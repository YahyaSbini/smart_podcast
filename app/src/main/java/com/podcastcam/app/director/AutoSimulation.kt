package com.podcastcam.app.director

internal object AutoSimulation {
    const val STEP_MS = 100L
    const val DURATION_MS = 12_000L

    fun inputAt(elapsedMs: Long): DirectorInput = when {
        elapsedMs < 4_000L -> DirectorInput(elapsedMs, 0.3f, 0f, 0.15f)
        elapsedMs < 8_000L -> DirectorInput(elapsedMs, 0f, 0.3f, 0.15f)
        else -> DirectorInput(elapsedMs, 0f, 0f, 0f)
    }
}
