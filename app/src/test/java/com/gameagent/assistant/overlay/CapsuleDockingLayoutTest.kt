package com.gameagent.assistant.overlay

import com.gameagent.assistant.service.accessibility.NormalizedBox
import com.gameagent.assistant.service.accessibility.NormalizedPoint
import com.gameagent.assistant.service.accessibility.ViewportMapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CapsuleDockingLayoutTest {

    @Test
    fun `portrait default position docks at right side upper-mid safe area within insets`() {
        val insets = ScreenInsets(top = 96, bottom = 120, left = 0, right = 0)
        val pos = CapsuleDockingLayout.defaultPosition(
            screenWidth = 1080,
            screenHeight = 2400,
            viewWidth = 360,
            viewHeight = 110,
            insets = insets
        )

        assertEquals(DockEdge.RIGHT, pos.edge)
        assertEquals(1080 - CapsuleDockingLayout.DEFAULT_MARGIN_PX - 360, pos.x)
        assertTrue(pos.y >= insets.top + CapsuleDockingLayout.DEFAULT_MARGIN_PX)
        assertTrue(pos.y + 110 <= 2400 - insets.bottom - CapsuleDockingLayout.DEFAULT_MARGIN_PX)
        assertFalse(CapsuleDockingLayout.isInLandscapeGameControlZone(pos.x, pos.y, 360, 110, 1080, 2400))
    }

    @Test
    fun `portrait drag snaps to left or right edge depending on drop position`() {
        val insets = ScreenInsets(top = 80, bottom = 96, left = 0, right = 0)

        val leftSnap = CapsuleDockingLayout.snapToNearestSafeEdge(
            currentX = 180,
            currentY = 640,
            screenWidth = 1080,
            screenHeight = 2400,
            viewWidth = 340,
            viewHeight = 100,
            insets = insets
        )
        assertEquals(DockEdge.LEFT, leftSnap.edge)
        assertEquals(CapsuleDockingLayout.DEFAULT_MARGIN_PX, leftSnap.x)
        assertEquals(640, leftSnap.y)

        val rightSnap = CapsuleDockingLayout.snapToNearestSafeEdge(
            currentX = 620,
            currentY = 920,
            screenWidth = 1080,
            screenHeight = 2400,
            viewWidth = 340,
            viewHeight = 100,
            insets = insets
        )
        assertEquals(DockEdge.RIGHT, rightSnap.edge)
        assertEquals(1080 - CapsuleDockingLayout.DEFAULT_MARGIN_PX - 340, rightSnap.x)
        assertEquals(920, rightSnap.y)
    }

    @Test
    fun `landscape default position docks at top safe area with zero intersection against joystick and skill zones`() {
        val insets = ScreenInsets(top = 48, bottom = 36, left = 84, right = 48)
        val viewW = 360
        val viewH = 110
        val screenW = 2400
        val screenH = 1080

        val pos = CapsuleDockingLayout.defaultPosition(
            screenWidth = screenW,
            screenHeight = screenH,
            viewWidth = viewW,
            viewHeight = viewH,
            insets = insets
        )

        assertEquals(DockEdge.TOP, pos.edge)
        assertEquals(insets.top + CapsuleDockingLayout.DEFAULT_MARGIN_PX, pos.y)
        assertTrue(pos.x >= insets.left + CapsuleDockingLayout.DEFAULT_MARGIN_PX)
        assertTrue(pos.x + viewW <= screenW - insets.right - CapsuleDockingLayout.DEFAULT_MARGIN_PX)
        assertFalse(CapsuleDockingLayout.isInLandscapeGameControlZone(pos.x, pos.y, viewW, viewH, screenW, screenH))

        val capsuleRect = ScreenRect(
            left = pos.x.toFloat(),
            top = pos.y.toFloat(),
            right = (pos.x + viewW).toFloat(),
            bottom = (pos.y + viewH).toFloat()
        )
        val leftZone = CapsuleDockingLayout.landscapeLeftControlZone(screenW, screenH)
        val rightZone = CapsuleDockingLayout.landscapeRightControlZone(screenW, screenH)
        assertFalse(capsuleRect.left < leftZone.right && capsuleRect.bottom > leftZone.top)
        assertFalse(capsuleRect.right > rightZone.left && capsuleRect.bottom > rightZone.top)
    }

    @Test
    fun `landscape drag dropped inside left joystick or right skill zone rebounds safely with zero intersection`() {
        val insets = ScreenInsets(top = 40, bottom = 24, left = 64, right = 24)
        val screenW = 2400
        val screenH = 1080
        val viewW = 360
        val viewH = 120

        // Drop right on bottom-left virtual joystick
        assertTrue(CapsuleDockingLayout.isInLandscapeGameControlZone(140, 760, viewW, viewH, screenW, screenH))
        val leftRebound = CapsuleDockingLayout.snapToNearestSafeEdge(
            currentX = 140,
            currentY = 760,
            screenWidth = screenW,
            screenHeight = screenH,
            viewWidth = viewW,
            viewHeight = viewH,
            insets = insets
        )
        assertFalse(
            CapsuleDockingLayout.isInLandscapeGameControlZone(
                leftRebound.x,
                leftRebound.y,
                viewW,
                viewH,
                screenW,
                screenH
            )
        )
        assertTrue(leftRebound.x >= insets.left + CapsuleDockingLayout.DEFAULT_MARGIN_PX)
        assertTrue(leftRebound.y >= insets.top + CapsuleDockingLayout.DEFAULT_MARGIN_PX)

        // Drop right on bottom-right skill pad
        assertTrue(CapsuleDockingLayout.isInLandscapeGameControlZone(1920, 820, viewW, viewH, screenW, screenH))
        val rightRebound = CapsuleDockingLayout.snapToNearestSafeEdge(
            currentX = 1920,
            currentY = 820,
            screenWidth = screenW,
            screenHeight = screenH,
            viewWidth = viewW,
            viewHeight = viewH,
            insets = insets
        )
        assertFalse(
            CapsuleDockingLayout.isInLandscapeGameControlZone(
                rightRebound.x,
                rightRebound.y,
                viewW,
                viewH,
                screenW,
                screenH
            )
        )
        assertTrue(rightRebound.x + viewW <= screenW - insets.right - CapsuleDockingLayout.DEFAULT_MARGIN_PX)
        assertTrue(rightRebound.y >= insets.top + CapsuleDockingLayout.DEFAULT_MARGIN_PX)

        // Tall view that cannot fit above 0.45*H on left/right must rebound to TOP safe middle band
        val tallRebound = CapsuleDockingLayout.snapToNearestSafeEdge(
            currentX = 100,
            currentY = 500,
            screenWidth = screenW,
            screenHeight = screenH,
            viewWidth = 360,
            viewHeight = 520,
            insets = insets
        )
        assertEquals(DockEdge.TOP, tallRebound.edge)
        assertFalse(
            CapsuleDockingLayout.isInLandscapeGameControlZone(
                tallRebound.x,
                tallRebound.y,
                360,
                520,
                screenW,
                screenH
            )
        )
    }

    @Test
    fun `rotation between portrait and landscape recomputes capsule to top safe zone and clamps expanded panel`() {
        val portraitInsets = ScreenInsets(top = 84, bottom = 108, left = 0, right = 0)
        val landscapeInsets = ScreenInsets(top = 36, bottom = 24, left = 84, right = 48)

        // Collapsed capsule: portrait -> landscape moves to top safe zone avoiding controls
        val landscapeCapsule = CapsuleDockingLayout.recomputeOnScreenChange(
            prevX = 696,
            prevY = 528,
            prevWidth = 1080,
            prevHeight = 2400,
            newWidth = 2400,
            newHeight = 1080,
            viewWidth = 360,
            viewHeight = 110,
            insets = landscapeInsets,
            isCollapsed = true
        )
        assertEquals(DockEdge.TOP, landscapeCapsule.edge)
        assertFalse(
            CapsuleDockingLayout.isInLandscapeGameControlZone(
                landscapeCapsule.x,
                landscapeCapsule.y,
                360,
                110,
                2400,
                1080
            )
        )

        // Landscape -> portrait moves back to portrait side safe area
        val portraitCapsule = CapsuleDockingLayout.recomputeOnScreenChange(
            prevX = landscapeCapsule.x,
            prevY = landscapeCapsule.y,
            prevWidth = 2400,
            prevHeight = 1080,
            newWidth = 1080,
            newHeight = 2400,
            viewWidth = 360,
            viewHeight = 110,
            insets = portraitInsets,
            isCollapsed = true
        )
        assertEquals(DockEdge.RIGHT, portraitCapsule.edge)
        assertTrue(portraitCapsule.x + 360 <= 1080 - CapsuleDockingLayout.DEFAULT_MARGIN_PX)
        assertTrue(portraitCapsule.y >= portraitInsets.top + CapsuleDockingLayout.DEFAULT_MARGIN_PX)

        // Expanded card (640x760): rotation from portrait (at y=1400) to landscape (height=1080) must clamp strictly
        val expandedLandscape = CapsuleDockingLayout.recomputeOnScreenChange(
            prevX = 360,
            prevY = 1400,
            prevWidth = 1080,
            prevHeight = 2400,
            newWidth = 2400,
            newHeight = 1080,
            viewWidth = 640,
            viewHeight = 760,
            insets = landscapeInsets,
            isCollapsed = false
        )
        assertTrue(expandedLandscape.x >= landscapeInsets.left + CapsuleDockingLayout.DEFAULT_MARGIN_PX)
        assertTrue(expandedLandscape.x + 640 <= 2400 - landscapeInsets.right - CapsuleDockingLayout.DEFAULT_MARGIN_PX)
        assertTrue(expandedLandscape.y >= landscapeInsets.top + CapsuleDockingLayout.DEFAULT_MARGIN_PX)
        assertTrue(expandedLandscape.y + 760 <= 1080 - landscapeInsets.bottom - CapsuleDockingLayout.DEFAULT_MARGIN_PX)

        // Expanded card rotating back to portrait clamps inside portrait bounds
        val expandedPortrait = CapsuleDockingLayout.recomputeOnScreenChange(
            prevX = 1600,
            prevY = 200,
            prevWidth = 2400,
            prevHeight = 1080,
            newWidth = 1080,
            newHeight = 2400,
            viewWidth = 640,
            viewHeight = 760,
            insets = portraitInsets,
            isCollapsed = false
        )
        assertTrue(expandedPortrait.x >= portraitInsets.left + CapsuleDockingLayout.DEFAULT_MARGIN_PX)
        assertTrue(expandedPortrait.x + 640 <= 1080 - portraitInsets.right - CapsuleDockingLayout.DEFAULT_MARGIN_PX)
        assertTrue(expandedPortrait.y >= portraitInsets.top + CapsuleDockingLayout.DEFAULT_MARGIN_PX)
        assertTrue(expandedPortrait.y + 760 <= 2400 - portraitInsets.bottom - CapsuleDockingLayout.DEFAULT_MARGIN_PX)
    }

    @Test
    fun `viewport mapper bidirectional normalized coordinate roundtrip stays exact across portrait and landscape rotations`() {
        // Portrait 1080x2400 with top camera cutout = 96px
        val portraitViewport = ViewportMapper.fromScreenMetrics(
            screenWidth = 1080,
            screenHeight = 2400,
            safeTop = 96
        )
        assertEquals(0, portraitViewport.left)
        assertEquals(96, portraitViewport.top)
        assertEquals(1080, portraitViewport.width)
        assertEquals(2304, portraitViewport.height)

        val portraitPt = NormalizedPoint(250, 500)
        val (pPxX, pPxY) = ViewportMapper.toScreenPx(portraitPt, portraitViewport)
        assertEquals(270f, pPxX, 0.01f)
        assertEquals(96f + 1152f, pPxY, 0.01f)
        assertEquals(portraitPt, ViewportMapper.toNormalized(pPxX, pPxY, portraitViewport))

        // Rotated 90 deg landscape 2400x1080 with left camera cutout = 96px
        val landscapeViewport = ViewportMapper.fromScreenMetrics(
            screenWidth = 2400,
            screenHeight = 1080,
            safeLeft = 96
        )
        assertEquals(96, landscapeViewport.left)
        assertEquals(0, landscapeViewport.top)
        assertEquals(2304, landscapeViewport.width)
        assertEquals(1080, landscapeViewport.height)

        val landscapePt = NormalizedPoint(500, 750)
        val (lPxX, lPxY) = ViewportMapper.toScreenPx(landscapePt, landscapeViewport)
        assertEquals(96f + 1152f, lPxX, 0.01f)
        assertEquals(810f, lPxY, 0.01f)
        assertEquals(landscapePt, ViewportMapper.toNormalized(lPxX, lPxY, landscapeViewport))

        val rect = ViewportMapper.boxToScreenRect(NormalizedBox(100, 200, 900, 800), landscapeViewport)
        assertEquals(96f + 230.4f, rect[0], 0.1f)
        assertEquals(216f, rect[1], 0.1f)
        assertEquals(96f + 2073.6f, rect[2], 0.1f)
        assertEquals(864f, rect[3], 0.1f)
    }

    @Test
    fun `canvas overlay transient tap ripple and swipe arrow durations match 500ms contract`() {
        assertEquals(500L, CanvasOverlayView.EFFECT_DURATION_MS)
        assertEquals(500L, CanvasOverlayView.TAP_RIPPLE_DURATION_MS)
        assertEquals(500L, CanvasOverlayView.SWIPE_ARROW_DURATION_MS)
    }
}
