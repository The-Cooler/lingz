package com.gameagent.assistant.core.vision

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.gameagent.assistant.core.network.GroundingBox
import com.gameagent.assistant.core.pipeline.ColorRangeSpec
import com.gameagent.assistant.service.accessibility.NormalizedPoint
import kotlinx.serialization.Serializable
import org.opencv.android.OpenCVLoader
import org.opencv.android.Utils
import org.opencv.calib3d.Calib3d
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.DMatch
import org.opencv.core.Mat
import org.opencv.core.MatOfDMatch
import org.opencv.core.MatOfKeyPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Rect
import org.opencv.core.Scalar
import org.opencv.features2d.AKAZE
import org.opencv.features2d.DescriptorMatcher
import org.opencv.features2d.Feature2D
import org.opencv.features2d.ORB
import org.opencv.features2d.SIFT
import org.opencv.imgproc.Imgproc
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sqrt

@Serializable
data class RelativeColorPoint(
    val dxRatio: Float,
    val dyRatio: Float,
    val r: Int,
    val g: Int,
    val b: Int,
    val tolerance: Int = 28
)

data class ExtractedTemplateFeature(
    val templatePath: String,
    val colorPoints: List<RelativeColorPoint>,
    val colorRanges: List<ColorRangeSpec> = emptyList(),
    val minColorCount: Int = 60
)

data class TemplateMatchResult(
    val confidence: Double,
    val centerPoint: NormalizedPoint,
    val box: GroundingBox? = null
)

/**
 * Production Android OpenCV 4.10.0 720p canonical vision matching engine:
 * - TemplateMatch (`TM_CCOEFF_NORMED` + pure green `(0,255,0)` `green_mask` + coverage NMS)
 * - FeatureMatch (`AKAZE`/`ORB`/`SIFT` + `knnMatch(k=2)` + Lowe Ratio `0.6` + iterative `RANSAC Homography`)
 * - ColorMatch (`HSV`/`RGB` multi-range `inRange` + 8-neighborhood `connectedComponentsWithStats`)
 *
 * Every OpenCV native object (`Mat`, `MatOfKeyPoint`, `MatOfDMatch`, `MatOfPoint2f`) is strictly
 * released inside `try / finally` blocks.
 */
object OpenCvMatcher {

    @Volatile
    private var initialized = false

    fun ensureInitialized() {
        if (initialized) return
        synchronized(this) {
            if (!initialized) {
                if (!OpenCVLoader.initLocal()) {
                    throw IllegalStateException("OpenCV Android SDK 本地初始化失败 (OpenCVLoader.initLocal() == false)。")
                }
                initialized = true
            }
        }
    }

