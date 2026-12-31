package com.local.tinyvt

import android.animation.ValueAnimator
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * A small draggable floating bubble (like Whisper's) that stays in the corner of the screen as a
 * shortcut to the «گفتار به متن» tab. Pure platform APIs — no AndroidX / no external libraries.
 *
 * - Drawn with a Canvas (dark navy #0D1621 circle + #14B8C4 ring + white mic), matches the app theme.
 * - Drag anywhere, snaps to the nearest screen edge on release; position is remembered.
 * - Tap launches MainActivity with extra open_tab=asr.
 * - Runs as a special-use foreground service with a low-priority persistent notification so
 *   Android keeps it alive.
 */
class FloatingBubbleService : Service() {

    private var windowManager: WindowManager? = null
    private var bubbleView: BubbleView? = null
    private var params: WindowManager.LayoutParams? = null
    private var prefs: android.content.SharedPreferences? = null

    private var screenWidth = 0
    private var screenHeight = 0
    private var sizePx = 0
    private var marginPx = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        createNotificationChannel()
        if (!promoteToForeground()) {
            stopSelf()
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return
        }
        showBubble()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (bubbleView == null && Settings.canDrawOverlays(this)) {
            showBubble()
        }
        return START_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        updateScreenMetrics()
        val lp = params ?: return
        val view = bubbleView ?: return
        val clampedX = lp.x.coerceIn(0, maxX())
        val clampedY = lp.y.coerceIn(minY(), maxY())
        if (clampedX != lp.x || clampedY != lp.y) {
            lp.x = clampedX
            lp.y = clampedY
            try {
                windowManager?.updateViewLayout(view, lp)
            } catch (e: Exception) {
            }
        }
    }

    override fun onDestroy() {
        try {
            bubbleView?.let { windowManager?.removeView(it) }
        } catch (e: Exception) {
        }
        bubbleView = null
        params = null
        super.onDestroy()
    }

    // ------------------------------------------------------------------ notification

    private fun createNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.bubble_channel_name),
            NotificationManager.IMPORTANCE_LOW
        )
        ch.description = getString(R.string.bubble_channel_desc)
        ch.setShowBadge(false)
        ch.lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        nm.createNotificationChannel(ch)
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(MainActivity.EXTRA_OPEN_TAB, MainActivity.TAB_ASR)
        }
        val pi = PendingIntent.getActivity(
            this, 42, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_mic)
            .setContentTitle(getString(R.string.bubble_notif_title))
            .setContentText(getString(R.string.bubble_notif_text))
            .setContentIntent(pi)
            .setOngoing(true)
            .setAutoCancel(false)
            .setPriority(Notification.PRIORITY_LOW)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setColor(Color.parseColor("#0891B2"))
            .build()
    }

    /** Android 14+ needs the specialUse FGS type at startForeground time. */
    private fun promoteToForeground(): Boolean {
        val notif = buildNotification()
        return try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIF_ID, notif)
            }
            true
        } catch (e: Exception) {
            false
        }
    }

    // ------------------------------------------------------------------ bubble window

    private fun updateScreenMetrics() {
        val metrics = resources.displayMetrics
        screenWidth = metrics.widthPixels
        screenHeight = metrics.heightPixels
        val density = metrics.density
        sizePx = (56 * density).roundToInt()
        marginPx = (6 * density).roundToInt()
    }

    private fun maxX(): Int = (screenWidth - sizePx).coerceAtLeast(0)
    private fun minY(): Int = marginPx
    private fun maxY(): Int = (screenHeight - sizePx - marginPx * 3).coerceAtLeast(minY())

    private fun showBubble() {
        updateScreenMetrics()
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        windowManager = wm

        val view = BubbleView(this, sizePx)
        view.contentDescription = getString(R.string.bubble_toggle_on)
        bubbleView = view

        val savedX = prefs?.getInt(KEY_X, Int.MIN_VALUE) ?: Int.MIN_VALUE
        val savedY = prefs?.getInt(KEY_Y, Int.MIN_VALUE) ?: Int.MIN_VALUE
        val x = if (savedX != Int.MIN_VALUE) savedX.coerceIn(0, maxX()) else maxX()
        val y = if (savedY != Int.MIN_VALUE) savedY.coerceIn(minY(), maxY())
        else (screenHeight * 0.62f).roundToInt().coerceIn(minY(), maxY())

        val lp = WindowManager.LayoutParams(
            sizePx,
            sizePx,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        lp.x = x
        lp.y = y
        params = lp

        view.setOnTouchListener(buildTouchListener(view, lp))
        try {
            wm.addView(view, lp)
        } catch (e: Exception) {
            stopSelf()
        }
    }

    private fun buildTouchListener(view: View, lp: WindowManager.LayoutParams): View.OnTouchListener {
        val slop = 8 * resources.displayMetrics.density
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        return View.OnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    startX = lp.x
                    startY = lp.y
                    moved = false
                    view.alpha = 0.82f
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downRawX
                    val dy = ev.rawY - downRawY
                    if (!moved && (abs(dx) > slop || abs(dy) > slop)) moved = true
                    if (moved) {
                        lp.x = (startX + dx).roundToInt().coerceIn(0, maxX())
                        lp.y = (startY + dy).roundToInt().coerceIn(minY(), maxY())
                        try {
                            windowManager?.updateViewLayout(view, lp)
                        } catch (e: Exception) {
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    view.alpha = 1f
                    if (!moved) {
                        view.performClick()
                        openAsrTab()
                    } else {
                        snapToEdge(view, lp)
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    view.alpha = 1f
                    if (moved) snapToEdge(view, lp)
                    true
                }
                else -> false
            }
        }
    }

    private fun snapToEdge(view: View, lp: WindowManager.LayoutParams) {
        val targetX = if (lp.x + sizePx / 2 < screenWidth / 2) 0 else maxX()
        val startX = lp.x
        val anim = ValueAnimator.ofInt(startX, targetX)
        anim.duration = 160
        anim.interpolator = DecelerateInterpolator()
        anim.addUpdateListener { a ->
            lp.x = (a.animatedValue as Int).coerceIn(0, maxX())
            try {
                windowManager?.updateViewLayout(view, lp)
            } catch (e: Exception) {
            }
        }
        anim.start()
        prefs?.edit()?.putInt(KEY_X, targetX)?.putInt(KEY_Y, lp.y)?.apply()
    }

    private fun openAsrTab() {
        try {
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                putExtra(MainActivity.EXTRA_OPEN_TAB, MainActivity.TAB_ASR)
            }
            startActivity(intent)
        } catch (e: Exception) {
        }
    }

    /**
     * The bubble itself: a #0D1621 circle with a #14B8C4 ring and a white microphone glyph,
     * drawn directly on a Canvas so it needs no external assets or libraries.
     */
    private class BubbleView(context: Context, private val size: Int) : View(context) {

        private val density = resources.displayMetrics.density
        private val navy = Color.parseColor("#0D1621")
        private val teal = Color.parseColor("#14B8C4")
        private val tealDark = Color.parseColor("#0891B2")

        private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#40000000")
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = navy
        }
        private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#1F14B8C4")
        }
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.6f * density
            color = teal
        }
        private val micPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.1f * density
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = Color.WHITE
        }
        private val micFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.WHITE
        }
        private val arcRect = RectF()
        private val capsule = RectF()

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            setMeasuredDimension(size, size)
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val cx = w / 2f
            val cy = h / 2f
            val r = (minOf(w, h) / 2f) - 2f * density

            // soft drop shadow + outer glow
            canvas.drawCircle(cx, cy + 1.5f * density, r + 0.5f * density, shadowPaint)
            canvas.drawCircle(cx, cy, r - 0.5f * density, glowPaint)

            // dark navy body with cyan ring (the theme's #14B8C4 / #0D1621 pair)
            canvas.drawCircle(cx, cy, r, fillPaint)
            canvas.drawCircle(cx, cy, r, ringPaint)

            // microphone capsule
            val capHalfW = r * 0.16f
            val capTop = cy - r * 0.44f
            val capH = r * 0.56f
            capsule.set(cx - capHalfW, capTop, cx + capHalfW, capTop + capH)
            val capR = capHalfW
            canvas.drawRoundRect(capsule, capR, capR, micFillPaint)

            // holder arc (bottom half of a circle around the capsule)
            val arcR = r * 0.34f
            arcRect.set(cx - arcR, cy - arcR * 0.86f, cx + arcR, cy + arcR * 1.14f)
            canvas.drawArc(arcRect, 0f, 180f, false, micPaint)

            // stem + base
            canvas.drawLine(cx, cy + arcR * 1.14f, cx, cy + r * 0.52f, micPaint)
            canvas.drawLine(cx - r * 0.2f, cy + r * 0.52f, cx + r * 0.2f, cy + r * 0.52f, micPaint)
        }
    }

    companion object {
        const val PREFS_NAME = "tinyvt_bubble"
        const val KEY_X = "bubble_x"
        const val KEY_Y = "bubble_y"
        private const val CHANNEL_ID = "bubble_channel"
        private const val NOTIF_ID = 7301
    }
}
