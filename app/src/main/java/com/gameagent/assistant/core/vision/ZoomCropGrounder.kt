package com.gameagent.assistant.core.vision

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.Base64
import com.gameagent.assistant.core.config.ValidatedConfig
import com.gameagent.assistant.core.network.CompactProtocolIncompatibleException
import com.gameagent.assistant.core.network.GroundingBox
import com.gameagent.assistant.core.network.GroundingOnlyResult
import com.gameagent.assistant.core.network.PrivateNetworkPolicyException
import com.gameagent.assistant.core.network.VlmActionDecision
import com.gameagent.assistant.core.network.VlmActionType
import com.gameagent.assistant.core.utg.PixelBuffer
import com.gameagent.assistant.service.accessibility.NormalizedPoint
import com.gameagent.assistant.service.accessibility.ViewportMapper
import com.gameagent.assistant.service.accessibility.ViewportRect
import kotlinx.coroutines.CancellationException
import java.io.ByteArrayOutputStream
import kotlin.math.floor
import kotlin.math.roundToInt

data class ZoomCropWindow(
    val left: Int,
    val top: Int,
    val width: Int,
    val height: Int,
    val rawWidth: Int,
    val rawHeight: Int
) {
    init {
        require(rawWidth > 0 && rawHeight > 0) {
            "原始截图尺寸必须为正数: ${rawWidth}x${rawHeight}"
        }
        require(width > 0 && height > 0) {
            "裁剪窗口尺寸必须为正数: ${width}x${height}"
        }
        require(left >= 0 && top >= 0 && left + width <= rawWidth && top + height <= rawHeight) {
            "裁剪窗口越界: ($left, $top, $width, $height) 超出原始图像 ${rawWidth}x${rawHeight}"
        }
    }
}

data class ZoomCropMappedCoordinates(
    val rawCenterX: Float,
    val rawCenterY: Float,
    val fullScreenNormalizedBox: GroundingBox
) {
    fun toViewportNormalizedPoint(targetViewport: ViewportRect): NormalizedPoint =
        ViewportMapper.toNormalized(rawCenterX, rawCenterY, targetViewport)
}

sealed class ZoomCropOutcome {
    data object NotTriggered : ZoomCropOutcome()

    data class Refined(
        val window: ZoomCropWindow,
        val localResult: GroundingOnlyResult,
        val mapped: ZoomCropMappedCoordinates
    ) : ZoomCropOutcome()

    data class FallbackToManualPin(
        val reason: String,
        val window: ZoomCropWindow? = null
    ) : ZoomCropOutcome()
}

/**
 * Coarse-to-Fine Zoom-Crop Grounder.
 *
 * - On-demand trigger ONLY when `action == tap`, once per step (`alreadyZoomedThisStep` guard),
 *   when either `confidence < 0.75f` OR previous pure-vision/game-canvas tap resulted in `C` (no change).
 * - Crops a `300x300` physical pixel window directly from the UNSCALED original high-res screenshot
 *   (edge-clamped, small-screen safe), upscales to `600x600`, overlays a `10x10` positioning grid,
 *   routes to [ValidatedConfig.primaryVisionEndpoint], and back-projects local `[0..1000]` box to
 *   full-screen portrait/landscape physical & normalized coordinates.
 * - Falls back immediately to `need_manual_pin` if refined `confidence < 0.45f` or grounding fails.
 */
object ZoomCropGrounder {

    const val DEFAULT_CROP_SIZE_PX = 300
    const val DEFAULT_UPSCALE_SIZE_PX = 600
    const val GRID_DIVISIONS = 10
    const val TRIGGER_CONFIDENCE_THRESHOLD = 0.75f
    const val MIN_REFINED_CONFIDENCE = 0.45f

    fun shouldTrigger(
        decision: VlmActionDecision,
        alreadyZoomedThisStep: Boolean,
        previousPureVisionTapNoChange: Boolean
    ): Boolean {
        if (alreadyZoomedThisStep) return false
        if (decision.actionType() != VlmActionType.TAP) return false
        if (decision.targetBoxOrNull() == null) return false
        return decision.confidence < TRIGGER_CONFIDENCE_THRESHOLD || previousPureVisionTapNoChange
    }

