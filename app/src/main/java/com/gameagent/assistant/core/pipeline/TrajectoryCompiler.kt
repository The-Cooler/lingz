package com.gameagent.assistant.core.pipeline

import android.graphics.BitmapFactory
import com.gameagent.assistant.core.config.ValidatedConfig
import com.gameagent.assistant.core.network.GroundingBox
import com.gameagent.assistant.core.network.OpenAiCompatibleClient
import com.gameagent.assistant.core.vision.ExtractedTemplateFeature
import com.gameagent.assistant.core.vision.OpenCvMatcher
import com.gameagent.assistant.service.accessibility.A11ySnapshot
import com.gameagent.assistant.service.accessibility.CompactUiElement
import com.gameagent.assistant.service.accessibility.PerceptionMode
import com.gameagent.assistant.service.agent.DemonstrationRecorder
import com.gameagent.assistant.service.agent.TrajectoryStepRecord
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import kotlin.math.max
import kotlin.math.min

@Serializable
private data class StepSummaryForInduction(
    val stepIndex: Int,
    val source: String,
    val userIntent: String,
    val actionType: String,
    val targetBox: GroundingBox?,
    val packageName: String = "",
    val activityName: String = "",
    val perceptionMode: String = PerceptionMode.PURE_VISION.name,
    val isHumanCorrection: Boolean = false
)

@Serializable
data class InducedTrajectoryGraph(
    val name: String = "蒸馏任务",
    @SerialName("timeout_ms")
    val timeoutMs: Long = 25_000L,
    @SerialName("entry_node_id")
    val entryNodeId: String,
    @SerialName("global_jump_back_node_ids")
    val globalJumpBackNodeIds: List<String> = emptyList(),
    val nodes: List<InducedStateNode>
)

@Serializable
data class InducedStateNode(
    val id: String,
    val name: String,
    @SerialName("source_step_index")
    val sourceStepIndex: Int,
    @SerialName("matcher_type")
    val matcherType: String? = null,
    @SerialName("green_mask")
    val greenMask: Boolean = false,
    @SerialName("feature_detector")
    val featureDetector: String = "AKAZE",
    @SerialName("color_ranges")
    val colorRanges: List<ColorRangeSpec> = emptyList(),
    @SerialName("color_connected")
    val colorConnected: Boolean = true,
    @SerialName("min_color_count")
    val minColorCount: Int? = null,
    @SerialName("ocr_roi")
    val ocrRoi: GroundingBox? = null,
    @SerialName("ocr_regex")
    val ocrRegex: String? = null,
    @SerialName("ocr_only_rec")
    val ocrOnlyRec: Boolean = false,
    @SerialName("ocr_color_filter")
    val ocrColorFilter: ColorFilterSpec? = null,
    @SerialName("wait_ms_after")
    val waitMsAfter: Long = 0L,
    @SerialName("wait_freezes_ms")
    val waitFreezesMs: Long = 0L,
    @SerialName("wait_freezes_threshold")
    val waitFreezesThreshold: Double = 0.95,
    @SerialName("next_node_ids")
    val nextNodeIds: List<String> = emptyList(),
    @SerialName("jump_back_node_ids")
    val jumpBackNodeIds: List<String> = emptyList(),
    @SerialName("on_error_node_ids")
    val onErrorNodeIds: List<String> = emptyList(),
    @SerialName("timeout_ms")
    val timeoutMs: Long = 10_000L
)

/**
 * Local Trajectory Distillation Compiler:
 * Uses LLM to induce state transitions with explicit [sourceStepIndex], [nextNodeIds],
 * [jumpBackNodeIds], [waitFreezesMs], and [onErrorNodeIds] references, then locally compiles:
 * - Regular App steps (valid HYBRID_A11Y_AND_VISION A11ySnapshot) -> StructuralFingerprint (minJaccard=0.85)
 *   + AccessibilityNodeSelector
 * - Game steps -> 720p canonical template PNGs, TemplateMatch (with greenMask), FeatureMatch (AKAZE/ORB),
 *   or ColorMatch (HSV connected components)
 * - Optional PaddleOCR OCR_REGEX (with colorFilter & onlyRec) ONLY when PaddleOCR is installed;
 *   absence of PaddleOCR NEVER blocks compiling vision or accessibility pipelines.
 */
