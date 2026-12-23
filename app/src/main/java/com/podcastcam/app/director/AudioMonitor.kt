package com.podcastcam.app.director

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import androidx.annotation.MainThread
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/** Idle microphone capture. Stop it before recording and restart after the recorder releases the mic. */
class AudioMonitor(
    context: Context,
    private val onAudioLevel: (Float) -> Unit,
    private val onError: (Throwable) -> Unit = { Log.e("AudioMonitor", "Microphone monitor failed", it) },
) {
    private val appContext = context.applicationContext
    private val mainExecutor = ContextCompat.getMainExecutor(appContext)
    private var active: Capture? = null

    @MainThread
    fun start() {
        if (active != null) return
        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            throw SecurityException("Missing permission: ${Manifest.permission.RECORD_AUDIO}")
        }
        val capture = Capture()
        capture.thread = Thread({ monitor(capture) }, "PodcastCam-AudioMonitor")
        active = capture
        try {
            capture.thread.start()
        } catch (error: RuntimeException) {
            active = null
            throw error
        }
    }

    @MainThread
    fun stop() {
        val capture = active ?: return
        capture.running.set(false)
        var interrupted = false
        while (capture.thread.isAlive) {
            try {
                capture.thread.join()
            } catch (_: InterruptedException) {
                interrupted = true
            }
        }
        active = null
        if (interrupted) Thread.currentThread().interrupt()
        onAudioLevel(0f)
    }

    private fun monitor(capture: Capture) {
        var microphone: AudioRecord? = null
        var failure: Exception? = null
        try {
            if (!capture.running.get()) return
            val input = openMicrophone()
            microphone = input
            check(input.state == AudioRecord.STATE_INITIALIZED) { "Cannot initialize microphone monitor" }
            if (!capture.running.get()) return
            input.startRecording()
            check(input.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "Microphone monitor did not start" }
            val samples = ShortArray(CHUNK_SAMPLES)
            while (capture.running.get()) {
                val count = input.read(samples, 0, samples.size, AudioRecord.READ_NON_BLOCKING)
                check(count >= 0) { "Microphone monitor read failed ($count)" }
                if (count > 0) {
                    val level = normalizedPcmLevel(samples, count)
                    mainExecutor.execute {
                        if (active === capture && capture.running.get()) onAudioLevel(level)
                    }
                }
                Thread.sleep(READ_INTERVAL_MS)
            }
        } catch (error: Exception) {
            failure = error
        } finally {
            try {
                if (microphone != null) {
                    try {
                        if (microphone.recordingState == AudioRecord.RECORDSTATE_RECORDING) microphone.stop()
                    } finally {
                        microphone.release()
                    }
                }
            } catch (error: Exception) {
                if (failure == null) failure = error else failure.addSuppressed(error)
            }
            mainExecutor.execute {
                if (active === capture) {
                    active = null
                    onAudioLevel(0f)
                    failure?.let(onError)
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun openMicrophone(): AudioRecord {
        val channel = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minimum = AudioRecord.getMinBufferSize(SAMPLE_RATE, channel, encoding)
        check(minimum > 0) { "48 kHz mono microphone capture is not supported" }
        return AudioRecord(
            MediaRecorder.AudioSource.MIC,
            SAMPLE_RATE,
            channel,
            encoding,
            maxOf(minimum * 2, CHUNK_SAMPLES * Short.SIZE_BYTES * 2),
        )
    }

    private class Capture {
        val running = AtomicBoolean(true)
        lateinit var thread: Thread
    }

    private companion object {
        const val SAMPLE_RATE = 48_000
        const val CHUNK_SAMPLES = 1024
        const val READ_INTERVAL_MS = 16L
    }
}

internal fun normalizedPcmLevel(samples: ShortArray, count: Int): Float {
    require(count in 0..samples.size)
    if (count == 0) return 0f
    var squareSum = 0L
    for (index in 0 until count) {
        val sample = samples[index].toInt()
        squareSum += sample * sample
    }
    return (sqrt(squareSum.toDouble() / count) / 32768.0).toFloat().coerceIn(0f, 1f)
}
