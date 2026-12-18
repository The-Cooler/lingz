package com.gameagent.assistant.service.accessibility

import org.junit.Assert.assertEquals
import org.junit.Test

class ViewportMapperTest {

    @Test
    fun `maps normalized point to screen pixels with safe area offset`() {
        val viewport = ViewportRect(left = 80, top = 40, width = 2000, height = 1000)
        val (px, py) = ViewportMapper.toScreenPx(NormalizedPoint(500, 250), viewport)
        assertEquals(1080f, px, 0.01f)
        assertEquals(290f, py, 0.01f)
    }

    @Test
    fun `maps raw touch back to normalized coordinates`() {
        val viewport = ViewportRect(left = 80, top = 40, width = 2000, height = 1000)
        val norm = ViewportMapper.toNormalized(1080f, 290f, viewport)
        assertEquals(NormalizedPoint(500, 250), norm)
    }

    @Test
    fun `clamps out-of-bounds raw touch to normalized range`() {
        val viewport = ViewportRect(left = 100, top = 100, width = 1000, height = 1000)
        val topLeft = ViewportMapper.toNormalized(0f, 0f, viewport)
        val bottomRight = ViewportMapper.toNormalized(2500f, 2500f, viewport)
        assertEquals(NormalizedPoint(0, 0), topLeft)
        assertEquals(NormalizedPoint(1000, 1000), bottomRight)
    }
}
