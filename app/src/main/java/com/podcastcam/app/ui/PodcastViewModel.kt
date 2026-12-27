package com.podcastcam.app.ui

import android.app.Application
import android.net.Uri
import android.os.SystemClock
import android.view.Surface
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.viewModelScope
import com.podcastcam.app.camera.PodcastCameraController
import com.podcastcam.app.director.AudioMonitor
import com.podcastcam.app.director.AutoSimulation
import com.podcastcam.app.director.DetectedFace
import com.podcastcam.app.director.DirectorState
import com.podcastcam.app.director.DirectorStateMachine
import com.podcastcam.app.director.FaceAnalysisResult
import com.podcastcam.app.director.FaceSpeakerAnalyzer
import com.podcastcam.app.director.PhoneSpeechDirector
import com.podcastcam.app.model.CropRect
import com.podcastcam.app.model.FramingConfig
import com.podcastcam.app.model.NormalizedBounds
import com.podcastcam.app.model.ShotType
import com.podcastcam.app.model.TransitionMode
import com.podcastcam.app.util.DeviceHealth
import com.podcastcam.app.util.DeviceSafeguards
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class RecordingState { IDLE, RECORDING, FINALIZING }

data class PodcastUiState(
    val deviceHealth: DeviceHealth,
    val recordingState: RecordingState = RecordingState.IDLE,
    val elapsedSeconds: Long = 0L,
    val cameraReady: Boolean = false,
    val currentShot: ShotType = ShotType.WIDE,
    val manualOverride: ShotType? = null,
    val transitionMode: TransitionMode = TransitionMode.SMOOTH,
    val isSetupMode: Boolean = false,
    val framingConfig: FramingConfig = FramingConfig(),
    val hostFace: DetectedFace? = null,
    val guestFace: DetectedFace? = null,
    val hostSpeaking: Boolean = false,
    val guestSpeaking: Boolean = false,
    val showFaceTracking: Boolean = true,
    val previewCrop: NormalizedBounds? = null,
    val audioLevel: Float = 0f,
    val voiceDetected: Boolean = false,
    val diagnosticsVisible: Boolean = false,
    val analysisFrames: Long = 0,
    val analyzerError: String? = null,
    val isSimulating: Boolean = false,
    val statusBanner: String? = null,
    val errorBanner: String? = null,
)

class PodcastViewModel(application: Application) : AndroidViewModel(application) {
    private val mutableState = MutableStateFlow(PodcastUiState(DeviceSafeguards.read(application)))
    val uiState: StateFlow<PodcastUiState> = mutableState.asStateFlow()

    private var director = PhoneSpeechDirector()
    private var session: CameraSession? = null
    private var recordingSession: CameraSession? = null
    private var startedAtMs = 0L
    private var heartbeat: Job? = null
    private var simulation: Job? = null

    fun setPreviewSurface(owner: LifecycleOwner, surface: Surface?, rotation: Int) {
        val live = session?.takeIf { it.owner === owner }
            ?: if (surface == null) return else connect(owner, rotation)
        live.camera.setTargetRotation(rotation)
        if (live.surface === surface) return
        live.surface = surface
        mutableState.update { it.copy(cameraReady = false, previewCrop = null) }
        live.camera.setPreviewSurface(surface)
    }

    fun detachCamera(owner: LifecycleOwner) {
        session?.takeIf { it.owner === owner }?.let(::disconnect)
    }

    fun setSetupMode(enabled: Boolean) {
        if (mutableState.value.recordingState != RecordingState.IDLE) return
        if (enabled && mutableState.value.isSimulating) setManualOverride(null)
        session?.camera?.setSetupMode(enabled)
        mutableState.update { it.copy(isSetupMode = enabled, statusBanner = null) }
    }

    fun setTransitionMode(mode: TransitionMode) {
        session?.camera?.setTransitionMode(mode)
        mutableState.update { it.copy(transitionMode = mode) }
    }

