package com.podcastcam.app.director

import com.podcastcam.app.model.ShotType
import org.junit.Assert.assertEquals
import org.junit.Test

class AutoSimulationTest {
    @Test
    fun replayConfirmsHostThenGuestThenReturnsToWideAtEndOfSilence() {
        val director = DirectorStateMachine()
        for (elapsed in 0L..AutoSimulation.DURATION_MS step AutoSimulation.STEP_MS) {
            val expected = when {
                elapsed < 600L -> ShotType.WIDE
                elapsed < 4_600L -> ShotType.HOST
                elapsed < 12_000L -> ShotType.GUEST
                else -> ShotType.WIDE
            }
            assertEquals("Shot at ${elapsed}ms", expected, director.update(AutoSimulation.inputAt(elapsed)).currentShot)
        }
    }
}
