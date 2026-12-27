package com.podcastcam.app.director

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.PixelFormat
import android.os.SystemClock
import android.util.Log
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarker
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarkerResult
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot

data class DetectedFace(
    val centerX: Float,
    val centerY: Float,
    val width: Float,
    val height: Float,
    val mouthActivity: Float,
)

data class FaceAnalysisResult(
    val timestampMs: Long,
    val hostFace: DetectedFace?,
    val guestFace: DetectedFace?,
)

/** Delivers results on the analyzer executor, in upright image coordinates. */
class FaceSpeakerAnalyzer(
    context: Context,
    private val onResult: (FaceAnalysisResult) -> Unit,
    private val onError: (Throwable) -> Unit = { Log.e("FaceSpeakerAnalyzer", "Face analysis failed", it) },
    private val mirrorHorizontally: Boolean = false,
) : ImageAnalysis.Analyzer, AutoCloseable {
    private val appContext = context.applicationContext
    private val lock = Any()
    private var landmarker: FaceLandmarker? = null
    private var initializationFailed = false
    @Volatile private var closed = false
    private var lastFrameMs: Long? = null
    private var packedPixels: ByteBuffer? = null
    private val hostMotion = MouthMotionTracker()
    private val guestMotion = MouthMotionTracker()

    override fun analyze(image: ImageProxy) {
        val outcome = try {
            Result.success(synchronized(lock) { analyzeFrame(image) })
        } catch (error: RuntimeException) {
            Result.failure(error)
        } catch (error: LinkageError) {
            Result.failure(error)
        } finally {
            image.close()
        }
        if (!closed) outcome.fold(onSuccess = { it?.let(onResult) }, onFailure = onError)
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            packedPixels = null
            val detector = landmarker
            landmarker = null
            detector?.close()
        }
    }

    private fun analyzeFrame(image: ImageProxy): FaceAnalysisResult? {
        if (closed || initializationFailed) return null
        val timestamp = SystemClock.elapsedRealtime()
        if (lastFrameMs?.let { timestamp - it < FRAME_INTERVAL_MS } == true) return null
        lastFrameMs = timestamp
        val detector = landmarker ?: createLandmarker()
        val bitmap = uprightBitmap(image)
        try {
            val aspect = bitmap.width.toFloat() / bitmap.height
            val result = BitmapImageBuilder(bitmap).build().use { detector.detectForVideo(it, timestamp) }
            return toAnalysisResult(result, timestamp, aspect)
        } finally {
            bitmap.recycle()
        }
    }

    private fun createLandmarker(): FaceLandmarker {
        initializationFailed = true
        val options = FaceLandmarker.FaceLandmarkerOptions.builder()
            .setBaseOptions(BaseOptions.builder().setModelAssetPath("face_landmarker.task").build())
            .setRunningMode(RunningMode.VIDEO)
            .setNumFaces(2)
            .setOutputFaceBlendshapes(true)
            .setMinFaceDetectionConfidence(0.35f)
            .setMinFacePresenceConfidence(0.35f)
            .setMinTrackingConfidence(0.35f)
            .build()
        return FaceLandmarker.createFromOptions(appContext, options).also {
            landmarker = it
            initializationFailed = false
        }
    }

    private fun uprightBitmap(image: ImageProxy): Bitmap {
        check(image.format == PixelFormat.RGBA_8888) { "Face analysis requires CameraX RGBA_8888" }
        val plane = image.planes.single()
        check(plane.pixelStride == 4) { "Unexpected RGBA pixel stride: ${plane.pixelStride}" }
        val pixels = plane.buffer.duplicate()
        val width = image.width
        val height = image.height
        val rowBytes = width * plane.pixelStride
        val frame = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            if (plane.rowStride == rowBytes && frame.rowBytes == rowBytes) {
                frame.copyPixelsFromBuffer(pixels)
            } else {
                val size = frame.rowBytes * height
                val packed = packedPixels?.takeIf { it.capacity() >= size }
                    ?: ByteBuffer.allocateDirect(size).also { packedPixels = it }
                packed.clear()
                val offset = pixels.position()
                val limit = pixels.limit()
                check(plane.rowStride >= rowBytes && frame.rowBytes >= rowBytes) { "Invalid RGBA row stride" }
                for (row in 0 until height) {
                    val rowStart = offset + row * plane.rowStride
                    pixels.limit(limit)
                    pixels.position(rowStart)
                    pixels.limit(rowStart + rowBytes)
                    packed.position(row * frame.rowBytes)
                    packed.put(pixels)
                }
                packed.limit(size)
                packed.position(0)
                frame.copyPixelsFromBuffer(packed)
            }
            val crop = image.cropRect
            val transform = Matrix().apply {
                postRotate(image.imageInfo.rotationDegrees.toFloat())
                if (mirrorHorizontally) postScale(-1f, 1f)
            }
            val upright = Bitmap.createBitmap(frame, crop.left, crop.top, crop.width(), crop.height(), transform, false)
            if (upright !== frame) frame.recycle()
            return upright
        } catch (error: RuntimeException) {
            frame.recycle()
            throw error
        }
    }

    private fun toAnalysisResult(result: FaceLandmarkerResult, timestamp: Long, imageAspect: Float): FaceAnalysisResult {
        val blendshapes = result.faceBlendshapes().orElse(emptyList())
        val faces = result.faceLandmarks().mapIndexedNotNull { index, points ->
            if (points.size <= LOWER_INNER_LIP || points.any { !it.x().isFinite() || !it.y().isFinite() }) {
                return@mapIndexedNotNull null
            }
            val left = points.minOf { it.x() }.coerceIn(0f, 1f)
            val right = points.maxOf { it.x() }.coerceIn(0f, 1f)
            val top = points.minOf { it.y() }.coerceIn(0f, 1f)
            val bottom = points.maxOf { it.y() }.coerceIn(0f, 1f)
            if (left >= right || top >= bottom) return@mapIndexedNotNull null
            val upper = points[UPPER_INNER_LIP]
            val lower = points[LOWER_INNER_LIP]
            val lipGap = hypot((upper.x() - lower.x()) * imageAspect, upper.y() - lower.y()) / (bottom - top)
            val jawOpen = blendshapes.getOrNull(index)?.firstOrNull { it.categoryName() == "jawOpen" }?.score()
                ?.takeIf { it.isFinite() }
            Observation(
                centerX = (left + right) / 2f,
                centerY = (top + bottom) / 2f,
                width = right - left,
                height = bottom - top,
                mouth = MouthOpenness(jawOpen, (lipGap * 8f).coerceIn(0f, 1f)),
            )
        }.sortedBy { it.centerX }

        val single = faces.singleOrNull()
        val host = if (faces.size > 1) faces.first() else single?.takeIf { it.centerX < 0.5f }
        val guest = if (faces.size > 1) faces.last() else single?.takeIf { it.centerX >= 0.5f }
        return FaceAnalysisResult(
            timestamp,
            track(host, hostMotion, timestamp),
            track(guest, guestMotion, timestamp),
        )
    }

    private fun track(face: Observation?, tracker: MouthMotionTracker, timestamp: Long): DetectedFace? {
        val activity = tracker.update(timestamp, face?.centerX, face?.mouth)
        return face?.let { DetectedFace(it.centerX, it.centerY, it.width, it.height, activity) }
    }

    private data class Observation(
        val centerX: Float,
        val centerY: Float,
        val width: Float,
        val height: Float,
        val mouth: MouthOpenness,
    )

    private companion object {
        const val FRAME_INTERVAL_MS = 64L
        const val UPPER_INNER_LIP = 13
        const val LOWER_INNER_LIP = 14
    }
}

