package com.local.tinyvt

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import kotlin.math.roundToInt

/**
 * v1.1 manual fallback: an «always on» floating bubble that stays in the corner of the screen
 * (overlay permission + foreground service) as a shortcut to the «گفتار به متن» tab.
 *
 * In v1.2 the primary experience is the smart bubble in [BubbleAccessibilityService] (it appears
 * only next to text fields, needs just one Accessibility switch and no overlay permission).
 * This service stays available for anyone who prefers a permanent bubble without Accessibility.
 */
class FloatingBubbleService : Service() {

    private var windowManager: WindowManager? = null
    private var bubbleView: SpeechBubbleView? = null
    private var params: WindowManager.LayoutParams? = null
    private var touchHandler: BubbleTouchHandler? = null
    private var prefs: SharedPreferences? = null

    private var screenWidth = 0
    private var screenHeight = 0
    private var sizePx = 0
    private var marginPx = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        prefs = getSharedPreferences(BubblePrefs.PREFS_NAME, MODE_PRIVATE)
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
        val b = bubbleBounds()
        val clampedX = lp.x.coerceIn(0, b.maxX)
        val clampedY = lp.y.coerceIn(b.minY, b.maxY)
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
            touchHandler?.cancelAnimation()
        } catch (e: Exception) {
        }
        try {
            bubbleView?.let { windowManager?.removeView(it) }
        } catch (e: Exception) {
        }
        bubbleView = null
        params = null
        touchHandler = null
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
            putExtra(MainActivity.EXTRA_DICTATION, true)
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
        sizePx = (BubblePrefs.SIZE_DP * density).roundToInt()
        marginPx = (BubblePrefs.MARGIN_DP * density).roundToInt()
    }

    private fun bubbleBounds(): BubbleBounds {
        val maxX = (screenWidth - sizePx).coerceAtLeast(0)
        val maxY = (screenHeight - sizePx - marginPx * 3).coerceAtLeast(marginPx)
        return BubbleBounds(maxX, marginPx, maxY, screenWidth)
    }

    private fun showBubble() {
        updateScreenMetrics()
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        windowManager = wm

        val view = SpeechBubbleView(this, sizePx)
        bubbleView = view

        val savedX = prefs?.getInt(BubblePrefs.KEY_X, Int.MIN_VALUE) ?: Int.MIN_VALUE
        val savedY = prefs?.getInt(BubblePrefs.KEY_Y, Int.MIN_VALUE) ?: Int.MIN_VALUE
        val b = bubbleBounds()
        val x = if (savedX != Int.MIN_VALUE) savedX.coerceIn(0, b.maxX) else b.maxX
        val y = if (savedY != Int.MIN_VALUE) savedY.coerceIn(b.minY, b.maxY)
        else (screenHeight * 0.62f).roundToInt().coerceIn(b.minY, b.maxY)

        val lp = WindowManager.LayoutParams(
            sizePx,
            sizePx,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        lp.x = x
        lp.y = y
        params = lp

        val touch = BubbleTouchHandler(
            view = view,
            lp = lp,
            wm = wm,
            sizePx = { sizePx },
            bounds = { bubbleBounds() },
            onTap = { openAsrTab() },
            onDrag = { _, _ -> },
            onSettle = { sx, sy ->
                prefs?.edit()?.putInt(BubblePrefs.KEY_X, sx)?.putInt(BubblePrefs.KEY_Y, sy)?.apply()
            }
        )
        touchHandler = touch
        view.setOnTouchListener(touch)
        try {
            wm.addView(view, lp)
        } catch (e: Exception) {
            bubbleView = null
            params = null
            stopSelf()
        }
    }

    private fun openAsrTab() {
        try {
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                putExtra(MainActivity.EXTRA_OPEN_TAB, MainActivity.TAB_ASR)
                putExtra(MainActivity.EXTRA_DICTATION, true)
            }
            startActivity(intent)
        } catch (e: Exception) {
        }
    }

    companion object {
        const val PREFS_NAME = BubblePrefs.PREFS_NAME
        private const val CHANNEL_ID = "bubble_channel"
        private const val NOTIF_ID = 7301
    }
}
