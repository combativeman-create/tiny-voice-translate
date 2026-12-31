package com.local.tinyvt

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.sin

/**
 * v1.3: the expanded, in-place floating dictation bar shown when the smart bubble is tapped:
 *
 *     ( ✕ )   [ ▂▅▇█▇▅▂▁▂ ]   ( ✓ )
 *
 *  - left  : circular Cancel button  — #202938 fill, #394050 border, #E2E8F0 ✕
 *  - center: waveform pill            — #101825 fill, #394050 border, 9 cyan (#21D4ED) bars whose
 *            heights follow the real microphone loudness (setLevel); while the offline engine is
 *            transcribing it switches to three gently pulsing dots
 *  - right : circular Confirm button  — #0891B2 cyan-teal fill, white ✓
 *
 * Drawn directly on a Canvas: pure platform APIs, no AndroidX, no image assets. The window that
 * hosts it is FLAG_NOT_FOCUSABLE, so the app behind it (and its text field + keyboard) keeps the
 * input focus the whole time.
 */
class DictationBarView(context: Context, private val wPx: Int, private val hPx: Int) : View(context) {

    var onCancel: (() -> Unit)? = null
    var onConfirm: (() -> Unit)? = null

    private val density = resources.displayMetrics.density

    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val pillFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#101825")
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * density
        color = Color.parseColor("#394050")
    }
    private val cancelFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val cancelStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * density
    }
    private val confirmFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#0891B2")
    }
    private val confirmRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * density
        color = Color.parseColor("#7FE9FB")
    }
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 2.3f * density
    }
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 2.8f * density
        color = Color.parseColor("#21D4ED")
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#21D4ED")
    }
    private val pillRect = RectF()
    private val checkPath = Path()

    private var modeTranscribing = false
    private var targetLevel = 0f
    private var smoothLevel = 0f
    private var animating = false
    private var pressedZone = 0
    private var downX = 0f
    private var downY = 0f

    private val ticker = object : Runnable {
        override fun run() {
            if (!animating) return
            smoothLevel += (targetLevel - smoothLevel) * 0.38f
            invalidate()
            postDelayed(this, FRAME_MS)
        }
    }

    init {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        isClickable = true
        contentDescription = context.getString(R.string.bubble_content_desc)
    }

    fun setLevel(level: Float) {
        targetLevel = level.coerceIn(0f, 1f)
    }

    /** Switches the center pill from live bars to the pulsing «transcribing» dots. */
    fun setTranscribing(b: Boolean) {
        modeTranscribing = b
        targetLevel = if (b) 0f else targetLevel
        invalidate()
    }

    fun startAnimation() {
        if (animating) return
        animating = true
        postDelayed(ticker, FRAME_MS)
    }

    fun stopAnimation() {
        animating = false
        removeCallbacks(ticker)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
    }

    override fun onDetachedFromWindow() {
        stopAnimation()
        super.onDetachedFromWindow()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(wPx, hPx)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val d = density
        val cy = h / 2f

        val rBtn = 22f * d
        val c1x = 4f * d + rBtn
        val c3x = w - 4f * d - rBtn
        val pillL = 56f * d
        val pillR = w - 56f * d
        val pillT = 4f * d
        val pillB = h - 4f * d
        val pillRadius = (pillB - pillT) / 2f

        // soft layered drop shadow (reads as elevation on any wallpaper)
        shadowPaint.color = Color.parseColor("#33000000")
        val sd1 = 2.4f * d
        pillRect.set(pillL, pillT + sd1 * 0.4f, pillR, pillB + sd1)
        canvas.drawRoundRect(pillRect, pillRadius, pillRadius, shadowPaint)
        shadowPaint.color = Color.parseColor("#40000000")
        val sd2 = 1.0f * d
        pillRect.set(pillL + sd2 * 0.5f, pillT + sd2 * 0.5f, pillR - sd2 * 0.5f, pillB + sd2 * 0.9f)
        canvas.drawRoundRect(pillRect, pillRadius, pillRadius, shadowPaint)
        shadowPaint.color = Color.parseColor("#3D000000")
        canvas.drawCircle(c1x, cy + sd2 * 0.9f, rBtn, shadowPaint)
        canvas.drawCircle(c3x, cy + sd2 * 0.9f, rBtn, shadowPaint)

        // center waveform pill
        pillRect.set(pillL, pillT, pillR, pillB)
        canvas.drawRoundRect(pillRect, pillRadius, pillRadius, pillFillPaint)
        canvas.drawRoundRect(pillRect, pillRadius, pillRadius, strokePaint)

        // cancel (✕)
        cancelFill.color = if (pressedZone == ZONE_CANCEL) Color.parseColor("#2B3648") else Color.parseColor("#202938")
        canvas.drawCircle(c1x, cy, rBtn, cancelFill)
        cancelStroke.color = if (pressedZone == ZONE_CANCEL) Color.parseColor("#64748B") else Color.parseColor("#394050")
        canvas.drawCircle(c1x, cy, rBtn, cancelStroke)
        iconPaint.color = Color.parseColor("#E2E8F0")
        val arm = 5.2f * d
        canvas.drawLine(c1x - arm, cy - arm, c1x + arm, cy + arm, iconPaint)
        canvas.drawLine(c1x - arm, cy + arm, c1x + arm, cy - arm, iconPaint)

        // confirm (✓)
        canvas.drawCircle(c3x, cy, rBtn, confirmFill)
        if (pressedZone == ZONE_CONFIRM) canvas.drawCircle(c3x, cy, rBtn - 1.1f * d, confirmRing)
        iconPaint.color = Color.WHITE
        checkPath.reset()
        checkPath.moveTo(c3x - 5.4f * d, cy + 0.4f * d)
        checkPath.lineTo(c3x - 1.6f * d, cy + 4.0f * d)
        checkPath.lineTo(c3x + 5.6f * d, cy - 3.8f * d)
        canvas.drawPath(checkPath, iconPaint)

        // center content
        val cx = (pillL + pillR) / 2f
        val t = (SystemClock.uptimeMillis() % 100000L) / 1000f
        if (modeTranscribing) {
            // three gently pulsing dots
            val gap = 7.5f * d
            val rad = 2.5f * d
            for (i in 0 until 3) {
                val ph = t * 1.9f - i * 0.55f
                val pulse = 0.5f + 0.5f * sin(ph)
                dotPaint.alpha = (70 + 185 * pulse).toInt().coerceIn(0, 255)
                canvas.drawCircle(cx + (i - 1) * gap, cy, rad, dotPaint)
            }
        } else {
            // nine live waveform bars: each bar breathes a little when silent and jumps with the
            // real microphone loudness (smoothLevel) while the user speaks
            val gap = 7f * d
            val maxHalf = 11.5f * d
            val amp = smoothLevel.coerceIn(0f, 1f)
            val speed = 4.2f + amp * 5.6f
            for (i in 0 until BAR_COUNT) {
                val x = cx + (i - 4) * gap
                val base = 0.15f + 0.05f * sin(t * 2.4f + i * 0.55f)
                val wave = 0.50f + 0.50f * abs(sin(t * speed + i * 0.82f))
                val energy = (base + amp * wave * 0.92f).coerceIn(0.08f, 1f)
                val hh = maxHalf * energy
                canvas.drawLine(x, cy - hh, x, cy + hh, barPaint)
            }
        }
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        val d = density
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
                pressedZone = zoneAt(ev.x, ev.y, d)
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val moved = abs(ev.x - downX) > 12f * d || abs(ev.y - downY) > 12f * d
                if (moved && pressedZone != 0) {
                    pressedZone = 0
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                val zone = pressedZone
                pressedZone = 0
                invalidate()
                if (zone != 0 && zoneAt(ev.x, ev.y, d) == zone) {
                    performClick()
                    if (zone == ZONE_CANCEL) onCancel?.invoke() else onConfirm?.invoke()
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                pressedZone = 0
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(ev)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun zoneAt(x: Float, y: Float, d: Float): Int {
        val w = width.toFloat()
        val h = height.toFloat()
        val cy = h / 2f
        val rBtn = 22f * d
        val touchR = rBtn + 6f * d
        val c1x = 4f * d + rBtn
        val c3x = w - 4f * d - rBtn
        val dx1 = x - c1x
        val dy1 = y - cy
        if (dx1 * dx1 + dy1 * dy1 <= touchR * touchR) return ZONE_CANCEL
        val dx3 = x - c3x
        val dy3 = y - cy
        if (dx3 * dx3 + dy3 * dy3 <= touchR * touchR) return ZONE_CONFIRM
        return 0
    }

    companion object {
        /** Width/height of the expanded window in dp (3 pieces + small gaps + shadow room). */
        const val WIDTH_DP = 204f
        const val HEIGHT_DP = 56f
        const val BAR_COUNT = 9
        private const val FRAME_MS = 33L
        private const val ZONE_CANCEL = 1
        private const val ZONE_CONFIRM = 2
    }
}
