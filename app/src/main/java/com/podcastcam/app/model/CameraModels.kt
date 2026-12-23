package com.podcastcam.app.model

enum class ShotType { WIDE, HOST, GUEST }

enum class TransitionMode { SMOOTH, CUT }

data class NormalizedBounds(val left: Float, val top: Float, val right: Float, val bottom: Float)

data class CropRect(val centerX: Float, val centerY: Float, val zoom: Float) {
    fun toNormalizedBounds(): NormalizedBounds {
        val size = 1f / (if (zoom.isFinite()) zoom.coerceAtLeast(1f) else 1f)
        val half = size / 2f
        val left = ((if (centerX.isFinite()) centerX else 0.5f) - half).coerceIn(0f, 1f - size)
        val top = ((if (centerY.isFinite()) centerY else 0.5f) - half).coerceIn(0f, 1f - size)
        return NormalizedBounds(left, top, (left + size).coerceAtMost(1f), (top + size).coerceAtMost(1f))
    }
}

data class FramingConfig(
    val hostCrop: CropRect = CropRect(0.28f, 0.45f, 1.8f),
    val guestCrop: CropRect = CropRect(0.72f, 0.45f, 1.8f),
    val wideCrop: CropRect = CropRect(0.5f, 0.5f, 1.0f),
) {
    fun cropFor(shot: ShotType): CropRect = when (shot) {
        ShotType.WIDE -> wideCrop
        ShotType.HOST -> hostCrop
        ShotType.GUEST -> guestCrop
    }
}
