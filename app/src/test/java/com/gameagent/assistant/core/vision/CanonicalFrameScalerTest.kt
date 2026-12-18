package com.gameagent.assistant.core.vision

import com.gameagent.assistant.service.accessibility.NormalizedBox
import com.gameagent.assistant.service.accessibility.NormalizedPoint
import com.gameagent.assistant.service.accessibility.ViewportMapper
import com.gameagent.assistant.service.accessibility.ViewportRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CanonicalFrameScalerTest {

    @Test
    fun `portrait 1080x2400 scales short edge to 720x1600 with exact reversible ratios`() {
        val (targetW, targetH) = CanonicalFrameScaler.computeTargetDimensions(1080, 2400)
        assertEquals(720, targetW)
        assertEquals(1600, targetH)

        val transform = CanonicalFrameScaler.computeTransform(1080, 2400)
        assertEquals(1.5f, transform.scaleX, 1e-5f)
        assertEquals(1.5f, transform.scaleY, 1e-5f)

        val (rawX, rawY) = transform.canonicalToRaw(360f, 800f)
        assertEquals(540f, rawX, 0.01f)
        assertEquals(1200f, rawY, 0.01f)

        val (roundTripCX, roundTripCY) = transform.rawToCanonical(rawX, rawY)
        assertEquals(360f, roundTripCX, 0.01f)
        assertEquals(800f, roundTripCY, 0.01f)
    }

    @Test
    fun `landscape 1600x900 scales short edge to 1280x720 with exact reversible ratios`() {
        val (targetW, targetH) = CanonicalFrameScaler.computeTargetDimensions(1600, 900)
        assertEquals(1280, targetW)
        assertEquals(720, targetH)

        val transform = CanonicalFrameScaler.computeTransform(1600, 900)
        assertEquals(1.25f, transform.scaleX, 1e-5f)
        assertEquals(1.25f, transform.scaleY, 1e-5f)

        val (rawX, rawY) = transform.canonicalToRaw(640f, 360f)
        assertEquals(800f, rawX, 0.01f)
        assertEquals(450f, rawY, 0.01f)

        val (backCX, backCY) = transform.rawToCanonical(1200f, 600f)
        assertEquals(960f, backCX, 0.01f)
        assertEquals(480f, backCY, 0.01f)
    }

    @Test
    fun `frames with short edge at or below 720p preserve original dimensions without upscaling`() {
        val (w1, h1) = CanonicalFrameScaler.computeTargetDimensions(540, 960)
        assertEquals(540, w1)
        assertEquals(960, h1)

        val (w2, h2) = CanonicalFrameScaler.computeTargetDimensions(720, 1280)
        assertEquals(720, w2)
        assertEquals(1280, h2)

        val transform = CanonicalFrameScaler.computeTransform(540, 960)
        assertEquals(1.0f, transform.scaleX, 1e-6f)
        assertEquals(1.0f, transform.scaleY, 1e-6f)

        val (rawX, rawY) = transform.canonicalToRaw(270f, 480f)
        assertEquals(270f, rawX, 0.01f)
        assertEquals(480f, rawY, 0.01f)
    }

    @Test
    fun `canonicalToRaw and rawToCanonical clamp out-of-bounds coordinates safely`() {
        val transform = CanonicalFrameScaler.computeTransform(1080, 2400)

        val (minRawX, minRawY) = transform.canonicalToRaw(-50f, -10f)
        assertEquals(0f, minRawX, 0.001f)
        assertEquals(0f, minRawY, 0.001f)

        val (maxRawX, maxRawY) = transform.canonicalToRaw(9999f, 9999f)
        assertEquals(1079f, maxRawX, 0.001f)
        assertEquals(2399f, maxRawY, 0.001f)

        val (minCanX, minCanY) = transform.rawToCanonical(-100f, -20f)
        assertEquals(0f, minCanX, 0.001f)
        assertEquals(0f, minCanY, 0.001f)

        val (maxCanX, maxCanY) = transform.rawToCanonical(5000f, 5000f)
        assertEquals(719f, maxCanX, 0.001f)
        assertEquals(1599f, maxCanY, 0.001f)
    }

    @Test
    fun `normalized box and viewport mapping stay consistent through 720p canonical transform`() {
        val transform = CanonicalFrameScaler.computeTransform(1080, 2400)
        val box = NormalizedBox(x1 = 250, y1 = 500, x2 = 750, y2 = 750, label = "确认")

        val rect = transform.normalizedBoxToCanonicalRect(box)
        assertEquals(180f, rect[0], 0.01f)
        assertEquals(800f, rect[1], 0.01f)
        assertEquals(540f, rect[2], 0.01f)
        assertEquals(1200f, rect[3], 0.01f)

        val restored = transform.canonicalBoxToNormalized(rect[0], rect[1], rect[2], rect[3], "确认")
        assertEquals(box, restored)

        // Verify clicking through ViewportMapper lands on the exact raw physical pixel.
        val (canonicalCX, canonicalCY) = transform.normalizedPointToCanonical(NormalizedPoint(500, 625))
        val viewport = ViewportRect(left = 0, top = 0, width = 1080, height = 2400)
        val normPt = transform.canonicalToViewportNormalized(canonicalCX, canonicalCY, viewport)
        val (tapPxX, tapPxY) = ViewportMapper.toScreenPx(normPt, viewport)
        assertEquals(540f, tapPxX, 2f)
        assertEquals(1500f, tapPxY, 2f)
        assertTrue(normPt.x in 0..1000 && normPt.y in 0..1000)
    }
}
