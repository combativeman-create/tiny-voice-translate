package com.local.tinyvt

import android.animation.Animator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import kotlin.math.abs
import kotlin.math.roundToInt

/** Shared preferences keys and geometry for the floating speed-dictation bubble. */
object BubblePrefs {
    const val PREFS_NAME = "tinyvt_bubble"
    const val KEY_X = "bubble_x"
    const val KEY_Y = "bubble_y"

    /** v1.2: the «smart» bubble (AccessibilityService) master switch (default on). */
    const val KEY_SMART_ENABLED = "smart_enabled"

    /** Set while we sent the user to the Accessibility settings page, so onResume can confirm. */
    const val KEY_PENDING_ACCESSIBILITY = "pending_accessibility"

    /** v1.1 manual «always on» bubble (overlay permission + foreground service). */
    const val KEY_BUBBLE_ENABLED = "enabled"
    const val KEY_PENDING_OVERLAY = "pending"

    /** v1.3: the language mode chosen in the main app («fa» Persian | «en» English | «auto»), so the
     *  in-place floating dictation bar transcribes with the same language as the main page. */
    const val KEY_ASR_MODE = "asr_mode"

    /** View size in dp (includes a few dp of room around the pill for the soft shadow). */
    const val SIZE_DP = 64
    const val MARGIN_DP = 4

    /** "fa" (default), "en" or "auto". */
    fun asrMode(context: Context): String {
        val p = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val m = p.getString(KEY_ASR_MODE, "fa")
        return if (m == "fa" || m == "en" || m == "auto") m else "fa"
    }
}

/** Screen limits for dragging the bubble (re-read on demand: the keyboard changes maxY). */
data class BubbleBounds(val maxX: Int, val minY: Int, val maxY: Int, val screenWidth: Int)

/**
 * v1.2 «Wispr Flow style» floating pill:
 * a dark navy rounded square (#1A2433) with a subtle #394050 border, a soft drop shadow and
 * crisp cyan-teal (#21D4ED) waveform bars — the same icon language as the sampled app theme.
 * Drawn directly on a Canvas: pure platform APIs, no AndroidX, no image assets.
 */
class SpeechBubbleView(context: Context, private val size: Int) : View(context) {

    private val density = resources.displayMetrics.density

    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#1A2433")
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * density
        color = Color.parseColor("#394050")
    }
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 2.6f * density
        color = Color.parseColor("#21D4ED")
    }
    private val pill = RectF()
    private val barHeights = floatArrayOf(0.34f, 0.62f, 0.95f, 0.68f, 0.38f)

    init {
        contentDescription = context.getString(R.string.bubble_content_desc)
        isClickable = true
        // Keep the bubble itself out of accessibility events (otherwise the smart service would
        // see its own overlay window as an event source).
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(size, size)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val cx = w / 2f
        val cy = h / 2f
        val inset = size * 0.078f          // ~5dp of shadow room at 64dp
        val half = minOf(w, h) / 2f - inset
        val radius = half * 0.62f          // rounded square, like the Wispr pill
        pill.set(cx - half, cy - half, cx + half, cy + half)

        // soft layered drop shadow (reads as elevation on any wallpaper)
        shadowPaint.color = Color.parseColor("#22000000")
        val d1 = 3.4f * density
        canvas.drawRoundRect(
            pill.left, pill.top + d1 * 0.30f, pill.right, pill.bottom + d1,
            radius + 1f * density, radius + 1f * density, shadowPaint
        )
        shadowPaint.color = Color.parseColor("#3A000000")
        val d2 = 1.1f * density
        canvas.drawRoundRect(
            pill.left + d2 * 0.5f, pill.top + d2 * 0.5f, pill.right - d2 * 0.5f, pill.bottom + d2 * 0.9f,
            radius, radius, shadowPaint
        )

        // body + subtle border
        canvas.drawRoundRect(pill, radius, radius, fillPaint)
        canvas.drawRoundRect(pill, radius, radius, strokePaint)

        // cyan-teal waveform bars
        val gap = half * 0.27f
        val maxHalf = half * 0.46f
        val startX = cx - gap * 2f
        for (i in barHeights.indices) {
            val hh = maxHalf * barHeights[i]
            val x = startX + i * gap
            canvas.drawLine(x, cy - hh, x, cy + hh, barPaint)
        }
    }
}

/**
 * Shared drag + tap behaviour for both bubbles (smart Accessibility overlay and manual overlay):
 * drag anywhere inside [bounds], snap to the nearest screen edge on release, tap fires [onTap].
 */
class BubbleTouchHandler(
    private val view: View,
    private val lp: WindowManager.LayoutParams,
    private val wm: WindowManager,
    private val sizePx: () -> Int,
    private val bounds: () -> BubbleBounds,
    private val onTap: () -> Unit,
    private val onDrag: (Int, Int) -> Unit,
    private val onSettle: (Int, Int) -> Unit
) : View.OnTouchListener {

    private val slop = 8 * view.resources.displayMetrics.density
    private var downRawX = 0f
    private var downRawY = 0f
    private var startX = 0
    private var startY = 0
    private var moved = false
    private var anim: ValueAnimator? = null

    fun cancelAnimation() {
        try {
            anim?.cancel()
        } catch (e: Exception) {
        }
        anim = null
    }

    override fun onTouch(v: View, ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                cancelAnimation()
                downRawX = ev.rawX
                downRawY = ev.rawY
                startX = lp.x
                startY = lp.y
                moved = false
                view.animate().cancel()
                view.animate().scaleX(0.94f).scaleY(0.94f).setDuration(80).start()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = ev.rawX - downRawX
                val dy = ev.rawY - downRawY
                if (!moved && (abs(dx) > slop || abs(dy) > slop)) moved = true
                if (moved) {
                    val b = bounds()
                    lp.x = (startX + dx).roundToInt().coerceIn(0, b.maxX)
                    lp.y = (startY + dy).roundToInt().coerceIn(b.minY, b.maxY)
                    try {
                        wm.updateViewLayout(view, lp)
                    } catch (e: Exception) {
                    }
                    onDrag(lp.x, lp.y)
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                view.animate().scaleX(1f).scaleY(1f).setDuration(90).start()
                if (!moved) {
                    view.performClick()
                    onTap()
                } else {
                    snapToEdge()
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                view.animate().scaleX(1f).scaleY(1f).setDuration(90).start()
                if (moved) snapToEdge()
                return true
            }
        }
        return false
    }

    private fun snapToEdge() {
        val b = bounds()
        val targetX = if (lp.x + sizePx() / 2 < b.screenWidth / 2) 0 else b.maxX
        val fromX = lp.x
        val a = ValueAnimator.ofInt(fromX, targetX)
        a.duration = 170
        a.interpolator = DecelerateInterpolator()
        a.addUpdateListener { animator ->
            lp.x = (animator.animatedValue as Int).coerceIn(0, b.maxX)
            try {
                wm.updateViewLayout(view, lp)
            } catch (e: Exception) {
            }
        }
        a.addListener(object : Animator.AnimatorListener {
            override fun onAnimationStart(animation: Animator) {}
            override fun onAnimationCancel(animation: Animator) {}
            override fun onAnimationRepeat(animation: Animator) {}
            override fun onAnimationEnd(animation: Animator) {
                lp.x = targetX
                try {
                    wm.updateViewLayout(view, lp)
                } catch (e: Exception) {
                }
                onSettle(targetX, lp.y)
            }
        })
        anim = a
        a.start()
    }
}
