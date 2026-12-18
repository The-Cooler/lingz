package com.gameagent.assistant.core.vision

import android.graphics.Bitmap
import com.gameagent.assistant.service.accessibility.NormalizedBox
import com.gameagent.assistant.service.accessibility.NormalizedPoint
import com.gameagent.assistant.service.accessibility.ViewportMapper
import com.gameagent.assistant.service.accessibility.ViewportRect
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Bidirectional coordinate transform between a raw screen frame and its 720p canonical frame.
 *
 * Scaling rule:
 * - If `min(rawWidth, rawHeight) > targetShortEdge` (default 720), the shorter edge is scaled
 *   to `targetShortEdge` while preserving aspect ratio.
 * - If `min(rawWidth, rawHeight) <= targetShortEdge`, original dimensions are preserved without
 *   upscaling distortion, and `scaleX == 1f`, `scaleY == 1f` still allow exact back-projection.
 */
data class CanonicalFrameTransform(
    val rawWidth: Int,
    val rawHeight: Int,
    val targetWidth: Int,
    val targetHeight: Int
) {
    init {
        require(rawWidth > 0 && rawHeight > 0) {
            "Raw frame dimensions must be positive: ${rawWidth}x${rawHeight}"
        }
        require(targetWidth > 0 && targetHeight > 0) {
            "Canonical frame dimensions must be positive: ${targetWidth}x${targetHeight}"
        }
    }

    val scaleX: Float
        get() = rawWidth.toFloat() / targetWidth.toFloat()

    val scaleY: Float
        get() = rawHeight.toFloat() / targetHeight.toFloat()

    val canonicalViewport: ViewportRect
        get() = ViewportRect(left = 0, top = 0, width = targetWidth, height = targetHeight)

    val rawViewport: ViewportRect
        get() = ViewportRect(left = 0, top = 0, width = rawWidth, height = rawHeight)

    /**
     * Converts a point in canonical (720p) pixel space back to raw screen pixel coordinates
     * using `raw / target` ratios, clamped to `[0, rawWidth - 1]` x `[0, rawHeight - 1]`.
     */
    fun canonicalToRaw(canonicalX: Float, canonicalY: Float): Pair<Float, Float> {
        val rawX = (canonicalX * scaleX).coerceIn(0f, (rawWidth - 1).toFloat())
        val rawY = (canonicalY * scaleY).coerceIn(0f, (rawHeight - 1).toFloat())
        return rawX to rawY
    }

    /**
     * Converts a point in raw screen pixel space into canonical (720p) pixel coordinates,
     * clamped to `[0, targetWidth - 1]` x `[0, targetHeight - 1]`.
     */
    fun rawToCanonical(rawX: Float, rawY: Float): Pair<Float, Float> {
        val canonicalX = (rawX / scaleX).coerceIn(0f, (targetWidth - 1).toFloat())
        val canonicalY = (rawY / scaleY).coerceIn(0f, (targetHeight - 1).toFloat())
        return canonicalX to canonicalY
    }

    /**
     * Projects a `[0..1000]` normalized point onto canonical frame pixel coordinates.
     */
    fun normalizedPointToCanonical(point: NormalizedPoint): Pair<Float, Float> {
        return ViewportMapper.toScreenPx(point, canonicalViewport)
    }

    /**
     * Projects `[0..1000]` normalized coordinates onto canonical frame pixel coordinates.
     */
    fun normalizedPointToCanonical(normX: Int, normY: Int): Pair<Float, Float> {
        return ViewportMapper.toScreenPx(
            NormalizedPoint(
                x = normX.coerceIn(0, NormalizedPoint.NORMALIZED_MAX),
                y = normY.coerceIn(0, NormalizedPoint.NORMALIZED_MAX)
            ),
            canonicalViewport
        )
    }

    /**
     * Converts a canonical pixel coordinate into a `[0..1000]` [NormalizedPoint] aligned with
     * [targetViewport] (defaulting to the full raw frame) via `raw / target` back-projection.
     */
    fun canonicalToViewportNormalized(
        canonicalX: Float,
        canonicalY: Float,
        targetViewport: ViewportRect = rawViewport
    ): NormalizedPoint {
        val (rawX, rawY) = canonicalToRaw(canonicalX, canonicalY)
        return ViewportMapper.toNormalized(rawX, rawY, targetViewport)
    }

    /**
     * Projects a `[0..1000]` [NormalizedBox] into canonical pixel bounds `[left, top, right, bottom]`.
     */
    fun normalizedBoxToCanonicalRect(box: NormalizedBox): FloatArray {
        return ViewportMapper.boxToScreenRect(box, canonicalViewport)
    }

    /**
     * Converts canonical pixel bounds `[left, top, right, bottom]` into a `[0..1000]` [NormalizedBox].
     */
    fun canonicalBoxToNormalized(
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        label: String = ""
    ): NormalizedBox {
        val clampedLeft = minOf(left, right)
        val clampedRight = maxOf(left, right)
        val clampedTop = minOf(top, bottom)
        val clampedBottom = maxOf(top, bottom)
        val topLeft = ViewportMapper.toNormalized(clampedLeft, clampedTop, canonicalViewport)
        val bottomRight = ViewportMapper.toNormalized(clampedRight, clampedBottom, canonicalViewport)
        return NormalizedBox(
            x1 = minOf(topLeft.x, bottomRight.x),
            y1 = minOf(topLeft.y, bottomRight.y),
            x2 = maxOf(topLeft.x, bottomRight.x),
            y2 = maxOf(topLeft.y, bottomRight.y),
            label = label
        )
    }
}

