package com.gameagent.assistant.core.vision

import com.gameagent.assistant.core.config.AppConfig
import com.gameagent.assistant.core.config.AsrProvider
import com.gameagent.assistant.core.config.ModelEndpointConfig
import com.gameagent.assistant.core.config.ValidatedConfig
import com.gameagent.assistant.core.network.GroundingBox
import com.gameagent.assistant.core.network.GroundingOnlyResult
import com.gameagent.assistant.core.network.VlmActionDecision
import com.gameagent.assistant.core.utg.PixelBuffer
import com.gameagent.assistant.service.accessibility.ViewportRect
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class ZoomCropGrounderTest {

    @Test
    fun shouldTrigger_respectsConfidenceThresholdGameNoChangeAndSingleStepCap() {
        val highConfTap = VlmActionDecision(action = "tap", box = listOf(100, 100, 200, 200), confidence = 0.90f)
        val lowConfTap = VlmActionDecision(action = "tap", box = listOf(100, 100, 200, 200), confidence = 0.70f)
        val swipe = VlmActionDecision(action = "swipe", box = listOf(100, 100, 200, 200), endBox = listOf(300, 300, 400, 400), confidence = 0.50f)

        assertFalse(ZoomCropGrounder.shouldTrigger(highConfTap, alreadyZoomedThisStep = false, previousPureVisionTapNoChange = false))
        assertTrue(ZoomCropGrounder.shouldTrigger(lowConfTap, alreadyZoomedThisStep = false, previousPureVisionTapNoChange = false))
        assertTrue(ZoomCropGrounder.shouldTrigger(highConfTap, alreadyZoomedThisStep = false, previousPureVisionTapNoChange = true))
        assertFalse(ZoomCropGrounder.shouldTrigger(lowConfTap, alreadyZoomedThisStep = true, previousPureVisionTapNoChange = true))
        assertFalse(ZoomCropGrounder.shouldTrigger(swipe, alreadyZoomedThisStep = false, previousPureVisionTapNoChange = true))
    }

    @Test
    fun computeCropWindow_clampsCenterFourCornersEdgesAndSmallScreensWithoutOutOfBounds() {
        val landscapeW = 2400
        val landscapeH = 1080
        val boxes = listOf(
            GroundingBox(480, 480, 520, 520), // Center
            GroundingBox(0, 0, 20, 20),       // Top-Left corner
            GroundingBox(980, 0, 1000, 20),   // Top-Right corner
            GroundingBox(0, 980, 20, 1000),   // Bottom-Left corner
            GroundingBox(980, 980, 1000, 1000), // Bottom-Right corner
            GroundingBox(500, 0, 520, 10),    // Top edge
            GroundingBox(500, 990, 520, 1000),// Bottom edge
            GroundingBox(0, 500, 10, 520),    // Left edge
            GroundingBox(990, 500, 1000, 520) // Right edge
        )

        boxes.forEach { box ->
            val w = ZoomCropGrounder.computeCropWindow(landscapeW, landscapeH, box)
            assertEquals(300, w.width)
            assertEquals(300, w.height)
            assertTrue(w.left in 0..(landscapeW - 300))
            assertTrue(w.top in 0..(landscapeH - 300))
        }

        // Small screen adaptive clamping (< 300px)
        val tiny = ZoomCropGrounder.computeCropWindow(200, 180, GroundingBox(900, 900, 1000, 1000))
        assertEquals(0, tiny.left)
        assertEquals(0, tiny.top)
        assertEquals(200, tiny.width)
        assertEquals(180, tiny.height)
    }

    @Test
    fun mapLocalToFullScreen_isAccurateInBothPortraitAndLandscapeAndPureKotlinGridWorks() {
        // Landscape 2400x1080: tiny close icon at physical (2350, 30)
        val landscapeWindow = ZoomCropGrounder.computeCropWindow(
            rawWidth = 2400,
            rawHeight = 1080,
            coarseBox = GroundingBox(940, 10, 990, 60)
        )
        assertEquals(2100, landscapeWindow.left)
        assertEquals(0, landscapeWindow.top)

        // Expected local coordinates inside [2100..2400] x [0..300]:
        // x = (2350 - 2100) / 300 * 1000 = 833, y = 30 / 300 * 1000 = 100
        val mappedLandscape = ZoomCropGrounder.mapLocalToFullScreen(
            window = landscapeWindow,
            localBox = GroundingBox(823, 90, 843, 110)
        )
        assertTrue(abs(mappedLandscape.rawCenterX - 2350f) <= 1.0f)
        assertTrue(abs(mappedLandscape.rawCenterY - 30f) <= 1.0f)
        val ptLandscape = mappedLandscape.toViewportNormalizedPoint(ViewportRect(0, 0, 2400, 1080))
        assertEquals(979, ptLandscape.x)
        assertEquals(28, ptLandscape.y)

        // Portrait 1080x2400: tiny icon at physical (540, 2320)
        val portraitWindow = ZoomCropGrounder.computeCropWindow(
            rawWidth = 1080,
            rawHeight = 2400,
            coarseBox = GroundingBox(470, 950, 530, 990)
        )
        assertEquals(390, portraitWindow.left)
        assertEquals(2100, portraitWindow.top)
        // x = (540 - 390) / 300 * 1000 = 500, y = (2320 - 2100) / 300 * 1000 = 733
        val mappedPortrait = ZoomCropGrounder.mapLocalToFullScreen(
            window = portraitWindow,
            localBox = GroundingBox(490, 723, 510, 743)
        )
        assertTrue(abs(mappedPortrait.rawCenterX - 540f) <= 1.0f)
        assertTrue(abs(mappedPortrait.rawCenterY - 2320f) <= 1.0f)
        val ptPortrait = mappedPortrait.toViewportNormalizedPoint(ViewportRect(0, 0, 1080, 2400))
        assertEquals(500, ptPortrait.x)
        assertEquals(967, ptPortrait.y)

        // Pure-Kotlin PixelBuffer crop + upscale to 600x600 + 10x10 grid without Android Bitmap mock
        val rawBuffer = PixelBuffer(
            width = 2400,
            height = 1080,
            argbPixels = IntArray(2400 * 1080) { 0xFF102030.toInt() }
        )
        val zoomedBuffer = ZoomCropGrounder.cropAndRenderGrid(rawBuffer, landscapeWindow)
        assertEquals(600, zoomedBuffer.width)
        assertEquals(600, zoomedBuffer.height)
        // Verify grid line pixel at x = 60 (div 1 of 10) is brighter than non-grid pixel at (15, 15)
        val bgPixel = zoomedBuffer.argbPixels[15 * 600 + 15]
        val gridPixel = zoomedBuffer.argbPixels[15 * 600 + 60]
        assertTrue((gridPixel and 0xFF) > (bgPixel and 0xFF))
    }

    @Test
    fun refineTap_usesRawResolutionRoutesPrimaryVisionAndFallsBackToManualPinWhenLowConfidence() = runTest {
        val mainEp = ModelEndpointConfig("https://main.local/v1", "k-main", "qwen-vl-max", supportsVision = true)
        val singleModelCfg = ValidatedConfig(
            mainModel = mainEp,
            effectiveGroundingModel = mainEp,
            asrProvider = AsrProvider.SHERPA_ONNX,
            dashscopeWsEndpoint = AppConfig.DEFAULT_DASHSCOPE_WS_ENDPOINT,
            dashscopeApiKey = "",
            dashscopeModel = AppConfig.DEFAULT_DASHSCOPE_MODEL,
            enableAec = false,
            sherpaDownloadUrl = "",
            visionModelEnabled = false
        )

        val seenWindows = mutableListOf<ZoomCropWindow>()
        val usedEndpoints = mutableListOf<ModelEndpointConfig>()

        val refinedOutcome = ZoomCropGrounder.refineTap(
            config = singleModelCfg,
            rawWidth = 2400,
            rawHeight = 1080,
            coarseDecision = VlmActionDecision(
                thought = "点右上角关闭叉号",
                action = "tap",
                box = listOf(930, 20, 990, 80),
                confidence = 0.62f
            ),
            alreadyZoomedThisStep = false,
            previousPureVisionTapNoChange = false,
            encodeZoomCropJpeg = { window ->
                seenWindows += window
                "ZOOM_B64"
            },
            locateZoomCropTarget = { cfg, _, _ ->
                usedEndpoints += cfg.primaryVisionEndpoint()
                GroundingOnlyResult(box = listOf(480, 480, 520, 520), confidence = 0.94f, thought = "命中叉号")
            }
        )

        assertTrue(refinedOutcome is ZoomCropOutcome.Refined)
        assertEquals(2400, seenWindows.single().rawWidth)
        assertEquals(1080, seenWindows.single().rawHeight)
        assertEquals(mainEp, usedEndpoints.single())

        // Refined confidence < 0.45f -> immediate FallbackToManualPin
        val lowRefined = ZoomCropGrounder.refineTap(
            config = singleModelCfg,
            rawWidth = 2400,
            rawHeight = 1080,
            coarseDecision = VlmActionDecision(
                thought = "点极小按钮",
                action = "tap",
                box = listOf(480, 480, 520, 520),
                confidence = 0.60f
            ),
            alreadyZoomedThisStep = false,
            previousPureVisionTapNoChange = false,
            encodeZoomCropJpeg = { "ZOOM_B64" },
            locateZoomCropTarget = { _, _, _ ->
                GroundingOnlyResult(box = listOf(480, 480, 520, 520), confidence = 0.35f, thought = "依然模糊")
            }
        )
        assertTrue(lowRefined is ZoomCropOutcome.FallbackToManualPin)
    }
}
