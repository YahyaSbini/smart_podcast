package com.podcastcam.app.director

import com.podcastcam.app.model.ShotType

internal class PhoneSpeechDirector {
    private val config = DirectorConfig(audioThreshold = 0.02f, mouthThreshold = 0.08f)
    private val director = DirectorStateMachine(config)
    private var lastAudibleAtMs: Long? = null
    private val hostVisual = VisualEvidence()
    private val guestVisual = VisualEvidence()

    fun onAudioLevel(timestampMs: Long, level: Float) {
        if (!level.isFinite() || level < config.audioThreshold) return
        if (lastAudibleAtMs?.let { timestampMs < it } != true) lastAudibleAtMs = timestampMs
    }

    fun clearAudio() {
        lastAudibleAtMs = null
    }

    fun hasRecentVoice(timestampMs: Long): Boolean =
        lastAudibleAtMs?.let { timestampMs - it in 0L..VOICE_HOLD_MS } == true

    fun update(timestampMs: Long, hostMouthActivity: Float, guestMouthActivity: Float): DirectorState {
        val voice = hasRecentVoice(timestampMs)
        return director.update(DirectorInput(
            timestampMs,
            hostVisual.score(timestampMs, hostMouthActivity, voice),
            guestVisual.score(timestampMs, guestMouthActivity, voice),
            if (voice) config.audioThreshold else 0f,
        ))
    }

    fun setManualOverride(shot: ShotType?): DirectorState = director.setManualOverride(shot)

    private inner class VisualEvidence {
        private var lastActiveAtMs: Long? = null
        private var lastScore = 0f

        fun score(timestampMs: Long, activity: Float, voice: Boolean): Float {
            if (!voice) return 0f
            if (activity.isFinite() && activity >= config.mouthThreshold) {
                if (lastActiveAtMs?.let { timestampMs < it } != true) {
                    lastActiveAtMs = timestampMs
                    lastScore = activity
                }
                return activity
            }
            return if (lastActiveAtMs?.let { timestampMs - it in 0L..VISUAL_HOLD_MS } == true) lastScore else 0f
        }
    }

    private companion object {
        const val VOICE_HOLD_MS = 220L
        const val VISUAL_HOLD_MS = 330L
    }
}
