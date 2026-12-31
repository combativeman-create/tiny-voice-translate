package com.local.tinyvt

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.accessibility.AccessibilityManager
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.io.IOException

/**
 * Single-screen app with two bottom tabs:
 *   1) «گفتار به متن»  -> tinyasr (WebAssembly)  -> http://127.0.0.1:<port>/asr/
 *   2) «ترجمه»        -> tinytranslate (WebAssembly) -> http://127.0.0.1:<port>/translate/
 *
 * Everything (engines + Persian/English models) is packed inside the APK
 * assets and served by a small local HTTP server on the loopback interface,
 * so the app works completely offline (airplane mode). The server sends the
 * COOP/COEP headers WebAssembly threads need and the proper MIME types.
 */
class MainActivity : Activity() {

    private lateinit var asrWeb: WebView
    private lateinit var translateWeb: WebView
    private lateinit var tabAsr: TextView
    private lateinit var tabTranslate: TextView
    private lateinit var smartToggle: TextView
    private lateinit var bubbleToggle: TextView

    private var server: LocalAssetServer? = null
    private var port: Int = 0

    private var translateLoaded = false
    private var translateReady = false
    private var asrPageLoaded = false
    private var pendingDictation = false

    @Volatile
    private var pendingTranslateText: String? = null
    private var pendingAudioRequest: PermissionRequest? = null

    private val activeColor = Color.parseColor("#FFFFFF")
    private val inactiveColor = Color.parseColor("#98A0B0")
    private val chipIdleColor = Color.parseColor("#21D4ED")
    private val pageBgColor = Color.parseColor("#101825")

    private val bubblePrefs: SharedPreferences by lazy {
        getSharedPreferences(FloatingBubbleService.PREFS_NAME, MODE_PRIVATE)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        asrWeb = findViewById(R.id.asrWebView)
        translateWeb = findViewById(R.id.translateWebView)
        tabAsr = findViewById(R.id.tabAsr)
        tabTranslate = findViewById(R.id.tabTranslate)
        smartToggle = findViewById(R.id.smartToggle)
        bubbleToggle = findViewById(R.id.bubbleToggle)

        smartToggle.setOnClickListener { onSmartToggleClick() }
        bubbleToggle.setOnClickListener { toggleBubble() }
        updateSmartUi()
        updateBubbleUi()

        val srv = LocalAssetServer(assets, "www")
        try {
            port = srv.start()
        } catch (e: IOException) {
            Toast.makeText(this, "راه‌اندازی سرور محلی ممکن نشد", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        server = srv

        setupWebView(asrWeb)
        setupWebView(translateWeb)
        asrWeb.addJavascriptInterface(Bridge(), "AndroidBridge")
        translateWeb.addJavascriptInterface(Bridge(), "AndroidBridge")

        tabAsr.setOnClickListener { showTab(0) }
        tabTranslate.setOnClickListener { showTab(1) }

        asrWeb.loadUrl("http://127.0.0.1:$port/asr/")
        showTab(0)
        handleOpenTab(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleOpenTab(intent)
    }

    /** The floating bubble opens the app directly on the «گفتار به متن» tab, ready to dictate. */
    private fun handleOpenTab(intent: Intent?) {
        if (intent == null) return
        if (intent.getBooleanExtra(EXTRA_REQUEST_MIC, false)) {
            intent.removeExtra(EXTRA_REQUEST_MIC)
            askMicPermission()
        }
        if (intent.getStringExtra(EXTRA_OPEN_TAB) == TAB_ASR) {
            showTab(0)
            intent.removeExtra(EXTRA_OPEN_TAB)
            if (intent.getBooleanExtra(EXTRA_DICTATION, false)) {
                intent.removeExtra(EXTRA_DICTATION)
                pendingDictation = true
                if (asrPageLoaded) {
                    pendingDictation = false
                    asrWeb.post { triggerDictationReady() }
                }
            }
        }
    }

    /** v1.3: the inline floating bar needs RECORD_AUDIO; if it is missing, ask for it here once. */
    private fun askMicPermission() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) return
        Toast.makeText(this, getString(R.string.inline_mic_permission_needed), Toast.LENGTH_LONG).show()
        requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_AUDIO_DIRECT)
    }

    private fun triggerDictationReady() {
        try {
            asrWeb.evaluateJavascript("window.__tinyvtDictationReady && window.__tinyvtDictationReady()", null)
        } catch (e: Exception) {
        }
    }

