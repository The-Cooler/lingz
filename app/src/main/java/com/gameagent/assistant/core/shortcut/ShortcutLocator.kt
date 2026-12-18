package com.gameagent.assistant.core.shortcut

import com.gameagent.assistant.core.network.GroundingBox
import com.gameagent.assistant.core.utg.GameCanvasDHash
import com.gameagent.assistant.core.utg.PixelBuffer
import com.gameagent.assistant.core.utg.UtgFingerprintEngine
import com.gameagent.assistant.core.utg.UtgRenderMode
import com.gameagent.assistant.service.accessibility.A11ySnapshot
import com.gameagent.assistant.service.accessibility.CompactUiElement
import com.gameagent.assistant.service.accessibility.NormalizedPoint
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

sealed class LocatorResult {
    data class Located(
        val point: NormalizedPoint?,
        val box: GroundingBox?,
        val endPoint: NormalizedPoint? = null,
        val matchedElement: CompactUiElement? = null,
        val matchedPatchDistance: Int? = null
    ) : LocatorResult()

    data class Mismatch(val reason: String) : LocatorResult()
}

/**
 * Dual-mode anti-misclick locator:
 * - Regular App (`A11Y_TREE`): dynamically searches the live [A11ySnapshot] by `resId`/`text`/`desc`/`normBounds`
 *   and NEVER reuses stale static element indices from recording time.
 * - Game Canvas (`GAME_CANVAS`): verifies an 8%x8% local `patchDhash` around `normCenter` against the live
 *   [PixelBuffer] before allowing any tap/swipe, aborting immediately if occluded by popups or shifted.
 */
object ShortcutLocator {
    const val DEFAULT_PATCH_HAMMING_THRESHOLD = 6
    private const val MAX_BOUNDS_CENTER_DISTANCE = 0.18
    private const val GAME_PATCH_BOX_HALF_SPAN = 40

    fun locate(
        actionType: String,
        selector: ShortcutSelector?,
        declaredArgs: Set<String>,
        resolvedStepArgs: Map<String, String>,
        providedArgs: Map<String, String>,
        a11ySnapshot: A11ySnapshot?,
        pixelBuffer: PixelBuffer?,
        patchHammingThreshold: Int = DEFAULT_PATCH_HAMMING_THRESHOLD
    ): LocatorResult {
        val cleanAction = actionType.trim().lowercase()
        if ((cleanAction == "wait" || cleanAction == "back") && selector == null) {
            return LocatorResult.Located(point = null, box = null)
        }
        if (selector == null) {
            return LocatorResult.Mismatch("动作 '$cleanAction' 缺少定位选择器 selector，中止执行")
        }

        val combinedArgs = LinkedHashMap<String, String>(providedArgs.size + resolvedStepArgs.size).apply {
            putAll(providedArgs)
            putAll(resolvedStepArgs)
        }

        val renderMode = UtgFingerprintEngine.resolveRenderMode(a11ySnapshot)
        return when (renderMode) {
            UtgRenderMode.A11Y_TREE -> locateInA11yTree(
                actionType = cleanAction,
                selector = selector,
                declaredArgs = declaredArgs,
                combinedArgs = combinedArgs,
                resolvedStepArgs = resolvedStepArgs,
                snapshot = a11ySnapshot,
                pixelBuffer = pixelBuffer,
                patchHammingThreshold = patchHammingThreshold
            )
            UtgRenderMode.GAME_CANVAS -> locateInGameCanvas(
                actionType = cleanAction,
                selector = selector,
                pixelBuffer = pixelBuffer,
                patchHammingThreshold = patchHammingThreshold
            )
        }
    }

