package com.podcastcam.app.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.Surface as AndroidSurface
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.podcastcam.app.director.DetectedFace
import com.podcastcam.app.model.CropRect
import com.podcastcam.app.model.FramingConfig
import com.podcastcam.app.model.ShotType
import com.podcastcam.app.model.TransitionMode
import java.util.Locale

private val Ink = Color(0xE81A2029)
private val Frost = Color(0xFFE9EDF3)
private val Muted = Color(0xFFB8C2D0)
private val HostColor = Color(0xFF58E1EF)
private val GuestColor = Color(0xFFFFC36B)
private val Danger = Color(0xFFFF667A)
private val ReadyColor = Color(0xFF9EE8AB)
private val TalkingColor = Color(0xFF62FF8C)
private val HudShape = RoundedCornerShape(14.dp)
private val CameraPermissions = arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)

@Composable
fun PodcastCameraScreen(model: PodcastViewModel = viewModel()) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val activity = context.findActivity()
    var permissionsGranted by remember { mutableStateOf(CameraPermissions.all(context::hasPermission)) }
    var requestedPermissions by rememberSaveable { mutableStateOf(false) }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        permissionsGranted = CameraPermissions.all(context::hasPermission)
    }
    DisposableEffect(context, owner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) permissionsGranted = CameraPermissions.all(context::hasPermission)
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    if (!permissionsGranted) {
        val settingsNeeded = requestedPermissions && activity != null && CameraPermissions.any {
            !context.hasPermission(it) && !ActivityCompat.shouldShowRequestPermissionRationale(activity, it)
        }
        PermissionPrompt(settingsNeeded) {
            if (settingsNeeded) context.openAppSettings() else {
                requestedPermissions = true
                permissionLauncher.launch(CameraPermissions)
            }
        }
        return
    }

    val state by model.uiState.collectAsStateWithLifecycle()
    var requestedStorage by rememberSaveable { mutableStateOf(false) }
    val storageLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) ContextCompat.getMainExecutor(context).execute { model.startRecording() }
        else model.showError("Storage permission is needed to save recordings on this Android version.")
    }
    fun recordOrStop() {
        if (state.recordingState == RecordingState.RECORDING) {
            model.stopRecording()
        } else if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            !context.hasPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        ) {
            if (requestedStorage && activity != null && !ActivityCompat.shouldShowRequestPermissionRationale(
                    activity, Manifest.permission.WRITE_EXTERNAL_STORAGE,
                )
            ) {
                context.openAppSettings()
            } else {
                requestedStorage = true
                storageLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
        } else model.startRecording()
    }

    DisposableEffect(model, owner) {
        onDispose { model.detachCamera(owner) }
    }
    BoxWithConstraints(Modifier.fillMaxSize().background(Color(0xFF090D13))) {
        val previewWidth = minOf(maxWidth, maxHeight * (16f / 9f))
        Box(Modifier.size(previewWidth, previewWidth * (9f / 16f)).align(Alignment.Center)) {
            AndroidView(
                factory = { PreviewSurface(it) { surface, rotation -> model.setPreviewSurface(owner, surface, rotation) } },
                modifier = Modifier.fillMaxSize(),
            )
            if (state.showFaceTracking) FaceCircles(state)
            if (state.isSetupMode) {
                CropGuides(state.framingConfig) { shot, crop ->
                    if (shot == ShotType.HOST) model.updateHostCrop(crop) else model.updateGuestCrop(crop)
                }
            }
        }
        Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(12.dp)) {
            Column(Modifier.align(Alignment.TopCenter), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                TopHud(state, model::setTransitionMode, model::toggleDiagnostics, model::toggleFaceTracking) { model.setSetupMode(true) }
                if (state.showFaceTracking) {
                    val speaker = speakerBanner(state.hostFace != null, state.guestFace != null, state.hostSpeaking, state.guestSpeaking)
                    val color = when (speaker) {
                        SpeakerBanner.NONE -> GuestColor
                        SpeakerBanner.SILENT -> Frost
                        else -> TalkingColor
                    }
                    Box(Modifier.align(Alignment.CenterHorizontally)) { HudChip(speaker.text, color) }
                }
                if (state.diagnosticsVisible) DiagnosticsPill(state, model::startSimulation)
                val banner = state.errorBanner ?: state.statusBanner
                if (banner != null) {
                    MessageBanner(banner, state.errorBanner != null, model::dismissBanner)
                } else if (!state.cameraReady) {
                    HudChip("Opening camera…", Muted)
                }
            }
            if (state.isSetupMode) {
                SetupControls(state, model, Modifier.align(Alignment.BottomCenter))
            } else {
                LiveControls(
                    state, model::setManualOverride, ::recordOrStop,
                    Modifier.align(Alignment.BottomCenter),
                )
            }
        }
    }
}

