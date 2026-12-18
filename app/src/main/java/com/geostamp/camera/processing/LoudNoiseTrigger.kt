package com.geostamp.camera.processing

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * Hands-free shutter: listens to the microphone and calls [onTrigger] on a sudden loud sound such
 * as a clap or a shout. Nothing is recorded or kept.
 */
class LoudNoiseTrigger(private val context: Context, private val onTrigger: () -> Unit) {
    private var job: Job? = null

    val running get() = job?.isActive == true

    @SuppressLint("MissingPermission")
    fun start(scope: CoroutineScope) {
        if (running) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        job = scope.launch(Dispatchers.IO) {
            val rate = 16_000
            val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            if (minBuf <= 0) return@launch
            val rec = runCatching {
                AudioRecord(MediaRecorder.AudioSource.MIC, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minBuf * 2)
            }.getOrNull() ?: return@launch
            if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); return@launch }
            val buf = ShortArray(rate / 20) // 50 ms chunks
            val detector = Detector()
            try {
                rec.startRecording()
                while (isActive) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n <= 0) continue
                    var peak = 0
                    for (i in 0 until n) peak = maxOf(peak, abs(buf[i].toInt()))
                    if (detector.feed(peak / 32768f, System.currentTimeMillis())) {
                        launch(Dispatchers.Main) { onTrigger() }
                    }
                }
            } finally {
                runCatching { rec.stop() }
                rec.release()
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    /**
     * Fires when a chunk is much louder than the recent background and above an absolute floor,
     * then waits [cooldownMs] so one clap gives one photo.
     */
    class Detector(
        private val floor: Float = 0.35f,
        private val ratio: Float = 4f,
        private val cooldownMs: Long = 2500,
    ) {
        private var background = 0.02f
        private var lastFire = Long.MIN_VALUE / 2

        fun feed(peak: Float, nowMs: Long): Boolean {
            val fire = peak >= floor && peak >= background * ratio && nowMs - lastFire >= cooldownMs
            if (fire) lastFire = nowMs
            // Background follows quieter sounds quickly and loud ones slowly.
            background = if (peak < background) background * 0.8f + peak * 0.2f else background * 0.98f + peak * 0.02f
            background = background.coerceAtLeast(0.005f)
            return fire
        }
    }
}
