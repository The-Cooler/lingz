package com.gameagent.assistant.core.vision

import com.gameagent.assistant.core.network.GroundingBox
import com.gameagent.assistant.core.pipeline.ColorFilterSpec
import com.gameagent.assistant.core.pipeline.ColorRangeSpec
import java.util.ArrayDeque
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

data class PixelRect(
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int
) {
    init {
        require(width >= 0 && height >= 0) { "PixelRect dimensions must be non-negative: ${width}x${height}" }
    }

    val right: Int get() = x + width
    val bottom: Int get() = y + height
    val area: Int get() = width * height
    val centerX: Float get() = x + width / 2f
    val centerY: Float get() = y + height / 2f

    fun intersectionArea(other: PixelRect): Int {
        val ix1 = max(x, other.x)
        val iy1 = max(y, other.y)
        val ix2 = min(right, other.right)
        val iy2 = min(bottom, other.bottom)
        if (ix2 <= ix1 || iy2 <= iy1) return 0
        return (ix2 - ix1) * (iy2 - iy1)
    }

    fun containsPoint(px: Double, py: Double): Boolean {
        return px >= x && px < right && py >= y && py < bottom
    }

    fun toGroundingBox(frameWidth: Int, frameHeight: Int): GroundingBox {
        val w = max(1, frameWidth)
        val h = max(1, frameHeight)
        val x1 = (x.toDouble() / w * 1000.0).roundToInt().coerceIn(0, 1000)
        val y1 = (y.toDouble() / h * 1000.0).roundToInt().coerceIn(0, 1000)
        val x2 = (right.toDouble() / w * 1000.0).roundToInt().coerceIn(x1, 1000)
        val y2 = (bottom.toDouble() / h * 1000.0).roundToInt().coerceIn(y1, 1000)
        return GroundingBox(x1, y1, x2, y2)
    }
}

data class VisionMatchCandidate(
    val pixelRect: PixelRect,
    val normalizedBox: GroundingBox,
    val score: Double,
    val matchCount: Int = 0
)

class RgbImage(
    val width: Int,
    val height: Int,
    val pixels: IntArray
) {
    init {
        require(width > 0 && height > 0) { "Image dimensions must be positive: ${width}x${height}" }
        require(pixels.size >= width * height) {
            "Pixel buffer too small: expected ${width * height}, got ${pixels.size}"
        }
    }

    fun pixel(x: Int, y: Int): Int = pixels[y * width + x]

    fun crop(rect: PixelRect): RgbImage {
        val cx = rect.x.coerceIn(0, width - 1)
        val cy = rect.y.coerceIn(0, height - 1)
        val cw = rect.width.coerceIn(1, width - cx)
        val ch = rect.height.coerceIn(1, height - cy)
        val out = IntArray(cw * ch)
        for (row in 0 until ch) {
            System.arraycopy(pixels, (cy + row) * width + cx, out, row * cw, cw)
        }
        return RgbImage(cw, ch, out)
    }

    companion object {
        fun solid(width: Int, height: Int, r: Int, g: Int, b: Int): RgbImage {
            val px = argb(r, g, b)
            return RgbImage(width, height, IntArray(width * height) { px })
        }

        fun argb(r: Int, g: Int, b: Int, a: Int = 255): Int {
            return ((a and 0xFF) shl 24) or
                ((r and 0xFF) shl 16) or
                ((g and 0xFF) shl 8) or
                (b and 0xFF)
        }

        fun red(px: Int): Int = (px ushr 16) and 0xFF
        fun green(px: Int): Int = (px ushr 8) and 0xFF
        fun blue(px: Int): Int = px and 0xFF
    }
}

/**
 * Pure-Kotlin 720p MaaFramework-grade computer vision algorithms:
 * - 720p canonical scaling
 * - TemplateMatch with pure-green (0,255,0) green_mask & coverage NMS
 * - Multi-scale gradient-histogram FeatureMatch + Lowe Ratio 0.6 + iterative RANSAC DLT Homography
 * - HSV / RGB multi-range ColorMatch + 8-neighborhood connected components
 *
 * Shared between Android production [OpenCvMatcher] (which accelerates pixel ops via OpenCV 4.10 C++)
 * and JVM unit tests running directly on real 2D pixel buffers.
 */
object VisionMatchAlgorithms {

    const val DEFAULT_CANONICAL_SHORT_EDGE = CanonicalFrameScaler.DEFAULT_TARGET_SHORT_EDGE
    const val DEFAULT_LOWE_RATIO = 0.6f
    const val DEFAULT_NMS_OVERLAP_THRESHOLD = 0.50

    fun isPureGreen(px: Int): Boolean {
        return RgbImage.red(px) == 0 && RgbImage.green(px) == 255 && RgbImage.blue(px) == 0
    }

    /**
     * Returns a boolean foreground mask where `true` means active pixel and `false` means
     * pure green `(0, 255, 0)` transparent background.
     */
    fun extractGreenMask(template: RgbImage): BooleanArray {
        val total = template.width * template.height
        val mask = BooleanArray(total)
        for (i in 0 until total) {
            mask[i] = !isPureGreen(template.pixels[i])
        }
        return mask
    }

    fun scaleTo720p(
        image: RgbImage,
        targetShortEdge: Int = DEFAULT_CANONICAL_SHORT_EDGE
    ): Pair<RgbImage, CanonicalFrameTransform> {
        val transform = CanonicalFrameScaler.computeTransform(
            rawWidth = image.width,
            rawHeight = image.height,
            targetShortEdge = targetShortEdge
        )
        if (transform.targetWidth == image.width && transform.targetHeight == image.height) {
            return image to transform
        }
        val resized = resizeBilinear(image, transform.targetWidth, transform.targetHeight)
        return resized to transform
    }

