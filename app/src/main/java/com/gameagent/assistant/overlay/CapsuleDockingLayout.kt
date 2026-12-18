package com.gameagent.assistant.overlay

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.roundToInt

data class ScreenInsets(
    val top: Int = 0,
    val bottom: Int = 0,
    val left: Int = 0,
    val right: Int = 0
) {
    init {
        require(top >= 0 && bottom >= 0 && left >= 0 && right >= 0) {
            "ScreenInsets must be non-negative: $this"
        }
    }
}

enum class DockEdge {
    LEFT,
    RIGHT,
    TOP
}

data class DockedPosition(
    val x: Int,
    val y: Int,
    val edge: DockEdge
)

/**
 * Pure-Kotlin layout & edge-docking calculator for the Skydive-style floating capsule
 * and expanded panel. Handles portrait/landscape defaults, landscape joystick & skill-pad
 * control-zone avoidance, drag-release edge snapping, and rotation recomputation.
 */
object CapsuleDockingLayout {

    const val DEFAULT_MARGIN_PX = 24
    const val LANDSCAPE_LEFT_ZONE_MAX_X_RATIO = 0.36f
    const val LANDSCAPE_RIGHT_ZONE_MIN_X_RATIO = 0.64f
    const val LANDSCAPE_CONTROL_ZONE_MIN_Y_RATIO = 0.45f

    private const val PORTRAIT_DEFAULT_Y_RATIO = 0.22f
    private const val LANDSCAPE_DEFAULT_CENTER_X_RATIO = 0.54f

    private data class SafeBounds(
        val minX: Int,
        val maxX: Int,
        val minY: Int,
        val maxY: Int
    )

    fun landscapeLeftControlZone(screenWidth: Int, screenHeight: Int): ScreenRect {
        val w = screenWidth.coerceAtLeast(1).toFloat()
        val h = screenHeight.coerceAtLeast(1).toFloat()
        return ScreenRect(
            left = 0f,
            top = h * LANDSCAPE_CONTROL_ZONE_MIN_Y_RATIO,
            right = w * LANDSCAPE_LEFT_ZONE_MAX_X_RATIO,
            bottom = h
        )
    }

    fun landscapeRightControlZone(screenWidth: Int, screenHeight: Int): ScreenRect {
        val w = screenWidth.coerceAtLeast(1).toFloat()
        val h = screenHeight.coerceAtLeast(1).toFloat()
        return ScreenRect(
            left = w * LANDSCAPE_RIGHT_ZONE_MIN_X_RATIO,
            top = h * LANDSCAPE_CONTROL_ZONE_MIN_Y_RATIO,
            right = w,
            bottom = h
        )
    }

    fun isInLandscapeGameControlZone(
        rect: ScreenRect,
        screenWidth: Int,
        screenHeight: Int
    ): Boolean {
        if (screenWidth <= screenHeight || screenWidth <= 0 || screenHeight <= 0) {
            return false
        }
        val leftZone = landscapeLeftControlZone(screenWidth, screenHeight)
        val rightZone = landscapeRightControlZone(screenWidth, screenHeight)
        return rectsStrictlyIntersect(rect, leftZone) || rectsStrictlyIntersect(rect, rightZone)
    }

    fun isInLandscapeGameControlZone(
        x: Int,
        y: Int,
        width: Int,
        height: Int,
        screenWidth: Int,
        screenHeight: Int
    ): Boolean {
        val safeW = width.coerceAtLeast(1)
        val safeH = height.coerceAtLeast(1)
        val rect = ScreenRect(
            left = x.toFloat(),
            top = y.toFloat(),
            right = (x + safeW).toFloat(),
            bottom = (y + safeH).toFloat()
        )
        return isInLandscapeGameControlZone(rect, screenWidth, screenHeight)
    }

