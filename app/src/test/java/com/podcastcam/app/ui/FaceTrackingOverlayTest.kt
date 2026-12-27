package com.podcastcam.app.ui

import com.podcastcam.app.director.DetectedFace
import com.podcastcam.app.model.FramingConfig
import com.podcastcam.app.model.NormalizedBounds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class FaceTrackingOverlayTest {
    @Test
    fun wideAndZoomedCirclesUseTheActualCropAndPixelAspectRatio() {
        val face = DetectedFace(0.25f, 0.375f, 0.1f, 0.2f, 0f)
        val wide = face.toPreviewCircle(NormalizedBounds(0f, 0f, 1f, 1f), 1600f, 900f)!!
        assertEquals(400f, wide.x, 0.001f)
        assertEquals(337.5f, wide.y, 0.001f)
        assertEquals(120.416f, wide.radius, 0.001f)

        val zoom = face.toPreviewCircle(NormalizedBounds(0.0625f, 0.125f, 0.5625f, 0.625f), 1600f, 900f)!!
        assertEquals(600f, zoom.x, 0.001f)
        assertEquals(450f, zoom.y, 0.001f)
        assertEquals(wide.radius * 2f, zoom.radius, 0.001f)
    }

    @Test
    fun oppositeFaceDisappearsAtHighZoomButPartialCircleStillDraws() {
        val crop = FramingConfig().guestCrop.copy(zoom = 2.5f).toNormalizedBounds()
        val host = DetectedFace(0.28f, 0.45f, 0.08f, 0.15f, 0.2f)
        assertNull(host.toPreviewCircle(crop, 1280f, 720f))
        val edge = host.copy(centerX = crop.left - 0.02f).toPreviewCircle(crop, 1280f, 720f)!!
        assertEquals(-64f, edge.x, 0.001f)

        val guest = host.copy(centerX = 0.72f)
        assertNotNull(guest.toPreviewCircle(crop, 1280f, 720f))
        assertNull(guest.toPreviewCircle(crop, 0f, 720f))
        assertNull(guest.copy(centerX = Float.NaN).toPreviewCircle(crop, 1280f, 720f))
        assertNull(guest.toPreviewCircle(NormalizedBounds(0.5f, 0f, 0.5f, 1f), 1280f, 720f))
    }

    @Test
    fun bannerCoversEachSpeakingStateAndIgnoresHeldEvidenceForMissingFaces() {
        assertEquals(SpeakerBanner.NONE, speakerBanner(false, false, true, true))
        assertEquals(SpeakerBanner.SILENT, speakerBanner(true, true, false, false))
        assertEquals(SpeakerBanner.SILENT, speakerBanner(false, true, true, false))
        assertEquals(SpeakerBanner.LEFT, speakerBanner(true, true, true, false))
        assertEquals(SpeakerBanner.RIGHT, speakerBanner(false, true, true, true))
        assertEquals(SpeakerBanner.BOTH, speakerBanner(true, true, true, true))
    }
}