    fun resizeBilinear(image: RgbImage, dstW: Int, dstH: Int): RgbImage {
        require(dstW > 0 && dstH > 0) { "Target dimensions must be positive: ${dstW}x${dstH}" }
        if (dstW == image.width && dstH == image.height) return image
        val out = IntArray(dstW * dstH)
        val scaleX = image.width.toFloat() / dstW.toFloat()
        val scaleY = image.height.toFloat() / dstH.toFloat()
        val maxX = image.width - 1
        val maxY = image.height - 1

        for (y in 0 until dstH) {
            val fy = ((y + 0.5f) * scaleY - 0.5f).coerceIn(0f, maxY.toFloat())
            val y0 = floor(fy).toInt().coerceIn(0, maxY)
            val y1 = (y0 + 1).coerceAtMost(maxY)
            val wy1 = fy - y0
            val wy0 = 1f - wy1

            for (x in 0 until dstW) {
                val fx = ((x + 0.5f) * scaleX - 0.5f).coerceIn(0f, maxX.toFloat())
                val x0 = floor(fx).toInt().coerceIn(0, maxX)
                val x1 = (x0 + 1).coerceAtMost(maxX)
                val wx1 = fx - x0
                val wx0 = 1f - wx1

                val p00 = image.pixel(x0, y0)
                val p10 = image.pixel(x1, y0)
                val p01 = image.pixel(x0, y1)
                val p11 = image.pixel(x1, y1)

                val w00 = wx0 * wy0
                val w10 = wx1 * wy0
                val w01 = wx0 * wy1
                val w11 = wx1 * wy1

                val r = (RgbImage.red(p00) * w00 + RgbImage.red(p10) * w10 +
                    RgbImage.red(p01) * w01 + RgbImage.red(p11) * w11).roundToInt().coerceIn(0, 255)
                val g = (RgbImage.green(p00) * w00 + RgbImage.green(p10) * w10 +
                    RgbImage.green(p01) * w01 + RgbImage.green(p11) * w11).roundToInt().coerceIn(0, 255)
                val b = (RgbImage.blue(p00) * w00 + RgbImage.blue(p10) * w10 +
                    RgbImage.blue(p01) * w01 + RgbImage.blue(p11) * w11).roundToInt().coerceIn(0, 255)

                out[y * dstW + x] = RgbImage.argb(r, g, b)
            }
        }
        return RgbImage(dstW, dstH, out)
    }

    fun resolveRoiPixelRect(roi: GroundingBox, frameWidth: Int, frameHeight: Int): PixelRect {
        val rx = (roi.x1 / 1000.0 * frameWidth).toInt().coerceIn(0, frameWidth - 1)
        val ry = (roi.y1 / 1000.0 * frameHeight).toInt().coerceIn(0, frameHeight - 1)
        val rw = ((roi.x2 - roi.x1) / 1000.0 * frameWidth).roundToInt()
            .coerceIn(1, frameWidth - rx)
        val rh = ((roi.y2 - roi.y1) / 1000.0 * frameHeight).roundToInt()
            .coerceIn(1, frameHeight - ry)
        return PixelRect(rx, ry, rw, rh)
    }

    /**
     * Coverage-based Non-Maximum Suppression (MaaFramework style):
     * Suppresses lower-scoring candidates whose intersection over min(areaA, areaB) >= [maxOverlapRatio].
     */
    fun applyCoverageNms(
        candidates: List<VisionMatchCandidate>,
        maxOverlapRatio: Double = DEFAULT_NMS_OVERLAP_THRESHOLD
    ): List<VisionMatchCandidate> {
        if (candidates.size <= 1) return candidates
        val sorted = candidates.sortedByDescending { it.score }
        val kept = mutableListOf<VisionMatchCandidate>()
        for (cand in sorted) {
            val candArea = cand.pixelRect.area
            if (candArea <= 0) continue
            val overlaps = kept.any { prev ->
                val minArea = min(candArea, prev.pixelRect.area)
                if (minArea <= 0) false
                else cand.pixelRect.intersectionArea(prev.pixelRect).toDouble() / minArea.toDouble() >= maxOverlapRatio
            }
            if (!overlaps) {
                kept += cand
            }
        }
        return kept
    }