/**
 * Holds a 720p canonicalized [Bitmap] together with its [CanonicalFrameTransform].
 * Call [recycleIfOwned] when done so newly allocated scaled bitmaps are promptly released
 * without recycling an unchanged caller-owned source bitmap prematurely.
 */
data class CanonicalFrame(
    val bitmap: Bitmap,
    val transform: CanonicalFrameTransform,
    val ownsBitmap: Boolean
) {
    fun recycleIfOwned() {
        if (ownsBitmap && !bitmap.isRecycled) {
            bitmap.recycle()
        }
    }
}

object CanonicalFrameScaler {
    const val DEFAULT_TARGET_SHORT_EDGE = 720

    /**
     * Computes target `(width, height)` for canonical 720p short-edge scaling.
     * Preserves original dimensions when `min(rawWidth, rawHeight) <= targetShortEdge`
     * to avoid upscaling blur, while maintaining exact `raw / target` ratios.
     */
    fun computeTargetDimensions(
        rawWidth: Int,
        rawHeight: Int,
        targetShortEdge: Int = DEFAULT_TARGET_SHORT_EDGE
    ): Pair<Int, Int> {
        require(rawWidth > 0 && rawHeight > 0) {
            "Raw frame dimensions must be positive: ${rawWidth}x${rawHeight}"
        }
        require(targetShortEdge > 0) {
            "targetShortEdge must be positive: $targetShortEdge"
        }

        val shortEdge = min(rawWidth, rawHeight)
        if (shortEdge <= targetShortEdge) {
            return rawWidth to rawHeight
        }

        val scale = targetShortEdge.toDouble() / shortEdge.toDouble()
        return if (rawWidth <= rawHeight) {
            val targetH = (rawHeight * scale).roundToInt().coerceAtLeast(1)
            targetShortEdge to targetH
        } else {
            val targetW = (rawWidth * scale).roundToInt().coerceAtLeast(1)
            targetW to targetShortEdge
        }
    }

    /**
     * Computes [CanonicalFrameTransform] for raw dimensions without requiring a [Bitmap].
     */
    fun computeTransform(
        rawWidth: Int,
        rawHeight: Int,
        targetShortEdge: Int = DEFAULT_TARGET_SHORT_EDGE
    ): CanonicalFrameTransform {
        val (targetWidth, targetHeight) = computeTargetDimensions(
            rawWidth = rawWidth,
            rawHeight = rawHeight,
            targetShortEdge = targetShortEdge
        )
        return CanonicalFrameTransform(
            rawWidth = rawWidth,
            rawHeight = rawHeight,
            targetWidth = targetWidth,
            targetHeight = targetHeight
        )
    }

    /**
     * Scales [source] so its short edge is 720px (or keeps original size if already `<= 720px`).
     */
    fun scaleBitmapTo720p(
        source: Bitmap,
        targetShortEdge: Int = DEFAULT_TARGET_SHORT_EDGE
    ): CanonicalFrame {
        require(!source.isRecycled) { "Source bitmap is already recycled" }
        val transform = computeTransform(
            rawWidth = source.width,
            rawHeight = source.height,
            targetShortEdge = targetShortEdge
        )
        if (transform.targetWidth == source.width && transform.targetHeight == source.height) {
            return CanonicalFrame(
                bitmap = source,
                transform = transform,
                ownsBitmap = false
            )
        }
        val scaled = Bitmap.createScaledBitmap(
            source,
            transform.targetWidth,
            transform.targetHeight,
            true
        )
        return CanonicalFrame(
            bitmap = scaled,
            transform = transform,
            ownsBitmap = true
        )
    }
}