    fun defaultPosition(
        screenWidth: Int,
        screenHeight: Int,
        viewWidth: Int,
        viewHeight: Int,
        insets: ScreenInsets = ScreenInsets(),
        marginPx: Int = DEFAULT_MARGIN_PX
    ): DockedPosition {
        val bounds = computeSafeBounds(screenWidth, screenHeight, viewWidth, viewHeight, insets, marginPx)
        if (screenWidth <= screenHeight) {
            val targetY = (insets.top + (screenHeight * PORTRAIT_DEFAULT_Y_RATIO).roundToInt())
                .coerceIn(bounds.minY, bounds.maxY)
            return DockedPosition(
                x = bounds.maxX,
                y = targetY,
                edge = DockEdge.RIGHT
            )
        }

        val safeViewW = viewWidth.coerceAtLeast(1)
        val midMinX = ceil(screenWidth * LANDSCAPE_LEFT_ZONE_MAX_X_RATIO).toInt()
            .coerceIn(bounds.minX, bounds.maxX)
        val midMaxX = (floor(screenWidth * LANDSCAPE_RIGHT_ZONE_MIN_X_RATIO).toInt() - safeViewW)
            .coerceIn(bounds.minX, bounds.maxX)
        val preferredX = (screenWidth * LANDSCAPE_DEFAULT_CENTER_X_RATIO - safeViewW / 2f).roundToInt()
        val targetX = if (midMinX <= midMaxX) {
            preferredX.coerceIn(midMinX, midMaxX)
        } else {
            preferredX.coerceIn(bounds.minX, bounds.maxX)
        }
        return DockedPosition(
            x = targetX,
            y = bounds.minY,
            edge = DockEdge.TOP
        )
    }

    fun snapToNearestSafeEdge(
        currentX: Int,
        currentY: Int,
        screenWidth: Int,
        screenHeight: Int,
        viewWidth: Int,
        viewHeight: Int,
        insets: ScreenInsets = ScreenInsets(),
        marginPx: Int = DEFAULT_MARGIN_PX
    ): DockedPosition {
        val bounds = computeSafeBounds(screenWidth, screenHeight, viewWidth, viewHeight, insets, marginPx)
        val clampedX = currentX.coerceIn(bounds.minX, bounds.maxX)
        val clampedY = currentY.coerceIn(bounds.minY, bounds.maxY)
        val safeViewW = viewWidth.coerceAtLeast(1)
        val safeViewH = viewHeight.coerceAtLeast(1)
        val margin = marginPx.coerceAtLeast(0)

        if (screenWidth <= screenHeight) {
            val centerX = clampedX + safeViewW / 2f
            val midX = (bounds.minX + bounds.maxX + safeViewW) / 2f
            val distTop = clampedY - bounds.minY
            val distLeft = clampedX - bounds.minX
            val distRight = bounds.maxX - clampedX
            val inCenterBand = centerX in (screenWidth * 0.30f)..(screenWidth * 0.70f)
            if (inCenterBand && distTop <= margin && distTop < minOf(distLeft, distRight)) {
                return DockedPosition(x = clampedX, y = bounds.minY, edge = DockEdge.TOP)
            }
            return if (centerX <= midX) {
                DockedPosition(x = bounds.minX, y = clampedY, edge = DockEdge.LEFT)
            } else {
                DockedPosition(x = bounds.maxX, y = clampedY, edge = DockEdge.RIGHT)
            }
        }

        val controlZoneTopPx = floor(screenHeight * LANDSCAPE_CONTROL_ZONE_MIN_Y_RATIO).toInt()
        val maxAboveControlY = controlZoneTopPx - safeViewH
        val candidates = mutableListOf<DockedPosition>()

        val topY = bounds.minY
        val topCandidate = if (!isInLandscapeGameControlZone(clampedX, topY, safeViewW, safeViewH, screenWidth, screenHeight)) {
            DockedPosition(clampedX, topY, DockEdge.TOP)
        } else {
            val midMinX = ceil(screenWidth * LANDSCAPE_LEFT_ZONE_MAX_X_RATIO).toInt()
                .coerceIn(bounds.minX, bounds.maxX)
            val midMaxX = (floor(screenWidth * LANDSCAPE_RIGHT_ZONE_MIN_X_RATIO).toInt() - safeViewW)
                .coerceIn(bounds.minX, bounds.maxX)
            val safeTopX = if (midMinX <= midMaxX) clampedX.coerceIn(midMinX, midMaxX) else clampedX
            DockedPosition(safeTopX, topY, DockEdge.TOP)
        }
        if (!isInLandscapeGameControlZone(topCandidate.x, topCandidate.y, safeViewW, safeViewH, screenWidth, screenHeight)) {
            candidates += topCandidate
        }

        if (maxAboveControlY >= bounds.minY) {
            val safeSideY = clampedY.coerceIn(bounds.minY, maxAboveControlY.coerceAtMost(bounds.maxY))
            val leftCandidate = DockedPosition(bounds.minX, safeSideY, DockEdge.LEFT)
            if (!isInLandscapeGameControlZone(leftCandidate.x, leftCandidate.y, safeViewW, safeViewH, screenWidth, screenHeight)) {
                candidates += leftCandidate
            }
            val rightCandidate = DockedPosition(bounds.maxX, safeSideY, DockEdge.RIGHT)
            if (!isInLandscapeGameControlZone(rightCandidate.x, rightCandidate.y, safeViewW, safeViewH, screenWidth, screenHeight)) {
                candidates += rightCandidate
            }
        }

        if (candidates.isEmpty()) {
            return defaultPosition(screenWidth, screenHeight, viewWidth, viewHeight, insets, marginPx)
        }

        return candidates.minBy { candidate ->
            hypot((candidate.x - clampedX).toDouble(), (candidate.y - clampedY).toDouble())
        }
    }