@Composable
private fun FaceCircles(state: PodcastUiState) {
    val crop = state.previewCrop ?: return
    val textMeasurer = rememberTextMeasurer()
    val labelStyle = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold)
    Canvas(Modifier.fillMaxSize().clipToBounds()) {
        fun drawFace(face: DetectedFace?, talking: Boolean, idleColor: Color, tag: String) {
            val circle = face?.toPreviewCircle(crop, size.width, size.height) ?: return
            val color = if (talking) TalkingColor else idleColor
            val center = Offset(circle.x, circle.y)
            drawCircle(Ink, circle.radius, center, style = Stroke(if (talking) 6.dp.toPx() else 4.dp.toPx()))
            drawCircle(color, circle.radius, center, style = Stroke(if (talking) 4.dp.toPx() else 2.dp.toPx()))

            val label = textMeasurer.measure(tag, labelStyle)
            val paddingX = 6.dp.toPx()
            val paddingY = 2.dp.toPx()
            val width = label.size.width + 2 * paddingX
            val height = label.size.height + 2 * paddingY
            val left = (circle.x - width / 2).coerceIn(0f, (size.width - width).coerceAtLeast(0f))
            val desiredTop = circle.y - circle.radius - height
            val top = (if (desiredTop >= 0f) desiredTop else circle.y + circle.radius)
                .coerceIn(0f, (size.height - height).coerceAtLeast(0f))
            drawRoundRect(Ink, Offset(left, top), Size(width, height), CornerRadius(paddingX))
            drawText(label, color = color, topLeft = Offset(left + paddingX, top + paddingY))
        }
        drawFace(state.hostFace, state.hostSpeaking, HostColor, if (state.hostSpeaking) "HOST • TALKING" else "HOST (L)")
        drawFace(state.guestFace, state.guestSpeaking, GuestColor, if (state.guestSpeaking) "GUEST • TALKING" else "GUEST (R)")
    }
}

@Composable
private fun PermissionPrompt(settingsNeeded: Boolean, onGrant: () -> Unit) {
    Box(
        Modifier.fillMaxSize().background(Color(0xFF090D13)).windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Surface(color = Ink, contentColor = Frost, shape = RoundedCornerShape(24.dp)) {
            Column(
                Modifier.widthIn(max = 440.dp).padding(horizontal = 32.dp, vertical = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("PODCAST CAM", color = HostColor, style = MaterialTheme.typography.labelLarge)
                Text("Set up your camera", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                Text(
                    "Allow camera and microphone access to record your podcast and follow the active speaker.",
                    color = Muted, textAlign = TextAlign.Center,
                )
                Button(onClick = onGrant, colors = ButtonDefaults.buttonColors(containerColor = HostColor, contentColor = Color(0xFF0A2028))) {
                    Text(if (settingsNeeded) "Open app settings" else "Grant access")
                }
            }
        }
    }
}

@Composable
private fun TopHud(
    state: PodcastUiState,
    onTransition: (TransitionMode) -> Unit,
    onDiagnostics: () -> Unit,
    onTrack: () -> Unit,
    onSetup: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            when (state.recordingState) {
                RecordingState.IDLE -> HudChip("READY", if (state.cameraReady) ReadyColor else Muted)
                RecordingState.RECORDING -> HudChip("REC ${formatElapsed(state.elapsedSeconds)}", Danger)
                RecordingState.FINALIZING -> HudChip("SAVING", GuestColor)
            }
            HudChip("${if (state.manualOverride == null) "AUTO" else "MANUAL"} • ${state.currentShot.name}", Frost)
            Spacer(Modifier.weight(1f))
            Surface(color = Ink, shape = HudShape) {
                Row {
                    ControlChoice("Track", state.showFaceTracking, onTrack)
                    ControlChoice("Diag", state.diagnosticsVisible, onDiagnostics)
                }
            }
            Surface(color = Ink, shape = HudShape) {
                Row {
                    ControlChoice("Smooth", state.transitionMode == TransitionMode.SMOOTH) { onTransition(TransitionMode.SMOOTH) }
                    ControlChoice("Cut", state.transitionMode == TransitionMode.CUT) { onTransition(TransitionMode.CUT) }
                }
            }
            if (!state.isSetupMode) {
                Surface(color = Ink, shape = HudShape) {
                    TextButton(
                        onClick = onSetup, enabled = state.recordingState == RecordingState.IDLE,
                        contentPadding = PaddingValues(horizontal = 10.dp),
                    ) {
                        Text("Frame Setup", color = if (state.recordingState == RecordingState.IDLE) Frost else Muted)
                    }
                }
            }
        }
        DeviceChips(state)
    }
}