    /**
     * Exact masked TM_CCOEFF_NORMED template matching on RGB channels with optional pure-green
     * `(0, 255, 0)` mask and coverage NMS for multi-target detection.
     */
    fun matchTemplateAll(
        frame: RgbImage,
        template: RgbImage,
        roi: GroundingBox = GroundingBox(0, 0, 1000, 1000),
        threshold: Double = 0.82,
        greenMask: Boolean = false,
        maxOverlapRatio: Double = DEFAULT_NMS_OVERLAP_THRESHOLD,
        normalizeTo720p: Boolean = true
    ): List<VisionMatchCandidate> {
        val (canonFrame, _) = if (normalizeTo720p) scaleTo720p(frame) else (frame to CanonicalFrameScaler.computeTransform(frame.width, frame.height))
        val roiRect = resolveRoiPixelRect(roi, canonFrame.width, canonFrame.height)
        if (roiRect.width < template.width || roiRect.height < template.height) {
            return emptyList()
        }

        val fgMask = if (greenMask) extractGreenMask(template) else BooleanArray(template.width * template.height) { true }
        val activeDx = IntArray(template.width * template.height)
        val activeDy = IntArray(template.width * template.height)
        val activeR = DoubleArray(template.width * template.height)
        val activeG = DoubleArray(template.width * template.height)
        val activeB = DoubleArray(template.width * template.height)
        var activeCount = 0
        var sumTR = 0.0
        var sumTG = 0.0
        var sumTB = 0.0

        for (ty in 0 until template.height) {
            for (tx in 0 until template.width) {
                val idx = ty * template.width + tx
                if (!fgMask[idx]) continue
                val px = template.pixels[idx]
                val r = RgbImage.red(px).toDouble()
                val g = RgbImage.green(px).toDouble()
                val b = RgbImage.blue(px).toDouble()
                activeDx[activeCount] = tx
                activeDy[activeCount] = ty
                activeR[activeCount] = r
                activeG[activeCount] = g
                activeB[activeCount] = b
                sumTR += r
                sumTG += g
                sumTB += b
                activeCount++
            }
        }
        if (activeCount == 0) return emptyList()

        val meanTR = sumTR / activeCount
        val meanTG = sumTG / activeCount
        val meanTB = sumTB / activeCount
        var tmplEnergy = 0.0
        for (i in 0 until activeCount) {
            activeR[i] -= meanTR
            activeG[i] -= meanTG
            activeB[i] -= meanTB
            tmplEnergy += activeR[i] * activeR[i] + activeG[i] * activeG[i] + activeB[i] * activeB[i]
        }
        if (tmplEnergy <= 1e-9) return emptyList()

        val maxOx = roiRect.width - template.width
        val maxOy = roiRect.height - template.height

        fun evalScore(ox: Int, oy: Int): Double {
            val baseX = roiRect.x + ox
            val baseY = roiRect.y + oy
            var num = 0.0
            var sumIR = 0.0
            var sumIG = 0.0
            var sumIB = 0.0
            var sumSqIR = 0.0
            var sumSqIG = 0.0
            var sumSqIB = 0.0

            for (i in 0 until activeCount) {
                val px = canonFrame.pixel(baseX + activeDx[i], baseY + activeDy[i])
                val r = RgbImage.red(px).toDouble()
                val g = RgbImage.green(px).toDouble()
                val b = RgbImage.blue(px).toDouble()
                num += activeR[i] * r + activeG[i] * g + activeB[i] * b
                sumIR += r
                sumIG += g
                sumIB += b
                sumSqIR += r * r
                sumSqIG += g * g
                sumSqIB += b * b
            }

            val imgEnergy = (sumSqIR - (sumIR * sumIR) / activeCount) +
                (sumSqIG - (sumIG * sumIG) / activeCount) +
                (sumSqIB - (sumIB * sumIB) / activeCount)
            val denom = sqrt(tmplEnergy * imgEnergy.coerceAtLeast(0.0))
            return if (denom > 1e-9) (num / denom).coerceIn(-1.0, 1.0) else 0.0
        }

        val rawCandidates = mutableListOf<VisionMatchCandidate>()
        val useCoarseRefine = (maxOx + 1) * (maxOy + 1) > 40_000 && template.width >= 16 && template.height >= 16
        if (!useCoarseRefine) {
            for (oy in 0..maxOy) {
                for (ox in 0..maxOx) {
                    val s = evalScore(ox, oy)
                    if (s >= threshold) {
                        val rect = PixelRect(roiRect.x + ox, roiRect.y + oy, template.width, template.height)
                        rawCandidates += VisionMatchCandidate(
                            pixelRect = rect,
                            normalizedBox = rect.toGroundingBox(canonFrame.width, canonFrame.height),
                            score = s,
                            matchCount = activeCount
                        )
                    }
                }
            }
        } else {
            val evaluated = HashSet<Long>()
            val coarseThreshold = (threshold - 0.18).coerceAtLeast(0.25)
            var oy = 0
            while (oy <= maxOy) {
                var ox = 0
                while (ox <= maxOx) {
                    val s = evalScore(ox, oy)
                    if (s >= coarseThreshold) {
                        for (dy in -1..1) {
                            val ry = oy + dy
                            if (ry !in 0..maxOy) continue
                            for (dx in -1..1) {
                                val rx = ox + dx
                                if (rx !in 0..maxOx) continue
                                val key = (ry.toLong() shl 20) or rx.toLong()
                                if (!evaluated.add(key)) continue
                                val refined = if (dx == 0 && dy == 0) s else evalScore(rx, ry)
                                if (refined >= threshold) {
                                    val rect = PixelRect(roiRect.x + rx, roiRect.y + ry, template.width, template.height)
                                    rawCandidates += VisionMatchCandidate(
                                        pixelRect = rect,
                                        normalizedBox = rect.toGroundingBox(canonFrame.width, canonFrame.height),
                                        score = refined,
                                        matchCount = activeCount
                                    )
                                }
                            }
                        }
                    }
                    ox += 2
                }
                oy += 2
            }
        }

        return applyCoverageNms(rawCandidates, maxOverlapRatio)
    }

    // -------------------------------------------------------------------------
    // FeatureMatch: Multi-scale Harris + 128-D Gradient Descriptors + Lowe Ratio + RANSAC DLT
    // -------------------------------------------------------------------------

    private data class LocalFeaturePoint(
        val x: Double,
        val y: Double,
        val scale: Double,
        val response: Double,
        val descriptor: FloatArray
    )

    private data class FeaturePair(
        val srcX: Double,
        val srcY: Double,
        val dstX: Double,
        val dstY: Double,
        val distance: Double
    )