    fun clampExpandedPosition(
        currentX: Int,
        currentY: Int,
        screenWidth: Int,
        screenHeight: Int,
        viewWidth: Int,
        viewHeight: Int,
        insets: ScreenInsets = ScreenInsets(),
        marginPx: Int = DEFAULT_MARGIN_PX
    ): DockedPosition {
        val bounds = computeSafeBounds(screenWidth, screenHeight, viewWidth, viewHeight, insets, marginPx)
        val x = currentX.coerceIn(bounds.minX, bounds.maxX)
        val y = currentY.coerceIn(bounds.minY, bounds.maxY)
        val edge = when {
            screenWidth > screenHeight && y <= bounds.minY + marginPx.coerceAtLeast(0) -> DockEdge.TOP
            x - bounds.minX <= bounds.maxX - x -> DockEdge.LEFT
            else -> DockEdge.RIGHT
        }
        return DockedPosition(x = x, y = y, edge = edge)
    }

    fun recomputeOnScreenChange(
        prevX: Int,
        prevY: Int,
        prevWidth: Int,
        prevHeight: Int,
        newWidth: Int,
        newHeight: Int,
        viewWidth: Int,
        viewHeight: Int,
        insets: ScreenInsets = ScreenInsets(),
        isCollapsed: Boolean,
        marginPx: Int = DEFAULT_MARGIN_PX
    ): DockedPosition {
        val wasLandscape = prevWidth > prevHeight
        val isLandscape = newWidth > newHeight

        if (isCollapsed) {
            if (wasLandscape != isLandscape) {
                return defaultPosition(newWidth, newHeight, viewWidth, viewHeight, insets, marginPx)
            }
            val ratioX = if (prevWidth > 0) prevX.toFloat() / prevWidth.toFloat() else 0f
            val ratioY = if (prevHeight > 0) prevY.toFloat() / prevHeight.toFloat() else 0f
            return snapToNearestSafeEdge(
                currentX = (ratioX * newWidth).roundToInt(),
                currentY = (ratioY * newHeight).roundToInt(),
                screenWidth = newWidth,
                screenHeight = newHeight,
                viewWidth = viewWidth,
                viewHeight = viewHeight,
                insets = insets,
                marginPx = marginPx
            )
        }

        if (!wasLandscape && isLandscape) {
            val bounds = computeSafeBounds(newWidth, newHeight, viewWidth, viewHeight, insets, marginPx)
            val centerX = ((newWidth - viewWidth) / 2f).roundToInt().coerceIn(bounds.minX, bounds.maxX)
            return clampExpandedPosition(
                currentX = centerX,
                currentY = bounds.minY,
                screenWidth = newWidth,
                screenHeight = newHeight,
                viewWidth = viewWidth,
                viewHeight = viewHeight,
                insets = insets,
                marginPx = marginPx
            )
        }

        val ratioX = if (prevWidth > 0) prevX.toFloat() / prevWidth.toFloat() else 0f
        val ratioY = if (prevHeight > 0) prevY.toFloat() / prevHeight.toFloat() else 0f
        return clampExpandedPosition(
            currentX = (ratioX * newWidth).roundToInt(),
            currentY = (ratioY * newHeight).roundToInt(),
            screenWidth = newWidth,
            screenHeight = newHeight,
            viewWidth = viewWidth,
            viewHeight = viewHeight,
            insets = insets,
            marginPx = marginPx
        )
    }

