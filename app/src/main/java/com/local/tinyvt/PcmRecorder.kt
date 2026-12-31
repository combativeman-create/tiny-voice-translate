package com.local.tinyvt

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.SystemClock
import java.io.ByteArrayOutputStream
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * v1.3: raw 16 kHz mono PCM-16 microphone capture for the in-place floating dictation bar.
 *
 * Pure platform API (AudioRecord): no WebView / getUserMedia involved, so capture works while the
 * user stays inside whatever app they are typing in.
 *  - reads 60 ms chunks, reports a normalised loudness level (0..1) for the live waveform,
 *  - buffers the PCM in memory (capped at 120 s = 3.84 MB; reaching the cap ends the clip the
 *    same way as tapping ✓),
 *  - posts every callback on the main [Handler] it was given.
 *
 * The actual AudioRecord loop runs on its own daemon thread. It is used either inside
 * [DictationMicService] (foreground service with foregroundServiceType="microphone", the reliable
 * route on Android 14/15 / One UI) or directly by the accessibility service as a fallback.
 */
class PcmRecorder(private val main: Handler) {

    interface Callbacks {
        fun onStarted(ok: Boolean, error: String?)
        fun onLevel(level: Float)
        fun onFinished(pcm: ByteArray, discarded: Boolean)
    }

    @Volatile
    private var stopRequested = false

    @Volatile
    private var discard = false

    @Volatile
    private var started = false

    private var thread: Thread? = null

    /**
     * Begin capturing (asynchronous). [stop] with deliver=true ends the clip and delivers the PCM to
     * [Callbacks.onFinished]; deliver=false throws the audio away.
     */
    fun start(cb: Callbacks) {
        if (started) return
        started = true
        stopRequested = false
        discard = false
        val t = Thread { loop(cb) }
        t.isDaemon = true
        t.name = "PcmRecorder"
        thread = t
        t.start()
    }

    fun stop(deliver: Boolean) {
        if (!started) return
        if (!deliver) discard = true
        stopRequested = true
    }

    @SuppressLint("MissingPermission")
    private fun loop(cb: Callbacks) {
        val minBuf = try {
            AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL, ENCODING)
        } catch (e: Exception) {
            -1
        }
        if (minBuf <= 0) {
            started = false
            main.post { cb.onStarted(false, "mic_unavailable") }
            return
        }
        var rec: AudioRecord? = null
        val sources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.DEFAULT
        )
        for (src in sources) {
            val r = try {
                AudioRecord(src, SAMPLE_RATE, CHANNEL, ENCODING, maxOf(minBuf * 2, 16384))
            } catch (e: Exception) {
                null
            }
            if (r != null && r.state == AudioRecord.STATE_INITIALIZED) {
                rec = r
                break
            }
            try {
                r?.release()
            } catch (e: Exception) {
            }
        }
        if (rec == null) {
            started = false
            main.post { cb.onStarted(false, "mic_init_failed") }
            return
        }
        var began = false
        try {
            rec.startRecording()
            began = rec.recordingState == AudioRecord.RECORDSTATE_RECORDING
        } catch (e: Exception) {
            began = false
        }
        if (!began) {
            try {
                rec.release()
            } catch (e: Exception) {
            }
            started = false
            main.post { cb.onStarted(false, "mic_start_failed") }
            return
        }
        main.post { cb.onStarted(true, null) }

        val out = ByteArrayOutputStream()
        val shorts = ShortArray(CHUNK_SAMPLES)          // 60 ms
        val bytes = ByteArray(CHUNK_SAMPLES * 2)
        var totalSamples = 0L
        var lastLevelAt = 0L
        var readError = false
        while (!stopRequested) {
            val n = try {
                rec.read(shorts, 0, CHUNK_SAMPLES)
            } catch (e: Exception) {
                -1
            }
            if (n < 0) {
                readError = true
                break
            }
            if (n == 0) continue
            var sum = 0.0
            for (i in 0 until n) {
                val s = shorts[i].toInt()
                sum += s.toDouble() * s
                bytes[2 * i] = (s and 0xFF).toByte()
                bytes[2 * i + 1] = ((s shr 8) and 0xFF).toByte()
            }
            if (!discard) out.write(bytes, 0, n * 2)
            totalSamples += n
            val now = SystemClock.uptimeMillis()
            if (now - lastLevelAt >= 50L) {
                lastLevelAt = now
                val rms = sqrt(sum / n) / 32768.0
                // -50 dBFS maps to 0, -10 dBFS to 1 (speech sits around 0.4..0.9)
                val db = 20.0 * log10(rms + 1e-6)
                val level = ((db + 50.0) / 40.0).coerceIn(0.0, 1.0).toFloat()
                main.post { cb.onLevel(level) }
            }
            if (totalSamples >= MAX_SAMPLES) break           // 120 s safety cap → treated as ✓
        }
        try {
            rec.stop()
        } catch (e: Exception) {
        }
        try {
            rec.release()
        } catch (e: Exception) {
        }
        started = false
        val dropped = discard
        val pcm = if (dropped) ByteArray(0) else out.toByteArray()
        main.post { cb.onFinished(pcm, dropped) }
        // A read error simply ends the clip; the service treats an empty clip as «no speech».
        if (readError && pcm.isEmpty() && !dropped) {
            main.post { cb.onLevel(0f) }
        }
    }

    companion object {
        const val SAMPLE_RATE = 16000
        private const val CHANNEL = AudioFormat.CHANNEL_IN_MONO
        private const val ENCODING = AudioFormat.ENCODING_PCM_16BIT
        private const val CHUNK_SAMPLES = 960                 // 60 ms at 16 kHz
        const val MAX_SECONDS = 120
        const val MAX_SAMPLES = MAX_SECONDS * SAMPLE_RATE.toLong()
    }
}
