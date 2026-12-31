package com.local.tinyvt

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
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
import android.widget.Toast
import kotlin.math.roundToInt

/**
 * v1.2 «Wispr Flow style» smart bubble.
 *
 * One AccessibilityService does everything — the user only has to flip ONE switch in
 * Android settings (no «display over other apps» permission needed, because the bubble is an
 * overlay of type TYPE_ACCESSIBILITY_OVERLAY):
 *
 *  - It watches only WHETHER an editable text field has input focus (or the soft keyboard is
 *    visible) in the current app; it never reads, stores or sends any text.
 *  - When a text field gets focus / the keyboard opens, the pill appears (draggable, snaps to the
 *    nearest screen edge, saved position, and it sits just above the keyboard).
 *  - When focus leaves the text field and the keyboard closes, it hides again after a short
 *    debounce so rapid focus changes don't make it blink.
 *  - The bubble never appears over our own app (com.local.tinyvt).
 *  - Tapping it opens MainActivity straight on the «گفتار به متن» tab in dictation-ready mode.
 *  - After recording, the «کپی و درج در فیلد قبلی» button in the app returns to the previous app
 *    and pastes the transcript into the focused editable field (ACTION_PASTE); the text is always
 *    copied to the clipboard first, so even apps that refuse ACTION_PASTE can paste by hand.
 */
class BubbleAccessibilityService : AccessibilityService() {

    private lateinit var wm: WindowManager
    private lateinit var prefs: SharedPreferences
    private val handler = Handler(Looper.getMainLooper())

    private var bubbleView: SpeechBubbleView? = null
    private var lp: WindowManager.LayoutParams? = null
    private var touchHandler: BubbleTouchHandler? = null
    private var isShown = false

    private var sizePx = 0
    private var marginPx = 0
    private var screenW = 0
    private var screenH = 0
    private var preferredY = Int.MIN_VALUE
    private var lastKeyboardTop = 0
    private var hideRunnable: Runnable? = null

    // «paste back» state — the package the bubble was tapped from (where we paste back to)
    private var expectedReturnPackage: String? = null
    private var pendingPaste = false
    private var pasteDeadline = 0L
    private var pasteTargetPackage: String? = null
    private var pasteMismatchSince = 0L
    private var pasteRunnable: Runnable? = null

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == BubblePrefs.KEY_SMART_ENABLED) {
            handler.post {
                if (!isSmartEnabled()) {
                    cancelScheduledHide()
                    hideBubble()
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
                hideBubble()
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
        if (::wm.isInitialized) hideBubble()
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
            hideBubble()
            return
        }
        val kt = dockedKeyboardTop()
        if (kt != lastKeyboardTop) {
            lastKeyboardTop = kt
            if (isShown) repositionForKeyboard(kt)
        }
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

    private fun repositionForKeyboard(keyboardTop: Int) {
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

    private fun onBubbleTap() {
        // Remember which app the bubble was tapped in, so «کپی و درج در فیلد قبلی» knows where to go.
        expectedReturnPackage = currentForegroundPackage()
        cancelScheduledHide()
        hideBubble()
        try {
            val i = Intent(this, MainActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP
                )
                putExtra(MainActivity.EXTRA_OPEN_TAB, MainActivity.TAB_ASR)
                putExtra(MainActivity.EXTRA_DICTATION, true)
            }
            startActivity(i)
        } catch (e: Exception) {
        }
    }

    // ------------------------------------------------------------------ «paste back» into the previous app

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

        fun isConnected(): Boolean = instance != null
    }
}
