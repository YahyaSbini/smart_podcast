package com.podcastcam.app.director

import com.podcastcam.app.model.ShotType

data class DirectorConfig(
    val audioThreshold: Float = 0.08f,
    val mouthThreshold: Float = 0.12f,
    val dominanceMargin: Float = 0.05f,
    val speechConfirmMs: Long = 600L,
    val crosstalkConfirmMs: Long = 900L,
    val minHoldMs: Long = 2500L,
    val silenceToWideMs: Long = 4000L,
)

data class DirectorInput(
    val timestampMs: Long,
    val hostMouthActivity: Float,
    val guestMouthActivity: Float,
    val audioLevel: Float,
)

data class DirectorState(
    val currentShot: ShotType,
    val manualOverride: ShotType?,
    val hostSpeaking: Boolean,
    val guestSpeaking: Boolean,
)

class DirectorStateMachine(private val config: DirectorConfig = DirectorConfig()) {
    private var autoShot = ShotType.WIDE
    private var manualOverride: ShotType? = null
    private var evidence = Evidence.SILENCE
    private var evidenceSinceMs = 0L
    private var lastUpdateMs: Long? = null
    private var shotChangedAtMs: Long? = null

    val state: DirectorState
        @Synchronized get() = snapshot()

    @Synchronized
    fun setManualOverride(shot: ShotType?): DirectorState {
        manualOverride = shot
        return snapshot()
    }

    @Synchronized
    fun update(input: DirectorInput): DirectorState {
        val now = input.timestampMs
        val previous = lastUpdateMs
        if (previous != null && now <= previous) return snapshot()

        val next = classify(input)
        if (previous == null || next != evidence) {
            evidence = next
            evidenceSinceMs = now
        }
        lastUpdateMs = now

        val target = evidence.shot
        val confirmationMs = when (evidence) {
            Evidence.HOST, Evidence.GUEST -> config.speechConfirmMs
            Evidence.CROSSTALK -> config.crosstalkConfirmMs
            Evidence.SILENCE -> config.silenceToWideMs
        }
        val holdSatisfied = shotChangedAtMs?.let { now - it >= config.minHoldMs } ?: true
        if (target != autoShot && holdSatisfied && now - evidenceSinceMs >= confirmationMs) {
            autoShot = target
            shotChangedAtMs = now
        }
        return snapshot()
    }

    private fun classify(input: DirectorInput): Evidence {
        if (!input.audioLevel.isFinite() || input.audioLevel < config.audioThreshold) return Evidence.SILENCE
        val host = input.hostMouthActivity
        val guest = input.guestMouthActivity
        val hostActive = host.isFinite() && host >= config.mouthThreshold
        val guestActive = guest.isFinite() && guest >= config.mouthThreshold
        return when {
            !hostActive && !guestActive -> Evidence.SILENCE
            !guestActive -> Evidence.HOST
            !hostActive -> Evidence.GUEST
            host > guest && host - guest >= config.dominanceMargin -> Evidence.HOST
            guest > host && guest - host >= config.dominanceMargin -> Evidence.GUEST
            else -> Evidence.CROSSTALK
        }
    }

    private fun snapshot() = DirectorState(
        currentShot = manualOverride ?: autoShot,
        manualOverride = manualOverride,
        hostSpeaking = evidence == Evidence.HOST || evidence == Evidence.CROSSTALK,
        guestSpeaking = evidence == Evidence.GUEST || evidence == Evidence.CROSSTALK,
    )

    private enum class Evidence(val shot: ShotType) {
        SILENCE(ShotType.WIDE),
        HOST(ShotType.HOST),
        GUEST(ShotType.GUEST),
        CROSSTALK(ShotType.WIDE),
    }
}