    fun matchFeatureAll(
        frame: RgbImage,
        template: RgbImage,
        roi: GroundingBox = GroundingBox(0, 0, 1000, 1000),
        ratio: Float = DEFAULT_LOWE_RATIO,
        minMatches: Int = 8,
        greenMask: Boolean = false,
        ransacReprojThreshold: Double = 6.0,
        normalizeTo720p: Boolean = true
    ): List<VisionMatchCandidate> {
        require(ratio in 0.05f..0.99f) { "Lowe ratio must be in (0.05, 0.99), got $ratio" }
        require(minMatches >= 4) { "minMatches must be >= 4 for Homography, got $minMatches" }

        val (canonFrame, _) = if (normalizeTo720p) scaleTo720p(frame) else (frame to CanonicalFrameScaler.computeTransform(frame.width, frame.height))
        val roiRect = resolveRoiPixelRect(roi, canonFrame.width, canonFrame.height)
        if (roiRect.width < 20 || roiRect.height < 20 || template.width < 20 || template.height < 20) {
            return emptyList()
        }

        val tmplMask = if (greenMask) extractGreenMask(template) else null
        val tmplFeatures = extractScaleFeatures(
            image = template,
            scales = doubleArrayOf(1.0),
            mask = tmplMask,
            maxKeypointsPerScale = 180
        )
        if (tmplFeatures.size < minMatches) return emptyList()

        val roiImage = canonFrame.crop(roiRect)
        val sceneScales = doubleArrayOf(0.65, 0.75, 0.833, 0.92, 1.0, 1.10, 1.18, 1.32, 1.50)
        val sceneFeatures = extractScaleFeatures(
            image = roiImage,
            scales = sceneScales,
            mask = null,
            maxKeypointsPerScale = 220
        )
        if (sceneFeatures.size < minMatches) return emptyList()

        // knnMatch(k=2) with spatial-distinct second neighbor & Lowe Ratio
        val goodMatches = mutableListOf<FeaturePair>()
        for (tFeat in tmplFeatures) {
            var best1Dist = Double.MAX_VALUE
            var best1Feat: LocalFeaturePoint? = null
            for (sFeat in sceneFeatures) {
                val d = l2Distance(tFeat.descriptor, sFeat.descriptor)
                if (d < best1Dist) {
                    best1Dist = d
                    best1Feat = sFeat
                }
            }
            val first = best1Feat ?: continue

            var best2Dist = Double.MAX_VALUE
            for (sFeat in sceneFeatures) {
                if (hypot(sFeat.x - first.x, sFeat.y - first.y) < 6.0) continue
                val d = l2Distance(tFeat.descriptor, sFeat.descriptor)
                if (d < best2Dist) {
                    best2Dist = d
                }
            }
            if (best2Dist < Double.MAX_VALUE && best1Dist < ratio.toDouble() * best2Dist) {
                goodMatches += FeaturePair(
                    srcX = tFeat.x,
                    srcY = tFeat.y,
                    dstX = first.x,
                    dstY = first.y,
                    distance = best1Dist
                )
            }
        }

        if (goodMatches.size < minMatches) return emptyList()

        val results = mutableListOf<VisionMatchCandidate>()
        val remaining = goodMatches.toMutableList()
        val totalGood = goodMatches.size.toDouble()
        val rng = Random(42L)

        while (remaining.size >= minMatches) {
            val ransac = runRansacHomography(
                matches = remaining,
                reprojThreshold = ransacReprojThreshold,
                iterations = 350,
                rng = rng
            ) ?: break

            val (hMatrix, inlierIndices) = ransac
            if (inlierIndices.size < minMatches) break

            val projected = validateHomographyAndProjectBox(
                hMatrix = hMatrix,
                tmplWidth = template.width,
                tmplHeight = template.height,
                roiOffsetX = roiRect.x,
                roiOffsetY = roiRect.y,
                roiWidth = roiRect.width,
                roiHeight = roiRect.height
            ) ?: break

            val score = (inlierIndices.size.toDouble() / max(minMatches.toDouble(), totalGood)).coerceIn(0.0, 1.0)
            results += VisionMatchCandidate(
                pixelRect = projected,
                normalizedBox = projected.toGroundingBox(canonFrame.width, canonFrame.height),
                score = score,
                matchCount = inlierIndices.size
            )

            val localBox = PixelRect(
                x = projected.x - roiRect.x,
                y = projected.y - roiRect.y,
                width = projected.width,
                height = projected.height
            )
            val inlierSet = inlierIndices.toHashSet()
            val nextRemaining = remaining.filterIndexed { idx, pair ->
                idx !in inlierSet && !localBox.containsPoint(pair.dstX, pair.dstY)
            }
            if (nextRemaining.size == remaining.size) break
            remaining.clear()
            remaining.addAll(nextRemaining)
        }

        return applyCoverageNms(results, DEFAULT_NMS_OVERLAP_THRESHOLD)
    }

    /**
     * Validates a 3x3 Homography matrix (row-major 9 doubles) by projecting template corners,
     * verifying positive orientation & strict convexity of the projected quadrilateral,
     * checking scale/aspect sanity, and returning the clamped bounding [PixelRect] in frame coords.
     */
    fun validateHomographyAndProjectBox(
        hMatrix: DoubleArray,
        tmplWidth: Int,
        tmplHeight: Int,
        roiOffsetX: Int,
        roiOffsetY: Int,
        roiWidth: Int,
        roiHeight: Int
    ): PixelRect? {
        if (hMatrix.size != 9) return null
        if (hMatrix.any { it.isNaN() || it.isInfinite() }) return null

        val det3 = hMatrix[0] * (hMatrix[4] * hMatrix[8] - hMatrix[5] * hMatrix[7]) -
            hMatrix[1] * (hMatrix[3] * hMatrix[8] - hMatrix[5] * hMatrix[6]) +
            hMatrix[2] * (hMatrix[3] * hMatrix[7] - hMatrix[4] * hMatrix[6])
        if (abs(det3) < 1e-6) return null

        val cornersX = doubleArrayOf(0.0, tmplWidth.toDouble(), tmplWidth.toDouble(), 0.0)
        val cornersY = doubleArrayOf(0.0, 0.0, tmplHeight.toDouble(), tmplHeight.toDouble())
        val projX = DoubleArray(4)
        val projY = DoubleArray(4)

        for (i in 0 until 4) {
            val sx = cornersX[i]
            val sy = cornersY[i]
            val w = hMatrix[6] * sx + hMatrix[7] * sy + hMatrix[8]
            if (w <= 1e-4) return null
            projX[i] = (hMatrix[0] * sx + hMatrix[1] * sy + hMatrix[2]) / w
            projY[i] = (hMatrix[3] * sx + hMatrix[4] * sy + hMatrix[5]) / w
            if (projX[i].isNaN() || projY[i].isNaN() || projX[i].isInfinite() || projY[i].isInfinite()) {
                return null
            }
        }

        // Strict convexity and consistent positive orientation (screen Y-down)
        for (i in 0 until 4) {
            val p0x = projX[i]
            val p0y = projY[i]
            val p1x = projX[(i + 1) % 4]
            val p1y = projY[(i + 1) % 4]
            val p2x = projX[(i + 2) % 4]
            val p2y = projY[(i + 2) % 4]
            val cross = (p1x - p0x) * (p2y - p1y) - (p1y - p0y) * (p2x - p1x)
            if (cross <= 1e-3) return null
        }

        // Shoelace area check
        var area2 = 0.0
        for (i in 0 until 4) {
            val j = (i + 1) % 4
            area2 += projX[i] * projY[j] - projX[j] * projY[i]
        }
        val quadArea = abs(area2) * 0.5
        val tmplArea = tmplWidth.toDouble() * tmplHeight.toDouble()
        if (quadArea < max(16.0, tmplArea * 0.05) || quadArea > tmplArea * 16.0) {
            return null
        }

        val minX = projX.min().roundToInt().coerceIn(0, roiWidth - 1)
        val maxX = projX.max().roundToInt().coerceIn(minX, roiWidth)
        val minY = projY.min().roundToInt().coerceIn(0, roiHeight - 1)
        val maxY = projY.max().roundToInt().coerceIn(minY, roiHeight)
        val w = maxX - minX
        val h = maxY - minY
        if (w < 6 || h < 6) return null

        return PixelRect(
            x = roiOffsetX + minX,
            y = roiOffsetY + minY,
            width = w,
            height = h
        )
    }

