package com.podcastcam.app.director

import com.podcastcam.app.model.ShotType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectorStateMachineTest {
    private val director = DirectorStateMachine()

    @Test
    fun silenceOrUnattributedAudioDoesNotTriggerAShot() {
        assertEquals(DirectorState(ShotType.WIDE, null, false, false), director.state)
        input(0, host = 0.8f, audio = 0.07f)
        assertEquals(ShotType.WIDE, input(1000, host = 0.8f, audio = 0.07f).currentShot)
        assertEquals(ShotType.WIDE, input(2000).currentShot)
        assertFalse(input(3000, host = Float.NaN, audio = Float.NaN).hostSpeaking)
    }

    @Test
    fun speechMustBeVisibleAndAudibleForSixHundredMilliseconds() {
        assertTrue(input(0, host = 0.5f).hostSpeaking)
        assertEquals(ShotType.WIDE, input(599, host = 0.5f).currentShot)
        input(600, audio = 0f)
        input(700, host = 0.5f)
        assertEquals(ShotType.WIDE, input(1299, host = 0.5f).currentShot)
        assertEquals(ShotType.HOST, input(1300, host = 0.5f).currentShot)
    }

    @Test
    fun sustainedDominantGuestCannotCutBeforeMinimumHold() {
        cutToHost()
        input(700, host = 0.16f, guest = 0.5f)
        val hold = input(3099, host = 0.16f, guest = 0.5f)
        assertTrue(hold.guestSpeaking)
        assertFalse(hold.hostSpeaking)
        assertEquals(ShotType.HOST, hold.currentShot)
        assertEquals(ShotType.GUEST, input(3100, host = 0.16f, guest = 0.5f).currentShot)
    }

    @Test
    fun crosstalkRequiresNineHundredMillisecondsAndRespectsHold() {
        cutToHost()
        val both = input(1000, host = 0.4f, guest = 0.42f)
        assertTrue(both.hostSpeaking && both.guestSpeaking)
        assertEquals(ShotType.HOST, input(1900, host = 0.4f, guest = 0.42f).currentShot)
        input(2000, host = 0.5f)
        input(3000, host = 0.4f, guest = 0.42f)
        assertEquals(ShotType.HOST, input(3899, host = 0.4f, guest = 0.42f).currentShot)
        assertEquals(ShotType.WIDE, input(3900, host = 0.4f, guest = 0.42f).currentShot)
    }

    @Test
    fun silenceReturnsToWideAfterFourSeconds() {
        cutToHost()
        input(700, host = 0.5f, audio = 0f)
        assertEquals(ShotType.HOST, input(4699, audio = 0f).currentShot)
        assertEquals(ShotType.WIDE, input(4700, audio = 0f).currentShot)
    }

    @Test
    fun overrideBypassesHoldAndClearingRestoresLatestAutomaticShot() {
        cutToHost()
        assertEquals(ShotType.WIDE, director.setManualOverride(ShotType.WIDE).currentShot)
        input(700, guest = 0.5f)
        val forced = input(3100, guest = 0.5f)
        assertEquals(ShotType.WIDE, forced.currentShot)
        assertEquals(ShotType.WIDE, forced.manualOverride)
        val automatic = director.setManualOverride(null)
        assertEquals(DirectorState(ShotType.GUEST, null, false, true), automatic)
    }

    @Test
    fun duplicateAndOutOfOrderFramesCannotReplaceCurrentEvidence() {
        input(1000, host = 0.5f)
        assertTrue(input(1000, guest = 0.8f).hostSpeaking)
        assertTrue(input(900, guest = 0.8f).hostSpeaking)
        assertEquals(ShotType.HOST, input(1600, host = 0.5f).currentShot)
    }

    private fun cutToHost() {
        input(0, host = 0.5f)
        assertEquals(ShotType.HOST, input(600, host = 0.5f).currentShot)
    }

    private fun input(time: Long, host: Float = 0f, guest: Float = 0f, audio: Float = 0.2f) =
        director.update(DirectorInput(time, host, guest, audio))
}
