package com.local.tinyvt

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import org.json.JSONObject
import kotlin.math.roundToInt

/**
 * v1.3 «Wispr Flow style» in-place dictation — one AccessibilityService does everything:
 *
 *  - IDLE: the smart bubble (v1.2) appears next to an editable field / the open keyboard and never
 *    over our own app. It is a FLAG_NOT_FOCUSABLE TYPE_ACCESSIBILITY_OVERLAY window, so touching it
 *    never steals keyboard focus from the app the user is typing in.
 *  - The user taps the bubble: it expands IN PLACE into the floating dictation bar
 *    `( ✕ ) [ live waveform ] ( ✓ )` and recording starts immediately via [DictationMicService]
 *    (foreground service, foregroundServiceType="microphone"), while the hidden offline tinyasr
 *    engine ([ensureEngine] + assets/www/asr/headless.html) is pre-warmed in parallel. No app
 *    switch: the user stays in Telegram / Chrome / Notes with the cursor still in the text field.
 *  - ✕: discard the clip and collapse back to the idle bubble.
 *  - ✓: stop recording, transcribe the clip offline in the headless WebView, copy the text to the
 *    clipboard (safety net) and paste it straight into the focused editable field (ACTION_PASTE);
 *    if the app refuses ACTION_PASTE, a Persian toast tells the user the text is on the clipboard.
 *
 * The service never reads, stores or sends the content of any field; the transcript exists only
 * in memory for the paste. Everything (engine + models) runs on 127.0.0.1 from the APK assets.
 */
class BubbleAccessibilityService : AccessibilityService() {

    private enum class DictState { IDLE, RECORDING, STOPPING, TRANSCRIBING }

    private lateinit var wm: WindowManager
    private lateinit var prefs: SharedPreferences
    private val handler = Handler(Looper.getMainLooper())

    // ---- idle smart bubble
    private var bubbleView: SpeechBubbleView? = null
    private var lp: WindowManager.LayoutParams? = null
    private var touchHandler: BubbleTouchHandler? = null
    private var isShown = false

    // ---- expanded in-place dictation bar
    private var barView: DictationBarView? = null
    private var barLp: WindowManager.LayoutParams? = null
    private var state = DictState.IDLE

    private var sizePx = 0
    private var marginPx = 0
    private var screenW = 0
    private var screenH = 0
    private var preferredY = Int.MIN_VALUE
    private var lastKeyboardTop = 0
    private var hideRunnable: Runnable? = null

    // ---- v1.2 «paste back» from MainActivity (kept working: the app's own «درج در فیلد قبلی»)
    private var expectedReturnPackage: String? = null
    private var pendingPaste = false
    private var pasteDeadline = 0L
    private var pasteTargetPackage: String? = null
    private var pasteMismatchSince = 0L
    private var pasteRunnable: Runnable? = null

    // ---- v1.3 inline microphone
    private var micSession = 0
    private var micReady = false
    private var micServiceActive = false
    private var micWatchdog: Runnable? = null
    private var stopWatchdog: Runnable? = null
    private var directRecorder: PcmRecorder? = null

