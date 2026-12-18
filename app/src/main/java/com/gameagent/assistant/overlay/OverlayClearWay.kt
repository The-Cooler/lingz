package com.gameagent.assistant.overlay

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class ScreenPoint(val x: Float, val y: Float)

data class ScreenRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
) {
    val width: Float get() = (right - left).coerceAtLeast(0f)
    val height: Float get() = (bottom - top).coerceAtLeast(0f)

    fun isEmpty(): Boolean = right <= left || bottom <= top

    fun expand(marginPx: Float): ScreenRect = ScreenRect(
        left = left - marginPx,
        top = top - marginPx,
        right = right + marginPx,
        bottom = bottom + marginPx
    )

    fun contains(point: ScreenPoint): Boolean =
        point.x in left..right && point.y in top..bottom
}

sealed class GestureTarget {
    data class PointTarget(val point: ScreenPoint) : GestureTarget()
    data class SegmentTarget(val start: ScreenPoint, val end: ScreenPoint) : GestureTarget()
    data class RectTarget(val rect: ScreenRect) : GestureTarget()
}

object OverlayCollisionGeometry {
    const val DEFAULT_SAFETY_MARGIN_PX = 24f

    fun intersects(
        target: GestureTarget,
        cardRect: ScreenRect,
        safetyMarginPx: Float = DEFAULT_SAFETY_MARGIN_PX
    ): Boolean {
        if (cardRect.isEmpty()) return false
        val expanded = cardRect.expand(safetyMarginPx.coerceAtLeast(0f))
        return when (target) {
            is GestureTarget.PointTarget -> expanded.contains(target.point)
            is GestureTarget.RectTarget -> rectsIntersect(target.rect, expanded)
            is GestureTarget.SegmentTarget -> segmentIntersectsRect(target.start, target.end, expanded)
        }
    }

    private fun rectsIntersect(a: ScreenRect, b: ScreenRect): Boolean {
        if (a.isEmpty() || b.isEmpty()) return false
        return a.left <= b.right &&
            a.right >= b.left &&
            a.top <= b.bottom &&
            a.bottom >= b.top
    }

    /**
     * Exact Liang-Barsky parametric clipping test for line segment vs axis-aligned rectangle.
     */
    private fun segmentIntersectsRect(
        start: ScreenPoint,
        end: ScreenPoint,
        rect: ScreenRect
    ): Boolean {
        if (rect.contains(start) || rect.contains(end)) return true

        val dx = end.x - start.x
        val dy = end.y - start.y
        var t0 = 0f
        var t1 = 1f

        val p = floatArrayOf(-dx, dx, -dy, dy)
        val q = floatArrayOf(
            start.x - rect.left,
            rect.right - start.x,
            start.y - rect.top,
            rect.bottom - start.y
        )

        for (i in 0..3) {
            val pi = p[i]
            val qi = q[i]
            if (pi == 0f) {
                if (qi < 0f) return false
            } else {
                val r = qi / pi
                if (pi < 0f) {
                    if (r > t1) return false
                    if (r > t0) t0 = r
                } else {
                    if (r < t0) return false
                    if (r < t1) t1 = r
                }
            }
        }
        return t0 <= t1
    }
}

interface OverlayClearWayHost {
    suspend fun <T> clearWay(
        target: GestureTarget,
        block: suspend () -> T
    ): T
}

/**
 * Coordinates temporary control-card pass-through (`FLAG_NOT_TOUCHABLE`) and dimming (`alpha`)
 * whenever an upcoming tap or swipe intersects the floating control card's screen rectangle.
 */
class ClearWayCoordinator(
    private val cardBoundsProvider: () -> ScreenRect?,
    private val applyPassThrough: suspend (passThrough: Boolean, alpha: Float) -> Unit,
    private val safetyMarginPx: Float = OverlayCollisionGeometry.DEFAULT_SAFETY_MARGIN_PX,
    private val dimmedAlpha: Float = DEFAULT_DIMMED_ALPHA,
    private val settleDelayMs: Long = DEFAULT_SETTLE_DELAY_MS,
    private val delayFn: suspend (Long) -> Unit = { delay(it) }
) : OverlayClearWayHost {

    private val mutex = Mutex()

    override suspend fun <T> clearWay(
        target: GestureTarget,
        block: suspend () -> T
    ): T = mutex.withLock {
        val cardRect = cardBoundsProvider()
        val needsAvoidance = cardRect != null &&
            OverlayCollisionGeometry.intersects(target, cardRect, safetyMarginPx)
        if (!needsAvoidance) {
            return@withLock block()
        }

        applyPassThrough(true, dimmedAlpha)
        try {
            if (settleDelayMs > 0L) {
                delayFn(settleDelayMs)
            }
            block()
        } finally {
            withContext(NonCancellable) {
                applyPassThrough(false, RESTORED_ALPHA)
            }
        }
    }

    companion object {
        const val DEFAULT_DIMMED_ALPHA = 0.25f
        const val RESTORED_ALPHA = 1.0f
        const val DEFAULT_SETTLE_DELAY_MS = 32L
    }
}