    fun setManualOverride(shot: ShotType?) {
        stopSimulation()
        applyDirector(director.setManualOverride(shot))
    }

    fun toggleDiagnostics() {
        mutableState.update { it.copy(diagnosticsVisible = !it.diagnosticsVisible) }
    }

    fun toggleFaceTracking() {
        mutableState.update { it.copy(showFaceTracking = !it.showFaceTracking) }
    }

    fun startSimulation() {
        val state = mutableState.value
        if (session?.foreground != true || !state.cameraReady || state.isSetupMode ||
            state.recordingState != RecordingState.IDLE || state.isSimulating
        ) return

        director = PhoneSpeechDirector()
        mutableState.update { it.copy(isSimulating = true) }
        simulation = viewModelScope.launch {
            val replay = DirectorStateMachine()
            val startedAt = SystemClock.elapsedRealtime()
            for (elapsed in 0L..AutoSimulation.DURATION_MS step AutoSimulation.STEP_MS) {
                delay(startedAt + elapsed - SystemClock.elapsedRealtime())
                applyDirector(replay.update(AutoSimulation.inputAt(elapsed)), updateSpeaking = false)
            }
            simulation = null
            mutableState.update { it.copy(isSimulating = false) }
        }
    }

    private fun stopSimulation() {
        simulation?.cancel()
        simulation = null
        mutableState.update { if (it.isSimulating) it.copy(isSimulating = false) else it }
    }

    fun autoFrameFromDetectedFaces() {
        val state = mutableState.value
        if (state.recordingState != RecordingState.IDLE) return
        if (state.hostFace == null && state.guestFace == null) {
            mutableState.update { it.copy(statusBanner = "No faces detected. Make sure both speakers are visible.", errorBanner = null) }
            return
        }
        applyFraming(state.framingConfig.withDetectedFaces(state.hostFace, state.guestFace))
        mutableState.update { it.copy(statusBanner = "Framing updated from visible faces.", errorBanner = null) }
    }

    fun updateHostCrop(crop: CropRect) {
        if (mutableState.value.recordingState != RecordingState.IDLE) return
        applyFraming(mutableState.value.framingConfig.copy(hostCrop = crop.editableCrop()))
    }

    fun updateGuestCrop(crop: CropRect) {
        if (mutableState.value.recordingState != RecordingState.IDLE) return
        applyFraming(mutableState.value.framingConfig.copy(guestCrop = crop.editableCrop()))
    }

    fun startRecording() {
        val live = session ?: return
        val state = mutableState.value
        if (!live.foreground || !state.cameraReady || state.isSetupMode || state.isSimulating || recordingSession != null) return
        recordingSession = live
        try {
            live.monitor.stop()
            director.clearAudio()
            live.camera.startRecording()
            startedAtMs = SystemClock.elapsedRealtime()
            mutableState.update {
                it.copy(
                    recordingState = RecordingState.RECORDING, elapsedSeconds = 0L, audioLevel = 0f,
                    voiceDetected = false, statusBanner = null, errorBanner = null,
                )
            }
        } catch (error: Exception) {
            recordingSession = null
            showError(error.message ?: "Unable to start recording.")
            startIdleMonitor(live)
        }
    }

    fun stopRecording() {
        val live = recordingSession ?: return
        if (mutableState.value.recordingState != RecordingState.RECORDING) return
        mutableState.update {
            it.copy(recordingState = RecordingState.FINALIZING, elapsedSeconds = elapsedSeconds())
        }
        live.camera.stopRecording()
    }

    fun showError(message: String) {
        mutableState.update { it.copy(errorBanner = message, statusBanner = null) }
    }

    fun dismissBanner() {
        mutableState.update { it.copy(errorBanner = null, statusBanner = null) }
    }

