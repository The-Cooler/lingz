package com.gameagent.assistant.service.accessibility

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.coroutines.resume

@OptIn(ExperimentalCoroutinesApi::class)
class GestureTrajectoryPlannerTest {

    @Test
    fun tap100Samples_haveGaussianVarianceStayInBoundsAndVaryDwellDuration() {
        val planner = GestureTrajectoryPlanner(Random(12345L))
        val viewport = ViewportRect(left = 0, top = 0, width = 1080, height = 2400)
        val clampBox = NormalizedBox(x1 = 450, y1 = 450, x2 = 550, y2 = 550)
        val clampPx = ViewportMapper.boxToScreenRect(clampBox, viewport)
        val center = NormalizedPoint(500, 500)

        val samples = (1..100).map {
            planner.planTap(
                point = center,
                viewport = viewport,
                jitterPx = 8f,
                dwellMsRange = 45L..115L,
                applyJitter = true,
                targetClampBox = clampBox
            )
        }

        val xs = samples.map { it.x.toDouble() }
        val ys = samples.map { it.y.toDouble() }
        val dwells = samples.map { it.dwellMs }

        assertTrue("Expected distinct X coordinates due to Gaussian jitter", xs.distinct().size > 15)
        assertTrue("Expected distinct Y coordinates due to Gaussian jitter", ys.distinct().size > 15)
        assertTrue("Expected distinct dwell durations", dwells.distinct().size > 5)

        val meanX = xs.average()
        val varX = xs.sumOf { (it - meanX) * (it - meanX) } / xs.size
        val meanY = ys.average()
        val varY = ys.sumOf { (it - meanY) * (it - meanY) } / ys.size
        assertTrue("Expected positive X variance, got $varX", varX > 1.0)
        assertTrue("Expected positive Y variance, got $varY", varY > 1.0)

        samples.forEach { tap ->
            assertTrue("x=${tap.x} out of clamp [${clampPx[0]}, ${clampPx[2]}]", tap.x in clampPx[0]..clampPx[2])
            assertTrue("y=${tap.y} out of clamp [${clampPx[1]}, ${clampPx[3]}]", tap.y in clampPx[1]..clampPx[3])
            assertTrue("dwell=${tap.dwellMs} out of 45..115", tap.dwellMs in 45L..115L)
        }
    }

    @Test
    fun swipe_avoidsSystemEdgeGestureZonesAndIncludes160msStationarySettleStroke() {
        val planner = GestureTrajectoryPlanner(Random(99L))
        val viewport = ViewportRect(left = 0, top = 0, width = 1080, height = 2400)
        val expectedMargin = planner.computeEdgeSafeMarginPx(viewport)
        assertTrue("Edge margin must be >= 36px on 1080p", expectedMargin >= 36f)

        // Request swipe starting/ending right on the extreme screen edges
        val trajectory = planner.planSwipe(
            start = NormalizedPoint(0, 1000),
            end = NormalizedPoint(1000, 0),
            viewport = viewport
        )

        assertTrue("startX=${trajectory.startX} must respect left safe margin", trajectory.startX >= expectedMargin - 0.01f)
        assertTrue(
            "startY=${trajectory.startY} must respect bottom safe margin",
            trajectory.startY <= viewport.height - 1 - expectedMargin + 0.01f
        )
        assertTrue(
            "endX=${trajectory.endX} must respect right safe margin",
            trajectory.endX <= viewport.width - 1 - expectedMargin + 0.01f
        )
        assertTrue("endY=${trajectory.endY} must respect top safe margin", trajectory.endY >= expectedMargin - 0.01f)

        assertEquals(2, trajectory.strokes.size)
        val mainStroke = trajectory.strokes[0]
        val settleStroke = trajectory.strokes[1]

        assertTrue(mainStroke.willContinue)
        assertTrue(mainStroke.durationMs in 220L..380L)

        assertFalse(settleStroke.willContinue)
        assertEquals(160L, settleStroke.durationMs)
        assertEquals(trajectory.endX, settleStroke.startX, 1e-4f)
        assertEquals(trajectory.endY, settleStroke.startY, 1e-4f)
        assertEquals(settleStroke.startX, settleStroke.endX, 1e-4f)
        assertEquals(settleStroke.startY, settleStroke.endY, 1e-4f)
    }

    private data class DispatchedStrokeRecord(
        val stage: String,
        val startX: Float,
        val startY: Float,
        val endX: Float,
        val endY: Float,
        val durationMs: Long,
        val willContinue: Boolean
    )