@Composable
private fun DiagnosticsPill(state: PodcastUiState, onSimulate: () -> Unit) {
    val host = state.hostFace
    val guest = state.guestFace
    val faceCount = (if (host != null) 1 else 0) + (if (guest != null) 1 else 0)
    Surface(color = Ink.copy(alpha = 0.80f), shape = HudShape) {
        Row(Modifier.padding(horizontal = 10.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f, fill = false)) {
                Text(
                    "Faces: $faceCount  |  H: ${if (host != null) "yes" else "no"}  G: ${if (guest != null) "yes" else "no"}",
                    style = MaterialTheme.typography.labelSmall, color = Frost,
                )
                Text(
                    String.format(Locale.US, "Mouth H=%.2f G=%.2f | Mic=%.2f", host?.mouthActivity ?: 0f,
                        guest?.mouthActivity ?: 0f, state.audioLevel),
                    style = MaterialTheme.typography.labelSmall, color = Frost,
                )
                Text("Analysis frames: ${state.analysisFrames}", style = MaterialTheme.typography.labelSmall, color = Frost)
                state.analyzerError?.let {
                    Text(it, style = MaterialTheme.typography.labelSmall, color = Danger)
                }
            }
            TextButton(
                onClick = onSimulate,
                enabled = state.cameraReady && !state.isSetupMode &&
                    state.recordingState == RecordingState.IDLE && !state.isSimulating,
            ) {
                Text(if (state.isSimulating) "Sim running…" else "Sim Test", color = if (state.isSimulating) Muted else HostColor)
            }
        }
    }
}

@Composable
private fun DeviceChips(state: PodcastUiState) {
    val health = state.deviceHealth
    val battery = if (health.batteryPercent < 0) "Battery —" else "Battery ${health.batteryPercent}%"
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        HudChip(
            if (health.isCharging) "$battery ⚡" else battery,
            if (health.lowBattery) GuestColor else Frost,
        )
        HudChip(
            String.format(Locale.getDefault(), "%.1f GB free", health.freeStorageGb),
            if (health.lowStorage) Danger else Frost,
        )
        HudChip(if (health.isDndEnabled) "DND on" else "DND off", if (health.isDndEnabled) Frost else GuestColor)
    }
}