    private fun connect(owner: LifecycleOwner, rotation: Int): CameraSession {
        session?.let(::disconnect)
        val live = CameraSession(owner)
        live.camera = PodcastCameraController(
            getApplication(),
            onAudioLevel = { if (session === live && recordingSession === live) updateAudio(it) },
            onRecordingFinished = { finishRecording(live, it) },
            onCameraError = {
                if (session === live) {
                    mutableState.update { state -> state.copy(cameraReady = false, previewCrop = null) }
                    showError(it.message ?: "Unable to open the camera.")
                }
            },
            onPreviewCrop = { bounds ->
                if (session === live && live.surface != null) {
                    mutableState.update { it.copy(cameraReady = true, previewCrop = bounds) }
                }
            },
        )
        live.analyzer = FaceSpeakerAnalyzer(
            getApplication(),
            onResult = { result -> viewModelScope.launch { acceptFaces(live, result) } },
            onError = { error -> viewModelScope.launch {
                if (session === live) {
                    val message = error.message ?: "Face tracking is unavailable. Use manual shots."
                    mutableState.update { it.copy(analyzerError = message, hostFace = null, guestFace = null) }
                    showError(message)
                }
            } },
        )
        live.monitor = AudioMonitor(
            getApplication(),
            onAudioLevel = { if (session === live && recordingSession == null) updateAudio(it) },
            onError = { if (session === live) showError(it.message ?: "Unable to monitor the microphone.") },
        )
        live.observer = object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) = resume(live)
            override fun onStop(owner: LifecycleOwner) = pause(live)
            override fun onDestroy(owner: LifecycleOwner) = disconnect(live)
        }
        session = live
        mutableState.update { it.copy(analysisFrames = 0, analyzerError = null) }
        val state = mutableState.value
        live.camera.setSetupMode(state.isSetupMode)
        live.camera.setTransitionMode(state.transitionMode)
        live.camera.updateFramingConfig(state.framingConfig)
        live.camera.setTargetShot(state.currentShot)
        live.camera.setAnalyzer(live.analyzer)
        try {
            live.camera.bind(owner, rotation)
            owner.lifecycle.addObserver(live.observer)
        } catch (error: Exception) {
            showError(error.message ?: "Unable to bind the camera.")
        }
        return live
    }

    private fun resume(live: CameraSession) {
        if (session !== live) return
        live.foreground = true
        startIdleMonitor(live)
        heartbeat?.cancel()
        heartbeat = viewModelScope.launch {
            var lastHealthCheck = -5_000L
            while (isActive) {
                val now = SystemClock.elapsedRealtime()
                if (mutableState.value.recordingState == RecordingState.RECORDING) {
                    mutableState.update { it.copy(elapsedSeconds = elapsedSeconds(now)) }
                }
                if (now - lastHealthCheck >= 5_000L) {
                    lastHealthCheck = now
                    val health = withContext(Dispatchers.IO) { DeviceSafeguards.read(getApplication()) }
                    mutableState.update { it.copy(deviceHealth = health) }
                }
                delay(250L)
            }
        }
    }

    private fun pause(live: CameraSession) {
        if (session !== live) return
        live.foreground = false
        stopSimulation()
        heartbeat?.cancel()
        heartbeat = null
        if (recordingSession === live) stopRecording()
        live.monitor.stop()
        val override = mutableState.value.manualOverride
        director = PhoneSpeechDirector()
        applyDirector(director.setManualOverride(override))
        mutableState.update { it.copy(hostFace = null, guestFace = null, audioLevel = 0f, voiceDetected = false) }
    }

    private fun disconnect(live: CameraSession) {
        if (session !== live) return
        pause(live)
        session = null
        live.owner.lifecycle.removeObserver(live.observer)
        live.camera.setAnalyzer(null)
        live.camera.setPreviewSurface(null)
        live.camera.release()
        live.analyzer.close()
        mutableState.update { it.copy(cameraReady = false, previewCrop = null) }
    }

    private fun finishRecording(live: CameraSession, result: Result<Uri>) {
        if (recordingSession !== live) return
        recordingSession = null
        director.clearAudio()
        mutableState.update {
            it.copy(
                recordingState = RecordingState.IDLE, audioLevel = 0f, voiceDetected = false,
                statusBanner = if (result.isSuccess) "Saved to Movies/PodcastCam." else null,
                errorBanner = result.exceptionOrNull()?.let { error -> error.message ?: "Unable to save the recording." },
            )
        }
        session?.let(::startIdleMonitor)
    }

    private fun startIdleMonitor(live: CameraSession) {
        if (!live.foreground || recordingSession != null) return
        try {
            live.monitor.start()
        } catch (error: Exception) {
            showError(error.message ?: "Unable to monitor the microphone.")
        }
    }

    private fun acceptFaces(live: CameraSession, result: FaceAnalysisResult) {
        if (session !== live || !live.foreground) return
        val now = SystemClock.elapsedRealtime()
        val speech = director.update(now, result.hostFace?.mouthActivity ?: 0f, result.guestFace?.mouthActivity ?: 0f)
        mutableState.update {
            it.copy(
                hostFace = result.hostFace,
                guestFace = result.guestFace,
                hostSpeaking = speech.hostSpeaking,
                guestSpeaking = speech.guestSpeaking,
                voiceDetected = director.hasRecentVoice(now),
                analysisFrames = it.analysisFrames + 1,
                analyzerError = null,
            )
        }
        if (!mutableState.value.isSimulating) {
            applyDirector(speech)
        }
    }

    private fun applyDirector(state: DirectorState, updateSpeaking: Boolean = true) {
        if (mutableState.value.currentShot != state.currentShot) session?.camera?.setTargetShot(state.currentShot)
        mutableState.update {
            it.copy(
                currentShot = state.currentShot, manualOverride = state.manualOverride,
                hostSpeaking = if (updateSpeaking) state.hostSpeaking else it.hostSpeaking,
                guestSpeaking = if (updateSpeaking) state.guestSpeaking else it.guestSpeaking,
            )
        }
    }

    private fun applyFraming(config: FramingConfig) {
        session?.camera?.updateFramingConfig(config)
        mutableState.update { it.copy(framingConfig = config) }
    }

    private fun updateAudio(level: Float) {
        val now = SystemClock.elapsedRealtime()
        director.onAudioLevel(now, level)
        mutableState.update { it.copy(audioLevel = level, voiceDetected = director.hasRecentVoice(now)) }
    }

    private fun elapsedSeconds(now: Long = SystemClock.elapsedRealtime()): Long = (now - startedAtMs) / 1000L

    override fun onCleared() {
        session?.let(::disconnect)
        super.onCleared()
    }

    private class CameraSession(val owner: LifecycleOwner) {
        lateinit var camera: PodcastCameraController
        lateinit var monitor: AudioMonitor
        lateinit var analyzer: FaceSpeakerAnalyzer
        lateinit var observer: DefaultLifecycleObserver
        var foreground = false
        var surface: Surface? = null
    }
}

internal const val MIN_FRAMING_ZOOM = 1.2f
internal const val MAX_FRAMING_ZOOM = 2.5f

internal fun CropRect.editableCrop() = CropRect(
    centerX.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0.5f,
    centerY.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0.5f,
    zoom.takeIf { it.isFinite() }?.coerceIn(MIN_FRAMING_ZOOM, MAX_FRAMING_ZOOM) ?: 1.8f,
)

internal fun FramingConfig.withDetectedFaces(host: DetectedFace?, guest: DetectedFace?) = copy(
    hostCrop = host?.let { hostCrop.copy(centerX = it.centerX, centerY = it.centerY).editableCrop() } ?: hostCrop,
    guestCrop = guest?.let { guestCrop.copy(centerX = it.centerX, centerY = it.centerY).editableCrop() } ?: guestCrop,
)