    override fun onResume() {
        super.onResume()
        val pendingOverlay = bubblePrefs.getBoolean(KEY_PENDING_OVERLAY, false)
        val canOverlay = Settings.canDrawOverlays(this)
        if (pendingOverlay) {
            bubblePrefs.edit().putBoolean(KEY_PENDING_OVERLAY, false).apply()
            if (canOverlay) {
                enableBubble()
            } else {
                Toast.makeText(this, "بدون اجازه «نمایش روی سایر برنامه‌ها» حباب شناور کار نمی‌کند", Toast.LENGTH_LONG).show()
            }
        } else if (isBubbleOn() && canOverlay) {
            // Make sure the service is alive again after the activity was recreated.
            startBubbleService(false)
        }
        val pendingAccessibility = bubblePrefs.getBoolean(BubblePrefs.KEY_PENDING_ACCESSIBILITY, false)
        if (pendingAccessibility) {
            bubblePrefs.edit().putBoolean(BubblePrefs.KEY_PENDING_ACCESSIBILITY, false).apply()
            if (isAccessibilityServiceEnabled()) {
                bubblePrefs.edit().putBoolean(BubblePrefs.KEY_SMART_ENABLED, true).apply()
                Toast.makeText(this, getString(R.string.smart_bubble_enabled_toast), Toast.LENGTH_LONG).show()
            }
        }
        updateSmartUi()
        updateBubbleUi()
        // v1.3: our visible ASR page has its own engine + model in the same process; when our own
        // app is in front, the accessibility service's hidden inline engine lets go of its copy.
        try {
            BubbleAccessibilityService.instance?.onOwnAppForeground()
        } catch (e: Exception) {
        }
    }

    // ------------------------------------------------------------------ smart bubble (AccessibilityService)

    private fun isSmartEnabled(): Boolean = bubblePrefs.getBoolean(BubblePrefs.KEY_SMART_ENABLED, true)

    /** Is «حباب هوشمند گفتار» switched on in Android's Accessibility settings? */
    private fun isAccessibilityServiceEnabled(): Boolean {
        try {
            val am = getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
            val list = am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            val targetClass = BubbleAccessibilityService::class.java.name
            for (info in list) {
                val si = info.resolveInfo?.serviceInfo ?: continue
                if (si.packageName == packageName && si.name == targetClass) return true
            }
        } catch (e: Exception) {
        }
        try {
            val flat = Settings.Secure.getString(
                contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: ""
            val cn = ComponentName(this, BubbleAccessibilityService::class.java)
            val full = cn.flattenToString()
            val short = cn.flattenToShortString()
            for (part in flat.split(':')) {
                if (part.equals(full, true) || part.equals(short, true)) return true
            }
        } catch (e: Exception) {
        }
        return false
    }

    private fun updateSmartUi() {
        val on = isAccessibilityServiceEnabled() && isSmartEnabled()
        smartToggle.text = getString(if (on) R.string.smart_toggle_on else R.string.smart_toggle_off)
        smartToggle.setBackgroundResource(if (on) R.drawable.bg_chip_on else R.drawable.bg_chip_off)
        smartToggle.setTextColor(if (on) Color.WHITE else chipIdleColor)
    }

    private fun onSmartToggleClick() {
        if (!isAccessibilityServiceEnabled()) {
            // First time: walk the user to the one Accessibility switch that turns the bubble on.
            bubblePrefs.edit().putBoolean(BubblePrefs.KEY_PENDING_ACCESSIBILITY, true).apply()
            Toast.makeText(this, getString(R.string.smart_enable_hint_toast), Toast.LENGTH_LONG).show()
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            } catch (e: Exception) {
                Toast.makeText(this, getString(R.string.open_settings_failed), Toast.LENGTH_SHORT).show()
            }
            return
        }
        val next = !isSmartEnabled()
        bubblePrefs.edit().putBoolean(BubblePrefs.KEY_SMART_ENABLED, next).apply()
        updateSmartUi()
        Toast.makeText(
            this,
            getString(if (next) R.string.smart_bubble_enabled_toast else R.string.smart_bubble_disabled_toast),
            Toast.LENGTH_SHORT
        ).show()
    }

    // ------------------------------------------------------------------ floating bubble toggle

    private fun isBubbleOn(): Boolean = bubblePrefs.getBoolean(KEY_BUBBLE_ENABLED, false)

