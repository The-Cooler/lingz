package com.gameagent.assistant.core.vision

import com.gameagent.assistant.core.network.GroundingBox
import com.gameagent.assistant.core.pipeline.ColorFilterSpec
import com.gameagent.assistant.core.pipeline.ColorRangeSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.roundToInt

class VisionMatchAlgorithmsTest {

    private fun makeCanvas(width: Int, height: Int, fill: (x: Int, y: Int) -> Int): RgbImage {
        val pixels = IntArray(width * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                pixels[y * width + x] = fill(x, y)
            }
        }
        return RgbImage(width, height, pixels)
    }

    private fun stampSprite(
        canvas: RgbImage,
        sprite: RgbImage,
        dstX: Int,
        dstY: Int,
        skipPureGreen: Boolean = true,
        brightnessOffset: Int = 0
    ) {
        for (sy in 0 until sprite.height) {
            val cy = dstY + sy
            if (cy !in 0 until canvas.height) continue
            for (sx in 0 until sprite.width) {
                val cx = dstX + sx
                if (cx !in 0 until canvas.width) continue
                val px = sprite.pixel(sx, sy)
                if (skipPureGreen && VisionMatchAlgorithms.isPureGreen(px)) continue
                val r = (RgbImage.red(px) + brightnessOffset).coerceIn(0, 255)
                val g = (RgbImage.green(px) + brightnessOffset).coerceIn(0, 255)
                val b = (RgbImage.blue(px) + brightnessOffset).coerceIn(0, 255)
                canvas.pixels[cy * canvas.width + cx] = RgbImage.argb(r, g, b)
            }
        }
    }

    private fun makeRichIcon(size: Int, greenBg: Boolean = false): RgbImage {
        val green = RgbImage.argb(0, 255, 0)
        return makeCanvas(size, size) { x, y ->
            val dx = x - size / 2
            val dy = y - size / 2
            val insideDiamond = abs(dx) + abs(dy) <= (size * 0.42)
            if (!insideDiamond) {
                if (greenBg) green else RgbImage.argb(20, 20, 30)
            } else {
                when {
                    x in (size / 4)..(size / 2) && y in (size / 4)..(size / 2) -> RgbImage.argb(240, 190, 40)
                    ((x / 4) + (y / 4)) % 2 == 0 -> RgbImage.argb(220, 70, 50)
                    else -> RgbImage.argb(50, 140, 230)
                }
            }
        }
    }

    @Test
    fun templateMatch_withGreenMask_ignoresDynamicNoiseBackgroundAndFindsMultipleTargetsViaNms() {
        val icon = makeRichIcon(size = 32, greenBg = true)

        // High-frequency colorful noisy gradient scene (completely different from pure green)
        val scene = makeCanvas(240, 160) { x, y ->
            val r = ((x * 17 + y * 31) % 200) + 25
            val g = ((x * 29 + y * 13) % 180) + 20
            val b = ((x * 43 + y * 7) % 210) + 30
            RgbImage.argb(r, g, b)
        }
        stampSprite(scene, icon, dstX = 24, dstY = 30, skipPureGreen = true)
        stampSprite(scene, icon, dstX = 160, dstY = 92, skipPureGreen = true)

        // Without greenMask, dynamic background ruins correlation
        val withoutMask = VisionMatchAlgorithms.matchTemplateAll(
            frame = scene,
            template = icon,
            roi = GroundingBox(0, 0, 1000, 1000),
            threshold = 0.85,
            greenMask = false,
            normalizeTo720p = false
        )
        assertTrue("Without greenMask, noisy background should break high-threshold match", withoutMask.isEmpty())

        // With greenMask = true, both icons match cleanly and NMS keeps 2 distinct targets
        val withMask = VisionMatchAlgorithms.matchTemplateAll(
            frame = scene,
            template = icon,
            roi = GroundingBox(0, 0, 1000, 1000),
            threshold = 0.90,
            greenMask = true,
            normalizeTo720p = false
        )
        assertEquals(2, withMask.size)
        val xs = withMask.map { it.pixelRect.x }.sorted()
        val ys = withMask.map { it.pixelRect.y }.sorted()
        assertTrue(abs(xs[0] - 24) <= 1)
        assertTrue(abs(xs[1] - 160) <= 1)
        assertTrue(abs(ys[0] - 30) <= 1)
        assertTrue(abs(ys[1] - 92) <= 1)
    }

    @Test
    fun featureMatch_handlesScaleAndBrightnessShiftAndRejectsUnrelatedTexture() {
        // Textured 96x96 target with non-symmetric corners/checkerboard/bars
        val template = makeCanvas(96, 96) { x, y ->
            val v = when {
                x in 12..32 && y in 12..32 -> 210
                x in 52..80 && y in 16..42 && ((x + y) % 6 < 3) -> 195
                x in 16..48 && y in 52..82 && (x % 8 < 4) -> 180
                x in 54..84 && y in 56..84 && (y % 7 < 3) -> 205
                ((x * 3 + y * 5) % 19) < 5 -> 160
                else -> 35
            }
            RgbImage.argb(v, (v * 0.85).roundToInt(), (v * 0.65).roundToInt())
        }

        // Case A: 0.85x downscaled + +35 brightness shift
        val scaledDown = VisionMatchAlgorithms.resizeBilinear(
            template,
            (template.width * 0.85).roundToInt(),
            (template.height * 0.85).roundToInt()
        )
        val sceneDown = makeCanvas(280, 220) { x, y ->
            val base = 40 + ((x * 2 + y) % 15)
            RgbImage.argb(base, base, base)
        }
        stampSprite(sceneDown, scaledDown, dstX = 110, dstY = 65, skipPureGreen = false, brightnessOffset = 35)

        val hitsDown = VisionMatchAlgorithms.matchFeatureAll(
            frame = sceneDown,
            template = template,
            roi = GroundingBox(0, 0, 1000, 1000),
            ratio = 0.6f,
            minMatches = 6,
            normalizeTo720p = false
        )
        assertTrue("Expected 0.85x +35 brightness target to match", hitsDown.isNotEmpty())
        val boxDown = hitsDown.first().pixelRect
        assertTrue("Projected X=${boxDown.x} should be near 110", abs(boxDown.x - 110) <= 18)
        assertTrue("Projected Y=${boxDown.y} should be near 65", abs(boxDown.y - 65) <= 18)

        // Case B: 1.2x upscaled + +35 brightness shift
        val scaledUp = VisionMatchAlgorithms.resizeBilinear(
            template,
            (template.width * 1.2).roundToInt(),
            (template.height * 1.2).roundToInt()
        )
        val sceneUp = makeCanvas(300, 240) { x, y ->
            val base = 45 + ((x + y * 2) % 12)
            RgbImage.argb(base, base, base)
        }
        stampSprite(sceneUp, scaledUp, dstX = 90, dstY = 50, skipPureGreen = false, brightnessOffset = 35)

        val hitsUp = VisionMatchAlgorithms.matchFeatureAll(
            frame = sceneUp,
            template = template,
            roi = GroundingBox(0, 0, 1000, 1000),
            ratio = 0.6f,
            minMatches = 6,
            normalizeTo720p = false
        )
        assertTrue("Expected 1.2x +35 brightness target to match", hitsUp.isNotEmpty())
        val boxUp = hitsUp.first().pixelRect
        assertTrue("Projected X=${boxUp.x} should be near 90", abs(boxUp.x - 90) <= 20)
        assertTrue("Projected Y=${boxUp.y} should be near 50", abs(boxUp.y - 50) <= 20)

        // Case C: Completely different texture -> must reject
        val unrelated = makeCanvas(280, 220) { x, y ->
            val v = if ((x / 10) % 2 == 0) 200 else 20
            RgbImage.argb(v, 220 - v, (y * 3) % 255)
        }
        val falseHits = VisionMatchAlgorithms.matchFeatureAll(
            frame = unrelated,
            template = template,
            roi = GroundingBox(0, 0, 1000, 1000),
            ratio = 0.6f,
            minMatches = 8,
            normalizeTo720p = false
        )
        assertTrue("Unrelated texture must be rejected by Lowe ratio + RANSAC", falseHits.isEmpty())
    }

    @Test
    fun colorMatch_hsvAndRgb_distinguishesConnectedBlobsFromScatteredNoise() {
        val redPixel = RgbImage.argb(240, 20, 20)
        val bgPixel = RgbImage.argb(20, 30, 40)

        // Scene 1: Two solid red blobs (20x15 = 300px, 12x12 = 144px)
        val blobScene = makeCanvas(160, 120) { x, y ->
            val inBlob1 = x in 20 until 40 && y in 20 until 35
            val inBlob2 = x in 100 until 112 && y in 70 until 82
            if (inBlob1 || inBlob2) redPixel else bgPixel
        }
        val hsvRedRanges = listOf(
            ColorRangeSpec(lower = listOf(0, 150, 150), upper = listOf(10, 255, 255)),
            ColorRangeSpec(lower = listOf(170, 150, 150), upper = listOf(179, 255, 255))
        )

        val blobHits = VisionMatchAlgorithms.matchColorAll(
            frame = blobScene,
            roi = GroundingBox(0, 0, 1000, 1000),
            colorSpace = "HSV",
            ranges = hsvRedRanges,
            connected = true,
            minCount = 100,
            normalizeTo720p = false
        )
        assertEquals(2, blobHits.size)
        assertEquals(300, blobHits[0].matchCount)
        assertEquals(20, blobHits[0].pixelRect.x)
        assertEquals(144, blobHits[1].matchCount)
        assertEquals(100, blobHits[1].pixelRect.x)

        // Scene 2: Scattered isolated pixels totaling 200+ pixels, each component = 1px
        val noiseScene = makeCanvas(160, 120) { x, y ->
            if (x % 4 == 0 && y % 4 == 0) redPixel else bgPixel
        }
        val connectedRejected = VisionMatchAlgorithms.matchColorAll(
            frame = noiseScene,
            roi = GroundingBox(0, 0, 1000, 1000),
            colorSpace = "HSV",
            ranges = hsvRedRanges,
            connected = true,
            minCount = 50,
            normalizeTo720p = false
        )
        assertTrue("Scattered noise must fail connected=true component area >= 50", connectedRejected.isEmpty())

        // With connected = false, total pixel count across ROI >= 50 passes
        val disconnectedAccepted = VisionMatchAlgorithms.matchColorAll(
            frame = noiseScene,
            roi = GroundingBox(0, 0, 1000, 1000),
            colorSpace = "RGB",
            ranges = listOf(ColorRangeSpec(lower = listOf(200, 0, 0), upper = listOf(255, 60, 60))),
            connected = false,
            minCount = 50,
            normalizeTo720p = false
        )
        assertEquals(1, disconnectedAccepted.size)
        assertTrue(disconnectedAccepted.first().matchCount >= 50)
    }

    @Test
    fun applyColorFilterToArgb_retainsMatchingForegroundAndZeroesBackground() {
        val gold = RgbImage.argb(255, 220, 40)
        val blueBg = RgbImage.argb(20, 40, 200)
        val pixels = intArrayOf(gold, blueBg, gold, blueBg)
        val filter = ColorFilterSpec(
            colorSpace = "HSV",
            ranges = listOf(ColorRangeSpec(lower = listOf(18, 120, 150), upper = listOf(35, 255, 255)))
        )
        val out = VisionMatchAlgorithms.applyColorFilterToArgb(pixels, 2, 2, filter)
        assertEquals(gold, out[0])
        assertEquals(RgbImage.argb(0, 0, 0), out[1])
        assertEquals(gold, out[2])
        assertEquals(RgbImage.argb(0, 0, 0), out[3])
    }
}