internal data class MouthOpenness(val jawOpen: Float?, val lipGap: Float)

internal class MouthMotionTracker {
    private var previous: Sample? = null

    fun update(timestampMs: Long, centerX: Float?, openness: MouthOpenness?): Float {
        if (centerX == null || openness == null) {
            if (previous?.let { timestampMs - it.timestampMs > FACE_GAP_MS } == true) previous = null
            return 0f
        }
        val last = previous
        val elapsed = last?.let { timestampMs - it.timestampMs }
        val activity = if (
            last == null || elapsed == null || elapsed !in 1L..FACE_GAP_MS || abs(centerX - last.centerX) > 0.18f
        ) {
            0f
        } else {
            val gapDelta = abs(openness.lipGap - last.openness.lipGap)
            val jaw = openness.jawOpen
            val lastJaw = last.openness.jawOpen
            val jawDelta = if (jaw != null && lastJaw != null) abs(jaw - lastJaw) else 0f
            val delta = maxOf(gapDelta, jawDelta)
            val motion = ((delta - 0.015f) / 0.16f).coerceIn(0f, 1f)
            val peakOpenness = maxOf(openness.lipGap, last.openness.lipGap, jaw ?: 0f, lastJaw ?: 0f)
            val instantaneous = motion * (0.55f + 0.45f * peakOpenness.coerceIn(0f, 1f))
            maxOf(instantaneous, last.activity * exp(-elapsed / 170.0).toFloat())
        }
        previous = Sample(timestampMs, centerX, openness, activity)
        return activity
    }

    private data class Sample(
        val timestampMs: Long,
        val centerX: Float,
        val openness: MouthOpenness,
        val activity: Float,
    )

    private companion object {
        const val FACE_GAP_MS = 500L
    }
}