    private fun updateBubbleUi() {
        val on = isBubbleOn() && Settings.canDrawOverlays(this)
        bubbleToggle.text = getString(if (on) R.string.bubble_toggle_on else R.string.bubble_toggle_off)
        bubbleToggle.setBackgroundResource(if (on) R.drawable.bg_chip_on else R.drawable.bg_chip_off)
        bubbleToggle.setTextColor(if (on) Color.WHITE else chipIdleColor)
    }

    private fun toggleBubble() {
        if (isBubbleOn()) {
            bubblePrefs.edit().putBoolean(KEY_BUBBLE_ENABLED, false).apply()
            stopService(Intent(this, FloatingBubbleService::class.java))
            updateBubbleUi()
            Toast.makeText(this, "حباب شناور خاموش شد", Toast.LENGTH_SHORT).show()
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            bubblePrefs.edit().putBoolean(KEY_PENDING_OVERLAY, true).apply()
            Toast.makeText(
                this,
                "برای نمایش حباب شناور، گزینه «نمایش روی سایر برنامه‌ها» را برای این برنامه روشن کنید",
                Toast.LENGTH_LONG
            ).show()
            try {
                val i = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
                startActivity(i)
            } catch (e: Exception) {
                try {
                    startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
                } catch (e2: Exception) {
                    Toast.makeText(this, "باز کردن تنظیمات ممکن نشد", Toast.LENGTH_SHORT).show()
                }
            }
            return
        }
        enableBubble()
    }