    private fun computeSafeBounds(
        screenWidth: Int,
        screenHeight: Int,
        viewWidth: Int,
        viewHeight: Int,
        insets: ScreenInsets,
        marginPx: Int
    ): SafeBounds {
        val safeScreenW = screenWidth.coerceAtLeast(1)
        val safeScreenH = screenHeight.coerceAtLeast(1)
        val clampedViewW = viewWidth.coerceAtLeast(0).coerceAtMost(safeScreenW)
        val clampedViewH = viewHeight.coerceAtLeast(0).coerceAtMost(safeScreenH)
        val margin = marginPx.coerceAtLeast(0)

        val maxPossibleX = (safeScreenW - clampedViewW).coerceAtLeast(0)
        val maxPossibleY = (safeScreenH - clampedViewH).coerceAtLeast(0)

        val rawMinX = (insets.left + margin).coerceIn(0, maxPossibleX)
        val rawMaxX = (safeScreenW - insets.right - margin - clampedViewW).coerceIn(0, maxPossibleX)
        val availLeft = insets.left.coerceIn(0, maxPossibleX)
        val availRight = (safeScreenW - insets.right - clampedViewW).coerceIn(0, maxPossibleX)
        val (minX, maxX) = resolveAxisBounds(rawMinX, rawMaxX, availLeft, availRight, safeScreenW, clampedViewW, maxPossibleX)

        val rawMinY = (insets.top + margin).coerceIn(0, maxPossibleY)
        val rawMaxY = (safeScreenH - insets.bottom - margin - clampedViewH).coerceIn(0, maxPossibleY)
        val availTop = insets.top.coerceIn(0, maxPossibleY)
        val availBottom = (safeScreenH - insets.bottom - clampedViewH).coerceIn(0, maxPossibleY)
        val (minY, maxY) = resolveAxisBounds(rawMinY, rawMaxY, availTop, availBottom, safeScreenH, clampedViewH, maxPossibleY)

        return SafeBounds(minX = minX, maxX = maxX, minY = minY, maxY = maxY)
    }

    private fun resolveAxisBounds(
        rawMin: Int,
        rawMax: Int,
        availMin: Int,
        availMax: Int,
        screenDim: Int,
        viewDim: Int,
        maxPossible: Int
    ): Pair<Int, Int> {
        return when {
            rawMin <= rawMax -> rawMin to rawMax
            availMin <= availMax -> availMin to availMax
            else -> {
                val centered = ((screenDim - viewDim) / 2).coerceIn(0, maxPossible)
                centered to centered
            }
        }
    }

    private fun rectsStrictlyIntersect(a: ScreenRect, b: ScreenRect): Boolean {
        if (a.isEmpty() || b.isEmpty()) return false
        return a.left < b.right &&
            a.right > b.left &&
            a.top < b.bottom &&
            a.bottom > b.top
    }
}
