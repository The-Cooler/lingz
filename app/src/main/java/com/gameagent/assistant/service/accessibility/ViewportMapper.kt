package com.gameagent.assistant.service.accessibility

import kotlin.math.roundToInt

data class NormalizedPoint(val x: Int, val y: Int) {
    init {
        require(x in 0..NORMALIZED_MAX && y in 0..NORMALIZED_MAX) {
            "NormalizedPoint ($x, $y) must be within 0..$NORMALIZED_MAX"
        }
    }

    companion object {
        const val NORMALIZED_MAX = 1000
    }
}

data class NormalizedBox(
    val x1: Int,
    val y1: Int,
    val x2: Int,
    val y2: Int,
    val label: String = ""
) {
    fun center(): NormalizedPoint = NormalizedPoint(
        x = ((x1 + x2) / 2f).roundToInt().coerceIn(0, NormalizedPoint.NORMALIZED_MAX),
        y = ((y1 + y2) / 2f).roundToInt().coerceIn(0, NormalizedPoint.NORMALIZED_MAX)
    )
}

data class ViewportRect(
    val left: Int = 0,
    val top: Int = 0,
    val width: Int,
    val height: Int
) {
    init {
        require(width > 0 && height > 0) {
            "ViewportRect dimensions must be positive: ${width}x${height}"
        }
    }
}

object ViewportMapper {

    fun fromScreenMetrics(
        screenWidth: Int,
        screenHeight: Int,
        safeLeft: Int = 0,
        safeTop: Int = 0,
        safeRight: Int = 0,
        safeBottom: Int = 0
    ): ViewportRect {
        val left = safeLeft.coerceAtLeast(0)
        val top = safeTop.coerceAtLeast(0)
        val right = safeRight.coerceAtLeast(0)
        val bottom = safeBottom.coerceAtLeast(0)
        val safeW = (screenWidth - left - right).coerceAtLeast(1)
        val safeH = (screenHeight - top - bottom).coerceAtLeast(1)
        return ViewportRect(left = left, top = top, width = safeW, height = safeH)
    }

    fun toScreenPx(point: NormalizedPoint, viewport: ViewportRect): Pair<Float, Float> {
        val xRatio = point.x.coerceIn(0, NormalizedPoint.NORMALIZED_MAX) / 1000f
        val yRatio = point.y.coerceIn(0, NormalizedPoint.NORMALIZED_MAX) / 1000f
        val px = viewport.left + xRatio * viewport.width
        val py = viewport.top + yRatio * viewport.height
        return px to py
    }

    fun toNormalized(rawX: Float, rawY: Float, viewport: ViewportRect): NormalizedPoint {
        val normX = (((rawX - viewport.left) / viewport.width) * 1000f)
            .roundToInt()
            .coerceIn(0, NormalizedPoint.NORMALIZED_MAX)
        val normY = (((rawY - viewport.top) / viewport.height) * 1000f)
            .roundToInt()
            .coerceIn(0, NormalizedPoint.NORMALIZED_MAX)
        return NormalizedPoint(normX, normY)
    }

    fun boxToScreenRect(box: NormalizedBox, viewport: ViewportRect): FloatArray {
        val (left, top) = toScreenPx(
            NormalizedPoint(
                box.x1.coerceIn(0, NormalizedPoint.NORMALIZED_MAX),
                box.y1.coerceIn(0, NormalizedPoint.NORMALIZED_MAX)
            ),
            viewport
        )
        val (right, bottom) = toScreenPx(
            NormalizedPoint(
                box.x2.coerceIn(0, NormalizedPoint.NORMALIZED_MAX),
                box.y2.coerceIn(0, NormalizedPoint.NORMALIZED_MAX)
            ),
            viewport
        )
        return floatArrayOf(left, top, right, bottom)
    }
}