@Composable
private fun HudChip(label: String, color: Color) {
    Surface(color = Ink, shape = HudShape) {
        Text(label, Modifier.padding(horizontal = 9.dp, vertical = 6.dp), color = color,
            style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun MessageBanner(message: String, isError: Boolean, dismiss: () -> Unit) {
    Surface(color = Ink, shape = HudShape) {
        Row(
            Modifier.widthIn(max = 420.dp).padding(start = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(message, Modifier.weight(1f, fill = false), color = if (isError) Danger else Frost,
                style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = dismiss) { Text("Dismiss", color = Muted) }
        }
    }
}

@Composable
private fun LiveControls(
    state: PodcastUiState,
    onOverride: (ShotType?) -> Unit,
    recordOrStop: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Bottom) {
        Box(Modifier.weight(1f)) {
            Surface(color = Ink, shape = HudShape) {
                Column(Modifier.padding(horizontal = 10.dp, vertical = 7.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        when {
                            state.voiceDetected -> "MIC · VOICE"
                            else -> "MIC LEVEL"
                        },
                        color = if (state.voiceDetected) ReadyColor else Muted,
                        style = MaterialTheme.typography.labelSmall,
                    )
                    LinearProgressIndicator(
                        progress = { state.audioLevel }, modifier = Modifier.width(92.dp),
                        color = HostColor, trackColor = Color(0xFF434D5E),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SpeakingDot("Host", state.hostFace != null, state.hostSpeaking, HostColor)
                        SpeakingDot("Guest", state.guestFace != null, state.guestSpeaking, GuestColor)
                    }
                }
            }
        }
        Surface(color = Ink, shape = HudShape) {
            Row(Modifier.padding(horizontal = 2.dp)) {
                ControlChoice("Auto", state.manualOverride == null) { onOverride(null) }
                ControlChoice("Host", state.manualOverride == ShotType.HOST) { onOverride(ShotType.HOST) }
                ControlChoice("Wide", state.manualOverride == ShotType.WIDE) { onOverride(ShotType.WIDE) }
                ControlChoice("Guest", state.manualOverride == ShotType.GUEST) { onOverride(ShotType.GUEST) }
            }
        }
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
            val recording = state.recordingState == RecordingState.RECORDING
            val saving = state.recordingState == RecordingState.FINALIZING
            Button(
                onClick = recordOrStop, enabled = recording || (state.cameraReady && !saving && !state.isSimulating),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (recording) Frost else Danger,
                    contentColor = Color(0xFF261015),
                    disabledContainerColor = Ink, disabledContentColor = Muted,
                ),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 9.dp),
            ) {
                Box(Modifier.size(9.dp).background(if (recording) Danger else Color(0xFF261015),
                    if (recording) RoundedCornerShape(2.dp) else CircleShape))
                Spacer(Modifier.width(6.dp))
                Text(if (recording) "Stop" else if (saving) "Saving" else "Record", fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
private fun SpeakingDot(label: String, visible: Boolean, active: Boolean, color: Color) {
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(7.dp).background(
            if (active) color else if (visible) Color(0xFF667284) else Color.Transparent, CircleShape,
        ).semantics {
            contentDescription = when {
                active -> "$label speaking"
                visible -> "$label quiet"
                else -> "$label not detected"
            }
        })
        Text(label, color = if (active) color else Muted, style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
private fun ControlChoice(label: String, active: Boolean, onClick: () -> Unit) {
    TextButton(
        onClick = onClick,
        modifier = Modifier.semantics { selected = active },
        contentPadding = PaddingValues(horizontal = 9.dp),
        colors = ButtonDefaults.textButtonColors(
            contentColor = if (active) Color(0xFF06242A) else Frost,
            containerColor = if (active) HostColor else Color.Transparent,
        ),
    ) {
        Text(label, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun SetupControls(state: PodcastUiState, model: PodcastViewModel, modifier: Modifier = Modifier) {
    Surface(modifier.widthIn(max = 680.dp).fillMaxWidth(), color = Ink, contentColor = Frost, shape = HudShape) {
        Row(
            Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            ZoomControl("Host", state.framingConfig.hostCrop.zoom, HostColor, Modifier.weight(1f)) {
                model.updateHostCrop(state.framingConfig.hostCrop.copy(zoom = it))
            }
            ZoomControl("Guest", state.framingConfig.guestCrop.zoom, GuestColor, Modifier.weight(1f)) {
                model.updateGuestCrop(state.framingConfig.guestCrop.copy(zoom = it))
            }
            TextButton(onClick = model::autoFrameFromDetectedFaces, contentPadding = PaddingValues(horizontal = 6.dp)) {
                Text("Auto-Frame", color = HostColor)
            }
            Button(onClick = { model.setSetupMode(false) }, contentPadding = PaddingValues(horizontal = 10.dp),
                colors = ButtonDefaults.buttonColors(containerColor = HostColor, contentColor = Color(0xFF06242A))) {
                Text("Done")
            }
        }
    }
}

@Composable
private fun ZoomControl(label: String, zoom: Float, color: Color, modifier: Modifier, onZoom: (Float) -> Unit) {
    Column(modifier) {
        Text(String.format(Locale.getDefault(), "%s  %.1f×", label, zoom), color = color,
            style = MaterialTheme.typography.labelMedium)
        Slider(
            value = zoom, onValueChange = onZoom, valueRange = MIN_FRAMING_ZOOM..MAX_FRAMING_ZOOM,
            colors = SliderDefaults.colors(thumbColor = color, activeTrackColor = color, inactiveTrackColor = Color(0xFF434D5E)),
        )
    }
}

@Composable
private fun CropGuides(config: FramingConfig, onCrop: (ShotType, CropRect) -> Unit) {
    val latestConfig by rememberUpdatedState(config)
    val latestOnCrop by rememberUpdatedState(onCrop)
    BoxWithConstraints(Modifier.fillMaxSize()) {
        Canvas(Modifier.fillMaxSize().pointerInput(Unit) {
            var shot: ShotType? = null
            var crop: CropRect? = null
            detectDragGestures(
                onDragStart = { point ->
                    val framing = latestConfig
                    val selected = framing.cropAt(point.x / size.width, point.y / size.height)
                    shot = selected
                    crop = selected?.let { framing.cropFor(it).centerOnVisibleBounds() }
                },
                onDrag = { change, delta ->
                    val selected = shot
                    val current = crop
                    if (selected != null && current != null) {
                        change.consume()
                        val moved = current.copy(
                            centerX = current.centerX + delta.x / size.width,
                            centerY = current.centerY + delta.y / size.height,
                        ).centerOnVisibleBounds()
                        crop = moved
                        latestOnCrop(selected, moved)
                    }
                },
            )
        }) {
            for ((crop, color) in listOf(config.hostCrop to HostColor, config.guestCrop to GuestColor)) {
                val rect = crop.toNormalizedBounds()
                val topLeft = Offset(rect.left * size.width, rect.top * size.height)
                val rectSize = Size((rect.right - rect.left) * size.width, (rect.bottom - rect.top) * size.height)
                drawRect(color.copy(alpha = 0.09f), topLeft, rectSize)
                drawRect(color, topLeft, rectSize, style = Stroke(2.dp.toPx()))
            }
        }
        for ((crop, label, color) in listOf(
            Triple(config.hostCrop, "HOST", HostColor), Triple(config.guestCrop, "GUEST", GuestColor),
        )) {
            val rect = crop.toNormalizedBounds()
            Surface(
                Modifier.offset(maxWidth * rect.left + 4.dp, maxHeight * rect.top + 4.dp),
                color = color, shape = RoundedCornerShape(5.dp),
            ) {
                Text(label, Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                    color = Color(0xFF10202A), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
            }
        }
    }
}

internal fun FramingConfig.cropAt(x: Float, y: Float): ShotType? =
    listOf(ShotType.HOST, ShotType.GUEST)
        .filter {
            val bounds = cropFor(it).toNormalizedBounds()
            x in bounds.left..bounds.right && y in bounds.top..bounds.bottom
        }
        .minByOrNull {
            val crop = cropFor(it).centerOnVisibleBounds()
            val dx = (x - crop.centerX) * (16f / 9f)
            val dy = y - crop.centerY
            dx * dx + dy * dy
        }

private fun CropRect.centerOnVisibleBounds(): CropRect {
    val bounds = toNormalizedBounds()
    return copy(centerX = (bounds.left + bounds.right) / 2f, centerY = (bounds.top + bounds.bottom) / 2f)
}

internal fun formatElapsed(seconds: Long): String = String.format(Locale.US, "%02d:%02d", seconds / 60L, seconds % 60L)

private fun Context.hasPermission(permission: String) =
    ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

private fun Context.openAppSettings() {
    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
}

private class PreviewSurface(context: Context, private val onSurface: (AndroidSurface?, Int) -> Unit) :
    SurfaceView(context), SurfaceHolder.Callback, DisplayManager.DisplayListener {
    private val displays = context.getSystemService(DisplayManager::class.java)

    init {
        holder.addCallback(this)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        displays?.registerDisplayListener(this, null)
    }

    override fun onDetachedFromWindow() {
        displays?.unregisterDisplayListener(this)
        super.onDetachedFromWindow()
    }

    override fun surfaceCreated(holder: SurfaceHolder) = publishSurface()
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = publishSurface()
    override fun surfaceDestroyed(holder: SurfaceHolder) = onSurface(null, display?.rotation ?: AndroidSurface.ROTATION_0)
    override fun onDisplayAdded(displayId: Int) = Unit
    override fun onDisplayRemoved(displayId: Int) = Unit

    override fun onDisplayChanged(displayId: Int) {
        if (display?.displayId == displayId && holder.surface.isValid) publishSurface()
    }

    private fun publishSurface() = onSurface(holder.surface, display?.rotation ?: AndroidSurface.ROTATION_0)
}
