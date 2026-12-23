package com.podcastcam.app.director

import org.junit.Assert.assertEquals
import org.junit.Test

class AudioMonitorTest {
    @Test
    fun normalizesPcmByRootMeanSquareAndIgnoresUnreadSamples() {
        assertEquals(0.5f, normalizedPcmLevel(shortArrayOf(-16384, 16384, 32767), 2), 0.0001f)
        assertEquals(1f, normalizedPcmLevel(shortArrayOf(Short.MIN_VALUE), 1), 0.0001f)
    }

    @Test
    fun emptyAndSilentBuffersHaveZeroLevel() {
        assertEquals(0f, normalizedPcmLevel(shortArrayOf(), 0))
        assertEquals(0f, normalizedPcmLevel(shortArrayOf(0, 0), 2))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsSampleCountOutsideBuffer() {
        normalizedPcmLevel(shortArrayOf(0), 2)
    }
}