    fun computeCropWindow(
        rawWidth: Int,
        rawHeight: Int,
        coarseBox: GroundingBox,
        cropSizePx: Int = DEFAULT_CROP_SIZE_PX
    ): ZoomCropWindow {
        require(rawWidth > 0 && rawHeight > 0) {
            "原始截图尺寸必须为正数: ${rawWidth}x${rawHeight}"
        }
        require(cropSizePx > 0) { "cropSizePx 必须为正数: $cropSizePx" }

        val cropW = minOf(cropSizePx, rawWidth)
        val cropH = minOf(cropSizePx, rawHeight)

        val normCenterX = ((coarseBox.x1 + coarseBox.x2) / 2f).coerceIn(0f, 1000f)
        val normCenterY = ((coarseBox.y1 + coarseBox.y2) / 2f).coerceIn(0f, 1000f)

        val rawCenterX = (normCenterX / 1000f) * rawWidth.toFloat()
        val rawCenterY = (normCenterY / 1000f) * rawHeight.toFloat()

        val maxLeft = (rawWidth - cropW).coerceAtLeast(0)
        val maxTop = (rawHeight - cropH).coerceAtLeast(0)
        val left = (rawCenterX - cropW / 2f).roundToInt().coerceIn(0, maxLeft)
        val top = (rawCenterY - cropH / 2f).roundToInt().coerceIn(0, maxTop)

        return ZoomCropWindow(
            left = left,
            top = top,
            width = cropW,
            height = cropH,
            rawWidth = rawWidth,
            rawHeight = rawHeight
        )
    }

    fun mapLocalToFullScreen(
        window: ZoomCropWindow,
        localBox: GroundingBox
    ): ZoomCropMappedCoordinates {
        val rawX1 = (window.left + (localBox.x1 / 1000f) * window.width).coerceIn(0f, window.rawWidth.toFloat())
        val rawY1 = (window.top + (localBox.y1 / 1000f) * window.height).coerceIn(0f, window.rawHeight.toFloat())
        val rawX2 = (window.left + (localBox.x2 / 1000f) * window.width).coerceIn(0f, window.rawWidth.toFloat())
        val rawY2 = (window.top + (localBox.y2 / 1000f) * window.height).coerceIn(0f, window.rawHeight.toFloat())

        val localCenterX = (localBox.x1 + localBox.x2) / 2f
        val localCenterY = (localBox.y1 + localBox.y2) / 2f
        val rawCenterX = (window.left + (localCenterX / 1000f) * window.width)
            .coerceIn(0f, (window.rawWidth - 1).coerceAtLeast(0).toFloat())
        val rawCenterY = (window.top + (localCenterY / 1000f) * window.height)
            .coerceIn(0f, (window.rawHeight - 1).coerceAtLeast(0).toFloat())

        val normX1 = ((rawX1 / window.rawWidth.toFloat()) * 1000f).roundToInt().coerceIn(0, 1000)
        val normY1 = ((rawY1 / window.rawHeight.toFloat()) * 1000f).roundToInt().coerceIn(0, 1000)
        val normX2 = ((rawX2 / window.rawWidth.toFloat()) * 1000f).roundToInt().coerceIn(normX1, 1000)
        val normY2 = ((rawY2 / window.rawHeight.toFloat()) * 1000f).roundToInt().coerceIn(normY1, 1000)

        return ZoomCropMappedCoordinates(
            rawCenterX = rawCenterX,
            rawCenterY = rawCenterY,
            fullScreenNormalizedBox = GroundingBox(normX1, normY1, normX2, normY2)
        )
    }

    /**
     * Pure-Kotlin crop + bilinear upscale + faint 10x10 positioning grid overlay on [PixelBuffer],
     * enabling full JVM verification without Android Bitmap dependencies.
     */
    fun cropAndRenderGrid(
        rawBuffer: PixelBuffer,
        window: ZoomCropWindow,
        outputSize: Int = DEFAULT_UPSCALE_SIZE_PX
    ): PixelBuffer {
        require(rawBuffer.width == window.rawWidth && rawBuffer.height == window.rawHeight) {
            "PixelBuffer 尺寸 (${rawBuffer.width}x${rawBuffer.height}) 与窗口原始尺寸 (${window.rawWidth}x${window.rawHeight}) 不一致"
        }
        require(outputSize >= GRID_DIVISIONS) { "outputSize 必须 >= $GRID_DIVISIONS: $outputSize" }

        val outPixels = IntArray(outputSize * outputSize)
        val srcPixels = rawBuffer.argbPixels
        val srcStride = rawBuffer.width

        val scaleX = window.width.toFloat() / outputSize.toFloat()
        val scaleY = window.height.toFloat() / outputSize.toFloat()

        for (dy in 0 until outputSize) {
            val fy = window.top + ((dy + 0.5f) * scaleY - 0.5f)
            val y0 = floor(fy).toInt().coerceIn(window.top, window.top + window.height - 1)
            val y1 = (y0 + 1).coerceAtMost(window.top + window.height - 1)
            val wy = (fy - y0).coerceIn(0f, 1f)

            val outRow = dy * outputSize
            val srcRow0 = y0 * srcStride
            val srcRow1 = y1 * srcStride

            for (dx in 0 until outputSize) {
                val fx = window.left + ((dx + 0.5f) * scaleX - 0.5f)
                val x0 = floor(fx).toInt().coerceIn(window.left, window.left + window.width - 1)
                val x1 = (x0 + 1).coerceAtMost(window.left + window.width - 1)
                val wx = (fx - x0).coerceIn(0f, 1f)

                outPixels[outRow + dx] = bilerpArgb(
                    c00 = srcPixels[srcRow0 + x0],
                    c10 = srcPixels[srcRow0 + x1],
                    c01 = srcPixels[srcRow1 + x0],
                    c11 = srcPixels[srcRow1 + x1],
                    wx = wx,
                    wy = wy
                )
            }
        }

        // Overlay faint 10x10 positioning grid lines (at every 1/10th division)
        for (div in 1 until GRID_DIVISIONS) {
            val lineCoord = (div * outputSize) / GRID_DIVISIONS
            for (i in 0 until outputSize) {
                val hIdx = lineCoord * outputSize + i
                outPixels[hIdx] = blendWhiteLine(outPixels[hIdx], alpha = 0.35f)
                val vIdx = i * outputSize + lineCoord
                outPixels[vIdx] = blendWhiteLine(outPixels[vIdx], alpha = 0.35f)
            }
        }

        return PixelBuffer(width = outputSize, height = outputSize, argbPixels = outPixels)
    }

