package com.gameagent.assistant.overlay

import com.gameagent.assistant.service.accessibility.GestureDispatchBackend
import com.gameagent.assistant.service.accessibility.HumanizedGestureExecutor
import com.gameagent.assistant.service.accessibility.JitterConfig
import com.gameagent.assistant.service.accessibility.NormalizedPoint
import com.gameagent.assistant.service.accessibility.ViewportRect
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.resume

class OverlayClearWayTest {

    private val cardRect = ScreenRect(left = 100f, top = 200f, right = 350f, bottom = 500f)

    @Test
    fun `point inside card or safety margin intersects while far point does not`() {
        assertTrue(
            OverlayCollisionGeometry.intersects(
                GestureTarget.PointTarget(ScreenPoint(200f, 350f)),
                cardRect,
                safetyMarginPx = 24f
            )
        )
        // 10px outside right edge, still inside 24px safety margin
        assertTrue(
            OverlayCollisionGeometry.intersects(
                GestureTarget.PointTarget(ScreenPoint(360f, 300f)),
                cardRect,
                safetyMarginPx = 24f
            )
        )
        // 30px outside right edge, outside 24px safety margin
        assertFalse(
            OverlayCollisionGeometry.intersects(
                GestureTarget.PointTarget(ScreenPoint(380f, 300f)),
                cardRect,
                safetyMarginPx = 24f
            )
        )
    }

    @Test
    fun `swipe segment crossing through card with exterior endpoints intersects`() {
        val crossingSwipe = GestureTarget.SegmentTarget(
            start = ScreenPoint(20f, 350f),
            end = ScreenPoint(600f, 350f)
        )
        assertTrue(OverlayCollisionGeometry.intersects(crossingSwipe, cardRect, safetyMarginPx = 24f))

        val diagonalCrossing = GestureTarget.SegmentTarget(
            start = ScreenPoint(50f, 150f),
            end = ScreenPoint(420f, 550f)
        )
        assertTrue(OverlayCollisionGeometry.intersects(diagonalCrossing, cardRect, safetyMarginPx = 24f))

        val nonIntersectingSwipe = GestureTarget.SegmentTarget(
            start = ScreenPoint(500f, 100f),
            end = ScreenPoint(900f, 800f)
        )
        assertFalse(OverlayCollisionGeometry.intersects(nonIntersectingSwipe, cardRect, safetyMarginPx = 24f))
    }

    @Test
    fun `clearWay skips dimming when gesture misses card and applies dimming plus restore when colliding`() = runTest {
        val transitions = mutableListOf<Pair<Boolean, Float>>()
        val coordinator = ClearWayCoordinator(
            cardBoundsProvider = { cardRect },
            applyPassThrough = { passThrough, alpha -> transitions += (passThrough to alpha) },
            settleDelayMs = 16L,
            delayFn = {}
        )

        // Misses card -> zero transitions
        val missResult = coordinator.clearWay(
            GestureTarget.PointTarget(ScreenPoint(700f, 700f))
        ) { "missed" }
        assertEquals("missed", missResult)
        assertTrue(transitions.isEmpty())

        // Collides with card -> dims & sets pass-through then restores
        val hitResult = coordinator.clearWay(
            GestureTarget.PointTarget(ScreenPoint(220f, 300f))
        ) {
            assertEquals(listOf(true to 0.25f), transitions)
            "hit"
        }
        assertEquals("hit", hitResult)
        assertEquals(listOf(true to 0.25f, false to 1.0f), transitions)
    }

    @Test
    fun `clearWay restores pass-through and alpha in finally even when gesture block throws`() = runTest {
        val transitions = mutableListOf<Pair<Boolean, Float>>()
        val coordinator = ClearWayCoordinator(
            cardBoundsProvider = { cardRect },
            applyPassThrough = { passThrough, alpha -> transitions += (passThrough to alpha) },
            settleDelayMs = 16L,
            delayFn = {}
        )

        var thrown: Throwable? = null
        try {
            coordinator.clearWay<Unit>(
                GestureTarget.SegmentTarget(ScreenPoint(50f, 300f), ScreenPoint(450f, 300f))
            ) {
                throw IllegalStateException("gesture dispatch failed")
            }
        } catch (t: Throwable) {
            thrown = t
        }

        assertTrue(thrown is IllegalStateException)
        assertEquals(listOf(true to 0.25f, false to 1.0f), transitions)
    }

