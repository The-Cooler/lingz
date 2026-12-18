package com.gameagent.assistant.core.vision

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameFreezeDetectorTest {

    private fun solidPixels(width: Int, height: Int, argb: Int): IntArray {
        return IntArray(width * height) { argb }
    }

    private fun buildUiFrame(
        width: Int = 128,
        height: Int = 128,
        bgArgb: Int = 0xFF102030.toInt(),
        boxArgb: Int = 0xFF20AA55.toInt(),
        boxOffsetX: Int = 0,
        noiseDelta: Int = 0
    ): IntArray {
        val pixels = IntArray(width * height) { idx ->
            if (noiseDelta == 0) {
                bgArgb
            } else {
                val delta = if (idx % 2 == 0) noiseDelta else -noiseDelta
                adjustRgb(bgArgb, delta)
            }
        }
        val xStart = (32 + boxOffsetX).coerceIn(0, width - 1)
        val xEnd = (96 + boxOffsetX).coerceIn(xStart + 1, width)
        for (y in 32 until 96) {
            for (x in xStart until xEnd) {
                pixels[y * width + x] = boxArgb
            }
        }
        return pixels
    }

    private fun adjustRgb(argb: Int, delta: Int): Int {
        val a = (argb ushr 24) and 0xFF
        val r = (((argb ushr 16) and 0xFF) + delta).coerceIn(0, 255)
        val g = (((argb ushr 8) and 0xFF) + delta).coerceIn(0, 255)
        val b = ((argb and 0xFF) + delta).coerceIn(0, 255)
        return (a shl 24) or (r shl 16) or (g shl 8) or b
    }

    @Test
    fun `similarity distinguishes identical frames, minor jitter, and major visual changes`() {
        val base = FrameFingerprint.fromArgbPixels(buildUiFrame(), 128, 128)
        val identical = FrameFingerprint.fromArgbPixels(buildUiFrame(), 128, 128)
        val minorJitter = FrameFingerprint.fromArgbPixels(buildUiFrame(noiseDelta = 4), 128, 128)
        val majorUiPopup = FrameFingerprint.fromArgbPixels(
            buildUiFrame(bgArgb = 0xFFEEEEEE.toInt(), boxArgb = 0xFFDD2222.toInt()),
            128,
            128
        )
        val allBlack = FrameFingerprint.fromArgbPixels(solidPixels(64, 64, 0xFF000000.toInt()), 64, 64)
        val allWhite = FrameFingerprint.fromArgbPixels(solidPixels(64, 64, 0xFFFFFFFF.toInt()), 64, 64)

        assertEquals(1.0, FrameFingerprint.computeSimilarity(base, identical), 1e-6)
        assertTrue(
            "Expected minor jitter similarity > 0.95, got ${FrameFingerprint.computeSimilarity(base, minorJitter)}",
            FrameFingerprint.computeSimilarity(base, minorJitter) > 0.95
        )
        assertTrue(
            "Expected major popup similarity < 0.95, got ${FrameFingerprint.computeSimilarity(base, majorUiPopup)}",
            FrameFingerprint.computeSimilarity(base, majorUiPopup) < 0.95
        )
        assertEquals(0.0, FrameFingerprint.computeSimilarity(allBlack, allWhite), 1e-6)
    }

    @Test
    fun `waitUntilFrozen returns Frozen once consecutive frames stay stable for freezeTimeMs`() = runTest {
        val engine = WaitFreezesEngine()
        val staticFp = FrameFingerprint.fromArgbPixels(buildUiFrame(), 128, 128)
        var now = 1_000L

        val result = engine.waitUntilFrozen(
            freezeTimeMs = 600L,
            threshold = 0.95,
            timeoutMs = 3_000L,
            pollIntervalMs = 200L,
            sampleFrame = { staticFp },
            clock = { now },
            delayFn = { ms -> now += ms }
        )

        assertTrue(result is WaitFreezesResult.Frozen)
        val frozen = result as WaitFreezesResult.Frozen
        assertEquals(600L, frozen.elapsedMs)
        assertEquals(4, frozen.samplesTaken)
        assertEquals(1.0, frozen.lastSimilarity, 1e-6)
    }

    @Test
    fun `waitUntilFrozen returns TimedOut when frames keep changing past timeoutMs`() = runTest {
        val engine = WaitFreezesEngine()
        val frameA = FrameFingerprint.fromArgbPixels(solidPixels(64, 64, 0xFF000000.toInt()), 64, 64)
        val frameB = FrameFingerprint.fromArgbPixels(solidPixels(64, 64, 0xFFFFFFFF.toInt()), 64, 64)
        var now = 0L
        var toggle = 0

        val result = engine.waitUntilFrozen(
            freezeTimeMs = 400L,
            threshold = 0.95,
            timeoutMs = 1_000L,
            pollIntervalMs = 200L,
            sampleFrame = {
                toggle++
                if (toggle % 2 == 0) frameA else frameB
            },
            clock = { now },
            delayFn = { ms -> now += ms }
        )

        assertTrue(result is WaitFreezesResult.TimedOut)
        val timedOut = result as WaitFreezesResult.TimedOut
        assertEquals(1_000L, timedOut.elapsedMs)
        assertTrue(timedOut.lastSimilarity < 0.95)
    }

    @Test
    fun `waitUntilFrozen resets stability timer on motion then succeeds once frozen`() = runTest {
        val engine = WaitFreezesEngine()
        val movingA = FrameFingerprint.fromArgbPixels(solidPixels(64, 64, 0xFF111111.toInt()), 64, 64)
        val movingB = FrameFingerprint.fromArgbPixels(solidPixels(64, 64, 0xFFEEEEEE.toInt()), 64, 64)
        val settled = FrameFingerprint.fromArgbPixels(buildUiFrame(), 128, 128)
        val sequence = listOf(movingA, movingB, settled, settled, settled, settled)
        var idx = 0
        var now = 0L

        val result = engine.waitUntilFrozen(
            freezeTimeMs = 400L,
            threshold = 0.95,
            timeoutMs = 5_000L,
            pollIntervalMs = 200L,
            sampleFrame = {
                val item = sequence[idx.coerceAtMost(sequence.lastIndex)]
                idx++
                item
            },
            clock = { now },
            delayFn = { ms -> now += ms }
        )

        assertTrue(result is WaitFreezesResult.Frozen)
        val frozen = result as WaitFreezesResult.Frozen
        // Sample 0 (0ms): movingA -> Sample 1 (200ms): movingB (reset) -> Sample 2 (400ms): settled (reset)
        // -> Sample 3 (600ms): settled (200ms stable) -> Sample 4 (800ms): settled (400ms stable -> Frozen!)
        assertEquals(800L, frozen.elapsedMs)
        assertEquals(5, frozen.samplesTaken)
    }

    @Test
    fun `upload throttle gate skips identical static frames and allows changed, new intent, or forced refresh`() {
        val gate = FrameUploadThrottleGate(similarityThreshold = 0.95)
        val screen1 = FrameFingerprint.fromArgbPixels(buildUiFrame(), 128, 128)
        val screen1Jitter = FrameFingerprint.fromArgbPixels(buildUiFrame(noiseDelta = 3), 128, 128)
        val screen2 = FrameFingerprint.fromArgbPixels(
            buildUiFrame(bgArgb = 0xFFF4F4F4.toInt(), boxArgb = 0xFFCC3311.toInt()),
            128,
            128
        )

        // 1. Initial frame allowed
        val d1 = gate.evaluate(screen1, intent = "点击开始", turnId = 1L)
        assertTrue(d1 is UploadGateDecision.AllowUpload)
        assertEquals("initial_frame", (d1 as UploadGateDecision.AllowUpload).reason)

        // 2. Identical or near-identical static frame for same intent & turn -> skipped!
        val d2 = gate.evaluate(screen1, intent = "点击开始", turnId = 1L)
        assertTrue(d2 is UploadGateDecision.SkipDuplicateFrame)
        val d3 = gate.evaluate(screen1Jitter, intent = "点击开始", turnId = 1L)
        assertTrue(d3 is UploadGateDecision.SkipDuplicateFrame)

        // 3. Post-action forced refresh -> allowed even if screen looks unchanged
        val d4 = gate.evaluate(screen1, intent = "点击开始", turnId = 1L, forceRefreshAfterAction = true)
        assertTrue(d4 is UploadGateDecision.AllowUpload)
        assertEquals("force_refresh_after_action", (d4 as UploadGateDecision.AllowUpload).reason)

        // 4. Static again after forced refresh -> skipped
        val d5 = gate.evaluate(screen1, intent = "点击开始", turnId = 1L)
        assertTrue(d5 is UploadGateDecision.SkipDuplicateFrame)

        // 5. New user intent / turn -> allowed
        val d6 = gate.evaluate(screen1, intent = "打开背包", turnId = 2L)
        assertTrue(d6 is UploadGateDecision.AllowUpload)
        assertEquals("new_user_intent", (d6 as UploadGateDecision.AllowUpload).reason)

        // 6. Visual screen change -> allowed
        val d7 = gate.evaluate(screen2, intent = "打开背包", turnId = 2L)
        assertTrue(d7 is UploadGateDecision.AllowUpload)
        assertEquals("frame_changed", (d7 as UploadGateDecision.AllowUpload).reason)
    }
}