    /**
     * Scales [bitmap] to 720p canonical resolution first, then crops [normalizedBox] (optionally
     * shrunk by [shrinkRatio]), saves the PNG template, and extracts high-contrast color points
     * and dominant HSV color range specs.
     */
    fun cropCoreTemplateAndExtractColors(
        bitmap: Bitmap,
        normalizedBox: GroundingBox,
        outputFile: File,
        shrinkRatio: Float = 0.70f,
        pointCount: Int = 6
    ): ExtractedTemplateFeature {
        ensureInitialized()
        val canonicalFrame = CanonicalFrameScaler.scaleBitmapTo720p(bitmap)
        try {
            val canonBmp = canonicalFrame.bitmap
            val w = canonBmp.width
            val h = canonBmp.height
            val boxLeft = (normalizedBox.x1 / 1000f * w).toInt().coerceIn(0, w - 2)
            val boxTop = (normalizedBox.y1 / 1000f * h).toInt().coerceIn(0, h - 2)
            val boxRight = (normalizedBox.x2 / 1000f * w).toInt().coerceIn(boxLeft + 2, w)
            val boxBottom = (normalizedBox.y2 / 1000f * h).toInt().coerceIn(boxTop + 2, h)

            val boxW = boxRight - boxLeft
            val boxH = boxBottom - boxTop
            val coreW = (boxW * shrinkRatio).toInt().coerceAtLeast(8).coerceAtMost(boxW)
            val coreH = (boxH * shrinkRatio).toInt().coerceAtLeast(8).coerceAtMost(boxH)
            val coreX = (boxLeft + (boxW - coreW) / 2).coerceIn(0, w - coreW)
            val coreY = (boxTop + (boxH - coreH) / 2).coerceIn(0, h - coreH)

            val cropped = Bitmap.createBitmap(canonBmp, coreX, coreY, coreW, coreH)
            try {
                outputFile.parentFile?.mkdirs()
                FileOutputStream(outputFile).use { out ->
                    if (!cropped.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                        throw IllegalStateException("无法保存 OpenCV 模板小图: ${outputFile.absolutePath}")
                    }
                }
                val colorPoints = extractHighContrastColorPoints(cropped, pointCount)
                val cropPixels = IntArray(coreW * coreH)
                cropped.getPixels(cropPixels, 0, coreW, 0, 0, coreW, coreH)
                val (colorRanges, minCount) = VisionMatchAlgorithms.extractDominantColorSpec(
                    RgbImage(coreW, coreH, cropPixels)
                )
                return ExtractedTemplateFeature(
                    templatePath = outputFile.absolutePath,
                    colorPoints = colorPoints,
                    colorRanges = colorRanges,
                    minColorCount = minCount
                )
            } finally {
                if (!cropped.isRecycled) cropped.recycle()
            }
        } finally {
            canonicalFrame.recycleIfOwned()
        }
    }

    internal fun extractHighContrastColorPoints(
        cropped: Bitmap,
        maxPoints: Int = 6
    ): List<RelativeColorPoint> {
        val w = cropped.width
        val h = cropped.height
        val rgba = Mat()
        val gray = Mat()
        val gradX = Mat()
        val gradY = Mat()
        val mag = Mat()

        try {
            Utils.bitmapToMat(cropped, rgba)
            Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
            Imgproc.Sobel(gray, gradX, CvType.CV_32F, 1, 0, 3)
            Imgproc.Sobel(gray, gradY, CvType.CV_32F, 0, 1, 3)
            Core.magnitude(gradX, gradY, mag)

            val magBuf = FloatArray(w * h)
            mag.get(0, 0, magBuf)
            val pixels = IntArray(w * h)
            cropped.getPixels(pixels, 0, w, 0, 0, w, h)

            var sumR = 0.0
            var sumG = 0.0
            var sumB = 0.0
            for (p in pixels) {
                sumR += android.graphics.Color.red(p)
                sumG += android.graphics.Color.green(p)
                sumB += android.graphics.Color.blue(p)
            }
            val meanR = sumR / pixels.size
            val meanG = sumG / pixels.size
            val meanB = sumB / pixels.size

            return selectDispersedHighContrastPoints(
                width = w,
                height = h,
                pixels = pixels,
                gradMag = magBuf,
                meanR = meanR,
                meanG = meanG,
                meanB = meanB,
                maxPoints = maxPoints
            )
        } finally {
            rgba.release()
            gray.release()
            gradX.release()
            gradY.release()
            mag.release()
        }
    }