    private fun locateInA11yTree(
        actionType: String,
        selector: ShortcutSelector,
        declaredArgs: Set<String>,
        combinedArgs: Map<String, String>,
        resolvedStepArgs: Map<String, String>,
        snapshot: A11ySnapshot?,
        pixelBuffer: PixelBuffer?,
        patchHammingThreshold: Int
    ): LocatorResult {
        if (snapshot == null || snapshot.degraded || snapshot.elements.isEmpty()) {
            return LocatorResult.Mismatch("当前界面无可用无障碍控件树，无法定位常规应用节点")
        }

        val targetResId = resolveFieldWithOverride(
            rawTemplate = selector.resId,
            declaredArgs = declaredArgs,
            combinedArgs = combinedArgs,
            resolvedStepArgs = resolvedStepArgs,
            overrideKeys = listOf("resId", "viewId")
        )
        val targetText = resolveFieldWithOverride(
            rawTemplate = selector.text,
            declaredArgs = declaredArgs,
            combinedArgs = combinedArgs,
            resolvedStepArgs = resolvedStepArgs,
            overrideKeys = listOf("text", "targetText", "target_text", "label")
        )
        val targetDesc = resolveFieldWithOverride(
            rawTemplate = selector.desc,
            declaredArgs = declaredArgs,
            combinedArgs = combinedArgs,
            resolvedStepArgs = resolvedStepArgs,
            overrideKeys = listOf("desc", "contentDesc", "content_desc")
        )

        val hasSemanticConstraint = targetResId != null || targetText != null || targetDesc != null
        val hasBoundsConstraint = selector.normBounds != null || selector.normCenter != null
        if (!hasSemanticConstraint && !hasBoundsConstraint) {
            return LocatorResult.Mismatch("常规应用选择器缺少 resId/text/desc/normBounds，拒绝盲点")
        }

        val expectedCenter = expectedCenterNormalized(selector)
        val candidates = snapshot.elements.mapNotNull { el ->
            val score = scoreA11yCandidate(
                element = el,
                targetResId = targetResId,
                targetText = targetText,
                targetDesc = targetDesc,
                normBounds = selector.normBounds,
                expectedCenter = expectedCenter,
                requireGeometryMatch = !hasSemanticConstraint
            ) ?: return@mapNotNull null
            el to score
        }

        val best = candidates.maxByOrNull { it.second }?.first
            ?: return LocatorResult.Mismatch(
                "当前无障碍树未命中目标节点 (resId=${targetResId.orEmpty()}, text=${targetText.orEmpty()}, desc=${targetDesc.orEmpty()})"
            )

        if (!selector.patchDhash.isNullOrBlank() && pixelBuffer != null) {
            val cx = ((best.bounds[0] + best.bounds[2]) / 2f) / 1000f
            val cy = ((best.bounds[1] + best.bounds[3]) / 2f) / 1000f
            val livePatch = GameCanvasDHash.patchDhash(pixelBuffer, cx, cy, GameCanvasDHash.DEFAULT_PATCH_RATIO)
            val dist = GameCanvasDHash.hammingDistanceHex(livePatch, selector.patchDhash)
            if (dist == null || dist > patchHammingThreshold) {
                return LocatorResult.Mismatch("控件区域局部指纹 patchDhash 失配 (dist=$dist)，目标可能被遮挡")
            }
        }

        val box = GroundingBox(
            x1 = best.bounds[0],
            y1 = best.bounds[1],
            x2 = best.bounds[2],
            y2 = best.bounds[3]
        )
        val center = NormalizedPoint(
            x = ((box.x1 + box.x2) / 2).coerceIn(0, 1000),
            y = ((box.y1 + box.y2) / 2).coerceIn(0, 1000)
        )
        val endPt = if (actionType == "swipe") {
            selector.endNormCenter?.let { normListToPoint(it) }
        } else {
            null
        }
        return LocatorResult.Located(
            point = center,
            box = box,
            endPoint = endPt,
            matchedElement = best
        )
    }

