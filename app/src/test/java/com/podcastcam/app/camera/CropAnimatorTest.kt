package com.podcastcam.app.camera

import com.podcastcam.app.model.CropRect
import com.podcastcam.app.model.FramingConfig
import com.podcastcam.app.model.NormalizedBounds
import com.podcastcam.app.model.TransitionMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CropAnimatorTest {
    private val framing = FramingConfig()

    @Test
    fun fullFrameAndInvalidInputStayInBounds() {
        val full = NormalizedBounds(0f, 0f, 1f, 1f)
        assertEquals(full, framing.wideCrop.toNormalizedBounds())
        assertEquals(full, CropRect(Float.NaN, Float.POSITIVE_INFINITY, -1f).toNormalizedBounds())
    }

    @Test
    fun edgeCropShiftsWhilePreservingZoom() {
        val bounds = CropRect(2f, -1f, 2f).toNormalizedBounds()
        assertEquals(NormalizedBounds(0.5f, 0f, 1f, 0.5f), bounds)
    }

    @Test
    fun smoothTransitionUsesFrameTimeAndIgnoresOutOfOrderFrames() {
        val animator = CropAnimator()
        assertEquals(framing.wideCrop, animator.cropAt(0))
        animator.setTargetCrop(framing.hostCrop)
        val intermediate = animator.cropAt(100_000_000)
        assertTrue(intermediate.zoom > framing.wideCrop.zoom && intermediate.zoom < framing.hostCrop.zoom)
        assertEquals(intermediate, animator.cropAt(50_000_000))
        val settled = animator.cropAt(450_000_000)
        assertEquals(framing.hostCrop.zoom, settled.zoom, 0.01f)
        assertEquals(framing.hostCrop.centerX, settled.centerX, 0.003f)
    }

    @Test
    fun cutSnapsOnModeChangeAndNewTargets() {
        val animator = CropAnimator()
        animator.setTargetCrop(framing.hostCrop)
        animator.setTransitionMode(TransitionMode.CUT)
        assertEquals(framing.hostCrop, animator.cropAt(0))
        animator.setTargetCrop(framing.guestCrop)
        assertEquals(framing.guestCrop, animator.cropAt(1))
    }
}