    internal fun selectDispersedHighContrastPoints(
        width: Int,
        height: Int,
        pixels: IntArray,
        gradMag: FloatArray,
        meanR: Double,
        meanG: Double,
        meanB: Double,
        maxPoints: Int = 6
    ): List<RelativeColorPoint> {
        data class Candidate(val x: Int, val y: Int, val r: Int, val g: Int, val b: Int, val score: Double)

        val border = max(1, minOf(width, height) / 12)
        val stride = max(1, minOf(width, height) / 24)
        val candidates = ArrayList<Candidate>()

        var y = border
        while (y < height - border) {
            var x = border
            while (x < width - border) {
                val idx = y * width + x
                val px = pixels[idx]
                val r = (px shr 16) and 0xFF
                val g = (px shr 8) and 0xFF
                val b = px and 0xFF
                val colorDist = sqrt(
                    (r - meanR) * (r - meanR) +
                        (g - meanG) * (g - meanG) +
                        (b - meanB) * (b - meanB)
                )
                val score = colorDist * (1.0 + gradMag[idx].toDouble() / 64.0)
                candidates.add(Candidate(x, y, r, g, b, score))
                x += stride
            }
            y += stride
        }

        candidates.sortByDescending { it.score }
        val minDist = hypot(width.toDouble(), height.toDouble()) * 0.18
        val selected = mutableListOf<Candidate>()
        for (cand in candidates) {
            if (selected.size >= maxPoints) break
            val farEnough = selected.all { prev ->
                hypot((cand.x - prev.x).toDouble(), (cand.y - prev.y).toDouble()) >= minDist
            }
            if (farEnough) {
                selected += cand
            }
        }
        if (selected.size < minOf(maxPoints, candidates.size)) {
            for (cand in candidates) {
                if (selected.size >= maxPoints) break
                if (selected.none { it.x == cand.x && it.y == cand.y }) {
                    selected += cand
                }
            }
        }

        return selected.map { c ->
            RelativeColorPoint(
                dxRatio = c.x.toFloat() / max(1, width - 1).toFloat(),
                dyRatio = c.y.toFloat() / max(1, height - 1).toFloat(),
                r = c.r,
                g = c.g,
                b = c.b
            )
        }
    }

    fun matchTemplate(
        screenshot: Bitmap,
        templatePath: String,
        roi: GroundingBox,
        threshold: Double,
        greenMask: Boolean = false
    ): TemplateMatchResult? {
        val top = matchTemplateAll(
            screenshot = screenshot,
            templatePath = templatePath,
            roi = roi,
            threshold = threshold,
            greenMask = greenMask
        ).firstOrNull() ?: return null
        val box = top.normalizedBox
        val cx = ((box.x1 + box.x2) / 2).coerceIn(0, 1000)
        val cy = ((box.y1 + box.y2) / 2).coerceIn(0, 1000)
        return TemplateMatchResult(
            confidence = top.score,
            centerPoint = NormalizedPoint(cx, cy),
            box = box
        )
    }