    private fun extractScaleFeatures(
        image: RgbImage,
        scales: DoubleArray,
        mask: BooleanArray?,
        maxKeypointsPerScale: Int
    ): List<LocalFeaturePoint> {
        val all = mutableListOf<LocalFeaturePoint>()
        for (scale in scales) {
            val scaledImg = if (abs(scale - 1.0) < 1e-4) {
                image
            } else {
                val sw = (image.width * scale).roundToInt()
                val sh = (image.height * scale).roundToInt()
                if (sw < 20 || sh < 20) continue
                resizeBilinear(image, sw, sh)
            }
            val gray = toSmoothGray(scaledImg)
            val w = scaledImg.width
            val h = scaledImg.height

            val ix = FloatArray(w * h)
            val iy = FloatArray(w * h)
            for (y in 1 until h - 1) {
                val row = y * w
                for (x in 1 until w - 1) {
                    ix[row + x] = 0.5f * (gray[row + x + 1] - gray[row + x - 1])
                    iy[row + x] = 0.5f * (gray[row + w + x] - gray[row - w + x])
                }
            }

            // Harris cornerness with 3x3 structure tensor
            val response = FloatArray(w * h)
            var maxResp = 0f
            for (y in 2 until h - 2) {
                for (x in 2 until w - 2) {
                    var sxx = 0f
                    var syy = 0f
                    var sxy = 0f
                    for (dy in -1..1) {
                        val rOff = (y + dy) * w
                        for (dx in -1..1) {
                            val idx = rOff + x + dx
                            val gx = ix[idx]
                            val gy = iy[idx]
                            sxx += gx * gx
                            syy += gy * gy
                            sxy += gx * gy
                        }
                    }
                    val det = sxx * syy - sxy * sxy
                    val trace = sxx + syy
                    val r = det - 0.04f * trace * trace
                    if (r > 0f) {
                        response[y * w + x] = r
                        if (r > maxResp) maxResp = r
                    }
                }
            }
            if (maxResp <= 1e-3f) continue

            val minResp = maxResp * 0.005f
            data class RawKp(val x: Int, val y: Int, val resp: Float)
            val candidates = mutableListOf<RawKp>()
            val margin = 9
            if (w <= margin * 2 || h <= margin * 2) continue

            for (y in margin until h - margin) {
                val row = y * w
                for (x in margin until w - margin) {
                    val r = response[row + x]
                    if (r < minResp) continue
                    if (mask != null && abs(scale - 1.0) < 1e-4 && !mask[row + x]) continue
                    var isMax = true
                    for (dy in -1..1) {
                        val rOff = (y + dy) * w
                        for (dx in -1..1) {
                            if (dx == 0 && dy == 0) continue
                            if (response[rOff + x + dx] > r) {
                                isMax = false
                                break
                            }
                        }
                        if (!isMax) break
                    }
                    if (isMax) {
                        candidates += RawKp(x, y, r)
                    }
                }
            }

            candidates.sortByDescending { it.resp }
            val chosen = mutableListOf<RawKp>()
            for (cand in candidates) {
                if (chosen.size >= maxKeypointsPerScale) break
                val tooClose = chosen.any { prev ->
                    abs(prev.x - cand.x) <= 3 && abs(prev.y - cand.y) <= 3
                }
                if (!tooClose) {
                    chosen += cand
                }
            }

            for (kp in chosen) {
                val desc = computeGradientHistogramDescriptor(ix, iy, w, kp.x, kp.y)
                all += LocalFeaturePoint(
                    x = kp.x.toDouble() / scale,
                    y = kp.y.toDouble() / scale,
                    scale = scale,
                    response = kp.resp.toDouble(),
                    descriptor = desc
                )
            }
        }
        return all
    }

    private fun toSmoothGray(image: RgbImage): FloatArray {
        val w = image.width
        val h = image.height
        val raw = FloatArray(w * h)
        for (i in 0 until w * h) {
            val px = image.pixels[i]
            raw[i] = 0.299f * RgbImage.red(px) + 0.587f * RgbImage.green(px) + 0.114f * RgbImage.blue(px)
        }
        val smooth = FloatArray(w * h)
        System.arraycopy(raw, 0, smooth, 0, raw.size)
        for (y in 1 until h - 1) {
            val row = y * w
            for (x in 1 until w - 1) {
                val sum = raw[row - w + x - 1] + 2f * raw[row - w + x] + raw[row - w + x + 1] +
                    2f * raw[row + x - 1] + 4f * raw[row + x] + 2f * raw[row + x + 1] +
                    raw[row + w + x - 1] + 2f * raw[row + w + x] + raw[row + w + x + 1]
                smooth[row + x] = sum / 16f
            }
        }
        return smooth
    }

    /**
     * 4x4 spatial cells x 8 orientation bins = 128-D SIFT-style descriptor.
     * Uses purely image gradients + L2 normalization, making it invariant to additive
     * illumination offsets and multiplicative contrast shifts.
     */
    private fun computeGradientHistogramDescriptor(
        ix: FloatArray,
        iy: FloatArray,
        width: Int,
        cx: Int,
        cy: Int
    ): FloatArray {
        val desc = FloatArray(128)
        val startX = cx - 8
        val startY = cy - 8
        val twoPi = 2.0 * PI

        for (py in 0 until 16) {
            val cellY = py / 4
            val row = (startY + py) * width
            for (px in 0 until 16) {
                val cellX = px / 4
                val idx = row + startX + px
                val gx = ix[idx].toDouble()
                val gy = iy[idx].toDouble()
                val mag = hypot(gx, gy)
                if (mag <= 1e-6) continue

                var angle = atan2(gy, gx)
                if (angle < 0.0) angle += twoPi
                val binF = (angle / twoPi) * 8.0
                val b0 = floor(binF).toInt() % 8
                val b1 = (b0 + 1) % 8
                val frac = (binF - floor(binF)).toFloat()

                val dxCenter = (px - 7.5) / 6.0
                val dyCenter = (py - 7.5) / 6.0
                val weight = (mag * kotlin.math.exp(-0.5 * (dxCenter * dxCenter + dyCenter * dyCenter))).toFloat()

                val base = (cellY * 4 + cellX) * 8
                desc[base + b0] += weight * (1f - frac)
                desc[base + b1] += weight * frac
            }
        }

        normalizeL2AndClamp(desc)
        return desc
    }

