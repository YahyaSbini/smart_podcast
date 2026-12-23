package com.podcastcam.app.director

import com.podcastcam.app.model.ShotType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneSpeechDirectorTest {
    private val phone = PhoneSpeechDirector()

    @Test
    fun quietSpeechWithPcmDipsStillConfirmsSpeaker() {
        for (time in 0L..700L step 70L) {
            if (time % 210L == 0L) phone.onAudioLevel(time, 0.036f)
            phone.onAudioLevel(time, 0.006f)
            val state = phone.update(time, hostMouthActivity = 0.10f, guestMouthActivity = 0f)
            assertTrue(state.hostSpeaking)
            assertEquals(if (time >= 600L) ShotType.HOST else ShotType.WIDE, state.currentShot)
        }
    }

    @Test
    fun backgroundNoiseAloneOrMouthMotionWithoutAudibleSpeechDoesNotCut() {
        for (time in 0L..1400L step 70L) {
            phone.onAudioLevel(time, 0.006f)
            assertEquals(ShotType.WIDE, phone.update(time, 0.24f, 0f).currentShot)
        }
        for (time in 1470L..2800L step 70L) {
            phone.onAudioLevel(time, 0.15f)
            val state = phone.update(time, 0f, 0f)
            assertFalse(state.hostSpeaking || state.guestSpeaking)
            assertEquals(ShotType.WIDE, state.currentShot)
        }
    }

    @Test
    fun transientSoundDoesNotConfirmSpeechAndAudioDoesNotCarryAcrossMicHandoff() {
        phone.onAudioLevel(0, 0.1f)
        assertTrue(phone.update(0, 0.24f, 0f).hostSpeaking)
        assertFalse(phone.update(230, 0.24f, 0f).hostSpeaking)
        assertEquals(ShotType.WIDE, phone.update(600, 0.24f, 0f).currentShot)

        phone.onAudioLevel(650, 0.1f)
        phone.onAudioLevel(660, Float.NaN)
        assertTrue(phone.hasRecentVoice(660))
        phone.clearAudio()
        assertFalse(phone.hasRecentVoice(660))
    }

    @Test
    fun guestCanTakeOverAndAConfirmationStillRespectsMinimumShotHold() {
        for (time in 0L..630L step 70L) {
            phone.onAudioLevel(time, 0.04f)
            phone.update(time, 0.10f, 0f)
        }
        for (time in 700L..3150L step 70L) {
            phone.onAudioLevel(time, 0.04f)
            val state = phone.update(time, 0f, 0.10f)
            assertEquals(if (time >= 3130L) ShotType.GUEST else ShotType.HOST, state.currentShot)
        }
    }
}
