package com.podcastcam.app.camera

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.view.Surface
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.sqrt

internal class PodcastRecorder(
    context: Context,
    private val onReady: (Surface, Long) -> Unit,
    private val onAudioLevel: (Float) -> Unit,
    private val onFinished: (Result<Uri>) -> Unit,
) {
    private val resolver = context.applicationContext.contentResolver
    private val stopping = AtomicBoolean()
    private val abortCause = AtomicReference<Throwable?>(null)

    fun start() {
        Thread(::record, "PodcastCam-Recorder").start()
    }

    fun stop() {
        stopping.set(true)
    }

    fun abort(error: Throwable) {
        abortCause.compareAndSet(null, error)
        stop()
    }

    private fun record() {
        var destination: Uri? = null
        var muxer: RecordingMuxer? = null
        var video: MediaCodec? = null
        var audio: MediaCodec? = null
        var encoderSurface: Surface? = null
        var microphone: AudioRecord? = null
        var failure: Throwable? = null
        var complete = false
        try {
            val uri = createDestination()
            destination = uri
            val output = checkNotNull(resolver.openFileDescriptor(uri, "rw")) { "Cannot open recording output" }
            val writer = output.use {
                RecordingMuxer(MediaMuxer(it.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4))
                    .also { muxer = it }
            }

            val videoEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            video = videoEncoder
            val videoFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, WIDTH, HEIGHT).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_FRAME_RATE, FRAME_RATE)
                setInteger(MediaFormat.KEY_BIT_RATE, 12_000_000)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            videoEncoder.configure(videoFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = videoEncoder.createInputSurface()
            encoderSurface = surface
            videoEncoder.start()

            val audioEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            audio = audioEncoder
            val audioFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, 1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, PCM_CHUNK_SAMPLES * Short.SIZE_BYTES)
            }
            audioEncoder.configure(audioFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            audioEncoder.start()

            val input = createMicrophone()
            microphone = input
            abortCause.get()?.let { throw it }
            check(!stopping.get()) { "Recording stopped before the first frame" }
            val epoch = System.nanoTime()
            input.startRecording()
            check(input.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "Microphone did not start" }
            onReady(surface, epoch)

            pump(videoEncoder, audioEncoder, input, writer, epoch)
            check(writer.hasSamplesFromBothTracks) { "Recording contains no video or audio samples" }
            complete = true
        } catch (error: Exception) {
            failure = error
        } finally {
            fun cleanup(action: () -> Unit) {
                try {
                    action()
                } catch (error: Exception) {
                    val original = failure
                    if (original == null) failure = error else if (original !== error) original.addSuppressed(error)
                }
            }
            microphone?.let { input ->
                cleanup { if (input.recordingState == AudioRecord.RECORDSTATE_RECORDING) input.stop() }
                cleanup { input.release() }
            }
            // Release is still required when stop() rejects an empty or interrupted mux.
            muxer?.let {
                cleanup { it.stop() }
                cleanup { it.release() }
            }
            cleanup { encoderSurface?.release() }
            cleanup { audio?.release() }
            cleanup { video?.release() }
            cleanup { onAudioLevel(0f) }
            if (complete && failure == null && destination != null) {
                cleanup { publish(destination) }
            }
            if (!complete || failure != null) {
                destination?.let { uri -> cleanup { resolver.delete(uri, null, null) } }
            }
        }
        val error = failure
        onFinished(if (error == null) Result.success(checkNotNull(destination)) else Result.failure(error))
    }

    private fun pump(
        video: MediaCodec,
        audio: MediaCodec,
        microphone: AudioRecord,
        muxer: RecordingMuxer,
        epoch: Long,
    ) {
        val videoInfo = MediaCodec.BufferInfo()
        val audioInfo = MediaCodec.BufferInfo()
        val pcm = ShortArray(PCM_CHUNK_SAMPLES)
        var available = 0
        var readOffset = 0
        var audioStartUs = 0L
        var samplesQueued = 0L
        var audioInputEnded = false
        var videoOutputEnded = false
        var audioOutputEnded = false
        var stopNanos: Long? = null
        while (!videoOutputEnded || !audioOutputEnded) {
            abortCause.get()?.let { throw it }
            val now = System.nanoTime()
            if (stopping.get() && stopNanos == null) {
                microphone.stop()
                video.signalEndOfInputStream()
                stopNanos = now
            }
            if (stopNanos != null) {
                check(now - stopNanos < STOP_TIMEOUT_NANOS) { "Timed out draining the MP4 encoders" }
            } else {
                check(now - epoch < START_TIMEOUT_NANOS || muxer.hasSamplesFromBothTracks) {
                    "Camera or microphone produced no recording samples"
                }
            }

            if (!audioInputEnded && available == 0 && stopNanos == null) {
                val count = microphone.read(pcm, 0, pcm.size, AudioRecord.READ_NON_BLOCKING)
                check(count >= 0) { "Microphone read failed ($count)" }
                if (count > 0) {
                    if (samplesQueued == 0L) {
                        audioStartUs = ((System.nanoTime() - epoch) / 1_000L - samplesToUs(count.toLong()))
                            .coerceAtLeast(0L)
                    }
                    available = count
                    readOffset = 0
                    val meanSquare = (0 until count).sumOf {
                        val sample = pcm[it] / 32768.0
                        sample * sample
                    } / count
                    onAudioLevel(sqrt(meanSquare).toFloat().coerceIn(0f, 1f))
                }
            }

            if (!audioInputEnded && (available > 0 || stopNanos != null)) {
                val index = audio.dequeueInputBuffer(0)
                if (index >= 0) {
                    val timestampUs = audioStartUs + samplesToUs(samplesQueued)
                    if (available == 0) {
                        audio.queueInputBuffer(index, 0, 0, timestampUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        audioInputEnded = true
                    } else {
                        val buffer = checkNotNull(audio.getInputBuffer(index)).apply {
                            clear()
                            order(ByteOrder.nativeOrder())
                        }
                        val count = minOf(available, buffer.remaining() / Short.SIZE_BYTES)
                        check(count > 0) { "AAC encoder provided an empty input buffer" }
                        buffer.asShortBuffer().put(pcm, readOffset, count)
                        audio.queueInputBuffer(index, 0, count * Short.SIZE_BYTES, timestampUs, 0)
                        available -= count
                        readOffset += count
                        samplesQueued += count
                    }
                }
            }

            if (!videoOutputEnded) videoOutputEnded = drain(video, videoInfo, muxer, Track.VIDEO)
            if (!audioOutputEnded) audioOutputEnded = drain(audio, audioInfo, muxer, Track.AUDIO)
            if (!videoOutputEnded || !audioOutputEnded) Thread.sleep(4)
        }
    }

    private fun drain(codec: MediaCodec, info: MediaCodec.BufferInfo, muxer: RecordingMuxer, track: Track): Boolean {
        while (true) {
            when (val index = codec.dequeueOutputBuffer(info, 0)) {
                MediaCodec.INFO_TRY_AGAIN_LATER -> return false
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> muxer.addTrack(track, codec.outputFormat)
                MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> Unit
                else -> {
                    check(index >= 0) { "Unexpected encoder output status $index" }
                    try {
                        if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            muxer.write(track, checkNotNull(codec.getOutputBuffer(index)), info)
                        }
                    } finally {
                        codec.releaseOutputBuffer(index, false)
                    }
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return true
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun createMicrophone(): AudioRecord {
        val channel = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minimum = AudioRecord.getMinBufferSize(SAMPLE_RATE, channel, encoding)
        check(minimum > 0) { "48 kHz mono microphone capture is not supported" }
        val input = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            SAMPLE_RATE,
            channel,
            encoding,
            maxOf(minimum * 2, PCM_CHUNK_SAMPLES * Short.SIZE_BYTES * 2),
        )
        if (input.state != AudioRecord.STATE_INITIALIZED) {
            input.release()
            error("Cannot initialize microphone")
        }
        return input
    }

    @Suppress("DEPRECATION")
    private fun createDestination(): Uri {
        val filename = "Podcast_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}.mp4"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, filename)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/PodcastCam")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            } else {
                val directory = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "PodcastCam")
                check(directory.isDirectory || directory.mkdirs()) { "Cannot create PodcastCam movies directory" }
                val file = File(directory, filename)
                check(!file.exists()) { "A podcast recording already exists for this second" }
                put(MediaStore.Video.Media.DATA, file.absolutePath)
            }
        }
        return checkNotNull(resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)) {
            "Cannot create the MediaStore video entry"
        }
    }

    private fun publish(uri: Uri) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
            check(resolver.update(uri, values, null, null) == 1) { "Cannot publish the recording" }
        }
    }

    private enum class Track { VIDEO, AUDIO }

    private class RecordingMuxer(private val muxer: MediaMuxer) {
        private val indexes = mutableMapOf<Track, Int>()
        private val writtenTracks = mutableSetOf<Track>()
        private val pending = mutableListOf<Sample>()
        private var pendingBytes = 0L
        private var started = false

        val hasSamplesFromBothTracks: Boolean get() = writtenTracks.size == Track.entries.size

        fun addTrack(track: Track, format: MediaFormat) {
            check(track !in indexes) { "Encoder changed format after providing its track" }
            indexes[track] = muxer.addTrack(format)
            if (indexes.size == Track.entries.size) {
                muxer.start()
                started = true
                pending.forEach { write(it.track, it.buffer, it.info) }
                pending.clear()
                pendingBytes = 0
            }
        }

        fun write(track: Track, buffer: ByteBuffer, info: MediaCodec.BufferInfo) {
            if (started) {
                muxer.writeSampleData(checkNotNull(indexes[track]), buffer, info)
                writtenTracks.add(track)
            } else {
                pendingBytes += info.size
                check(pendingBytes <= MAX_PENDING_BYTES) { "Encoders did not provide both MP4 track formats" }
                val source = buffer.duplicate().apply { position(info.offset); limit(info.offset + info.size) }
                val copy = ByteBuffer.allocateDirect(info.size).apply { put(source); flip() }
                val metadata = MediaCodec.BufferInfo().apply { set(0, info.size, info.presentationTimeUs, info.flags) }
                pending.add(Sample(track, copy, metadata))
            }
        }

        fun stop() {
            if (started) muxer.stop()
        }

        fun release() = muxer.release()

        private data class Sample(val track: Track, val buffer: ByteBuffer, val info: MediaCodec.BufferInfo)
    }

    companion object {
        const val WIDTH = 1920
        const val HEIGHT = 1080
        private const val FRAME_RATE = 30
        private const val SAMPLE_RATE = 48_000
        private const val PCM_CHUNK_SAMPLES = 1024
        private const val STOP_TIMEOUT_NANOS = 5_000_000_000L
        private const val START_TIMEOUT_NANOS = 10_000_000_000L
        private const val MAX_PENDING_BYTES = 16_000_000L

        private fun samplesToUs(samples: Long): Long = samples * 1_000_000L / SAMPLE_RATE
    }
}