    @Test
    fun `HumanizedGestureExecutor invokes clearWay on colliding tap and swipe and restores after error`() = runTest {
        val transitions = mutableListOf<String>()
        val tapVisuals = mutableListOf<NormalizedPoint>()
        val swipeVisuals = mutableListOf<Pair<NormalizedPoint, NormalizedPoint>>()

        val clearWayHost = ClearWayCoordinator(
            cardBoundsProvider = { ScreenRect(left = 400f, top = 400f, right = 600f, bottom = 600f) },
            applyPassThrough = { passThrough, alpha ->
                transitions += if (passThrough) "dim:$alpha" else "restore:$alpha"
            },
            settleDelayMs = 0L,
            delayFn = {}
        )

        var shouldThrowOnDispatch = false
        val executor = HumanizedGestureExecutor(
            backend = GestureDispatchBackend { _, _, _ ->
                transitions += "dispatch"
                if (shouldThrowOnDispatch) {
                    throw IllegalStateException("synthetic dispatch failure")
                }
                true
            },
            jitter = JitterConfig(maxOffsetPx = 0f),
            clearWayHost = clearWayHost,
            onTapVisual = { pt -> tapVisuals += pt },
            onSwipeVisual = { s, e -> swipeVisuals += (s to e) }
        )

        val viewport = ViewportRect(width = 1000, height = 1000)

        // Tap inside card (500, 500)
        val ok = executor.tap(NormalizedPoint(500, 500), viewport, applyJitter = false)
        assertTrue(ok)
        assertEquals(listOf(NormalizedPoint(500, 500)), tapVisuals)
        assertEquals(listOf("dim:0.25", "dispatch", "restore:1.0"), transitions)

        // Swipe crossing card with exception during dispatch -> finally must still restore
        transitions.clear()
        shouldThrowOnDispatch = true
        var caught: Throwable? = null
        try {
            executor.swipe(NormalizedPoint(100, 500), NormalizedPoint(900, 500), viewport)
        } catch (t: Throwable) {
            caught = t
        }
        assertTrue(caught is IllegalStateException)
        assertEquals(listOf(NormalizedPoint(100, 500) to NormalizedPoint(900, 500)), swipeVisuals)
        assertEquals(listOf("dim:0.25", "dispatch", "restore:1.0"), transitions)
    }

    @Test
    fun `clearWay still restores suspending pass-through under NonCancellable when coroutine is cancelled`() =
        runBlocking {
            val transitions = CopyOnWriteArrayList<Pair<Boolean, Float>>()
            val enteredGesture = CompletableDeferred<Unit>()

            val coordinator = ClearWayCoordinator(
                cardBoundsProvider = { cardRect },
                applyPassThrough = { passThrough, alpha ->
                    withContext(Dispatchers.IO) {
                        transitions += (passThrough to alpha)
                    }
                },
                settleDelayMs = 0L,
                delayFn = {}
            )

            val job = launch(Dispatchers.Default) {
                coordinator.clearWay<Unit>(
                    GestureTarget.PointTarget(ScreenPoint(220f, 320f))
                ) {
                    enteredGesture.complete(Unit)
                    suspendCancellableCoroutine { _ ->
                        // Hold until cancelled
                    }
                }
            }

            enteredGesture.await()
            job.cancelAndJoin()

            assertEquals(listOf(true to 0.25f, false to 1.0f), transitions.toList())
        }

    @Test
    fun `HumanizedGestureExecutor removes completed and failed continuations without leaking`() = runTest {
        var mode = 0
        val executor = HumanizedGestureExecutor(
            backend = GestureDispatchBackend { _, onRegisterCancellation, _ ->
                suspendCancellableCoroutine { cont ->
                    onRegisterCancellation(cont)
                    when (mode) {
                        0 -> cont.resume(true)
                        1 -> cont.resume(false)
                        else -> throw IllegalStateException("backend boom")
                    }
                }
            },
            jitter = JitterConfig(maxOffsetPx = 0f)
        )

        val viewport = ViewportRect(width = 1000, height = 1000)

        // 10 consecutive normal completions
        repeat(10) {
            assertTrue(executor.tap(NormalizedPoint(100, 100), viewport, applyJitter = false))
            assertTrue(executor.swipe(NormalizedPoint(100, 200), NormalizedPoint(300, 200), viewport))
        }
        assertEquals(0, executor.pendingContinuationCount)

        // Rejected / false completion
        mode = 1
        assertFalse(executor.tap(NormalizedPoint(100, 100), viewport, applyJitter = false))
        assertEquals(0, executor.pendingContinuationCount)

        // Exception path
        mode = 2
        var caught: Throwable? = null
        try {
            executor.tap(NormalizedPoint(100, 100), viewport, applyJitter = false)
        } catch (t: Throwable) {
            caught = t
        }
        assertTrue(caught is IllegalStateException)
        assertEquals(0, executor.pendingContinuationCount)
    }
}