    private fun normalizeL2AndClamp(vec: FloatArray) {
        var normSq = 0f
        for (v in vec) normSq += v * v
        if (normSq <= 1e-12f) return
        val invNorm = 1f / sqrt(normSq)
        for (i in vec.indices) {
            vec[i] = min(0.2f, vec[i] * invNorm)
        }
        var normSq2 = 0f
        for (v in vec) normSq2 += v * v
        if (normSq2 <= 1e-12f) return
        val invNorm2 = 1f / sqrt(normSq2)
        for (i in vec.indices) {
            vec[i] *= invNorm2
        }
    }

    private fun l2Distance(a: FloatArray, b: FloatArray): Double {
        var sum = 0.0
        for (i in a.indices) {
            val d = (a[i] - b[i]).toDouble()
            sum += d * d
        }
        return sqrt(sum)
    }

    private fun runRansacHomography(
        matches: List<FeaturePair>,
        reprojThreshold: Double,
        iterations: Int,
        rng: Random
    ): Pair<DoubleArray, List<Int>>? {
        val n = matches.size
        if (n < 4) return null

        var bestH: DoubleArray? = null
        var bestInliers: List<Int> = emptyList()
        val sampleIdx = IntArray(4)
        val threshSq = reprojThreshold * reprojThreshold

        for (iter in 0 until iterations) {
            // Pick 4 distinct indices
            var count = 0
            var guard = 0
            while (count < 4 && guard < 32) {
                guard++
                val idx = rng.nextInt(n)
                var dup = false
                for (j in 0 until count) {
                    if (sampleIdx[j] == idx) {
                        dup = true
                        break
                    }
                }
                if (!dup) {
                    sampleIdx[count++] = idx
                }
            }
            if (count < 4) continue

            val p0 = matches[sampleIdx[0]]
            val p1 = matches[sampleIdx[1]]
            val p2 = matches[sampleIdx[2]]
            val p3 = matches[sampleIdx[3]]
            val h = computeHomography4PointNormalized(p0, p1, p2, p3) ?: continue

            val inliers = mutableListOf<Int>()
            for (i in 0 until n) {
                val m = matches[i]
                val w = h[6] * m.srcX + h[7] * m.srcY + h[8]
                if (abs(w) <= 1e-6) continue
                val px = (h[0] * m.srcX + h[1] * m.srcY + h[2]) / w
                val py = (h[3] * m.srcX + h[4] * m.srcY + h[5]) / w
                val errSq = (px - m.dstX) * (px - m.dstX) + (py - m.dstY) * (py - m.dstY)
                if (errSq <= threshSq) {
                    inliers += i
                }
            }

            if (inliers.size > bestInliers.size) {
                bestInliers = inliers
                bestH = h
                if (inliers.size >= (n * 0.85).toInt() && inliers.size >= 12) {
                    break
                }
            }
        }

        val finalH = bestH ?: return null
        return finalH to bestInliers
    }

    /**
     * Computes 3x3 Homography from 4 point correspondences using Hartley normalization + 8x8 linear solver.
     */
    private fun computeHomography4PointNormalized(
        p0: FeaturePair,
        p1: FeaturePair,
        p2: FeaturePair,
        p3: FeaturePair
    ): DoubleArray? {
        val sx = doubleArrayOf(p0.srcX, p1.srcX, p2.srcX, p3.srcX)
        val sy = doubleArrayOf(p0.srcY, p1.srcY, p2.srcY, p3.srcY)
        val dx = doubleArrayOf(p0.dstX, p1.dstX, p2.dstX, p3.dstX)
        val dy = doubleArrayOf(p0.dstY, p1.dstY, p2.dstY, p3.dstY)

        // Reject degenerate collinear triplets
        for (i in 0 until 4) {
            val j = (i + 1) % 4
            val k = (i + 2) % 4
            val areaSrc = abs((sx[j] - sx[i]) * (sy[k] - sy[i]) - (sy[j] - sy[i]) * (sx[k] - sx[i]))
            val areaDst = abs((dx[j] - dx[i]) * (dy[k] - dy[i]) - (dy[j] - dy[i]) * (dx[k] - dx[i]))
            if (areaSrc < 4.0 || areaDst < 4.0) return null
        }

        val (nsx, nsy, tSrc) = normalizePoints4(sx, sy) ?: return null
        val (ndx, ndy, tDst) = normalizePoints4(dx, dy) ?: return null

        val a = Array(8) { DoubleArray(8) }
        val b = DoubleArray(8)
        for (i in 0 until 4) {
            val x = nsx[i]
            val y = nsy[i]
            val u = ndx[i]
            val v = ndy[i]

            val r0 = i * 2
            a[r0][0] = x; a[r0][1] = y; a[r0][2] = 1.0
            a[r0][6] = -u * x; a[r0][7] = -u * y
            b[r0] = u

            val r1 = r0 + 1
            a[r1][3] = x; a[r1][4] = y; a[r1][5] = 1.0
            a[r1][6] = -v * x; a[r1][7] = -v * y
            b[r1] = v
        }

        val sol = solveLinear8x8(a, b) ?: return null
        val hNorm = doubleArrayOf(sol[0], sol[1], sol[2], sol[3], sol[4], sol[5], sol[6], sol[7], 1.0)

        // H = T_dst^-1 * H_norm * T_src
        val invTDst = invertSimilarityTransform(tDst)
        val tmp = mul3x3(hNorm, tSrc)
        val h = mul3x3(invTDst, tmp)
        val scale = if (abs(h[8]) > 1e-9) h[8] else 1.0
        for (i in 0 until 9) h[i] /= scale
        return h
    }