    /**
     * Android runtime crop + upscale to 600x600 + faint 10x10 coordinate grid + Base64 JPEG encoding.
     * Always crops from the unscaled [rawBitmap] and immediately recycles temporary bitmaps.
     */
    fun cropAndEncodeBitmapBase64Jpeg(
        rawBitmap: Bitmap,
        window: ZoomCropWindow,
        outputSize: Int = DEFAULT_UPSCALE_SIZE_PX
    ): String {
        require(!rawBitmap.isRecycled) { "原始截图已回收，无法执行局部放大裁剪" }
        require(rawBitmap.width == window.rawWidth && rawBitmap.height == window.rawHeight) {
            "Bitmap 尺寸 (${rawBitmap.width}x${rawBitmap.height}) 与窗口原始尺寸 (${window.rawWidth}x${window.rawHeight}) 不一致"
        }

        var cropped: Bitmap? = null
        var upscaled: Bitmap? = null
        var canvasBitmap: Bitmap? = null
        try {
            cropped = Bitmap.createBitmap(rawBitmap, window.left, window.top, window.width, window.height)
            upscaled = if (cropped.width == outputSize && cropped.height == outputSize) {
                cropped
            } else {
                Bitmap.createScaledBitmap(cropped, outputSize, outputSize, true)
            }
            canvasBitmap = if (upscaled.isMutable && upscaled.config == Bitmap.Config.ARGB_8888) {
                upscaled
            } else {
                upscaled.copy(Bitmap.Config.ARGB_8888, true)
            }

            drawGridOverlayOnBitmap(canvasBitmap, outputSize)

            val baos = ByteArrayOutputStream()
            if (!canvasBitmap.compress(Bitmap.CompressFormat.JPEG, 88, baos)) {
                throw IllegalStateException("局部放大图像 JPEG 编码失败")
            }
            return Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
        } finally {
            if (canvasBitmap != null && canvasBitmap !== upscaled && canvasBitmap !== cropped && !canvasBitmap.isRecycled) {
                canvasBitmap.recycle()
            }
            if (upscaled != null && upscaled !== cropped && !upscaled.isRecycled) {
                upscaled.recycle()
            }
            if (cropped != null && !cropped.isRecycled) {
                cropped.recycle()
            }
        }
    }