    @Test
    fun twoStageSwipeDispatch_executesMainThen160msSettleAndSkipsStage2OnInterStageCancel() = runTest {
        val dispatched = mutableListOf<DispatchedStrokeRecord>()
        val driver = object : TwoStageSwipeDriver<DispatchedStrokeRecord> {
            override fun createMainStroke(request: GestureDispatchRequest.Swipe): DispatchedStrokeRecord {
                return DispatchedStrokeRecord(
                    stage = "MAIN",
                    startX = request.startX,
                    startY = request.startY,
                    endX = request.endX,
                    endY = request.endY,
                    durationMs = request.durationMs,
                    willContinue = true
                )
            }

            override fun createContinueSettleStroke(
                mainStroke: DispatchedStrokeRecord,
                request: GestureDispatchRequest.Swipe
            ): DispatchedStrokeRecord {
                return DispatchedStrokeRecord(
                    stage = "SETTLE_CONTINUE",
                    startX = mainStroke.endX,
                    startY = mainStroke.endY,
                    endX = request.endX,
                    endY = request.endY,
                    durationMs = request.settleDurationMs,
                    willContinue = false
                )
            }

            override suspend fun dispatchStroke(
                stroke: DispatchedStrokeRecord,
                onRegisterCancellation: (kotlinx.coroutines.CancellableContinuation<Boolean>) -> Unit,
                isStillValid: () -> Boolean
            ): Boolean {
                dispatched += stroke
                return isStillValid()
            }
        }

        val req = GestureDispatchRequest.Swipe(
            startX = 200f,
            startY = 1600f,
            controlX = 212f,
            controlY = 1100f,
            endX = 205f,
            endY = 600f,
            durationMs = 280L,
            settleDurationMs = 160L
        )

        // 1. Normal sequential two-stage dispatch
        val ok = executeTwoStageSwipe(
            driver = driver,
            request = req,
            onRegisterCancellation = {},
            isStillValid = { true }
        )
        assertTrue(ok)
        assertEquals(2, dispatched.size)
        assertEquals("MAIN", dispatched[0].stage)
        assertTrue(dispatched[0].willContinue)
        assertEquals(280L, dispatched[0].durationMs)

        assertEquals("SETTLE_CONTINUE", dispatched[1].stage)
        assertFalse(dispatched[1].willContinue)
        assertEquals(160L, dispatched[1].durationMs)
        assertEquals(dispatched[0].endX, dispatched[1].startX, 1e-4f)
        assertEquals(dispatched[0].endY, dispatched[1].startY, 1e-4f)
        assertEquals(dispatched[1].startX, dispatched[1].endX, 1e-4f)
        assertEquals(dispatched[1].startY, dispatched[1].endY, 1e-4f)

        // 2. Inter-stage cancellation via cancelPendingGestures() must NOT dispatch stage 2 and must not leak continuations
        dispatched.clear()
        val stage1Started = CompletableDeferred<Unit>()
        lateinit var executor: HumanizedGestureExecutor
        executor = HumanizedGestureExecutor(
            backend = GestureDispatchBackend { request, onRegisterCancellation, isStillValid ->
                val swipeReq = request as GestureDispatchRequest.Swipe
                val cancelAwareDriver = object : TwoStageSwipeDriver<DispatchedStrokeRecord> by driver {
                    override suspend fun dispatchStroke(
                        stroke: DispatchedStrokeRecord,
                        onRegisterCancellation: (kotlinx.coroutines.CancellableContinuation<Boolean>) -> Unit,
                        isStillValid: () -> Boolean
                    ): Boolean {
                        dispatched += stroke
                        return suspendCancellableCoroutine { cont ->
                            onRegisterCancellation(cont)
                            if (stroke.stage == "MAIN") {
                                stage1Started.complete(Unit)
                            } else {
                                cont.resume(isStillValid())
                            }
                        }
                    }
                }
                executeTwoStageSwipe(cancelAwareDriver, swipeReq, onRegisterCancellation, isStillValid)
            },
            jitter = JitterConfig(maxOffsetPx = 0f)
        )

        var swipeResult: Boolean? = null
        val job = launch {
            swipeResult = executor.swipe(
                start = NormalizedPoint(500, 800),
                end = NormalizedPoint(500, 300),
                viewport = ViewportRect(width = 1080, height = 2400)
            )
        }
        stage1Started.await()
        executor.cancelPendingGestures()
        job.join()

        assertEquals(false, swipeResult)
        assertEquals(1, dispatched.size)
        assertEquals("MAIN", dispatched[0].stage)
        assertEquals(0, executor.pendingContinuationCount)
    }
}