    private fun normalizePoints4(xs: DoubleArray, ys: DoubleArray): Triple<DoubleArray, DoubleArray, DoubleArray>? {
        val mx = xs.average()
        val my = ys.average()
        var meanDist = 0.0
        for (i in 0 until 4) {
            meanDist += hypot(xs[i] - mx, ys[i] - my)
        }
        meanDist /= 4.0
        if (meanDist <= 1e-6) return null
        val s = sqrt(2.0) / meanDist
        val nx = DoubleArray(4) { (xs[it] - mx) * s }
        val ny = DoubleArray(4) { (ys[it] - my) * s }
        val t = doubleArrayOf(
            s, 0.0, -s * mx,
            0.0, s, -s * my,
            0.0, 0.0, 1.0
        )
        return Triple(nx, ny, t)
    }

    private fun invertSimilarityTransform(t: DoubleArray): DoubleArray {
        val s = t[0]
        val invS = 1.0 / s
        return doubleArrayOf(
            invS, 0.0, -t[2] * invS,
            0.0, invS, -t[5] * invS,
            0.0, 0.0, 1.0
        )
    }

    private fun mul3x3(a: DoubleArray, b: DoubleArray): DoubleArray {
        val out = DoubleArray(9)
        for (r in 0 until 3) {
            for (c in 0 until 3) {
                out[r * 3 + c] = a[r * 3] * b[c] + a[r * 3 + 1] * b[3 + c] + a[r * 3 + 2] * b[6 + c]
            }
        }
        return out
    }

    private fun solveLinear8x8(a: Array<DoubleArray>, b: DoubleArray): DoubleArray? {
        val n = 8
        for (col in 0 until n) {
            var pivot = col
            var maxVal = abs(a[col][col])
            for (row in col + 1 until n) {
                val v = abs(a[row][col])
                if (v > maxVal) {
                    maxVal = v
                    pivot = row
                }
            }
            if (maxVal < 1e-10) return null
            if (pivot != col) {
                val tmpRow = a[col]; a[col] = a[pivot]; a[pivot] = tmpRow
                val tmpB = b[col]; b[col] = b[pivot]; b[pivot] = tmpB
            }
            val diag = a[col][col]
            for (row in col + 1 until n) {
                val factor = a[row][col] / diag
                if (factor == 0.0) continue
                for (c in col until n) {
                    a[row][c] -= factor * a[col][c]
                }
                b[row] -= factor * b[col]
            }
        }
        val x = DoubleArray(n)
        for (row in n - 1 downTo 0) {
            var sum = b[row]
            for (c in row + 1 until n) {
                sum -= a[row][c] * x[c]
            }
            x[row] = sum / a[row][row]
        }
        return x
    }

    // -------------------------------------------------------------------------
    // ColorMatch: OpenCV-compatible HSV/RGB inRange + 8-neighborhood BFS
    // -------------------------------------------------------------------------

    /**
     * Converts `(r, g, b)` in `[0..255]` to OpenCV HSV (`H in [0..179]`, `S in [0..255]`, `V in [0..255]`).
     */
    fun rgbToOpenCvHsv(r: Int, g: Int, b: Int): Triple<Int, Int, Int> {
        val maxC = max(r, max(g, b))
        val minC = min(r, min(g, b))
        val diff = maxC - minC
        val v = maxC.coerceIn(0, 255)
        val s = if (maxC == 0) 0 else ((diff * 255.0) / maxC).roundToInt().coerceIn(0, 255)
        val hDeg = when {
            diff == 0 -> 0.0
            maxC == r -> 60.0 * (g - b).toDouble() / diff.toDouble()
            maxC == g -> 120.0 + 60.0 * (b - r).toDouble() / diff.toDouble()
            else -> 240.0 + 60.0 * (r - g).toDouble() / diff.toDouble()
        }
        val wrappedDeg = if (hDeg < 0.0) hDeg + 360.0 else hDeg
        var h = (wrappedDeg / 2.0).roundToInt()
        if (h >= 180) h -= 180
        return Triple(h.coerceIn(0, 179), s, v)
    }

    fun matchColorAll(
        frame: RgbImage,
        roi: GroundingBox = GroundingBox(0, 0, 1000, 1000),
        colorSpace: String = "HSV",
        ranges: List<ColorRangeSpec>,
        connected: Boolean = true,
        minCount: Int = 60,
        normalizeTo720p: Boolean = true
    ): List<VisionMatchCandidate> {
        if (ranges.isEmpty()) return emptyList()
        val (canonFrame, _) = if (normalizeTo720p) scaleTo720p(frame) else (frame to CanonicalFrameScaler.computeTransform(frame.width, frame.height))
        val roiRect = resolveRoiPixelRect(roi, canonFrame.width, canonFrame.height)
        val rw = roiRect.width
        val rh = roiRect.height
        val useHsv = colorSpace.trim().equals("HSV", ignoreCase = true)

        val mask = BooleanArray(rw * rh)
        var totalHits = 0
        var minHitX = rw
        var minHitY = rh
        var maxHitX = -1
        var maxHitY = -1

        for (y in 0 until rh) {
            val frameRow = (roiRect.y + y) * canonFrame.width + roiRect.x
            val maskRow = y * rw
            for (x in 0 until rw) {
                val px = canonFrame.pixels[frameRow + x]
                val r = RgbImage.red(px)
                val g = RgbImage.green(px)
                val b = RgbImage.blue(px)

                val c0: Int
                val c1: Int
                val c2: Int
                if (useHsv) {
                    val hsv = rgbToOpenCvHsv(r, g, b)
                    c0 = hsv.first
                    c1 = hsv.second
                    c2 = hsv.third
                } else {
                    c0 = r
                    c1 = g
                    c2 = b
                }

                val matched = ranges.any { range ->
                    c0 in range.lower[0]..range.upper[0] &&
                        c1 in range.lower[1]..range.upper[1] &&
                        c2 in range.lower[2]..range.upper[2]
                }
                if (matched) {
                    mask[maskRow + x] = true
                    totalHits++
                    if (x < minHitX) minHitX = x
                    if (x > maxHitX) maxHitX = x
                    if (y < minHitY) minHitY = y
                    if (y > maxHitY) maxHitY = y
                }
            }
        }

        if (!connected) {
            if (totalHits < minCount || maxHitX < minHitX || maxHitY < minHitY) {
                return emptyList()
            }
            val rect = PixelRect(
                x = roiRect.x + minHitX,
                y = roiRect.y + minHitY,
                width = maxHitX - minHitX + 1,
                height = maxHitY - minHitY + 1
            )
            val score = (totalHits.toDouble() / max(1, minCount).toDouble()).coerceAtMost(1.0)
            return listOf(
                VisionMatchCandidate(
                    pixelRect = rect,
                    normalizedBox = rect.toGroundingBox(canonFrame.width, canonFrame.height),
                    score = score,
                    matchCount = totalHits
                )
            )
        }

        // 8-neighborhood BFS connected components
        val visited = BooleanArray(rw * rh)
        val queue = ArrayDeque<Int>()
        val results = mutableListOf<VisionMatchCandidate>()

        for (sy in 0 until rh) {
            for (sx in 0 until rw) {
                val startIdx = sy * rw + sx
                if (!mask[startIdx] || visited[startIdx]) continue

                visited[startIdx] = true
                queue.addLast(startIdx)
                var area = 0
                var cMinX = sx
                var cMaxX = sx
                var cMinY = sy
                var cMaxY = sy

                while (queue.isNotEmpty()) {
                    val cur = queue.removeFirst()
                    val cx = cur % rw
                    val cy = cur / rw
                    area++
                    if (cx < cMinX) cMinX = cx
                    if (cx > cMaxX) cMaxX = cx
                    if (cy < cMinY) cMinY = cy
                    if (cy > cMaxY) cMaxY = cy

                    for (dy in -1..1) {
                        val ny = cy + dy
                        if (ny !in 0 until rh) continue
                        val nRow = ny * rw
                        for (dx in -1..1) {
                            if (dx == 0 && dy == 0) continue
                            val nx = cx + dx
                            if (nx !in 0 until rw) continue
                            val nIdx = nRow + nx
                            if (mask[nIdx] && !visited[nIdx]) {
                                visited[nIdx] = true
                                queue.addLast(nIdx)
                            }
                        }
                    }
                }

                if (area >= minCount) {
                    val rect = PixelRect(
                        x = roiRect.x + cMinX,
                        y = roiRect.y + cMinY,
                        width = cMaxX - cMinX + 1,
                        height = cMaxY - cMinY + 1
                    )
                    val boxArea = max(1, rect.area)
                    val density = area.toDouble() / boxArea.toDouble()
                    val score = (0.6 + 0.4 * density).coerceIn(0.0, 1.0)
                    results += VisionMatchCandidate(
                        pixelRect = rect,
                        normalizedBox = rect.toGroundingBox(canonFrame.width, canonFrame.height),
                        score = score,
                        matchCount = area
                    )
                }
            }
        }

        return results.sortedByDescending { it.matchCount }
    }