    fun matchTemplateAll(
        screenshot: Bitmap,
        templatePath: String,
        roi: GroundingBox = GroundingBox(0, 0, 1000, 1000),
        threshold: Double = 0.82,
        greenMask: Boolean = false,
        maxOverlapRatio: Double = VisionMatchAlgorithms.DEFAULT_NMS_OVERLAP_THRESHOLD
    ): List<VisionMatchCandidate> {
        ensureInitialized()
        var tmplBitmap: Bitmap? = null
        var canonicalFrame: CanonicalFrame? = null

        val screenRgba = Mat()
        val screenBgr = Mat()
        val tmplRgba = Mat()
        val tmplBgr = Mat()
        val bgGreenMask = Mat()
        val fgMask = Mat()
        val resultMat = Mat()
        var roiMat: Mat? = null

        try {
            val loadedTmpl = loadTemplateBitmapOrThrow(templatePath)
            tmplBitmap = loadedTmpl
            val scaledFrame = CanonicalFrameScaler.scaleBitmapTo720p(screenshot)
            canonicalFrame = scaledFrame

            val canonBmp = scaledFrame.bitmap
            Utils.bitmapToMat(canonBmp, screenRgba)
            Imgproc.cvtColor(screenRgba, screenBgr, Imgproc.COLOR_RGBA2BGR)
            Utils.bitmapToMat(loadedTmpl, tmplRgba)
            Imgproc.cvtColor(tmplRgba, tmplBgr, Imgproc.COLOR_RGBA2BGR)

            val roiRect = VisionMatchAlgorithms.resolveRoiPixelRect(roi, canonBmp.width, canonBmp.height)
            if (roiRect.width < tmplBgr.cols() || roiRect.height < tmplBgr.rows()) {
                return emptyList()
            }

            roiMat = Mat(screenBgr, Rect(roiRect.x, roiRect.y, roiRect.width, roiRect.height))
            if (greenMask) {
                // Pure green (0, 255, 0) in BGR is (B=0, G=255, R=0)
                Core.inRange(tmplBgr, Scalar(0.0, 255.0, 0.0), Scalar(0.0, 255.0, 0.0), bgGreenMask)
                Core.bitwise_not(bgGreenMask, fgMask)
                if (Core.countNonZero(fgMask) <= 0) {
                    return emptyList()
                }
                Imgproc.matchTemplate(roiMat, tmplBgr, resultMat, Imgproc.TM_CCOEFF_NORMED, fgMask)
            } else {
                Imgproc.matchTemplate(roiMat, tmplBgr, resultMat, Imgproc.TM_CCOEFF_NORMED)
            }

            val resCols = resultMat.cols()
            val resRows = resultMat.rows()
            if (resCols <= 0 || resRows <= 0) return emptyList()

            val scores = FloatArray(resCols * resRows)
            resultMat.get(0, 0, scores)

            val tmplW = tmplBgr.cols()
            val tmplH = tmplBgr.rows()
            val rawCandidates = mutableListOf<VisionMatchCandidate>()

            for (y in 0 until resRows) {
                val rowOff = y * resCols
                for (x in 0 until resCols) {
                    val s = scores[rowOff + x].toDouble()
                    if (!s.isNaN() && !s.isInfinite() && s >= threshold) {
                        val rect = PixelRect(roiRect.x + x, roiRect.y + y, tmplW, tmplH)
                        rawCandidates += VisionMatchCandidate(
                            pixelRect = rect,
                            normalizedBox = rect.toGroundingBox(canonBmp.width, canonBmp.height),
                            score = s.coerceIn(-1.0, 1.0)
                        )
                    }
                }
            }

            return VisionMatchAlgorithms.applyCoverageNms(rawCandidates, maxOverlapRatio)
        } finally {
            roiMat?.release()
            resultMat.release()
            fgMask.release()
            bgGreenMask.release()
            tmplBgr.release()
            tmplRgba.release()
            screenBgr.release()
            screenRgba.release()
            tmplBitmap?.let { if (!it.isRecycled) it.recycle() }
            canonicalFrame?.recycleIfOwned()
        }
    }

