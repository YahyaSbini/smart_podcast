package com.podcastcam.app.director

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MouthMotionTrackerTest {
    private val tracker = MouthMotionTracker()
    private val closed = MouthOpenness(0.02f, 0.01f)
    private val open = MouthOpenness(0.7f, 0.5f)

    @Test
    fun stationaryOpenMouthStartsSilentAndMotionDecaysIfItStaysOpen() {
        assertEquals(0f, tracker.update(0, 0.3f, open))
        assertEquals(0f, tracker.update(70, 0.3f, open))
        tracker.update(140, 0.3f, closed)
        assertTrue(tracker.update(210, 0.3f, open) > DirectorConfig().mouthThreshold)
        for (timestamp in 280L..560L step 70L) tracker.update(timestamp, 0.3f, open)
        assertTrue(tracker.update(630, 0.3f, open) < DirectorConfig().mouthThreshold)
    }

    @Test
    fun lipMotionWorksWithoutBlendshapes() {
        tracker.update(0, 0.3f, MouthOpenness(null, 0.03f))
        assertTrue(tracker.update(70, 0.3f, MouthOpenness(null, 0.21f)) > DirectorConfig().mouthThreshold)
    }

    @Test
    fun briefFaceLossPreservesHistoryButLongLossOrReassignmentResetsIt() {
        tracker.update(0, 0.3f, closed)
        assertEquals(0f, tracker.update(70, null, null))
        assertTrue(tracker.update(140, 0.3f, open) > DirectorConfig().mouthThreshold)
        assertEquals(0f, tracker.update(210, 0.65f, closed))
        assertEquals(0f, tracker.update(711, null, null))
        assertEquals(0f, tracker.update(780, 0.65f, open))
    }
}