    suspend fun refineTap(
        config: ValidatedConfig,
        rawWidth: Int,
        rawHeight: Int,
        coarseDecision: VlmActionDecision,
        alreadyZoomedThisStep: Boolean,
        previousPureVisionTapNoChange: Boolean,
        encodeZoomCropJpeg: (ZoomCropWindow) -> String,
        locateZoomCropTarget: suspend (
            config: ValidatedConfig,
            zoomedCropBase64Jpeg: String,
            targetDescription: String
        ) -> GroundingOnlyResult
    ): ZoomCropOutcome {
        if (!shouldTrigger(coarseDecision, alreadyZoomedThisStep, previousPureVisionTapNoChange)) {
            return ZoomCropOutcome.NotTriggered
        }
        val coarseBox = coarseDecision.targetBoxOrNull() ?: return ZoomCropOutcome.NotTriggered
        val window = computeCropWindow(
            rawWidth = rawWidth,
            rawHeight = rawHeight,
            coarseBox = coarseBox
        )

        val zoomedJpeg = try {
            encodeZoomCropJpeg(window)
        } catch (e: CancellationException) {
            throw e
        } catch (err: Exception) {
            return ZoomCropOutcome.FallbackToManualPin(
                reason = "局部画面裁剪失败，请点击屏幕手动标点（${err.message ?: "采图异常"}）",
                window = window
            )
        }

        val targetDesc = coarseDecision.thought.ifBlank { "画面中的目标点击控件" }
        val localResult = try {
            locateZoomCropTarget(config, zoomedJpeg, targetDesc)
        } catch (e: CancellationException) {
            throw e
        } catch (e: CompactProtocolIncompatibleException) {
            throw e
        } catch (e: PrivateNetworkPolicyException) {
            throw e
        } catch (err: Exception) {
            return ZoomCropOutcome.FallbackToManualPin(
                reason = "局部精细识别失败，请点击屏幕手动标点：${coarseDecision.thought}",
                window = window
            )
        }

        if (localResult.confidence < MIN_REFINED_CONFIDENCE) {
            return ZoomCropOutcome.FallbackToManualPin(
                reason = "局部精细确认后仍无法确定位置，请点击屏幕手动标点：${localResult.thought.ifBlank { coarseDecision.thought }}",
                window = window
            )
        }

        val mapped = mapLocalToFullScreen(window, localResult.toGroundingBox())
        return ZoomCropOutcome.Refined(
            window = window,
            localResult = localResult,
            mapped = mapped
        )
    }

    private fun drawGridOverlayOnBitmap(bitmap: Bitmap, size: Int) {
        val canvas = Canvas(bitmap)
        val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(90, 0, 0, 0)
            strokeWidth = 2f
            style = Paint.Style.STROKE
        }
        val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(120, 255, 255, 255)
            strokeWidth = 1f
            style = Paint.Style.STROKE
        }
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(190, 255, 255, 255)
            textSize = 14f
            setShadowLayer(2f, 1f, 1f, Color.argb(180, 0, 0, 0))
        }

        for (div in 1 until GRID_DIVISIONS) {
            val pos = (div * size) / GRID_DIVISIONS.toFloat()
            canvas.drawLine(pos, 0f, pos, size.toFloat(), shadowPaint)
            canvas.drawLine(pos, 0f, pos, size.toFloat(), linePaint)
            canvas.drawLine(0f, pos, size.toFloat(), pos, shadowPaint)
            canvas.drawLine(0f, pos, size.toFloat(), pos, linePaint)

            val label = (div * 100).toString()
            canvas.drawText(label, pos + 2f, 14f, textPaint)
            canvas.drawText(label, 2f, pos - 2f, textPaint)
        }
    }

    private fun bilerpArgb(c00: Int, c10: Int, c01: Int, c11: Int, wx: Float, wy: Float): Int {
        val invX = 1f - wx
        val invY = 1f - wy
        val w00 = invX * invY
        val w10 = wx * invY
        val w01 = invX * wy
        val w11 = wx * wy

        val a = (((c00 ushr 24) and 0xFF) * w00 + ((c10 ushr 24) and 0xFF) * w10 +
            ((c01 ushr 24) and 0xFF) * w01 + ((c11 ushr 24) and 0xFF) * w11).roundToInt().coerceIn(0, 255)
        val r = (((c00 ushr 16) and 0xFF) * w00 + ((c10 ushr 16) and 0xFF) * w10 +
            ((c01 ushr 16) and 0xFF) * w01 + ((c11 ushr 16) and 0xFF) * w11).roundToInt().coerceIn(0, 255)
        val g = (((c00 ushr 8) and 0xFF) * w00 + ((c10 ushr 8) and 0xFF) * w10 +
            ((c01 ushr 8) and 0xFF) * w01 + ((c11 ushr 8) and 0xFF) * w11).roundToInt().coerceIn(0, 255)
        val b = ((c00 and 0xFF) * w00 + (c10 and 0xFF) * w10 +
            (c01 and 0xFF) * w01 + (c11 and 0xFF) * w11).roundToInt().coerceIn(0, 255)
        return (a shl 24) or (r shl 16) or (g shl 8) or b
    }

    private fun blendWhiteLine(argb: Int, alpha: Float): Int {
        val a = (argb ushr 24) and 0xFF
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        val nr = (r * (1f - alpha) + 255f * alpha).roundToInt().coerceIn(0, 255)
        val ng = (g * (1f - alpha) + 255f * alpha).roundToInt().coerceIn(0, 255)
        val nb = (b * (1f - alpha) + 255f * alpha).roundToInt().coerceIn(0, 255)
        return (a shl 24) or (nr shl 16) or (ng shl 8) or nb
    }
}