    private fun locateInGameCanvas(
        actionType: String,
        selector: ShortcutSelector,
        pixelBuffer: PixelBuffer?,
        patchHammingThreshold: Int
    ): LocatorResult {
        if (pixelBuffer == null) {
            return LocatorResult.Mismatch("手游画面像素缓冲为空，无法执行 patchDhash 防错点校验")
        }
        val centerList = selector.normCenter
            ?: selector.normBounds?.let { listOf((it[0] + it[2]) / 2f, (it[1] + it[3]) / 2f) }
            ?: return LocatorResult.Mismatch("手游动作缺少 normCenter 坐标，中止执行")
        val expectedPatch = selector.patchDhash?.trim()?.takeIf { it.isNotEmpty() }
            ?: return LocatorResult.Mismatch("手游动作缺少 8%x8% patchDhash 指纹，禁止盲点固定坐标")

        val cx = centerList[0].coerceIn(0f, 1f)
        val cy = centerList[1].coerceIn(0f, 1f)
        val livePatchHex = GameCanvasDHash.patchDhash(
            buffer = pixelBuffer,
            normCenterX = cx,
            normCenterY = cy,
            patchRatio = GameCanvasDHash.DEFAULT_PATCH_RATIO
        )
        val dist = GameCanvasDHash.hammingDistanceHex(livePatchHex, expectedPatch)
            ?: return LocatorResult.Mismatch("无效的 patchDhash 指纹格式: $expectedPatch")

        if (dist > patchHammingThreshold) {
            return LocatorResult.Mismatch(
                "手游目标局部 8%x8% patchDhash 失配 (hamming=$dist > $patchHammingThreshold)，疑似被弹窗遮挡或页面已变更"
            )
        }

        val point = normListToPoint(listOf(cx, cy))
        val box = GroundingBox(
            x1 = (point.x - GAME_PATCH_BOX_HALF_SPAN).coerceIn(0, 1000),
            y1 = (point.y - GAME_PATCH_BOX_HALF_SPAN).coerceIn(0, 1000),
            x2 = (point.x + GAME_PATCH_BOX_HALF_SPAN).coerceIn(0, 1000),
            y2 = (point.y + GAME_PATCH_BOX_HALF_SPAN).coerceIn(0, 1000)
        )
        val endPt = if (actionType == "swipe") {
            selector.endNormCenter?.let { normListToPoint(it) }
        } else {
            null
        }
        return LocatorResult.Located(
            point = point,
            box = box,
            endPoint = endPt,
            matchedPatchDistance = dist
        )
    }

    private fun scoreA11yCandidate(
        element: CompactUiElement,
        targetResId: String?,
        targetText: String?,
        targetDesc: String?,
        normBounds: List<Float>?,
        expectedCenter: Pair<Float, Float>?,
        requireGeometryMatch: Boolean
    ): Double? {
        var score = 0.0

        if (targetResId != null) {
            val elId = element.viewId.trim()
            if (elId.isEmpty()) return null
            val matchedExact = elId == targetResId
            val matchedSuffix = !targetResId.contains('/') && elId.endsWith(":id/$targetResId")
            if (!matchedExact && !matchedSuffix) return null
            score += if (matchedExact) 200.0 else 160.0
        }

        if (targetText != null) {
            val elText = element.text.trim()
            val expected = targetText.trim()
            if (elText.isEmpty()) return null
            score += when {
                elText == expected -> 150.0
                elText.equals(expected, ignoreCase = true) -> 130.0
                elText.contains(expected, ignoreCase = true) -> 70.0
                else -> return null
            }
        }

        if (targetDesc != null) {
            val elDesc = element.contentDesc.trim()
            val expected = targetDesc.trim()
            if (elDesc.isEmpty()) return null
            score += when {
                elDesc == expected -> 140.0
                elDesc.equals(expected, ignoreCase = true) -> 120.0
                elDesc.contains(expected, ignoreCase = true) -> 60.0
                else -> return null
            }
        }

        val elCx = ((element.bounds[0] + element.bounds[2]) / 2f) / 1000f
        val elCy = ((element.bounds[1] + element.bounds[3]) / 2f) / 1000f
        if (requireGeometryMatch) {
            if (normBounds != null) {
                val iou = computeIoU(element.bounds, normBounds)
                val dist = expectedCenter?.let { hypot((elCx - it.first).toDouble(), (elCy - it.second).toDouble()) }
                    ?: Double.MAX_VALUE
                if (iou < 0.2f && dist > MAX_BOUNDS_CENTER_DISTANCE) {
                    return null
                }
                score += iou * 100.0 + (1.0 - dist.coerceAtMost(1.0)) * 30.0
            } else if (expectedCenter != null) {
                val dist = hypot((elCx - expectedCenter.first).toDouble(), (elCy - expectedCenter.second).toDouble())
                val inside = expectedCenter.first * 1000f in element.bounds[0].toFloat()..element.bounds[2].toFloat() &&
                    expectedCenter.second * 1000f in element.bounds[1].toFloat()..element.bounds[3].toFloat()
                if (!inside && dist > MAX_BOUNDS_CENTER_DISTANCE) {
                    return null
                }
                score += (if (inside) 60.0 else 0.0) + (1.0 - dist.coerceAtMost(1.0)) * 30.0
            }
        } else if (expectedCenter != null) {
            val dist = hypot((elCx - expectedCenter.first).toDouble(), (elCy - expectedCenter.second).toDouble())
            score += (1.0 - dist.coerceAtMost(1.0)) * 10.0
        }

        if (element.clickable) {
            score += 5.0
        }
        return score
    }