class TrajectoryCompiler(
    private val demonstrationRecorder: DemonstrationRecorder,
    private val pipelineRepository: PipelineRepository,
    private val openAiClient: OpenAiCompatibleClient,
    private val isPaddleOcrInstalled: () -> Boolean = { false }
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    suspend fun compileSession(
        sessionId: String,
        pipelineName: String,
        config: ValidatedConfig
    ): PipelinePackage {
        val steps = demonstrationRecorder.loadSession(sessionId)
        if (steps.isEmpty()) {
            throw IllegalStateException("轨迹会话 $sessionId 为空，无法蒸馏编译。")
        }

        val summaries = steps.map {
            StepSummaryForInduction(
                stepIndex = it.stepIndex,
                source = it.source,
                userIntent = it.userIntent,
                actionType = it.actionType,
                targetBox = it.targetBox,
                packageName = it.packageName,
                activityName = it.activityName,
                perceptionMode = it.perceptionMode.name,
                isHumanCorrection = it.isHumanCorrection
            )
        }
        val inducedJson = openAiClient.induceTrajectoryGraph(
            config = config,
            trajectorySummaryJson = json.encodeToString(summaries)
        )
        val induced = try {
            json.decodeFromString(InducedTrajectoryGraph.serializer(), inducedJson)
        } catch (err: SerializationException) {
            throw IllegalStateException("轨迹归纳 JSON 解析失败: ${err.message}\n$inducedJson", err)
        } catch (err: IllegalArgumentException) {
            throw IllegalStateException("轨迹归纳参数无效: ${err.message}\n$inducedJson", err)
        }

        val finalId = "pipe_${System.currentTimeMillis()}"
        val templatesDir = pipelineRepository.templatesDir(finalId)
        val compiled = compileInducedGraph(
            pipelineId = finalId,
            overrideName = pipelineName,
            induced = induced,
            steps = steps,
            featureExtractor = { step, nodeId ->
                val box = step.targetBox
                    ?: throw IllegalStateException("轨迹步 #${step.stepIndex} 缺少 targetBox，无法为节点 $nodeId 切图。")
                val beforeFile = File(step.beforeImagePath)
                if (!beforeFile.exists()) {
                    throw IllegalStateException("轨迹步 #${step.stepIndex} 截图不存在: ${step.beforeImagePath}")
                }
                val bitmap = BitmapFactory.decodeFile(beforeFile.absolutePath)
                    ?: throw IllegalStateException("无法解码轨迹截图: ${step.beforeImagePath}")
                try {
                    OpenCvMatcher.cropCoreTemplateAndExtractColors(
                        bitmap = bitmap,
                        normalizedBox = box,
                        outputFile = File(templatesDir, "$nodeId.png")
                    )
                } finally {
                    if (!bitmap.isRecycled) bitmap.recycle()
                }
            }
        )
        pipelineRepository.save(compiled)
        return compiled
    }

    internal fun compileInducedGraph(
        pipelineId: String,
        overrideName: String,
        induced: InducedTrajectoryGraph,
        steps: List<TrajectoryStepRecord>,
        featureExtractor: (step: TrajectoryStepRecord, nodeId: String) -> ExtractedTemplateFeature
    ): PipelinePackage {
        if (induced.nodes.isEmpty()) {
            throw IllegalStateException("轨迹归纳结果不包含任何状态节点。")
        }
        val stepsByIndex = steps.associateBy { it.stepIndex }
        val nodeIds = induced.nodes.map { it.id }.toSet()
        if (induced.entryNodeId !in nodeIds) {
            throw IllegalStateException("归纳入口节点 '${induced.entryNodeId}' 不存在于节点集合 $nodeIds 中。")
        }

        val ocrReady = isPaddleOcrInstalled()
        val compiledPipelineNodes = mutableListOf<PipelineNode>()
        val compiledStateNodes = mutableListOf<StateNode>()

        for (inode in induced.nodes) {
            val step = stepsByIndex[inode.sourceStepIndex]
                ?: throw IllegalStateException(
                    "归纳节点 '${inode.id}' 引用了不存在的 source_step_index=${inode.sourceStepIndex} (可用: ${stepsByIndex.keys})"
                )

            val isRegularApp = step.perceptionMode == PerceptionMode.HYBRID_A11Y_AND_VISION &&
                step.packageName.isNotBlank() &&
                step.compactElements.isNotEmpty()
            val requestedType = inode.matcherType?.trim()?.uppercase()

            val resolvedType = when (requestedType) {
                "ACCESSIBILITY_NODE" -> MatcherType.ACCESSIBILITY_NODE
                "FEATURE" -> MatcherType.FEATURE
                "COLOR" -> MatcherType.COLOR
                "OCR_REGEX" -> {
                    if (ocrReady && !inode.ocrRegex.isNullOrBlank()) {
                        MatcherType.OCR_REGEX
                    } else if (isRegularApp) {
                        MatcherType.ACCESSIBILITY_NODE
                    } else {
                        MatcherType.TEMPLATE
                    }
                }
                "TEMPLATE" -> MatcherType.TEMPLATE
                null, "" -> {
                    if (isRegularApp) MatcherType.ACCESSIBILITY_NODE else MatcherType.TEMPLATE
                }
                else -> MatcherType.TEMPLATE
            }

            val box = step.targetBox
            val expandedRoi = box?.let {
                GroundingBox(
                    x1 = (it.x1 - 40).coerceIn(0, 1000),
                    y1 = (it.y1 - 40).coerceIn(0, 1000),
                    x2 = (it.x2 + 40).coerceIn(0, 1000),
                    y2 = (it.y2 + 40).coerceIn(0, 1000)
                )
            } ?: GroundingBox(0, 0, 1000, 1000)

            val nextFiltered = inode.nextNodeIds.filter { it in nodeIds }
            val jumpBackFiltered = inode.jumpBackNodeIds.filter { it in nodeIds }
            val onErrorFiltered = inode.onErrorNodeIds.filter { it in nodeIds }

            if (resolvedType == MatcherType.ACCESSIBILITY_NODE) {
                val snapshot = A11ySnapshot(
                    packageName = step.packageName,
                    activityName = step.activityName,
                    elements = step.compactElements,
                    perceptionMode = PerceptionMode.HYBRID_A11Y_AND_VISION
                )
                val fingerprint = StructuralFingerprint.fromA11ySnapshot(
                    snapshot = snapshot,
                    minJaccard = StructuralFingerprint.DEFAULT_MIN_JACCARD
                )
                val matchedEl = findBestMatchingElement(step.compactElements, box, step.userIntent)
                val selector = matchedEl?.let { el ->
                    AccessibilityNodeSelector(
                        text = el.text.trim().takeIf { it.isNotEmpty() },
                        contentDesc = el.contentDesc.trim().takeIf { it.isNotEmpty() },
                        viewId = el.viewId.trim().takeIf { it.isNotEmpty() },
                        clickable = if (el.clickable) true else null
                    )
                } ?: AccessibilityNodeSelector(text = step.userIntent.trim().takeIf { it.isNotEmpty() })

                val actionBox = box ?: matchedEl?.let { GroundingBox.fromList(it.bounds) }
                val actionName = if (step.actionType.equals("swipe", ignoreCase = true)) "swipe" else "tap"
                val pipelineNode = PipelineNode(
                    id = inode.id,
                    name = inode.name,
                    matcherType = MatcherType.ACCESSIBILITY_NODE,
                    roi = (actionBox ?: GroundingBox(0, 0, 1000, 1000)).toList(),
                    accessibilitySelector = selector,
                    fingerprint = fingerprint,
                    next = nextFiltered,
                    jumpBack = jumpBackFiltered,
                    waitFreezesMs = inode.waitFreezesMs,
                    waitFreezesThreshold = inode.waitFreezesThreshold,
                    onError = onErrorFiltered,
                    timeoutMs = inode.timeoutMs,
                    action = actionName,
                    actionBox = actionBox?.toList(),
                    actionEndBox = step.endBox?.toList(),
                    waitMs = inode.waitMsAfter
                )
                compiledPipelineNodes += pipelineNode
                compiledStateNodes += pipelineNode.toStateNode()
                continue
            }

            if (resolvedType == MatcherType.OCR_REGEX) {
                val roi = inode.ocrRoi ?: box ?: GroundingBox(0, 0, 1000, 1000)
                val actionBox = box ?: roi
                val actionName = if (step.actionType.equals("swipe", ignoreCase = true)) "swipe" else "tap"
                val pipelineNode = PipelineNode(
                    id = inode.id,
                    name = inode.name,
                    matcherType = MatcherType.OCR_REGEX,
                    roi = roi.toList(),
                    ocrRegex = inode.ocrRegex,
                    ocrOnlyRec = inode.ocrOnlyRec,
                    ocrColorFilter = inode.ocrColorFilter,
                    next = nextFiltered,
                    jumpBack = jumpBackFiltered,
                    waitFreezesMs = inode.waitFreezesMs,
                    waitFreezesThreshold = inode.waitFreezesThreshold,
                    onError = onErrorFiltered,
                    timeoutMs = inode.timeoutMs,
                    action = actionName,
                    actionBox = actionBox.toList(),
                    actionEndBox = step.endBox?.toList(),
                    waitMs = inode.waitMsAfter
                )
                compiledPipelineNodes += pipelineNode
                compiledStateNodes += pipelineNode.toStateNode()
                continue
            }

            // Vision-based game nodes (TEMPLATE / FEATURE / COLOR)
            if (box == null) {
                throw IllegalStateException("轨迹步 #${step.stepIndex} 缺少 targetBox，无法编译视觉节点 '${inode.id}'。")
            }
            val extracted = featureExtractor(step, inode.id)
            val effectiveRanges = inode.colorRanges.ifEmpty { extracted.colorRanges }
            val effectiveMinCount = inode.minColorCount ?: extracted.minColorCount
            val actionName = if (step.actionType.equals("swipe", ignoreCase = true)) "swipe" else "tap"

            val pipelineNode = when (resolvedType) {
                MatcherType.FEATURE -> PipelineNode(
                    id = inode.id,
                    name = inode.name,
                    matcherType = MatcherType.FEATURE,
                    roi = expandedRoi.toList(),
                    templatePath = extracted.templatePath,
                    greenMask = inode.greenMask,
                    featureDetector = inode.featureDetector,
                    featureRatio = 0.6f,
                    minFeatureMatches = 8,
                    next = nextFiltered,
                    jumpBack = jumpBackFiltered,
                    waitFreezesMs = inode.waitFreezesMs,
                    waitFreezesThreshold = inode.waitFreezesThreshold,
                    onError = onErrorFiltered,
                    timeoutMs = inode.timeoutMs,
                    action = actionName,
                    actionBox = box.toList(),
                    actionEndBox = step.endBox?.toList(),
                    waitMs = inode.waitMsAfter
                )
                MatcherType.COLOR -> PipelineNode(
                    id = inode.id,
                    name = inode.name,
                    matcherType = MatcherType.COLOR,
                    roi = expandedRoi.toList(),
                    colorSpace = "HSV",
                    colorRanges = effectiveRanges,
                    colorConnected = inode.colorConnected,
                    minColorCount = effectiveMinCount,
                    next = nextFiltered,
                    jumpBack = jumpBackFiltered,
                    waitFreezesMs = inode.waitFreezesMs,
                    waitFreezesThreshold = inode.waitFreezesThreshold,
                    onError = onErrorFiltered,
                    timeoutMs = inode.timeoutMs,
                    action = actionName,
                    actionBox = box.toList(),
                    actionEndBox = step.endBox?.toList(),
                    waitMs = inode.waitMsAfter
                )
                else -> PipelineNode(
                    id = inode.id,
                    name = inode.name,
                    matcherType = MatcherType.TEMPLATE,
                    roi = expandedRoi.toList(),
                    templatePath = extracted.templatePath,
                    greenMask = inode.greenMask,
                    threshold = 0.82,
                    next = nextFiltered,
                    jumpBack = jumpBackFiltered,
                    waitFreezesMs = inode.waitFreezesMs,
                    waitFreezesThreshold = inode.waitFreezesThreshold,
                    onError = onErrorFiltered,
                    timeoutMs = inode.timeoutMs,
                    action = actionName,
                    actionBox = box.toList(),
                    actionEndBox = step.endBox?.toList(),
                    waitMs = inode.waitMsAfter
                )
            }
            compiledPipelineNodes += pipelineNode

            val conditions = buildList {
                when (resolvedType) {
                    MatcherType.FEATURE -> add(
                        MatchCondition.FeatureMatch(
                            templatePath = extracted.templatePath,
                            roi = expandedRoi,
                            detector = inode.featureDetector,
                            ratio = 0.6f,
                            minMatches = 8,
                            greenMask = inode.greenMask
                        )
                    )
                    MatcherType.COLOR -> add(
                        MatchCondition.ColorMatch(
                            roi = expandedRoi,
                            colorSpace = "HSV",
                            ranges = effectiveRanges,
                            connected = inode.colorConnected,
                            minCount = effectiveMinCount
                        )
                    )
                    else -> {
                        add(
                            MatchCondition.TemplateMatch(
                                templatePath = extracted.templatePath,
                                roi = expandedRoi,
                                threshold = 0.82,
                                greenMask = inode.greenMask
                            )
                        )
                        if (extracted.colorPoints.isNotEmpty()) {
                            add(
                                MatchCondition.MultiColorMatch(
                                    roi = box,
                                    points = extracted.colorPoints
                                )
                            )
                        }
                    }
                }
                if (ocrReady && inode.ocrRoi != null && !inode.ocrRegex.isNullOrBlank()) {
                    add(
                        MatchCondition.OcrTextMatch(
                            roi = inode.ocrRoi,
                            regex = inode.ocrRegex,
                            onlyRec = inode.ocrOnlyRec,
                            colorFilter = inode.ocrColorFilter
                        )
                    )
                }
            }

            val actions = buildList {
                if (actionName == "swipe") {
                    add(PipelineAction.SwipeAction(from = box, to = step.endBox ?: box))
                } else {
                    add(PipelineAction.ClickAction(roi = box))
                }
                if (inode.waitMsAfter > 0L) {
                    add(PipelineAction.WaitAction(durationMs = inode.waitMsAfter))
                }
            }

            compiledStateNodes += StateNode(
                id = inode.id,
                name = inode.name,
                matchConditions = conditions,
                actions = actions,
                nextNodeIds = nextFiltered,
                jumpBackNodeIds = jumpBackFiltered,
                waitFreezesMs = inode.waitFreezesMs,
                waitFreezesThreshold = inode.waitFreezesThreshold,
                onErrorNodeIds = onErrorFiltered,
                timeoutMs = inode.timeoutMs
            )
        }

        val finalName = overrideName.trim().ifBlank { induced.name }
        return PipelinePackage(
            id = pipelineId,
            name = finalName,
            version = 1,
            timeoutMs = induced.timeoutMs.coerceIn(5_000L, 120_000L),
            entryNodeId = induced.entryNodeId,
            nodes = compiledStateNodes,
            pipelineNodes = compiledPipelineNodes,
            globalJumpBackNodeIds = induced.globalJumpBackNodeIds.filter { it in nodeIds },
            displayName = finalName
        )
    }

    private fun findBestMatchingElement(
        elements: List<CompactUiElement>,
        targetBox: GroundingBox?,
        intent: String
    ): CompactUiElement? {
        if (elements.isEmpty()) return null
        if (targetBox != null) {
            val bestByIou = elements.maxByOrNull { el ->
                computeBoxIou(el.bounds, targetBox)
            }
            if (bestByIou != null && computeBoxIou(bestByIou.bounds, targetBox) > 0.0) {
                return bestByIou
            }
        }
        val cleanIntent = intent.trim()
        if (cleanIntent.isNotEmpty()) {
            val byText = elements.firstOrNull { el ->
                (el.text.isNotBlank() && cleanIntent.contains(el.text, ignoreCase = true)) ||
                    (el.contentDesc.isNotBlank() && cleanIntent.contains(el.contentDesc, ignoreCase = true))
            }
            if (byText != null) return byText
        }
        return elements.firstOrNull { it.clickable || it.viewId.isNotBlank() || it.text.isNotBlank() }
    }

    private fun computeBoxIou(bounds: List<Int>, target: GroundingBox): Double {
        if (bounds.size != 4) return 0.0
        val ix1 = max(bounds[0], target.x1)
        val iy1 = max(bounds[1], target.y1)
        val ix2 = min(bounds[2], target.x2)
        val iy2 = min(bounds[3], target.y2)
        if (ix2 <= ix1 || iy2 <= iy1) return 0.0
        val inter = (ix2 - ix1).toDouble() * (iy2 - iy1).toDouble()
        val areaA = (bounds[2] - bounds[0]).toDouble() * (bounds[3] - bounds[1]).toDouble()
        val areaB = (target.x2 - target.x1).toDouble() * (target.y2 - target.y1).toDouble()
        val union = areaA + areaB - inter
        return if (union <= 0.0) 0.0 else inter / union
    }
}
