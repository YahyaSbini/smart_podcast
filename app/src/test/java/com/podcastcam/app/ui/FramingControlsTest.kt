package com.podcastcam.app.ui

import com.podcastcam.app.director.DetectedFace
import com.podcastcam.app.model.CropRect
import com.podcastcam.app.model.FramingConfig
import com.podcastcam.app.model.ShotType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FramingControlsTest {
    private val defaultFraming = FramingConfig()

    @Test
    fun autoFrameCentersBothCropsWithoutChangingZoom() {
        val host = DetectedFace(0.31f, 0.4f, 0.1f, 0.2f, 0f)
        val guest = DetectedFace(0.63f, 0.52f, 0.1f, 0.2f, 0f)
        val updated = defaultFraming.withDetectedFaces(host, guest)
        assertEquals(defaultFraming.hostCrop.copy(centerX = 0.31f, centerY = 0.4f), updated.hostCrop)
        assertEquals(defaultFraming.guestCrop.copy(centerX = 0.63f, centerY = 0.52f), updated.guestCrop)
        assertEquals(defaultFraming.wideCrop, updated.wideCrop)
    }

    @Test
    fun autoFrameLeavesUndetectedSpeakersUnchanged() {
        assertEquals(defaultFraming, defaultFraming.withDetectedFaces(null, null))
        val guest = DetectedFace(0.65f, 0.5f, 0.1f, 0.2f, 0f)
        assertEquals(defaultFraming.hostCrop, defaultFraming.withDetectedFaces(null, guest).hostCrop)
    }

    @Test
    fun framingEditsAreClampedAndInvalidValuesAreSafe() {
        assertEquals(CropRect(0f, 1f, MAX_FRAMING_ZOOM), CropRect(-1f, 2f, 3f).editableCrop())
        assertEquals(CropRect(0.5f, 0.5f, 1.8f), CropRect(Float.NaN, Float.POSITIVE_INFINITY, Float.NaN).editableCrop())
        assertEquals(MIN_FRAMING_ZOOM, CropRect(0.5f, 0.5f, 1f).editableCrop().zoom, 0f)
    }

    @Test
    fun overlappingGuidesSelectClosestCenterAndMissesAreIgnored() {
        val framing = FramingConfig(hostCrop = CropRect(0.4f, 0.5f, 1.8f), guestCrop = CropRect(0.6f, 0.5f, 1.8f))
        assertEquals(ShotType.HOST, framing.cropAt(0.46f, 0.5f))
        assertEquals(ShotType.GUEST, framing.cropAt(0.54f, 0.5f))
        assertNull(framing.cropAt(0.5f, 0.05f))
        assertNull(framing.cropAt(Float.NaN, 0.5f))
    }

    @Test
    fun timerFormatsMinutesAndSeconds() {
        assertEquals("00:00", formatElapsed(0))
        assertEquals("01:05", formatElapsed(65))
        assertEquals("60:00", formatElapsed(3600))
    }
}
