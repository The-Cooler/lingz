package com.gameagent.assistant.core.agent

import com.gameagent.assistant.core.network.VlmActionDecision
import com.gameagent.assistant.core.network.VlmActionType
import com.gameagent.assistant.core.utg.PixelBuffer
import com.gameagent.assistant.core.utg.UtgFingerprintEngine
import com.gameagent.assistant.core.utg.UtgRenderMode
import com.gameagent.assistant.core.vision.FrameFingerprint
import com.gameagent.assistant.service.accessibility.A11ySnapshot
import com.gameagent.assistant.service.accessibility.CompactUiElement
import com.gameagent.assistant.service.accessibility.PerceptionMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkingNotesAndReflectorBreakerTest {

    @Test
    fun workingNotes_enforcesMaxTenEntries80CharLimitPrivacyFilterAndClear() {
        val buffer = WorkingNotesBuffer()

        // Credential note must be rejected outright
        val rejectedPwd = buffer.append("用户登录密码是 Passw0rd!999")
        assertFalse(rejectedPwd.added)
        assertTrue(rejectedPwd.rejectedByPrivacy)
        assertEquals(0, buffer.size())

        val rejectedOtp = buffer.append("验证码: 482910")
        assertFalse(rejectedOtp.added)
        assertTrue(rejectedOtp.rejectedByPrivacy)

        // Non-credential PII (e.g. phone number) is sanitized and kept <= 80 chars
        val longText = "笔记条目-" + "A".repeat(120)
        val resLong = buffer.append(longText)
        assertTrue(resLong.added)
        assertEquals(80, resLong.note.length)

        // Fill 11 more unique notes -> hard cap 10 entries (FIFO evicts oldest)
        for (i in 1..11) {
            assertTrue(buffer.append("跨页事实_$i").added)
        }
        assertEquals(10, buffer.size())
        val snap = buffer.snapshot()
        assertFalse(snap.any { it.startsWith("笔记条目-") })
        assertEquals("跨页事实_2", snap.first())
        assertEquals("跨页事实_11", snap.last())
        assertTrue(buffer.formatPromptBlock().contains("跨页事实_11"))

        buffer.clear()
        assertEquals(0, buffer.size())
        assertEquals("", buffer.formatPromptBlock())
    }

    @Test
    fun localReflector_classifiesABCAndInjectsHintsOnConsecutiveTapCAndB() {
        val reflector = LocalActionReflector()
        val pkg = "com.example.shop"
        val snapA = A11ySnapshot(
            packageName = pkg,
            activityName = "HomeActivity",
            elements = listOf(CompactUiElement(0, text = "首页", bounds = listOf(10, 10, 100, 100))),
            perceptionMode = PerceptionMode.HYBRID_A11Y_AND_VISION,
            degraded = false,
            windowCount = 1
        )
        val snapB = A11ySnapshot(
            packageName = pkg,
            activityName = "CartActivity",
            elements = listOf(CompactUiElement(0, text = "购物车", bounds = listOf(10, 10, 100, 100))),
            perceptionMode = PerceptionMode.HYBRID_A11Y_AND_VISION,
            degraded = false,
            windowCount = 1
        )
        val fpA = UtgFingerprintEngine.fromA11ySnapshot(snapA)
        val fpB = UtgFingerprintEngine.fromA11ySnapshot(snapB)

        // 1. Expected progress -> A
        val resA = reflector.evaluateAfterAction(
            actionType = VlmActionType.TAP,
            actionDispatched = true,
            beforePackage = pkg,
            afterPackage = pkg,
            beforeFingerprint = fpA,
            afterFingerprint = fpB
        )
        assertEquals(ReflectionOutcome.EXPECTED_PROGRESS, resA.outcome)
        assertEquals(0, resA.consecutiveTapNoChangeCount)

        // 2. Game canvas tap with zero change -> C (1st)
        val gameBuf = makeStripedBuffer(64, 64, seed = 10)
        val gameFp = UtgFingerprintEngine.fromPixelBuffer(gameBuf, "com.game.rpg", "Battle")
        val gameFrameFp = FrameFingerprint.fromArgbPixels(gameBuf.argbPixels, 64, 64)

        val resC1 = reflector.evaluateAfterAction(
            actionType = VlmActionType.TAP,
            actionDispatched = true,
            beforePackage = "com.game.rpg",
            afterPackage = "com.game.rpg",
            beforeFingerprint = gameFp,
            afterFingerprint = gameFp,
            beforeFrameFingerprint = gameFrameFp,
            afterFrameFingerprint = gameFrameFp,
            renderMode = UtgRenderMode.GAME_CANVAS
        )
        assertEquals(ReflectionOutcome.NO_CHANGE, resC1.outcome)
        assertEquals(1, resC1.consecutiveTapNoChangeCount)
        assertTrue(resC1.lastTapWasPureVisionNoChange)
        assertEquals("", resC1.promptHint)

        // 3. Second consecutive tap == C -> injects correction hint & reflection hint
        val resC2 = reflector.evaluateAfterAction(
            actionType = VlmActionType.TAP,
            actionDispatched = true,
            beforePackage = "com.game.rpg",
            afterPackage = "com.game.rpg",
            beforeFingerprint = gameFp,
            afterFingerprint = gameFp,
            beforeFrameFingerprint = gameFrameFp,
            afterFrameFingerprint = gameFrameFp,
            renderMode = UtgRenderMode.GAME_CANVAS
        )
        assertEquals(ReflectionOutcome.NO_CHANGE, resC2.outcome)
        assertEquals(2, resC2.consecutiveTapNoChangeCount)
        assertTrue(resC2.promptHint.contains("操作纠偏提示"))
        assertTrue(resC2.promptHint.contains("单步反思提示"))
        assertTrue(reflector.consumePendingHint().contains("操作纠偏提示"))
        assertEquals("", reflector.consumePendingHint())

        // 4. Unexpected package jump -> B
        val resB = reflector.evaluateAfterAction(
            actionType = VlmActionType.TAP,
            actionDispatched = true,
            beforePackage = "com.game.rpg",
            afterPackage = "com.android.browser",
            beforeFingerprint = gameFp,
            afterFingerprint = fpB
        )
        assertEquals(ReflectionOutcome.WRONG_PAGE_OR_ERROR, resB.outcome)
        assertTrue(resB.promptHint.contains("单步反思提示"))
        assertTrue(resB.promptHint.contains("com.android.browser"))
    }

    @Test
    fun circuitBreaker_enforcesMaxStepsConsecutiveFailuresAndRepeatedActionsExcludingSwipeAndBack() {
        // Breaker 1: default maxSteps = 30
        val defaultBreaker = LoopCircuitBreaker()
        assertEquals(30, defaultBreaker.maxSteps)
        assertEquals(CircuitBreakerDecision.Continue, defaultBreaker.checkStepBudget(30))
        assertTrue(defaultBreaker.checkStepBudget(31) is CircuitBreakerDecision.Tripped.MaxStepsReached)

        // Breaker 2: 3 consecutive B/C failures -> handover to human; A resets streak
        assertEquals(CircuitBreakerDecision.Continue, defaultBreaker.recordReflectionOutcome(ReflectionOutcome.NO_CHANGE, "无变化1"))
        assertEquals(CircuitBreakerDecision.Continue, defaultBreaker.recordReflectionOutcome(ReflectionOutcome.WRONG_PAGE_OR_ERROR, "跳错页"))
        assertEquals(CircuitBreakerDecision.Continue, defaultBreaker.recordReflectionOutcome(ReflectionOutcome.EXPECTED_PROGRESS))
        assertEquals(CircuitBreakerDecision.Continue, defaultBreaker.recordReflectionOutcome(ReflectionOutcome.NO_CHANGE, "无变化A"))
        assertEquals(CircuitBreakerDecision.Continue, defaultBreaker.recordReflectionOutcome(ReflectionOutcome.NO_CHANGE, "无变化B"))
        val trippedFailures = defaultBreaker.recordReflectionOutcome(ReflectionOutcome.WRONG_PAGE_OR_ERROR, "连续第3次失败")
        assertTrue(trippedFailures is CircuitBreakerDecision.Tripped.ConsecutiveFailuresHandover)

        // Breaker 3: swipe and back repeated 5 times NEVER trip; identical tap x3 trips
        val actionBreaker = LoopCircuitBreaker()
        val swipeDecision = VlmActionDecision(
            action = "swipe",
            box = listOf(500, 800, 520, 820),
            endBox = listOf(500, 200, 520, 220)
        )
        val backDecision = VlmActionDecision(action = "back")
        repeat(5) {
            assertEquals(CircuitBreakerDecision.Continue, actionBreaker.checkAndRecordAction(swipeDecision))
        }
        repeat(5) {
            assertEquals(CircuitBreakerDecision.Continue, actionBreaker.checkAndRecordAction(backDecision))
        }

        val identicalTap = VlmActionDecision(action = "tap", box = listOf(100, 200, 180, 260))
        assertEquals(CircuitBreakerDecision.Continue, actionBreaker.checkAndRecordAction(identicalTap))
        assertEquals(CircuitBreakerDecision.Continue, actionBreaker.checkAndRecordAction(identicalTap))
        val trippedRepeat = actionBreaker.checkAndRecordAction(identicalTap)
        assertTrue(trippedRepeat is CircuitBreakerDecision.Tripped.RepeatedIdenticalAction)
    }

    private fun makeStripedBuffer(w: Int, h: Int, seed: Int): PixelBuffer {
        val pixels = IntArray(w * h) { idx ->
            val x = idx % w
            val y = idx / w
            val v = ((x * 7 + y * 13 + seed * 31) and 0xFF)
            (0xFF shl 24) or (v shl 16) or (((v + 40) and 0xFF) shl 8) or ((v + 80) and 0xFF)
        }
        return PixelBuffer(w, h, pixels)
    }
}
