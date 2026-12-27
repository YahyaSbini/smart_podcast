package com.podcastcam.app.camera

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.util.Rational
import android.util.Range
import android.util.Size
import android.view.Surface
import androidx.annotation.MainThread
import androidx.camera.core.AspectRatio
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.ViewPort
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import com.podcastcam.app.model.FramingConfig
import com.podcastcam.app.model.NormalizedBounds
import com.podcastcam.app.model.ShotType
import com.podcastcam.app.model.TransitionMode
import java.util.concurrent.Executors

@MainThread
class PodcastCameraController(
    context: Context,
    private val onAudioLevel: (Float) -> Unit = {},
    private val onRecordingFinished: (Result<Uri>) -> Unit = {},
    private val onCameraError: (Throwable) -> Unit = {},
    private val onPreviewCrop: (NormalizedBounds) -> Unit = {},
) {
    private val appContext = context.applicationContext
    private val mainExecutor = ContextCompat.getMainExecutor(appContext)
    private val analysisExecutor = Executors.newSingleThreadExecutor { Thread(it, "PodcastCam-Analysis") }
    private var framing = FramingConfig()
    private var shot = ShotType.WIDE
    private val animator = CropAnimator(framing.wideCrop)
    private val renderer = GlCropRenderer(
        animator,
        onError = { error -> mainExecutor.execute { if (!released) onCameraError(error) } },
        onPreviewCrop = { bounds -> mainExecutor.execute { if (!released) onPreviewCrop(bounds) } },
    )
    private var owner: LifecycleOwner? = null
    private var provider: ProcessCameraProvider? = null
    private var targetRotation = Surface.ROTATION_0
    private var preview: Preview? = null
    private var analysis: ImageAnalysis? = null
    private var analyzer: ImageAnalysis.Analyzer? = null
    private var recorder: PodcastRecorder? = null
    private var stopping = false
    private var released = false
    private val lifecycleObserver = object : DefaultLifecycleObserver {
        override fun onStop(owner: LifecycleOwner) = stopRecording()
        override fun onDestroy(owner: LifecycleOwner) = release()
    }

    fun bind(
        lifecycleOwner: LifecycleOwner,
        targetRotation: Int,
        cameraSelector: CameraSelector = CameraSelector.DEFAULT_BACK_CAMERA,
    ) {
        check(!released && owner == null) { "Controller is closed or already bound" }
        check(lifecycleOwner.lifecycle.currentState != Lifecycle.State.DESTROYED) { "Lifecycle is destroyed" }
        requirePermission(Manifest.permission.CAMERA)
        this.targetRotation = targetRotation
        owner = lifecycleOwner
        lifecycleOwner.lifecycle.addObserver(lifecycleObserver)
        val future = ProcessCameraProvider.getInstance(appContext)
        future.addListener({
            if (released || owner !== lifecycleOwner) return@addListener
            try {
                val cameraProvider = future.get()
                val cameraPreview = Preview.Builder()
                    .setResolutionSelector(previewResolutionSelector())
                    .setTargetRotation(this.targetRotation)
                    .setTargetFrameRate(Range(30, 30))
                    .build()
                val imageAnalysis = ImageAnalysis.Builder()
                    .setTargetRotation(this.targetRotation)
                    .setResolutionSelector(analysisResolutionSelector())
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .build()
                analyzer?.let { imageAnalysis.setAnalyzer(analysisExecutor, it) }
                val viewport = ViewPort.Builder(Rational(16, 9), this.targetRotation)
                    .setScaleType(ViewPort.FILL_CENTER)
                    .build()
                val useCases = UseCaseGroup.Builder()
                    .setViewPort(viewport)
                    .addUseCase(cameraPreview)
                    .addUseCase(imageAnalysis)
                    .build()
                val camera = cameraProvider.bindToLifecycle(lifecycleOwner, cameraSelector, useCases)
                try {
                    val cameraInfo = camera.cameraInfo
                    val sensorOrientation = cameraInfo.getSensorRotationDegrees(Surface.ROTATION_0)
                    val frontFacing = cameraInfo.lensFacing == CameraSelector.LENS_FACING_FRONT
                    cameraPreview.setSurfaceProvider(mainExecutor) {
                        renderer.provideCameraSurface(it, sensorOrientation, frontFacing)
                    }
                } catch (error: RuntimeException) {
                    imageAnalysis.clearAnalyzer()
                    cameraProvider.unbind(cameraPreview, imageAnalysis)
                    throw error
                }
                provider = cameraProvider
                preview = cameraPreview
                analysis = imageAnalysis
            } catch (error: Exception) {
                lifecycleOwner.lifecycle.removeObserver(lifecycleObserver)
                owner = null
                onCameraError(error)
            }
        }, mainExecutor)
    }

    fun setPreviewSurface(surface: Surface?) {
        if (!released) renderer.setPreviewSurface(surface)
    }

    fun setTargetRotation(rotation: Int) {
        targetRotation = rotation
        preview?.targetRotation = rotation
        analysis?.targetRotation = rotation
    }

    /** The analyzer owns each ImageProxy and must close it when done. */
    fun setAnalyzer(analyzer: ImageAnalysis.Analyzer?) {
        if (released) return
        this.analyzer = analyzer
        analysis?.let { analysis ->
            if (analyzer == null) analysis.clearAnalyzer()
            else analysis.setAnalyzer(analysisExecutor, analyzer)
        }
    }

    fun startRecording() {
        check(!released && preview != null && owner?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.STARTED) == true) {
            "Start recording only while CameraX is bound to an active lifecycle"
        }
        check(recorder == null) { "A recording is already in progress or finalizing" }
        requirePermission(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            requirePermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }

        lateinit var session: PodcastRecorder
        session = PodcastRecorder(
            appContext,
            onReady = { surface, startNanos ->
                mainExecutor.execute {
                    if (recorder === session && !released && !stopping) {
                        renderer.attachEncoder(surface, startNanos, session::abort)
                    }
                }
            },
            onAudioLevel = { level ->
                mainExecutor.execute { if (recorder === session && !released) onAudioLevel(level) }
            },
            onFinished = { result ->
                mainExecutor.execute {
                    if (recorder === session) {
                        renderer.detachEncoder {}
                        recorder = null
                        stopping = false
                        onRecordingFinished(result)
                    }
                }
            },
        )
        recorder = session
        session.start()
    }

    fun stopRecording() {
        val session = recorder ?: return
        if (stopping) return
        stopping = true
        renderer.detachEncoder(session::stop)
    }

    fun setTargetShot(shot: ShotType) {
        this.shot = shot
        animator.setTargetCrop(framing.cropFor(shot))
    }

    fun setTransitionMode(mode: TransitionMode) = animator.setTransitionMode(mode)

    fun setSetupMode(enabled: Boolean) = renderer.setSetupMode(enabled)

    fun updateFramingConfig(config: FramingConfig) {
        framing = config
        animator.setTargetCrop(framing.cropFor(shot))
    }

    fun release() {
        if (released) return
        released = true
        stopRecording()
        owner?.lifecycle?.removeObserver(lifecycleObserver)
        owner = null
        analysis?.clearAnalyzer()
        provider?.unbind(preview, analysis)
        provider = null
        preview = null
        analysis = null
        analyzer = null
        analysisExecutor.shutdown()
        renderer.release()
    }

    private fun requirePermission(permission: String) {
        if (ContextCompat.checkSelfPermission(appContext, permission) != PackageManager.PERMISSION_GRANTED) {
            throw SecurityException("Missing permission: $permission")
        }
    }

    private fun previewResolutionSelector(): ResolutionSelector = ResolutionSelector.Builder()
        .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
        .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
        .setAllowedResolutionMode(ResolutionSelector.PREFER_HIGHER_RESOLUTION_OVER_CAPTURE_RATE)
        .setResolutionFilter { sizes, _ ->
            sizes.filter { maxOf(it.width, it.height) <= 3840 && minOf(it.width, it.height) <= 2160 }
        }
        .build()

    private fun analysisResolutionSelector(): ResolutionSelector = ResolutionSelector.Builder()
        .setAspectRatioStrategy(AspectRatioStrategy(AspectRatio.RATIO_16_9, AspectRatioStrategy.FALLBACK_RULE_AUTO))
        .setResolutionStrategy(ResolutionStrategy(Size(640, 360), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
        .build()
}