    fun matchFeatureAll(
        screenshot: Bitmap,
        templatePath: String,
        roi: GroundingBox = GroundingBox(0, 0, 1000, 1000),
        detector: String = "AKAZE",
        ratio: Float = VisionMatchAlgorithms.DEFAULT_LOWE_RATIO,
        minMatches: Int = 8,
        greenMask: Boolean = false
    ): List<VisionMatchCandidate> {
        ensureInitialized()
        require(minMatches >= 4) { "minMatches must be >= 4, got $minMatches" }
        var tmplBitmap: Bitmap? = null
        var canonicalFrame: CanonicalFrame? = null

        val screenRgba = Mat()
        val screenGray = Mat()
        val tmplRgba = Mat()
        val tmplBgr = Mat()
        val tmplGray = Mat()
        val bgGreenMask = Mat()
        val fgMask = Mat()
        val emptyMask = Mat()
        val tmplDesc = Mat()
        val roiDesc = Mat()
        val tmplKp = MatOfKeyPoint()
        val roiKp = MatOfKeyPoint()
        var roiGray: Mat? = null
        val knnMatches = ArrayList<MatOfDMatch>()

        try {
            val loadedTmpl = loadTemplateBitmapOrThrow(templatePath)
            tmplBitmap = loadedTmpl
            val scaledFrame = CanonicalFrameScaler.scaleBitmapTo720p(screenshot)
            canonicalFrame = scaledFrame

            val canonBmp = scaledFrame.bitmap
            Utils.bitmapToMat(canonBmp, screenRgba)
            Imgproc.cvtColor(screenRgba, screenGray, Imgproc.COLOR_RGBA2GRAY)
            Utils.bitmapToMat(loadedTmpl, tmplRgba)
            Imgproc.cvtColor(tmplRgba, tmplGray, Imgproc.COLOR_RGBA2GRAY)

            val roiRect = VisionMatchAlgorithms.resolveRoiPixelRect(roi, canonBmp.width, canonBmp.height)
            if (roiRect.width < 16 || roiRect.height < 16 || tmplGray.cols() < 16 || tmplGray.rows() < 16) {
                return emptyList()
            }
            roiGray = Mat(screenGray, Rect(roiRect.x, roiRect.y, roiRect.width, roiRect.height))

            val (feature2d, matcherType) = createFeatureDetectorAndMatcher(detector)
            if (greenMask) {
                Imgproc.cvtColor(tmplRgba, tmplBgr, Imgproc.COLOR_RGBA2BGR)
                Core.inRange(tmplBgr, Scalar(0.0, 255.0, 0.0), Scalar(0.0, 255.0, 0.0), bgGreenMask)
                Core.bitwise_not(bgGreenMask, fgMask)
                feature2d.detectAndCompute(tmplGray, fgMask, tmplKp, tmplDesc)
            } else {
                feature2d.detectAndCompute(tmplGray, emptyMask, tmplKp, tmplDesc)
            }
            feature2d.detectAndCompute(roiGray, emptyMask, roiKp, roiDesc)

            if (tmplDesc.empty() || roiDesc.empty() || tmplDesc.rows() < minMatches || roiDesc.rows() < 2) {
                return emptyList()
            }

            val matcher = DescriptorMatcher.create(matcherType)
            matcher.knnMatch(tmplDesc, roiDesc, knnMatches, 2)

            val tmplKpArr = tmplKp.toArray()
            val roiKpArr = roiKp.toArray()
            val goodMatches = ArrayList<DMatch>()
            for (dm in knnMatches) {
                val pair = dm.toArray()
                if (pair.size >= 2 && pair[0].distance < ratio * pair[1].distance) {
                    goodMatches += pair[0]
                }
            }
            if (goodMatches.size < minMatches) return emptyList()

            val results = mutableListOf<VisionMatchCandidate>()
            val remaining = goodMatches.toMutableList()
            val totalGood = goodMatches.size.toDouble()

            while (remaining.size >= minMatches) {
                val srcList = ArrayList<Point>(remaining.size)
                val dstList = ArrayList<Point>(remaining.size)
                for (m in remaining) {
                    srcList += tmplKpArr[m.queryIdx].pt
                    dstList += roiKpArr[m.trainIdx].pt
                }

                val srcMat = MatOfPoint2f()
                val dstMat = MatOfPoint2f()
                val inlierMask = Mat()
                var homography: Mat? = null
                try {
                    srcMat.fromList(srcList)
                    dstMat.fromList(dstList)
                    homography = Calib3d.findHomography(srcMat, dstMat, Calib3d.RANSAC, 5.0, inlierMask)
                    if (homography.empty() || homography.rows() != 3 || homography.cols() != 3) {
                        break
                    }

                    val maskRows = inlierMask.rows()
                    val maskBytes = ByteArray(maskRows)
                    if (maskRows > 0) {
                        inlierMask.get(0, 0, maskBytes)
                    }
                    val inlierIndices = ArrayList<Int>()
                    for (i in maskBytes.indices) {
                        if (maskBytes[i].toInt() != 0) {
                            inlierIndices += i
                        }
                    }
                    if (inlierIndices.size < minMatches) break

                    val hArray = DoubleArray(9)
                    homography.get(0, 0, hArray)
                    val projected = VisionMatchAlgorithms.validateHomographyAndProjectBox(
                        hMatrix = hArray,
                        tmplWidth = tmplGray.cols(),
                        tmplHeight = tmplGray.rows(),
                        roiOffsetX = roiRect.x,
                        roiOffsetY = roiRect.y,
                        roiWidth = roiRect.width,
                        roiHeight = roiRect.height
                    ) ?: break

                    val score = (inlierIndices.size.toDouble() / max(minMatches.toDouble(), totalGood))
                        .coerceIn(0.0, 1.0)
                    results += VisionMatchCandidate(
                        pixelRect = projected,
                        normalizedBox = projected.toGroundingBox(canonBmp.width, canonBmp.height),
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
                    val nextRemaining = remaining.filterIndexed { idx, match ->
                        if (idx in inlierSet) return@filterIndexed false
                        val pt = roiKpArr[match.trainIdx].pt
                        !localBox.containsPoint(pt.x, pt.y)
                    }
                    if (nextRemaining.size == remaining.size) break
                    remaining.clear()
                    remaining.addAll(nextRemaining)
                } finally {
                    homography?.release()
                    inlierMask.release()
                    dstMat.release()
                    srcMat.release()
                }
            }

            return VisionMatchAlgorithms.applyCoverageNms(results)
        } finally {
            for (dm in knnMatches) {
                dm.release()
            }
            roiGray?.release()
            roiKp.release()
            tmplKp.release()
            roiDesc.release()
            tmplDesc.release()
            emptyMask.release()
            fgMask.release()
            bgGreenMask.release()
            tmplGray.release()
            tmplBgr.release()
            tmplRgba.release()
            screenGray.release()
            screenRgba.release()
            tmplBitmap?.let { if (!it.isRecycled) it.recycle() }
            canonicalFrame?.recycleIfOwned()
        }
    }

    fun matchColorAll(
        screenshot: Bitmap,
        roi: GroundingBox = GroundingBox(0, 0, 1000, 1000),
        colorSpace: String = "HSV",
        ranges: List<ColorRangeSpec>,
        connected: Boolean = true,
        minCount: Int = 60
    ): List<VisionMatchCandidate> {
        if (ranges.isEmpty()) return emptyList()
        ensureInitialized()
        val canonicalFrame = CanonicalFrameScaler.scaleBitmapTo720p(screenshot)

        val screenRgba = Mat()
        val screenRgb = Mat()
        val converted = Mat()
        val combinedMask = Mat()
        val rangeMask = Mat()
        val labels = Mat()
        val stats = Mat()
        val centroids = Mat()
        var roiMat: Mat? = null

        try {
            val canonBmp = canonicalFrame.bitmap
            Utils.bitmapToMat(canonBmp, screenRgba)
            val roiRect = VisionMatchAlgorithms.resolveRoiPixelRect(roi, canonBmp.width, canonBmp.height)
            roiMat = Mat(screenRgba, Rect(roiRect.x, roiRect.y, roiRect.width, roiRect.height))
            Imgproc.cvtColor(roiMat, screenRgb, Imgproc.COLOR_RGBA2RGB)

            val useHsv = colorSpace.trim().equals("HSV", ignoreCase = true)
            if (useHsv) {
                Imgproc.cvtColor(screenRgb, converted, Imgproc.COLOR_RGB2HSV)
            } else {
                screenRgb.copyTo(converted)
            }

            combinedMask.create(roiRect.height, roiRect.width, CvType.CV_8UC1)
            combinedMask.setTo(Scalar(0.0))

            for (spec in ranges) {
                val lower = Scalar(spec.lower[0].toDouble(), spec.lower[1].toDouble(), spec.lower[2].toDouble())
                val upper = Scalar(spec.upper[0].toDouble(), spec.upper[1].toDouble(), spec.upper[2].toDouble())
                Core.inRange(converted, lower, upper, rangeMask)
                Core.bitwise_or(combinedMask, rangeMask, combinedMask)
            }

            if (!connected) {
                val totalHits = Core.countNonZero(combinedMask)
                if (totalHits < minCount) return emptyList()
                val score = (totalHits.toDouble() / max(1, minCount).toDouble()).coerceAtMost(1.0)
                return listOf(
                    VisionMatchCandidate(
                        pixelRect = roiRect,
                        normalizedBox = roiRect.toGroundingBox(canonBmp.width, canonBmp.height),
                        score = score,
                        matchCount = totalHits
                    )
                )
            }

            val numLabels = Imgproc.connectedComponentsWithStats(
                combinedMask,
                labels,
                stats,
                centroids,
                8,
                CvType.CV_32S
            )

            val results = mutableListOf<VisionMatchCandidate>()
            for (label in 1 until numLabels) {
                val area = stats.get(label, Imgproc.CC_STAT_AREA)[0].toInt()
                if (area < minCount) continue
                val left = stats.get(label, Imgproc.CC_STAT_LEFT)[0].toInt()
                val top = stats.get(label, Imgproc.CC_STAT_TOP)[0].toInt()
                val w = stats.get(label, Imgproc.CC_STAT_WIDTH)[0].toInt()
                val h = stats.get(label, Imgproc.CC_STAT_HEIGHT)[0].toInt()
                val rect = PixelRect(roiRect.x + left, roiRect.y + top, w, h)
                val boxArea = max(1, rect.area)
                val density = area.toDouble() / boxArea.toDouble()
                val score = (0.6 + 0.4 * density).coerceIn(0.0, 1.0)
                results += VisionMatchCandidate(
                    pixelRect = rect,
                    normalizedBox = rect.toGroundingBox(canonBmp.width, canonBmp.height),
                    score = score,
                    matchCount = area
                )
            }
            return results.sortedByDescending { it.matchCount }
        } finally {
            centroids.release()
            stats.release()
            labels.release()
            rangeMask.release()
            combinedMask.release()
            converted.release()
            roiMat?.release()
            screenRgb.release()
            screenRgba.release()
            canonicalFrame.recycleIfOwned()
        }
    }

    fun matchMultiColor(
        screenshot: Bitmap,
        roi: GroundingBox,
        colorPoints: List<RelativeColorPoint>
    ): Boolean {
        if (colorPoints.isEmpty()) return false
        val w = screenshot.width
        val h = screenshot.height
        val rx = (roi.x1 / 1000f * w).toInt().coerceIn(0, w - 1)
        val ry = (roi.y1 / 1000f * h).toInt().coerceIn(0, h - 1)
        val rw = ((roi.x2 - roi.x1) / 1000f * w).toInt().coerceAtLeast(1)
        val rh = ((roi.y2 - roi.y1) / 1000f * h).toInt().coerceAtLeast(1)

        return colorPoints.all { pt ->
            val px = (rx + pt.dxRatio * rw).toInt().coerceIn(0, w - 1)
            val py = (ry + pt.dyRatio * rh).toInt().coerceIn(0, h - 1)
            val pixel = screenshot.getPixel(px, py)
            abs(android.graphics.Color.red(pixel) - pt.r) <= pt.tolerance &&
                abs(android.graphics.Color.green(pixel) - pt.g) <= pt.tolerance &&
                abs(android.graphics.Color.blue(pixel) - pt.b) <= pt.tolerance
        }
    }

    private fun createFeatureDetectorAndMatcher(detector: String): Pair<Feature2D, Int> {
        return when (detector.trim().uppercase()) {
            "ORB" -> ORB.create(2000) to DescriptorMatcher.BRUTEFORCE_HAMMING
            "SIFT" -> SIFT.create() to DescriptorMatcher.BRUTEFORCE
            "AKAZE", "" -> AKAZE.create() to DescriptorMatcher.BRUTEFORCE_HAMMING
            else -> throw IllegalArgumentException("不支持的特征检测器类型: $detector (仅支持 AKAZE / ORB / SIFT)")
        }
    }

    private fun loadTemplateBitmapOrThrow(templatePath: String): Bitmap {
        val tmplFile = File(templatePath)
        if (!tmplFile.exists()) {
            throw IllegalStateException("模板小图不存在: $templatePath")
        }
        return BitmapFactory.decodeFile(templatePath)
            ?: throw IllegalStateException("无法解码模板小图: $templatePath")
    }
}