    private fun enableBubble() {
        bubblePrefs.edit().putBoolean(KEY_BUBBLE_ENABLED, true).putBoolean(KEY_PENDING_OVERLAY, false).apply()
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
        }
        startBubbleService(true)
        updateBubbleUi()
    }

    private fun startBubbleService(showToast: Boolean) {
        try {
            val i = Intent(this, FloatingBubbleService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(i) else startService(i)
            if (showToast) {
                Toast.makeText(this, getString(R.string.manual_bubble_enabled_toast), Toast.LENGTH_SHORT).show()
            }
        } catch (e: Exception) {
            if (showToast) Toast.makeText(this, "روشن کردن حباب شناور ممکن نشد", Toast.LENGTH_SHORT).show()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView(wv: WebView) {
        val s = wv.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.databaseEnabled = true
        s.allowFileAccess = false
        s.allowContentAccess = false
        s.mediaPlaybackRequiresUserGesture = false
        s.javaScriptCanOpenWindowsAutomatically = false
        s.cacheMode = WebSettings.LOAD_NO_CACHE
        wv.setBackgroundColor(pageBgColor)
        wv.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (view === asrWeb) {
                    asrPageLoaded = true
                    if (pendingDictation) {
                        pendingDictation = false
                        triggerDictationReady()
                    }
                }
            }
        }
        wv.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) {
                handleWebPermission(request)
            }
        }
    }

    /** getUserMedia() from the page asks for RESOURCE_AUDIO_CAPTURE here. */
    private fun handleWebPermission(request: PermissionRequest) {
        val host = request.origin?.host ?: ""
        val wantsAudio = request.resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)
        if (host != "127.0.0.1" || !wantsAudio) {
            request.deny()
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            request.grant(request.resources)
        } else {
            pendingAudioRequest?.deny()
            pendingAudioRequest = request
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_AUDIO)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_NOTIFICATIONS) {
            val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                Toast.makeText(
                    this,
                    "اعلان‌ها خاموش است؛ حباب کار می‌کند اما اندروید ممکن است دیرتر آن را ببندد",
                    Toast.LENGTH_LONG
                ).show()
            }
            return
        }
        if (requestCode == REQUEST_AUDIO_DIRECT) {
            val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
            Toast.makeText(
                this,
                getString(if (granted) R.string.mic_permission_granted else R.string.mic_permission_denied),
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        if (requestCode != REQUEST_AUDIO) return
        val req = pendingAudioRequest
        pendingAudioRequest = null
        if (req != null) {
            val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
            if (granted) {
                req.grant(req.resources)
            } else {
                req.deny()
                Toast.makeText(this, "برای ضبط صدا، دسترسی میکروفون لازم است", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun showTab(index: Int) {
        val translate = index == 1
        asrWeb.visibility = if (translate) View.GONE else View.VISIBLE
        translateWeb.visibility = if (translate) View.VISIBLE else View.GONE
        tabAsr.setTextColor(if (translate) inactiveColor else activeColor)
        tabTranslate.setTextColor(if (translate) activeColor else inactiveColor)
        tabAsr.setBackgroundResource(if (translate) R.drawable.bg_tab_inactive else R.drawable.bg_tab_active)
        tabTranslate.setBackgroundResource(if (translate) R.drawable.bg_tab_active else R.drawable.bg_tab_inactive)
        if (translate && !translateLoaded) {
            translateLoaded = true
            translateWeb.loadUrl("http://127.0.0.1:$port/translate/")
        }
        if (translate) translateWeb.requestFocus() else asrWeb.requestFocus()
    }

    private fun copyToClipboard(t: String) {
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("tinyvt", t))
        } catch (e: Exception) {
        }
    }

    private fun deliverPendingText() {
        val text = pendingTranslateText ?: return
        if (!translateReady) return
        val js = "if (window.__tinyvtSetText) { window.__tinyvtSetText(${JSONObject.quote(text)}); }"
        translateWeb.evaluateJavascript(js, null)
    }

    private fun switchToTranslate(text: String) {
        pendingTranslateText = text
        showTab(1)
        deliverPendingText()
    }

    /** Methods exposed to the local pages as window.AndroidBridge */
    inner class Bridge {

        @JavascriptInterface
        fun openTranslate(text: String?) {
            val t = text ?: return
            if (t.isBlank()) return
            runOnUiThread { switchToTranslate(t) }
        }

        @JavascriptInterface
        fun clearPendingText() {
            pendingTranslateText = null
        }

        @JavascriptInterface
        fun copyText(text: String?) {
            val t = text ?: return
            runOnUiThread {
                copyToClipboard(t)
                Toast.makeText(this@MainActivity, getString(R.string.copy_done), Toast.LENGTH_SHORT).show()
            }
        }

        /** True when the smart bubble service is on, so «درج در فیلد قبلی» can paste back. */
        @JavascriptInterface
        fun deliverReady(): Boolean = BubbleAccessibilityService.isConnected()

        /**
         * «کپی و درج در فیلد قبلی»: copy the transcript, return to the previous app and let
         * BubbleAccessibilityService paste it into the focused field (clipboard is the fallback).
         */
        @JavascriptInterface
        fun deliverBack(text: String?) {
            val t = text?.trim().orEmpty()
            if (t.isEmpty()) return
            runOnUiThread {
                copyToClipboard(t)
                val svc = BubbleAccessibilityService.instance
                if (svc != null) {
                    svc.armPasteBack()
                    Toast.makeText(this@MainActivity, getString(R.string.paste_returning), Toast.LENGTH_SHORT).show()
                    moveTaskToBack(true)
                } else {
                    Toast.makeText(this@MainActivity, getString(R.string.paste_clipboard_only), Toast.LENGTH_LONG).show()
                }
            }
        }

        @JavascriptInterface
        fun pageReady() {
            runOnUiThread {
                translateReady = true
                deliverPendingText()
            }
        }

        /** v1.3: the «گفتار به متن» page mirrors its language mode (fa | en | auto) here so the
         *  in-place floating dictation bar transcribes with the same language. */
        @JavascriptInterface
        fun setMode(mode: String?) {
            val m = mode ?: return
            if (m != "fa" && m != "en" && m != "auto") return
            bubblePrefs.edit().putString(BubblePrefs.KEY_ASR_MODE, m).apply()
        }
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (translateWeb.visibility == View.VISIBLE) {
            showTab(0)
        } else {
            super.onBackPressed()
        }
    }

    override fun onDestroy() {
        try {
            server?.stop()
        } catch (e: Exception) {
        }
        try {
            asrWeb.destroy()
        } catch (e: Exception) {
        }
        try {
            translateWeb.destroy()
        } catch (e: Exception) {
        }
        super.onDestroy()
    }

    companion object {
        private const val REQUEST_AUDIO = 1001
        private const val REQUEST_NOTIFICATIONS = 1002
        private const val REQUEST_AUDIO_DIRECT = 1003
        private const val KEY_BUBBLE_ENABLED = BubblePrefs.KEY_BUBBLE_ENABLED
        private const val KEY_PENDING_OVERLAY = BubblePrefs.KEY_PENDING_OVERLAY
        const val EXTRA_OPEN_TAB = "open_tab"
        const val EXTRA_DICTATION = "dictation"
        const val EXTRA_REQUEST_MIC = "request_mic"
        const val TAB_ASR = "asr"
    }
}
