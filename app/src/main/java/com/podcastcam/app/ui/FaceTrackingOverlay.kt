package com.podcastcam.app.ui

import com.podcastcam.app.director.DetectedFace
import com.podcastcam.app.model.NormalizedBounds
import kotlin.math.hypot

internal data class FaceCircle(val x: Float, val y: Float, val radius: Float)

internal fun DetectedFace.toPreviewCircle(crop: NormalizedBounds, previewWidth: Float, previewHeight: Float): FaceCircle? {
    val cropWidth = crop.right - crop.left
    val cropHeight = crop.bottom - crop.top
    if (cropWidth <= 0f || cropHeight <= 0f || previewWidth <= 0f || previewHeight <= 0f) return null

    val scaleX = previewWidth / cropWidth
    val scaleY = previewHeight / cropHeight
    val x = (centerX - crop.left) * scaleX
    val y = (centerY - crop.top) * scaleY
    val radius = hypot(width * scaleX, height * scaleY) / 2f
    if (!x.isFinite() || !y.isFinite() || !radius.isFinite() || width <= 0f || height <= 0f) return null

    val nearestX = x.coerceIn(0f, previewWidth)
    val nearestY = y.coerceIn(0f, previewHeight)
    return if (hypot(x - nearestX, y - nearestY) < radius) FaceCircle(x, y, radius) else null
}

internal enum class SpeakerBanner(val text: String) {
    NONE("NO FACES DETECTED"),
    SILENT("SILENT"),
    LEFT("LEFT (HOST) TALKING"),
    RIGHT("RIGHT (GUEST) TALKING"),
    BOTH("BOTH TALKING"),
}

internal fun speakerBanner(hasHost: Boolean, hasGuest: Boolean, hostSpeaking: Boolean, guestSpeaking: Boolean): SpeakerBanner {
    val left = hasHost && hostSpeaking
    val right = hasGuest && guestSpeaking
    return when {
        !hasHost && !hasGuest -> SpeakerBanner.NONE
        left && right -> SpeakerBanner.BOTH
        left -> SpeakerBanner.LEFT
        right -> SpeakerBanner.RIGHT
        else -> SpeakerBanner.SILENT
    }
}
