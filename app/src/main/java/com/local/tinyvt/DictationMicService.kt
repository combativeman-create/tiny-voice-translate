package com.local.tinyvt

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper

/**
 * v1.3: the microphone foreground service behind the in-place floating recording bar.
 *
 * Android 11+ silences microphone capture for apps that are only in the background; an
 * accessibility service doing the recording on the user's tap works on most phones, but on
 * Samsung One UI / Android 14-15 a foreground service of type `microphone` is the guaranteed
 * path. It is started when the user taps the bubble, lives only for one recording (a quiet
 * low-importance notification is shown while the mic is hot), and stops itself as soon as the
 * clip is delivered to [BubbleAccessibilityService] (or cancelled).
 *
 * It owns no state of its own: [PcmRecorder] does the capture and the result is handed straight
 * back to the accessibility service (same process), which drives the floating bar.
 */
class DictationMicService : Service() {

    private val main = Handler(Looper.getMainLooper())
    private var recorder: PcmRecorder? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> begin(intent.getIntExtra(EXTRA_SESSION, 0))
            ACTION_STOP -> recorder?.stop(true)
            ACTION_CANCEL -> {
                recorder?.stop(false)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun begin(session: Int) {
        if (recorder != null) return
        if (!promoteToForeground()) {
            BubbleAccessibilityService.instance?.onMicStarted(session, false, "fg_failed")
            stopSelf()
            return
        }
        val r = PcmRecorder(main)
        recorder = r
        r.start(object : PcmRecorder.Callbacks {
            override fun onStarted(ok: Boolean, error: String?) {
                BubbleAccessibilityService.instance?.onMicStarted(session, ok, error)
                if (!ok) {
                    if (recorder === r) recorder = null
                    stopSelf()
                }
            }

            override fun onLevel(level: Float) {
                BubbleAccessibilityService.instance?.onMicLevel(session, level)
            }

            override fun onFinished(pcm: ByteArray, discarded: Boolean) {
                if (recorder === r) recorder = null
                BubbleAccessibilityService.instance?.onMicAudio(session, pcm, discarded)
                stopSelf()
            }
        })
    }

    override fun onDestroy() {
        try {
            recorder?.stop(false)
        } catch (e: Exception) {
        }
        recorder = null
        try {
            stopForeground(true)
        } catch (e: Exception) {
        }
        super.onDestroy()
    }

    // ------------------------------------------------------------------ notification

    private fun createChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.dictation_channel_name),
            NotificationManager.IMPORTANCE_LOW
        )
        ch.description = getString(R.string.dictation_channel_desc)
        ch.setShowBadge(false)
        ch.setSound(null, null)
        nm.createNotificationChannel(ch)
    }

    private fun buildNotification(): Notification {
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_mic)
            .setContentTitle(getString(R.string.dictation_notif_title))
            .setContentText(getString(R.string.dictation_notif_text))
            .setOngoing(true)
            .setAutoCancel(false)
            .setPriority(Notification.PRIORITY_LOW)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setColor(Color.parseColor("#0891B2"))
            .build()
    }

    /** Android 14+ needs the microphone FGS type at startForeground time. */
    private fun promoteToForeground(): Boolean {
        val notif = buildNotification()
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(NOTIF_ID, notif)
            }
            true
        } catch (e: Exception) {
            false
        }
    }

    companion object {
        const val ACTION_START = "com.local.tinyvt.action.MIC_START"
        const val ACTION_STOP = "com.local.tinyvt.action.MIC_STOP"
        const val ACTION_CANCEL = "com.local.tinyvt.action.MIC_CANCEL"
        const val EXTRA_SESSION = "session"
        private const val CHANNEL_ID = "dictation_mic"
        private const val NOTIF_ID = 7302
    }
}