    private fun resolveFieldWithOverride(
        rawTemplate: String?,
        declaredArgs: Set<String>,
        combinedArgs: Map<String, String>,
        resolvedStepArgs: Map<String, String>,
        overrideKeys: List<String>
    ): String? {
        for (key in overrideKeys) {
            val overrideVal = resolvedStepArgs[key]?.trim()
            if (!overrideVal.isNullOrEmpty()) {
                return overrideVal
            }
        }
        return ShortcutArgumentResolver.resolveTemplateString(rawTemplate, declaredArgs, combinedArgs)
    }

    private fun expectedCenterNormalized(selector: ShortcutSelector): Pair<Float, Float>? {
        selector.normCenter?.let { return it[0] to it[1] }
        selector.normBounds?.let { return ((it[0] + it[2]) / 2f) to ((it[1] + it[3]) / 2f) }
        return null
    }

    private fun computeIoU(aBoundsInt: List<Int>, bNorm: List<Float>): Float {
        val ax1 = aBoundsInt[0] / 1000f
        val ay1 = aBoundsInt[1] / 1000f
        val ax2 = aBoundsInt[2] / 1000f
        val ay2 = aBoundsInt[3] / 1000f
        val interX1 = maxOf(ax1, bNorm[0])
        val interY1 = maxOf(ay1, bNorm[1])
        val interX2 = minOf(ax2, bNorm[2])
        val interY2 = minOf(ay2, bNorm[3])
        val interW = (interX2 - interX1).coerceAtLeast(0f)
        val interH = (interY2 - interY1).coerceAtLeast(0f)
        val interArea = interW * interH
        if (interArea <= 0f) return 0f
        val areaA = ((ax2 - ax1) * (ay2 - ay1)).coerceAtLeast(0f)
        val areaB = ((bNorm[2] - bNorm[0]) * (bNorm[3] - bNorm[1])).coerceAtLeast(0f)
        val union = areaA + areaB - interArea
        return if (union <= 0f) 0f else (interArea / union).coerceIn(0f, 1f)
    }

    private fun normListToPoint(norm: List<Float>): NormalizedPoint = NormalizedPoint(
        x = (norm[0].coerceIn(0f, 1f) * 1000f).roundToInt().coerceIn(0, 1000),
        y = (norm[1].coerceIn(0f, 1f) * 1000f).roundToInt().coerceIn(0, 1000)
    )
}