    /**
     * Masks out pixels outside [colorFilter] ranges by setting them to solid black `(0,0,0)`
     * so OCR detection/recognition focuses exclusively on target-colored text.
     */
    fun applyColorFilterToArgb(
        pixels: IntArray,
        width: Int,
        height: Int,
        colorFilter: ColorFilterSpec
    ): IntArray {
        if (colorFilter.ranges.isEmpty()) return pixels
        val out = IntArray(width * height)
        val useHsv = colorFilter.colorSpace.trim().equals("HSV", ignoreCase = true)
        val bg = RgbImage.argb(0, 0, 0)
        for (i in 0 until width * height) {
            val px = pixels[i]
            val r = RgbImage.red(px)
            val g = RgbImage.green(px)
            val b = RgbImage.blue(px)
            val c0: Int
            val c1: Int
            val c2: Int
            if (useHsv) {
                val hsv = rgbToOpenCvHsv(r, g, b)
                c0 = hsv.first; c1 = hsv.second; c2 = hsv.third
            } else {
                c0 = r; c1 = g; c2 = b
            }
            val keep = colorFilter.ranges.any { range ->
                c0 in range.lower[0]..range.upper[0] &&
                    c1 in range.lower[1]..range.upper[1] &&
                    c2 in range.lower[2]..range.upper[2]
            }
            out[i] = if (keep) px else bg
        }
        return out
    }

    /**
     * Extracts dominant foreground HSV range + pixel count from a cropped region
     * (excluding pure-green background if present) for TrajectoryCompiler ColorMatch distillation.
     */
    fun extractDominantColorSpec(crop: RgbImage): Pair<List<ColorRangeSpec>, Int> {
        val hBins = IntArray(18) // 180 / 10
        val binH = mutableListOf<Int>()
        val binS = mutableListOf<Int>()
        val binV = mutableListOf<Int>()

        for (px in crop.pixels) {
            if (isPureGreen(px)) continue
            val (h, s, v) = rgbToOpenCvHsv(RgbImage.red(px), RgbImage.green(px), RgbImage.blue(px))
            if (s < 35 || v < 35) continue // ignore near-black/near-gray background
            val bucket = (h / 10).coerceIn(0, 17)
            hBins[bucket]++
            binH += h
            binS += s
            binV += v
        }

        if (binH.isEmpty()) {
            return listOf(ColorRangeSpec(listOf(0, 0, 180), listOf(179, 50, 255))) to
                max(20, (crop.width * crop.height * 0.10).roundToInt())
        }

        var peakBucket = 0
        for (i in hBins.indices) {
            if (hBins[i] > hBins[peakBucket]) peakBucket = i
        }
        val peakHLow = (peakBucket * 10 - 12).coerceIn(0, 179)
        val peakHHigh = (peakBucket * 10 + 21).coerceIn(peakHLow, 179)

        val matchedS = mutableListOf<Int>()
        val matchedV = mutableListOf<Int>()
        for (i in binH.indices) {
            if (binH[i] in peakHLow..peakHHigh) {
                matchedS += binS[i]
                matchedV += binV[i]
            }
        }
        val minS = ((matchedS.minOrNull() ?: 60) - 25).coerceIn(20, 255)
        val maxS = ((matchedS.maxOrNull() ?: 255) + 25).coerceIn(minS, 255)
        val minV = ((matchedV.minOrNull() ?: 60) - 25).coerceIn(20, 255)
        val maxV = ((matchedV.maxOrNull() ?: 255) + 25).coerceIn(minV, 255)

        val minCount = max(20, (matchedS.size * 0.65).roundToInt())
        return listOf(
            ColorRangeSpec(
                lower = listOf(peakHLow, minS, minV),
                upper = listOf(peakHHigh, maxS, maxV)
            )
        ) to minCount
    }
}
