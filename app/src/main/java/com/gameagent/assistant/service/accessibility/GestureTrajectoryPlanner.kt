package com.gameagent.assistant.service.accessibility

import java.util.Random
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

data class PlannedTapGesture(
    val x: Float,
    val y: Float,
    val dwellMs: Long
)

data class PlannedStroke(
    val startX: Float,
    val startY: Float,
    val controlX: Float? = null,
    val controlY: Float? = null,
    val endX: Float,
    val endY: Float,
    val startTimeMs: Long,
    val durationMs: Long,
    val willContinue: Boolean
)

data class PlannedSwipeTrajectory(
    val startX: Float,
    val startY: Float,
    val controlX: Float,
    val controlY: Float,
    val endX: Float,
    val endY: Float,
    val moveDurationMs: Long,
    val settleDurationMs: Long = GestureTrajectoryPlanner.SETTLE_DURATION_MS,
    val strokes: List<PlannedStroke>
)

/**
 * Pure-Kotlin humanized touch trajectory planner:
 * - Box-Muller Gaussian tap coordinate jitter + non-constant dwell time sampling
 * - System edge gesture safe margin guarding for swipe start/end coordinates
 * - Slight quadratic arc curvature + mandatory 160ms stationary settle stroke at swipe end
 *   to prevent inertial list flinging (mobilerun-portal DeviceHands pattern).
 */