    // ---- v1.3 hidden offline engine (tinyasr WASM in a 1x1 WebView + loopback asset server)
    private var engineServer: LocalAssetServer? = null
    private var engineWeb: WebView? = null
    private var enginePageLoaded = false
    private var pendingDispatch: (() -> Unit)? = null
    private var transcribeToken = ""
    private var transcribeSeq = 0
    private var transcribeTimeout: Runnable? = null

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == BubblePrefs.KEY_SMART_ENABLED) {
            handler.post {
                if (!isSmartEnabled()) {
                    disableAll()
                } else {
                    evaluate(null)
                }
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        prefs = getSharedPreferences(BubblePrefs.PREFS_NAME, MODE_PRIVATE)
        prefs.registerOnSharedPreferenceChangeListener(prefsListener)
        updateMetrics()
        lastKeyboardTop = 0
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val ev = event ?: return
        val pkg = ev.packageName?.toString().orEmpty()
        if (pkg == packageName) {
            // Events of our own app: hide the bubble only when OUR app window is really in front.
            // (Events that come from the bubble's own overlay window while it floats over another
            // app must not hide it.)
            var activePkg: String? = null
            try {
                activePkg = rootInActiveWindow?.packageName?.toString()
            } catch (e: Exception) {
            }
            if (activePkg == null || activePkg == packageName) {
                cancelScheduledHide()
                if (state == DictState.IDLE) hideBubble()
            }
            return
        }
        evaluate(ev)
    }

    override fun onInterrupt() {
        // Nothing to interrupt: the bubble simply follows focus.
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        updateMetrics()
        if (state != DictState.IDLE) {
            val params = barLp ?: return
            val view = barView ?: return
            val w = barWidthPx()
            val rightSide = params.x + w / 2 >= screenW / 2
            val nx = if (rightSide) (screenW - w).coerceAtLeast(0) else 0
            if (params.x != nx) {
                params.x = nx
                try {
                    wm.updateViewLayout(view, params)
                } catch (e: Exception) {
                }
            }
            repositionForKeyboard(dockedKeyboardTop())
            return
        }
        val params = lp ?: return
        val view = bubbleView ?: return
        val b = bubbleBounds()
        val nx = params.x.coerceIn(0, b.maxX)
        val ny = preferredY.coerceIn(b.minY, b.maxY)
        if (nx != params.x || ny != params.y) {
            params.x = nx
            params.y = ny
            try {
                wm.updateViewLayout(view, params)
            } catch (e: Exception) {
            }
        }
    }

    override fun onDestroy() {
        try {
            if (::prefs.isInitialized) prefs.unregisterOnSharedPreferenceChangeListener(prefsListener)
        } catch (e: Exception) {
        }
        cancelScheduledHide()
        cancelPasteRunnable()
        pendingPaste = false
        state = DictState.IDLE
        micSession++
        micWatchdog?.let { handler.removeCallbacks(it) }
        micWatchdog = null
        stopWatchdog?.let { handler.removeCallbacks(it) }
        stopWatchdog = null
        cancelTranscribeTimers()
        try {
            directRecorder?.stop(false)
        } catch (e: Exception) {
        }
        directRecorder = null
        try {
            stopService(Intent(this, DictationMicService::class.java))
        } catch (e: Exception) {
        }
        if (::wm.isInitialized) {
            removeBar()
            hideBubble()
        }
        releaseEngine()
        handler.removeCallbacksAndMessages(null)
        if (instance === this) instance = null
        super.onDestroy()
    }

    // ------------------------------------------------------------------ smart show / hide

    private fun isSmartEnabled(): Boolean {
        val p = if (::prefs.isInitialized) prefs
        else getSharedPreferences(BubblePrefs.PREFS_NAME, MODE_PRIVATE)
        return p.getBoolean(BubblePrefs.KEY_SMART_ENABLED, true)
    }

    private fun evaluate(event: AccessibilityEvent?) {
        if (!isSmartEnabled()) {
            cancelScheduledHide()
            if (state == DictState.IDLE) hideBubble()
            return
        }
        val kt = dockedKeyboardTop()
        if (kt != lastKeyboardTop) {
            lastKeyboardTop = kt
            if (isShown || state != DictState.IDLE) repositionForKeyboard(kt)
        }
        if (state != DictState.IDLE) return      // the expanded bar is in charge right now
        if (isEditingActive(event)) {
            cancelScheduledHide()
            showBubble()
        } else {
            scheduleHide()
        }
    }

    /**
     * «Is the user typing somewhere?» — reliable across Chrome, Google app, Telegram, WhatsApp,
     * Samsung Notes…: an editable focused node, an editable event source, or a visible soft
     * keyboard (which only appears for text input on Samsung One UI / Android 14-15 even when
     * a search box doesn't flag isEditable).
     */
    private fun isEditingActive(event: AccessibilityEvent?): Boolean {
        var root: AccessibilityNodeInfo? = null
        try {
            root = rootInActiveWindow
        } catch (e: Exception) {
        }
        val rootPkg = root?.packageName?.toString()
        if (rootPkg == packageName) return false
        if (root != null) {
            try {
                val focus = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                if (focus != null && focus.isEditable) return true
            } catch (e: Exception) {
            }
        }
        try {
            val src = event?.source
            if (src != null && src.isEditable && event.packageName?.toString() != packageName) return true
        } catch (e: Exception) {
        }
        return isImeWindowVisible()
    }

    private fun scheduleHide() {
        if (!isShown || hideRunnable != null) return
        val r = Runnable {
            hideRunnable = null
            if (!isSmartEnabled()) {
                hideBubble()
                return@Runnable
            }
            if (state != DictState.IDLE) return@Runnable
            lastKeyboardTop = dockedKeyboardTop()
            if (isEditingActive(null)) {
                showBubble()
            } else {
                hideBubble()
            }
        }
        hideRunnable = r
        handler.postDelayed(r, HIDE_DELAY_MS)
    }

    private fun cancelScheduledHide() {
        hideRunnable?.let { handler.removeCallbacks(it) }
        hideRunnable = null
    }

    private fun updateMetrics() {
        val m = resources.displayMetrics
        screenW = m.widthPixels
        screenH = m.heightPixels
        sizePx = (BubblePrefs.SIZE_DP * m.density).roundToInt()
        marginPx = (BubblePrefs.MARGIN_DP * m.density).roundToInt()
    }

    private fun barWidthPx(): Int = (DictationBarView.WIDTH_DP * resources.displayMetrics.density).roundToInt()

    private fun barHeightPx(): Int = (DictationBarView.HEIGHT_DP * resources.displayMetrics.density).roundToInt()

    /** Top (in screen pixels) of a docked soft keyboard, or 0 when the keyboard is not shown. */
    private fun dockedKeyboardTop(): Int {
        var top = 0
        try {
            val wins = windows ?: return 0
            val minHeight = (screenH * 0.18f).roundToInt()
            for (w in wins) {
                if (w.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue
                val r = Rect()
                w.getBoundsInScreen(r)
                if (r.height() >= minHeight && r.top > 0 && r.top < screenH) {
                    if (top == 0 || r.top < top) top = r.top
                }
            }
        } catch (e: Exception) {
        }
        return top
    }

    /** The soft keyboard window is listed (with a non-empty frame) only while it is on screen. */
    private fun isImeWindowVisible(): Boolean {
        try {
            val wins = windows ?: return false
            for (w in wins) {
                if (w.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
                    val r = Rect()
                    w.getBoundsInScreen(r)
                    if (r.width() > 0 && r.height() > 0) return true
                }
            }
        } catch (e: Exception) {
        }
        return false
    }

    private fun bubbleBounds(keyboardTop: Int = dockedKeyboardTop()): BubbleBounds {
        val maxX = (screenW - sizePx).coerceAtLeast(0)
        val normalMaxY = (screenH - sizePx - marginPx * 3).coerceAtLeast(marginPx)
        val maxY = if (keyboardTop > 0) {
            (keyboardTop - sizePx - marginPx).coerceAtLeast(marginPx)
        } else {
            normalMaxY
        }
        return BubbleBounds(maxX, marginPx, maxY, screenW)
    }

    private fun barMaxY(keyboardTop: Int): Int {
        val h = barHeightPx()
        return if (keyboardTop > 0) {
            (keyboardTop - h - marginPx).coerceAtLeast(marginPx)
        } else {
            (screenH - h - marginPx * 3).coerceAtLeast(marginPx)
        }
    }

    private fun repositionForKeyboard(keyboardTop: Int) {
        if (state != DictState.IDLE) {
            val params = barLp ?: return
            val view = barView ?: return
            val ny = params.y.coerceIn(marginPx, barMaxY(keyboardTop))
            if (params.y != ny) {
                params.y = ny
                try {
                    wm.updateViewLayout(view, params)
                } catch (e: Exception) {
                }
            }
            return
        }
        val params = lp ?: return
        val view = bubbleView ?: return
        if (preferredY == Int.MIN_VALUE) return
        val b = bubbleBounds(keyboardTop)
        val ny = preferredY.coerceIn(b.minY, b.maxY)
        if (params.y != ny) {
            params.y = ny
            try {
                wm.updateViewLayout(view, params)
            } catch (e: Exception) {
            }
        }
    }

    private fun showBubble() {
        if (isShown && bubbleView != null) return
        if (state != DictState.IDLE) return
        updateMetrics()
        val prefX = prefs.getInt(BubblePrefs.KEY_X, Int.MIN_VALUE)
        val prefY = prefs.getInt(BubblePrefs.KEY_Y, Int.MIN_VALUE)
        preferredY = if (prefY != Int.MIN_VALUE) prefY else (screenH * 0.62f).roundToInt()

        val b = bubbleBounds()
        val x = if (prefX != Int.MIN_VALUE) prefX.coerceIn(0, b.maxX) else b.maxX
        val y = preferredY.coerceIn(b.minY, b.maxY)

        val view = SpeechBubbleView(this, sizePx)
        val params = WindowManager.LayoutParams(
            sizePx,
            sizePx,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        params.gravity = Gravity.TOP or Gravity.START
        params.x = x
        params.y = y

        val touch = BubbleTouchHandler(
            view = view,
            lp = params,
            wm = wm,
            sizePx = { sizePx },
            bounds = { bubbleBounds() },
            onTap = { onBubbleTap() },
            onDrag = { _, ny -> preferredY = ny },
            onSettle = { sx, sy ->
                preferredY = sy
                prefs.edit().putInt(BubblePrefs.KEY_X, sx).putInt(BubblePrefs.KEY_Y, sy).apply()
            }
        )
        view.setOnTouchListener(touch)

        // gentle pop-in
        view.scaleX = 0.72f
        view.scaleY = 0.72f
        view.alpha = 0f
        try {
            wm.addView(view, params)
        } catch (e: Exception) {
            return
        }
        bubbleView = view
        lp = params
        touchHandler = touch
        isShown = true
        view.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(150).start()
    }

    private fun hideBubble() {
        if (!isShown && bubbleView == null) return
        try {
            touchHandler?.cancelAnimation()
        } catch (e: Exception) {
        }
        val v = bubbleView
        bubbleView = null
        lp = null
        touchHandler = null
        isShown = false
        if (v != null) {
            try {
                wm.removeView(v)
            } catch (e: Exception) {
            }
        }
    }

    private fun currentForegroundPackage(): String? {
        try {
            val pkg = rootInActiveWindow?.packageName?.toString()
            if (!pkg.isNullOrEmpty() && pkg != packageName) return pkg
        } catch (e: Exception) {
        }
        return null
    }

    private fun disableAll() {
        cancelScheduledHide()
        if (state != DictState.IDLE) transitionToIdle()
        hideBubble()
        releaseEngine()
    }

    // ------------------------------------------------------------------ v1.3 in-place dictation

    private fun onBubbleTap() {
        startInlineDictation()
    }

    private fun hasMicPermission(): Boolean =
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun startInlineDictation() {
        if (!hasMicPermission()) {
            toast(getString(R.string.inline_mic_permission_needed))
            cancelScheduledHide()
            try {
                val i = Intent(this, MainActivity::class.java).apply {
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP
                    )
                    putExtra(MainActivity.EXTRA_OPEN_TAB, MainActivity.TAB_ASR)
                    putExtra(MainActivity.EXTRA_REQUEST_MIC, true)
                }
                startActivity(i)
            } catch (e: Exception) {
            }
            return
        }
        expectedReturnPackage = currentForegroundPackage()
        cancelScheduledHide()
        updateMetrics()

        // Anchor the expanded bar to wherever the idle bubble is right now.
        val cur = lp
        val anchorX: Int
        val anchorY: Int
        if (cur != null && isShown) {
            anchorX = cur.x
            anchorY = cur.y
        } else {
            val prefX = prefs.getInt(BubblePrefs.KEY_X, Int.MIN_VALUE)
            val prefY = prefs.getInt(BubblePrefs.KEY_Y, Int.MIN_VALUE)
            val bb = bubbleBounds()
            anchorX = if (prefX != Int.MIN_VALUE) prefX.coerceIn(0, bb.maxX) else bb.maxX
            anchorY = (if (prefY != Int.MIN_VALUE) prefY else (screenH * 0.62f).roundToInt())
                .coerceIn(bb.minY, bb.maxY)
        }

        hideBubble()
        if (!showBar(anchorX, anchorY)) {
            evaluate(null)
            return
        }
        state = DictState.RECORDING
        // Pre-warm the offline tinyasr engine while the user is still speaking.
        ensureEngine()
        startMicCapture()
    }

    private fun showBar(anchorX: Int, anchorY: Int): Boolean {
        removeBar()
        updateMetrics()
        val w = barWidthPx()
        val h = barHeightPx()
        val kt = dockedKeyboardTop()
        val rightSide = anchorX + sizePx / 2 >= screenW / 2
        val x = if (rightSide) (screenW - w).coerceAtLeast(0) else 0
        val centerY = anchorY + sizePx / 2
        val y = (centerY - h / 2).coerceIn(marginPx, barMaxY(kt))

        val view = DictationBarView(this, w, h)
        view.onCancel = { onBarCancel() }
        view.onConfirm = { onBarConfirm() }
        val params = WindowManager.LayoutParams(
            w,
            h,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        params.gravity = Gravity.TOP or Gravity.START
        params.x = x
        params.y = y
        view.scaleX = 0.88f
        view.scaleY = 0.88f
        view.alpha = 0f
        return try {
            wm.addView(view, params)
            barView = view
            barLp = params
            view.startAnimation()
            view.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(130).start()
            true
        } catch (e: Exception) {
            false
        }
    }

    private fun removeBar() {
        if (!::wm.isInitialized) return
        val v = barView
        barView = null
        barLp = null
        if (v != null) {
            try {
                v.stopAnimation()
            } catch (e: Exception) {
            }
            try {
                wm.removeView(v)
            } catch (e: Exception) {
            }
        }
    }

    private fun onBarCancel() {
        if (state == DictState.IDLE) return
        transitionToIdle()
    }

    private fun onBarConfirm() {
        if (state != DictState.RECORDING) return
        state = DictState.STOPPING
        barView?.setTranscribing(true)
        stopMic(true)
        // safety: if the microphone never hands over a clip, don't stay stuck in STOPPING
        val wd = Runnable {
            stopWatchdog = null
            if (state == DictState.STOPPING) {
                toast(getString(R.string.inline_no_speech))
                transitionToIdle()
            }
        }
        stopWatchdog = wd
        handler.postDelayed(wd, STOP_WATCHDOG_MS)
    }

    /** Ends the current inline dictation (recording/transcribing) and returns to the idle bubble. */
    private fun transitionToIdle() {
        state = DictState.IDLE
        cancelTranscribeTimers()
        stopWatchdog?.let { handler.removeCallbacks(it) }
        stopWatchdog = null
        micWatchdog?.let { handler.removeCallbacks(it) }
        micWatchdog = null
        micSession++
        stopMic(false)
        removeBar()
        transcribeToken = ""
        evaluate(null)
    }

    // ---- microphone

    private fun startMicCapture() {
        micReady = false
        val sid = ++micSession
        try {
            micServiceActive = true
            val i = Intent(this, DictationMicService::class.java).apply {
                action = DictationMicService.ACTION_START
                putExtra(DictationMicService.EXTRA_SESSION, sid)
            }
            startForegroundService(i)
            val wd = Runnable {
                micWatchdog = null
                if (micSession == sid && state == DictState.RECORDING && !micReady) {
                    // The foreground service did not report back — try AudioRecord straight from here.
                    startDirectMic(sid)
                }
            }
            micWatchdog = wd
            handler.postDelayed(wd, MIC_WATCHDOG_MS)
        } catch (e: Exception) {
            startDirectMic(sid)
        }
    }

    private fun startDirectMic(sid: Int) {
        if (sid != micSession) return
        if (state != DictState.RECORDING && state != DictState.STOPPING) return
        if (directRecorder != null) return
        micServiceActive = false
        try {
            stopService(Intent(this, DictationMicService::class.java))
        } catch (e: Exception) {
        }
        val rec = PcmRecorder(handler)
        directRecorder = rec
        rec.start(object : PcmRecorder.Callbacks {
            override fun onStarted(ok: Boolean, error: String?) {
                if (sid != micSession) {
                    rec.stop(false)
                    return
                }
                if (ok) {
                    micReady = true
                    if (state == DictState.STOPPING) rec.stop(true)
                } else {
                    onMicStartFailed()
                }
            }

            override fun onLevel(level: Float) {
                if (sid == micSession && state == DictState.RECORDING) barView?.setLevel(level)
            }

            override fun onFinished(pcm: ByteArray, discarded: Boolean) {
                if (directRecorder === rec) directRecorder = null
                if (discarded || pcm.isEmpty()) return
                if (sid == micSession) handleMicAudio(pcm)
            }
        })
    }

    /** Callbacks from [DictationMicService] (arrive on the main thread via the shared Handler). */
    fun onMicStarted(session: Int, ok: Boolean, error: String?) {
        if (session != micSession) return
        micWatchdog?.let { handler.removeCallbacks(it) }
        micWatchdog = null
        if (ok) {
            micReady = true
            if (state == DictState.STOPPING) sendMicStop(true)
        } else {
            micServiceActive = false
            startDirectMic(session)
        }
    }

    fun onMicLevel(session: Int, level: Float) {
        if (session != micSession) return
        if (state == DictState.RECORDING) barView?.setLevel(level)
    }

    fun onMicAudio(session: Int, pcm: ByteArray, discarded: Boolean) {
        if (session != micSession) return
        micServiceActive = false
        if (discarded || pcm.isEmpty()) return
        handleMicAudio(pcm)
    }

    private fun handleMicAudio(pcm: ByteArray) {
        stopWatchdog?.let { handler.removeCallbacks(it) }
        stopWatchdog = null
        if (state != DictState.STOPPING && state != DictState.RECORDING) return
        beginTranscribe(pcm)
    }

    private fun stopMic(deliver: Boolean) {
        micWatchdog?.let { handler.removeCallbacks(it) }
        micWatchdog = null
        val d = directRecorder
        if (d != null) {
            d.stop(deliver)
            if (!deliver) directRecorder = null
            return
        }
        if (!micServiceActive) return
        sendMicStop(deliver)
        if (!deliver) {
            micServiceActive = false
            try {
                stopService(Intent(this, DictationMicService::class.java))
            } catch (e: Exception) {
            }
        }
    }

    private fun sendMicStop(deliver: Boolean) {
        try {
            val i = Intent(this, DictationMicService::class.java).apply {
                action = if (deliver) DictationMicService.ACTION_STOP else DictationMicService.ACTION_CANCEL
            }
            startService(i)
        } catch (e: Exception) {
        }
    }

    private fun onMicStartFailed() {
        if (state == DictState.IDLE) return
        toast(getString(R.string.inline_mic_error))
        transitionToIdle()
    }

    // ---- offline transcription

    private fun beginTranscribe(pcm: ByteArray) {
        if (pcm.size < MIN_AUDIO_BYTES) {
            toast(getString(R.string.inline_no_speech))
            transitionToIdle()
            return
        }
        // quick silence gate: a clip whose loudest sample is tiny is just room noise
        var peak = 0
        var i = 0
        while (i + 1 < pcm.size) {
            val lo = pcm[i].toInt() and 0xFF
            val hi = pcm[i + 1].toInt()
            val s = (hi shl 8) or lo
            val a = if (s < 0) -s else s
            if (a > peak) peak = a
            i += 2
        }
        if (peak < SILENCE_PEAK) {
            toast(getString(R.string.inline_no_speech))
            transitionToIdle()
            return
        }
        val wav = buildWav(pcm)
        val server = ensureServer()
        val web = ensureEngine()
        if (server == null || web == null) {
            toast(getString(R.string.inline_transcribe_failed))
            transitionToIdle()
            return
        }
        server.setPendingAudio(wav)
        val token = (++transcribeSeq).toString()
        transcribeToken = token
        state = DictState.TRANSCRIBING
        barView?.setTranscribing(true)
        val mode = BubblePrefs.asrMode(this)
        val timeout = Runnable {
            if (state == DictState.TRANSCRIBING && transcribeToken == token) {
                transcribeTimeout = null
                toast(getString(R.string.inline_transcribe_failed))
                transitionToIdle()
            }
        }
        transcribeTimeout = timeout
        handler.postDelayed(timeout, TRANSCRIBE_TIMEOUT_MS)
        if (enginePageLoaded) {
            dispatchTranscribe(token, mode)
        } else {
            pendingDispatch = { dispatchTranscribe(token, mode) }
        }
    }

    private fun dispatchTranscribe(token: String, mode: String) {
        val web = engineWeb ?: return
        try {
            val js = "window.__inlineTranscribe && window.__inlineTranscribe(" +
                JSONObject.quote(token) + ", " + JSONObject.quote(mode) + ")"
            web.evaluateJavascript(js, null)
        } catch (e: Exception) {
            onEngineError(token, "eval_failed")
        }
    }

    private fun cancelTranscribeTimers() {
        transcribeTimeout?.let { handler.removeCallbacks(it) }
        transcribeTimeout = null
        pendingDispatch = null
    }

    private fun onEngineTranscript(token: String?, text: String?) {
        if (state != DictState.TRANSCRIBING) return
        if (token == null || token != transcribeToken) return
        cancelTranscribeTimers()
        val out = text?.trim().orEmpty()
        if (out.isEmpty()) {
            toast(getString(R.string.inline_no_speech))
            transitionToIdle()
            return
        }
        deliverTranscript(out)
    }

    private fun onEngineError(token: String?, message: String?) {
        if (state != DictState.TRANSCRIBING) return
        if (token != null && token.isNotEmpty() && token != transcribeToken) return
        cancelTranscribeTimers()
        toast(getString(R.string.inline_transcribe_failed))
        transitionToIdle()
    }

    private fun deliverTranscript(text: String) {
        // Always copy to the clipboard FIRST — the safety net for apps that refuse ACTION_PASTE.
        var clipOk = false
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("tinyvt", text))
            clipOk = true
        } catch (e: Exception) {
        }
        val pasted = tryPasteIntoFocusedField()
        transitionToIdle()
        if (!pasted) {
            toast(getString(if (clipOk) R.string.inline_paste_clipboard else R.string.inline_transcribe_failed))
        }
    }

    /** ACTION_PASTE into the focused editable field of whatever app is in front (never our own). */
    private fun tryPasteIntoFocusedField(): Boolean {
        val roots = ArrayList<AccessibilityNodeInfo>()
        try {
            val active = rootInActiveWindow
            if (active != null && active.packageName?.toString() != packageName) roots.add(active)
        } catch (e: Exception) {
        }
        try {
            val wins = windows
            if (wins != null) {
                for (w in wins) {
                    if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
                    try {
                        val r = w.root
                        if (r != null && r.packageName?.toString() != packageName) roots.add(r)
                    } catch (e: Exception) {
                    }
                }
            }
        } catch (e: Exception) {
        }
        for (root in roots) {
            val pkg = root.packageName?.toString() ?: continue
            val node = findEditableNode(root, pkg) ?: continue
            try {
                if (!node.isFocused) node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                var ok = node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                if (!ok) {
                    node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    ok = node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                }
                if (ok) return true
            } catch (e: Exception) {
            }
        }
        return false
    }

    // ---- hidden engine (headless tinyasr WebView + loopback asset server)

    private fun ensureServer(): LocalAssetServer? {
        val cur = engineServer
        if (cur != null) return cur
        val s = LocalAssetServer(assets, "www")
        return try {
            s.start()
            engineServer = s
            s
        } catch (e: Exception) {
            null
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun ensureEngine(): WebView? {
        val existing = engineWeb
        if (existing != null) return existing
        val srv = ensureServer() ?: return null
        val web = try {
            WebView(this)
        } catch (e: Exception) {
            // some ROMs insist on a themed context for a WebView created outside an Activity
            try {
                WebView(android.view.ContextThemeWrapper(this, android.R.style.Theme_DeviceDefault))
            } catch (e2: Exception) {
                return null
            }
        }
        val s = web.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.databaseEnabled = true
        s.allowFileAccess = false
        s.allowContentAccess = false
        s.mediaPlaybackRequiresUserGesture = false
        s.javaScriptCanOpenWindowsAutomatically = false
        s.cacheMode = WebSettings.LOAD_NO_CACHE
        web.setBackgroundColor(0xFF101825.toInt())
        web.addJavascriptInterface(InlineBridge(), "AndroidInlineBridge")
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                if (view !== engineWeb) return
                enginePageLoaded = true
                val p = pendingDispatch
                pendingDispatch = null
                p?.invoke()
            }
        }
        enginePageLoaded = false
        engineWeb = web
        val mode = BubblePrefs.asrMode(this)
        return try {
            web.loadUrl("http://127.0.0.1:${srv.port}/asr/headless.html?mode=$mode")
            web
        } catch (e: Exception) {
            releaseEngine()
            null
        }
    }

    private fun releaseEngine() {
        val v = engineWeb
        engineWeb = null
        enginePageLoaded = false
        pendingDispatch = null
        if (v != null) {
            try {
                v.stopLoading()
            } catch (e: Exception) {
            }
            try {
                v.removeJavascriptInterface("AndroidInlineBridge")
            } catch (e: Exception) {
            }
            try {
                v.destroy()
            } catch (e: Exception) {
            }
        }
        try {
            engineServer?.stop()
        } catch (e: Exception) {
        }
        engineServer = null
    }

    /**
     * Called by MainActivity when our own app comes to the front: the visible app has its own
     * full ASR WebView + model in the same process, so the hidden inline engine lets go of its
     * copy of the model (RAM) until the next bubble tap pre-warms it again.
     */
    fun onOwnAppForeground() {
        handler.post {
            if (state != DictState.IDLE) return@post
            hideBubble()
            releaseEngine()
        }
    }

    /** Bridge of headless.html. Every method is called from the WebView's background thread. */
    inner class InlineBridge {
        @JavascriptInterface
        fun onAsrReady(threads: String?) {
            // engine initialised; nothing native needs to do here (page continues to load the model)
        }

        @JavascriptInterface
        fun onModelReady(file: String?) {
            // model loaded in the headless engine
        }

        @JavascriptInterface
        fun onTranscript(token: String?, text: String?) {
            handler.post { onEngineTranscript(token, text) }
        }

        @JavascriptInterface
        fun onError(token: String?, message: String?) {
            handler.post { onEngineError(token, message) }
        }
    }

    private fun buildWav(pcm: ByteArray): ByteArray {
        val total = pcm.size
        val out = ByteArray(44 + total)
        fun w32(o: Int, v: Int) {
            out[o] = (v and 0xFF).toByte()
            out[o + 1] = ((v shr 8) and 0xFF).toByte()
            out[o + 2] = ((v shr 16) and 0xFF).toByte()
            out[o + 3] = ((v shr 24) and 0xFF).toByte()
        }
        fun w16(o: Int, v: Int) {
            out[o] = (v and 0xFF).toByte()
            out[o + 1] = ((v shr 8) and 0xFF).toByte()
        }
        fun str(o: Int, v: String) {
            for (k in v.indices) out[o + k] = v[k].code.toByte()
        }
        str(0, "RIFF")
        w32(4, 36 + total)
        str(8, "WAVE")
        str(12, "fmt ")
        w32(16, 16)
        w16(20, 1)          // PCM
        w16(22, 1)          // mono
        w32(24, PcmRecorder.SAMPLE_RATE)
        w32(28, PcmRecorder.SAMPLE_RATE * 2)
        w16(32, 2)
        w16(34, 16)
        str(36, "data")
        w32(40, total)
        System.arraycopy(pcm, 0, out, 44, total)
        return out
    }

    // ------------------------------------------------------------------ v1.2 «paste back» into the previous app

    /**
     * Called by MainActivity right after it copied the transcript to the clipboard and moved
     * itself to the back. Returns to the previous app, finds the focused editable field there
     * and pastes (ACTION_PASTE) — polling for a few seconds because the window transition takes
     * a moment. If the app refuses, the clipboard already holds the text.
     */
    fun armPasteBack() {
        handler.post {
            if (pendingPaste) return@post
            pendingPaste = true
            pasteDeadline = SystemClock.uptimeMillis() + PASTE_TIMEOUT_MS
            pasteTargetPackage = expectedReturnPackage
            pasteMismatchSince = 0L
            cancelPasteRunnable()
            val r = object : Runnable {
                override fun run() {
                    pasteRunnable = null
                    if (!pendingPaste) return
                    if (SystemClock.uptimeMillis() > pasteDeadline) {
                        pendingPaste = false
                        pasteTargetPackage = null
                        toast(getString(R.string.paste_clipboard_only))
                        return
                    }
                    if (tryPasteOnce()) return
                    pasteRunnable = this
                    handler.postDelayed(this, PASTE_RETRY_MS)
                }
            }
            pasteRunnable = r
            handler.postDelayed(r, PASTE_FIRST_DELAY_MS)
        }
    }

    private fun cancelPasteRunnable() {
        pasteRunnable?.let { handler.removeCallbacks(it) }
        pasteRunnable = null
    }

    private fun tryPasteOnce(): Boolean {
        var found: AccessibilityNodeInfo? = null
        try {
            found = rootInActiveWindow
        } catch (e: Exception) {
        }
        val root = found ?: return false
        val pkg = root.packageName?.toString() ?: return false
        if (pkg == packageName) return false

        val target = pasteTargetPackage
        if (target == null) {
            pasteTargetPackage = pkg
        } else if (pkg != target) {
            // The app we came from is still not in front (transition running). After a short grace
            // period accept whatever app is actually in front now.
            val now = SystemClock.uptimeMillis()
            if (pasteMismatchSince == 0L) pasteMismatchSince = now
            if (now - pasteMismatchSince < 1200L) return false
            pasteTargetPackage = pkg
        }

        val node = findEditableNode(root, pkg) ?: return false
        try {
            if (!node.isFocused) node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            var ok = node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            if (!ok) {
                node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                ok = node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            }
            if (ok) {
                pendingPaste = false
                pasteTargetPackage = null
                toast(getString(R.string.paste_done))
                return true
            }
        } catch (e: Exception) {
        }
        return false
    }

    private fun findEditableNode(root: AccessibilityNodeInfo, rootPkg: String): AccessibilityNodeInfo? {
        try {
            val focus = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (focus != null && focus.isEditable && focus.isVisibleToUser) return focus
        } catch (e: Exception) {
        }
        // Fallback: first visible enabled editable field of the same app (bounded search).
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 300) {
            val n = queue.removeFirst()
            visited++
            try {
                if (n.isEditable && n.isVisibleToUser && n.isEnabled &&
                    n.packageName?.toString() == rootPkg
                ) {
                    return n
                }
                for (i in 0 until n.childCount) {
                    val c = n.getChild(i)
                    if (c != null) queue.add(c)
                }
            } catch (e: Exception) {
            }
        }
        return null
    }

    private fun toast(msg: String) {
        try {
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
        }
    }

    companion object {
        @Volatile
        var instance: BubbleAccessibilityService? = null
            private set

        private const val HIDE_DELAY_MS = 450L
        private const val PASTE_FIRST_DELAY_MS = 260L
        private const val PASTE_RETRY_MS = 200L
        private const val PASTE_TIMEOUT_MS = 5000L

        private const val MIC_WATCHDOG_MS = 2500L
        private const val STOP_WATCHDOG_MS = 2500L
        private const val TRANSCRIBE_TIMEOUT_MS = 45000L
        private const val MIN_AUDIO_BYTES = 8000          // 0.25 s of 16 kHz PCM-16
        private const val SILENCE_PEAK = 60               // ≈ -55 dBFS: below this it is room noise

        fun isConnected(): Boolean = instance != null
    }
}
