package com.podcastcam.app.director

import com.podcastcam.app.model.ShotType

internal class PhoneSpeechDirector {
    private val config = DirectorConfig(audioThreshold = 0.02f, mouthThreshold = 0.08f)
    private val director = DirectorStateMachine(config)
    private var lastAudibleAtMs: Long? = null

    fun onAudioLevel(timestampMs: Long, level: Float) {
        if (!level.isFinite() || level < config.audioThreshold) return
        if (lastAudibleAtMs?.let { timestampMs < it } != true) lastAudibleAtMs = timestampMs
    }

    fun clearAudio() {
        lastAudibleAtMs = null
    }

    fun hasRecentVoice(timestampMs: Long): Boolean =
        lastAudibleAtMs?.let { timestampMs - it in 0L..VOICE_HOLD_MS } == true

    fun update(timestampMs: Long, hostMouthActivity: Float, guestMouthActivity: Float): DirectorState =
        director.update(DirectorInput(
            timestampMs, hostMouthActivity, guestMouthActivity,
            if (hasRecentVoice(timestampMs)) config.audioThreshold else 0f,
        ))

    fun setManualOverride(shot: ShotType?): DirectorState = director.setManualOverride(shot)

    private companion object {
        const val VOICE_HOLD_MS = 220L
    }
}
