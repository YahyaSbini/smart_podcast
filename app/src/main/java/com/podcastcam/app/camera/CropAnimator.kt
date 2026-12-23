package com.podcastcam.app.camera

import com.podcastcam.app.model.CropRect
import com.podcastcam.app.model.TransitionMode
import kotlin.math.abs
import kotlin.math.exp

class CropAnimator(initialCrop: CropRect = CropRect(0.5f, 0.5f, 1f)) {
    private var currentCrop = initialCrop
    private var targetCrop = initialCrop
    private var mode = TransitionMode.SMOOTH
    private var lastFrameNanos: Long? = null

    @Synchronized
    fun setTargetCrop(crop: CropRect) {
        targetCrop = crop
        if (mode == TransitionMode.CUT) currentCrop = crop
    }

    @Synchronized
    fun setTransitionMode(mode: TransitionMode) {
        this.mode = mode
        if (mode == TransitionMode.CUT) currentCrop = targetCrop
    }

    @Synchronized
    fun cropAt(frameTimeNanos: Long): CropRect {
        val previous = lastFrameNanos
        if (previous != null && frameTimeNanos <= previous) return currentCrop
        lastFrameNanos = frameTimeNanos
        if (previous == null || currentCrop == targetCrop) return currentCrop

        val remaining = exp(-(frameTimeNanos - previous) / 100_000_000.0).toFloat()
        fun damp(current: Float, target: Float): Float {
            if (!current.isFinite() || !target.isFinite()) return target
            val difference = (current - target) * remaining
            return if (abs(difference) < 0.0001f) target else target + difference
        }
        currentCrop = CropRect(
            damp(currentCrop.centerX, targetCrop.centerX),
            damp(currentCrop.centerY, targetCrop.centerY),
            damp(currentCrop.zoom, targetCrop.zoom),
        )
        return currentCrop
    }
}