class GestureTrajectoryPlanner(
    private val random: Random = Random()
) {
    /**
     * Generates a Box-Muller Gaussian sample with mean 0 and stddev 1.
     */
    fun nextGaussianBoxMuller(): Double {
        var u1 = random.nextDouble()
        while (u1 <= 1e-12) {
            u1 = random.nextDouble()
        }
        val u2 = random.nextDouble()
        return sqrt(-2.0 * ln(u1)) * cos(2.0 * PI * u2)
    }

    fun planTap(
        point: NormalizedPoint,
        viewport: ViewportRect,
        jitterPx: Float = 6f,
        dwellMsRange: LongRange = DEFAULT_TAP_DWELL_RANGE,
        applyJitter: Boolean = true,
        targetClampBox: NormalizedBox? = null
    ): PlannedTapGesture {
        val (baseX, baseY) = ViewportMapper.toScreenPx(point, viewport)
        var minX = viewport.left.toFloat()
        var maxX = (viewport.left + viewport.width - 1).toFloat()
        var minY = viewport.top.toFloat()
        var maxY = (viewport.top + viewport.height - 1).toFloat()

        if (targetClampBox != null) {
            val rect = ViewportMapper.boxToScreenRect(targetClampBox, viewport)
            minX = max(minX, min(rect[0], rect[2]))
            maxX = min(maxX, max(rect[0], rect[2])).coerceAtLeast(minX)
            minY = max(minY, min(rect[1], rect[3]))
            maxY = min(maxY, max(rect[1], rect[3])).coerceAtLeast(minY)
        }

        val targetX: Float
        val targetY: Float
        if (applyJitter && jitterPx > 0f) {
            val sigma = jitterPx / 2.0
            val dx = (nextGaussianBoxMuller() * sigma).toFloat().coerceIn(-jitterPx, jitterPx)
            val dy = (nextGaussianBoxMuller() * sigma).toFloat().coerceIn(-jitterPx, jitterPx)
            targetX = (baseX + dx).coerceIn(minX, maxX)
            targetY = (baseY + dy).coerceIn(minY, maxY)
        } else {
            targetX = baseX.coerceIn(minX, maxX)
            targetY = baseY.coerceIn(minY, maxY)
        }

        val dwell = sampleDuration(dwellMsRange.first, dwellMsRange.last)
        return PlannedTapGesture(
            x = targetX,
            y = targetY,
            dwellMs = dwell
        )
    }

    fun computeEdgeSafeMarginPx(viewport: ViewportRect, minEdgeMarginPx: Float = DEFAULT_EDGE_SAFE_MARGIN_PX): Float {
        val shortEdge = min(viewport.width, viewport.height).toFloat()
        val proportional = shortEdge * EDGE_SAFE_RATIO
        val desired = max(minEdgeMarginPx, proportional)
        // Guard against tiny unit-test viewports so min <= max remains valid
        return min(desired, shortEdge * 0.40f)
    }

    fun planSwipe(
        start: NormalizedPoint,
        end: NormalizedPoint,
        viewport: ViewportRect,
        jitterPx: Float = 4f,
        durationMsRange: LongRange = DEFAULT_SWIPE_DURATION_RANGE,
        minEdgeMarginPx: Float = DEFAULT_EDGE_SAFE_MARGIN_PX,
        settleDurationMs: Long = SETTLE_DURATION_MS
    ): PlannedSwipeTrajectory {
        require(settleDurationMs >= SETTLE_DURATION_MS) {
            "Swipe settle duration must be >= ${SETTLE_DURATION_MS}ms to prevent fling, got $settleDurationMs"
        }
        val (rawSx, rawSy) = ViewportMapper.toScreenPx(start, viewport)
        val (rawEx, rawEy) = ViewportMapper.toScreenPx(end, viewport)

        val margin = computeEdgeSafeMarginPx(viewport, minEdgeMarginPx)
        val safeMinX = (viewport.left + margin).coerceAtMost(viewport.left + viewport.width / 2f)
        val safeMaxX = (viewport.left + viewport.width - 1 - margin).coerceAtLeast(safeMinX)
        val safeMinY = (viewport.top + margin).coerceAtMost(viewport.top + viewport.height / 2f)
        val safeMaxY = (viewport.top + viewport.height - 1 - margin).coerceAtLeast(safeMinY)

        fun jitterAndClamp(value: Float, minVal: Float, maxVal: Float): Float {
            if (jitterPx <= 0f) return value.coerceIn(minVal, maxVal)
            val delta = (nextGaussianBoxMuller() * (jitterPx / 2.0)).toFloat().coerceIn(-jitterPx, jitterPx)
            return (value + delta).coerceIn(minVal, maxVal)
        }

        val startX = jitterAndClamp(rawSx, safeMinX, safeMaxX)
        val startY = jitterAndClamp(rawSy, safeMinY, safeMaxY)
        val endX = jitterAndClamp(rawEx, safeMinX, safeMaxX)
        val endY = jitterAndClamp(rawEy, safeMinY, safeMaxY)

        val dx = endX - startX
        val dy = endY - startY
        val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()
        val (ctrlX, ctrlY) = if (dist > 4f) {
            val perpX = -dy / dist
            val perpY = dx / dist
            val maxArc = min(24f, dist * 0.08f)
            val arcOffset = (nextGaussianBoxMuller() * (maxArc * 0.45)).toFloat().coerceIn(-maxArc, maxArc)
            val cx = ((startX + endX) / 2f + perpX * arcOffset).coerceIn(safeMinX, safeMaxX)
            val cy = ((startY + endY) / 2f + perpY * arcOffset).coerceIn(safeMinY, safeMaxY)
            cx to cy
        } else {
            ((startX + endX) / 2f) to ((startY + endY) / 2f)
        }

        val moveDurationMs = sampleDuration(durationMsRange.first, durationMsRange.last)
        val mainStroke = PlannedStroke(
            startX = startX,
            startY = startY,
            controlX = ctrlX,
            controlY = ctrlY,
            endX = endX,
            endY = endY,
            startTimeMs = 0L,
            durationMs = moveDurationMs,
            willContinue = true
        )
        val settleStroke = PlannedStroke(
            startX = endX,
            startY = endY,
            controlX = null,
            controlY = null,
            endX = endX,
            endY = endY,
            startTimeMs = moveDurationMs,
            durationMs = settleDurationMs,
            willContinue = false
        )

        return PlannedSwipeTrajectory(
            startX = startX,
            startY = startY,
            controlX = ctrlX,
            controlY = ctrlY,
            endX = endX,
            endY = endY,
            moveDurationMs = moveDurationMs,
            settleDurationMs = settleDurationMs,
            strokes = listOf(mainStroke, settleStroke)
        )
    }

    private fun sampleDuration(minMs: Long, maxMs: Long): Long {
        if (maxMs <= minMs) return minMs
        val span = (maxMs - minMs + 1L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        return minMs + random.nextInt(span)
    }

    companion object {
        const val SETTLE_DURATION_MS = 160L
        const val DEFAULT_EDGE_SAFE_MARGIN_PX = 36f
        const val EDGE_SAFE_RATIO = 0.03f
        val DEFAULT_TAP_DWELL_RANGE = 45L..115L
        val DEFAULT_SWIPE_DURATION_RANGE = 220L..380L
    }
}
