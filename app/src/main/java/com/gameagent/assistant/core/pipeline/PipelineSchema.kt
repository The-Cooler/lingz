package com.gameagent.assistant.core.pipeline

import android.content.Context
import com.gameagent.assistant.core.network.GroundingBox
import com.gameagent.assistant.core.vision.RelativeColorPoint
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

@Serializable
enum class OnErrorPolicy {
    PAUSE_FOR_HUMAN,
    AUTO_VISION_RECOVER;

    fun displayName(): String = when (this) {
        PAUSE_FOR_HUMAN -> "暂停等待我来修"
        AUTO_VISION_RECOVER -> "自动让 AI 视觉兜底恢复"
    }
}

@Serializable
data class PipelineRunPolicy(
    val maxLoops: Int = 0,
    val maxDurationMinutes: Int = 0,
    val onErrorPolicy: OnErrorPolicy = OnErrorPolicy.PAUSE_FOR_HUMAN
) {
    init {
        require(maxLoops >= 0) { "maxLoops 必须 >= 0，当前: $maxLoops" }
        require(maxDurationMinutes >= 0) { "maxDurationMinutes 必须 >= 0，当前: $maxDurationMinutes" }
    }
}

@Serializable
data class PipelineSnapshotRecord(
    val snapshotId: String,
    val timestampMs: Long,
    val summary: String = "",
    val templateCount: Int = 0
)

@Serializable
internal data class SnapshotMetadataFile(
    val snapshotId: String,
    val timestampMs: Long,
    val summary: String = ""
)

@Serializable
enum class MatcherType {
    TEMPLATE,
    FEATURE,
    COLOR,
    ACCESSIBILITY_NODE,
    OCR_REGEX
}

@Serializable
data class ColorRangeSpec(
    val lower: List<Int>,
    val upper: List<Int>
) {
    init {
        require(lower.size == 3 && upper.size == 3) {
            "ColorRangeSpec lower/upper must each contain 3 channel values, got lower=${lower.size}, upper=${upper.size}"
        }
        for (i in 0 until 3) {
            require(lower[i] <= upper[i]) {
                "ColorRangeSpec invalid at channel $i: lower=${lower[i]} > upper=${upper[i]}"
            }
        }
    }
}

@Serializable
data class ColorFilterSpec(
    val colorSpace: String = "HSV",
    val ranges: List<ColorRangeSpec> = emptyList()
)

@Serializable
data class AccessibilityNodeSelector(
    val text: String? = null,
    val contentDesc: String? = null,
    val viewId: String? = null,
    val clickable: Boolean? = null
) {
    fun hasAnyCriteria(): Boolean =
        !text.isNullOrBlank() || !contentDesc.isNullOrBlank() || !viewId.isNullOrBlank() || clickable != null
}

/**
 * MaaFramework-inspired declarative state-machine node supporting 5 matcher types:
 * TEMPLATE (with green_mask), FEATURE (AKAZE/ORB/SIFT + RANSAC), COLOR (HSV/RGB connected components),
 * ACCESSIBILITY_NODE (with StructuralFingerprint Jaccard guard), and optional OCR_REGEX (onlyRec + colorFilter).
 */
@Serializable
data class PipelineNode(
    val id: String,
    val name: String,
    val matcherType: MatcherType = MatcherType.TEMPLATE,
    val roi: List<Int> = listOf(0, 0, 1000, 1000),
    val templatePath: String? = null,
    val greenMask: Boolean = false,
    val threshold: Double = 0.82,
    val featureDetector: String = "AKAZE",
    val featureRatio: Float = 0.6f,
    val minFeatureMatches: Int = 8,
    val colorSpace: String = "HSV",
    val colorRanges: List<ColorRangeSpec> = emptyList(),
    val colorConnected: Boolean = true,
    val minColorCount: Int = 60,
    val accessibilitySelector: AccessibilityNodeSelector? = null,
    val fingerprint: StructuralFingerprint? = null,
    val ocrRegex: String? = null,
    val ocrOnlyRec: Boolean = false,
    val ocrColorFilter: ColorFilterSpec? = null,
    val next: List<String> = emptyList(),
    val jumpBack: List<String> = emptyList(),
    val waitFreezesMs: Long = 0L,
    val waitFreezesThreshold: Double = 0.95,
    val onError: List<String> = emptyList(),
    val timeoutMs: Long = 10_000L,
    val action: String = "tap",
    val actionBox: List<Int>? = null,
    val actionEndBox: List<Int>? = null,
    val waitMs: Long = 0L,
    val jitterPx: Float = 6f,
    val dwellMsMin: Long = 45L,
    val dwellMsMax: Long = 115L
) {
    init {
        require(roi.size == 4) { "PipelineNode($id) roi must have 4 ints [x1,y1,x2,y2], got $roi" }
        GroundingBox.fromList(roi)
        actionBox?.let { GroundingBox.fromList(it) }
        actionEndBox?.let { GroundingBox.fromList(it) }
        require(waitFreezesMs >= 0L) { "PipelineNode($id) waitFreezesMs must be >= 0" }
        require(!waitFreezesThreshold.isNaN() && waitFreezesThreshold in 0.0..1.0) {
            "PipelineNode($id) waitFreezesThreshold must be in [0.0, 1.0]"
        }
        require(timeoutMs >= 0L) { "PipelineNode($id) timeoutMs must be >= 0" }
    }

    fun roiBox(): GroundingBox = GroundingBox.fromList(roi)

    fun actionGroundingBoxOrNull(): GroundingBox? = actionBox?.let { GroundingBox.fromList(it) }

    fun actionEndGroundingBoxOrNull(): GroundingBox? = actionEndBox?.let { GroundingBox.fromList(it) }

    fun toStateNode(): StateNode {
        val box = roiBox()
        val conditions = buildList {
            when (matcherType) {
                MatcherType.TEMPLATE -> {
                    if (!templatePath.isNullOrBlank()) {
                        add(
                            MatchCondition.TemplateMatch(
                                templatePath = templatePath,
                                roi = box,
                                threshold = threshold,
                                greenMask = greenMask
                            )
                        )
                    }
                }
                MatcherType.FEATURE -> {
                    if (!templatePath.isNullOrBlank()) {
                        add(
                            MatchCondition.FeatureMatch(
                                templatePath = templatePath,
                                roi = box,
                                detector = featureDetector,
                                ratio = featureRatio,
                                minMatches = minFeatureMatches,
                                greenMask = greenMask
                            )
                        )
                    }
                }
                MatcherType.COLOR -> {
                    add(
                        MatchCondition.ColorMatch(
                            roi = box,
                            colorSpace = colorSpace,
                            ranges = colorRanges,
                            connected = colorConnected,
                            minCount = minColorCount
                        )
                    )
                }
                MatcherType.ACCESSIBILITY_NODE -> {
                    add(
                        MatchCondition.AccessibilityNodeMatch(
                            selector = accessibilitySelector ?: AccessibilityNodeSelector(),
                            fingerprint = fingerprint
                        )
                    )
                }
                MatcherType.OCR_REGEX -> {
                    add(
                        MatchCondition.OcrTextMatch(
                            roi = box,
                            regex = ocrRegex.orEmpty(),
                            onlyRec = ocrOnlyRec,
                            colorFilter = ocrColorFilter
                        )
                    )
                }
            }
        }

        val actions = buildList {
            val normalizedAction = action.trim().lowercase()
            val primaryBox = actionGroundingBoxOrNull() ?: box
            when (normalizedAction) {
                "swipe" -> {
                    val endBox = actionEndGroundingBoxOrNull() ?: primaryBox
                    add(PipelineAction.SwipeAction(from = primaryBox, to = endBox))
                }
                "wait" -> {
                    add(PipelineAction.WaitAction(durationMs = waitMs.coerceAtLeast(100L)))
                }
                else -> {
                    add(PipelineAction.ClickAction(roi = primaryBox, jitterRadiusPx = jitterPx))
                    if (waitMs > 0L) {
                        add(PipelineAction.WaitAction(durationMs = waitMs))
                    }
                }
            }
        }

        return StateNode(
            id = id,
            name = name,
            matchConditions = conditions,
            actions = actions,
            nextNodeIds = next,
            jumpBackNodeIds = jumpBack,
            waitFreezesMs = waitFreezesMs,
            waitFreezesThreshold = waitFreezesThreshold,
            onErrorNodeIds = onError,
            timeoutMs = timeoutMs,
            fingerprint = fingerprint,
            dwellMsMin = dwellMsMin,
            dwellMsMax = dwellMsMax
        )
    }
}

@Serializable
data class PipelinePackage(
    val id: String,
    val name: String,
    val version: Int = 1,
    val timeoutMs: Long = 25_000L,
    val entryNodeId: String,
    val nodes: List<StateNode> = emptyList(),
    val pipelineNodes: List<PipelineNode> = emptyList(),
    val globalJumpBackNodeIds: List<String> = emptyList(),
    val displayName: String = name,
    val runPolicy: PipelineRunPolicy = PipelineRunPolicy(),
    val lastUsedAtMs: Long = 0L,
    val pinned: Boolean = false
) {
    /**
     * Resolves executable [PipelineNode] definitions. Prefers explicit [pipelineNodes]
     * when present and seamlessly adapts legacy [StateNode] lists otherwise.
     */
    fun resolvePipelineNodes(): List<PipelineNode> {
        if (pipelineNodes.isNotEmpty()) return pipelineNodes
        return nodes.map { it.toPipelineNode() }
    }

    fun effectiveDisplayName(): String = displayName.trim().ifEmpty { name }

    fun sceneTypeLabel(): String {
        val hasA11yInPipeline = resolvePipelineNodes().any {
            it.matcherType == MatcherType.ACCESSIBILITY_NODE || it.fingerprint != null
        }
        val hasA11yInLegacy = nodes.any { node ->
            node.fingerprint != null ||
                node.matchConditions.any { it is MatchCondition.AccessibilityNodeMatch }
        }
        return if (hasA11yInPipeline || hasA11yInLegacy) {
            "无障碍+视觉（常规 App）"
        } else {
            "纯视觉（游戏模式）"
        }
    }
}

@Serializable
data class StateNode(
    val id: String,
    val name: String,
    val matchConditions: List<MatchCondition> = emptyList(),
    val actions: List<PipelineAction> = emptyList(),
    val nextNodeIds: List<String> = emptyList(),
    val jumpBackNodeIds: List<String> = emptyList(),
    val waitFreezesMs: Long = 0L,
    val waitFreezesThreshold: Double = 0.95,
    val onErrorNodeIds: List<String> = emptyList(),
    val timeoutMs: Long = 10_000L,
    val fingerprint: StructuralFingerprint? = null,
    val dwellMsMin: Long = 45L,
    val dwellMsMax: Long = 115L
) {
    fun toPipelineNode(): PipelineNode {
        val primaryCondition = matchConditions.firstOrNull()
        val clickAction = actions.filterIsInstance<PipelineAction.ClickAction>().firstOrNull()
        val swipeAction = actions.filterIsInstance<PipelineAction.SwipeAction>().firstOrNull()
        val waitAction = actions.filterIsInstance<PipelineAction.WaitAction>().firstOrNull()

        val matcherType: MatcherType
        var roiBox = GroundingBox(0, 0, 1000, 1000)
        var templatePath: String? = null
        var greenMask = false
        var threshold = 0.82
        var featureDetector = "AKAZE"
        var featureRatio = 0.6f
        var minFeatureMatches = 8
        var colorSpace = "HSV"
        var colorRanges: List<ColorRangeSpec> = emptyList()
        var colorConnected = true
        var minColorCount = 60
        var selector: AccessibilityNodeSelector? = null
        var nodeFingerprint: StructuralFingerprint? = fingerprint
        var ocrRegex: String? = null
        var ocrOnlyRec = false
        var ocrColorFilter: ColorFilterSpec? = null

        when (primaryCondition) {
            is MatchCondition.TemplateMatch -> {
                matcherType = MatcherType.TEMPLATE
                roiBox = primaryCondition.roi
                templatePath = primaryCondition.templatePath
                threshold = primaryCondition.threshold
                greenMask = primaryCondition.greenMask
            }
            is MatchCondition.FeatureMatch -> {
                matcherType = MatcherType.FEATURE
                roiBox = primaryCondition.roi
                templatePath = primaryCondition.templatePath
                featureDetector = primaryCondition.detector
                featureRatio = primaryCondition.ratio
                minFeatureMatches = primaryCondition.minMatches
                greenMask = primaryCondition.greenMask
            }
            is MatchCondition.ColorMatch -> {
                matcherType = MatcherType.COLOR
                roiBox = primaryCondition.roi
                colorSpace = primaryCondition.colorSpace
                colorRanges = primaryCondition.ranges
                colorConnected = primaryCondition.connected
                minColorCount = primaryCondition.minCount
            }
            is MatchCondition.AccessibilityNodeMatch -> {
                matcherType = MatcherType.ACCESSIBILITY_NODE
                selector = primaryCondition.selector
                nodeFingerprint = primaryCondition.fingerprint ?: fingerprint
            }
            is MatchCondition.OcrTextMatch -> {
                matcherType = MatcherType.OCR_REGEX
                roiBox = primaryCondition.roi
                ocrRegex = primaryCondition.regex
                ocrOnlyRec = primaryCondition.onlyRec
                ocrColorFilter = primaryCondition.colorFilter
            }
            is MatchCondition.MultiColorMatch -> {
                matcherType = MatcherType.COLOR
                roiBox = primaryCondition.roi
            }
            null -> {
                matcherType = MatcherType.TEMPLATE
            }
        }

        val actionName: String
        val actionBoxList: List<Int>?
        val actionEndBoxList: List<Int>?
        val jitterPx: Float
        when {
            swipeAction != null -> {
                actionName = "swipe"
                actionBoxList = swipeAction.from.toList()
                actionEndBoxList = swipeAction.to.toList()
                jitterPx = 6f
            }
            clickAction != null -> {
                actionName = "tap"
                actionBoxList = clickAction.roi.toList()
                actionEndBoxList = null
                jitterPx = clickAction.jitterRadiusPx
            }
            waitAction != null -> {
                actionName = "wait"
                actionBoxList = null
                actionEndBoxList = null
                jitterPx = 0f
            }
            else -> {
                actionName = "tap"
                actionBoxList = null
                actionEndBoxList = null
                jitterPx = 6f
            }
        }

        return PipelineNode(
            id = id,
            name = name,
            matcherType = matcherType,
            roi = roiBox.toList(),
            templatePath = templatePath,
            greenMask = greenMask,
            threshold = threshold,
            featureDetector = featureDetector,
            featureRatio = featureRatio,
            minFeatureMatches = minFeatureMatches,
            colorSpace = colorSpace,
            colorRanges = colorRanges,
            colorConnected = colorConnected,
            minColorCount = minColorCount,
            accessibilitySelector = selector,
            fingerprint = nodeFingerprint,
            ocrRegex = ocrRegex,
            ocrOnlyRec = ocrOnlyRec,
            ocrColorFilter = ocrColorFilter,
            next = nextNodeIds,
            jumpBack = jumpBackNodeIds,
            waitFreezesMs = waitFreezesMs,
            waitFreezesThreshold = waitFreezesThreshold,
            onError = onErrorNodeIds,
            timeoutMs = timeoutMs,
            action = actionName,
            actionBox = actionBoxList,
            actionEndBox = actionEndBoxList,
            waitMs = waitAction?.durationMs ?: 0L,
            jitterPx = jitterPx,
            dwellMsMin = dwellMsMin,
            dwellMsMax = dwellMsMax
        )
    }
}

@Serializable
sealed interface MatchCondition {
    @Serializable
    @SerialName("template")
    data class TemplateMatch(
        val templatePath: String,
        val roi: GroundingBox,
        val threshold: Double = 0.82,
        val greenMask: Boolean = false
    ) : MatchCondition

    @Serializable
    @SerialName("feature")
    data class FeatureMatch(
        val templatePath: String,
        val roi: GroundingBox,
        val detector: String = "AKAZE",
        val ratio: Float = 0.6f,
        val minMatches: Int = 8,
        val greenMask: Boolean = false
    ) : MatchCondition

    @Serializable
    @SerialName("color")
    data class ColorMatch(
        val roi: GroundingBox,
        val colorSpace: String = "HSV",
        val ranges: List<ColorRangeSpec> = emptyList(),
        val connected: Boolean = true,
        val minCount: Int = 60
    ) : MatchCondition

    @Serializable
    @SerialName("multi_color")
    data class MultiColorMatch(
        val roi: GroundingBox,
        val points: List<RelativeColorPoint>
    ) : MatchCondition

    @Serializable
    @SerialName("accessibility_node")
    data class AccessibilityNodeMatch(
        val selector: AccessibilityNodeSelector,
        val fingerprint: StructuralFingerprint? = null
    ) : MatchCondition

    @Serializable
    @SerialName("ocr_regex")
    data class OcrTextMatch(
        val roi: GroundingBox,
        val regex: String,
        val onlyRec: Boolean = false,
        val colorFilter: ColorFilterSpec? = null
    ) : MatchCondition
}

@Serializable
sealed interface PipelineAction {
    @Serializable
    @SerialName("click")
    data class ClickAction(
        val roi: GroundingBox,
        val jitterRadiusPx: Float = 6f
    ) : PipelineAction

    @Serializable
    @SerialName("swipe")
    data class SwipeAction(
        val from: GroundingBox,
        val to: GroundingBox,
        val durationMs: Long = 350L
    ) : PipelineAction

    @Serializable
    @SerialName("wait")
    data class WaitAction(
        val durationMs: Long = 1000L
    ) : PipelineAction
}

class PipelineRepository(private val pipelinesRoot: File) {

    constructor(context: Context) : this(File(context.applicationContext.filesDir, "pipelines"))

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    fun validatePipelineId(pipelineId: String) {
        require(pipelineId.isNotBlank()) { "Pipeline ID 不能为空" }
        require(pipelineId != "." && pipelineId != ".." && !pipelineId.contains("..")) {
            "非法的 Pipeline ID (禁止路径穿越): $pipelineId"
        }
        require(!pipelineId.contains('/') && !pipelineId.contains('\\') && !pipelineId.contains('\u0000')) {
            "非法的 Pipeline ID (禁止路径分隔符): $pipelineId"
        }
        val rootCanon = pipelinesRoot.canonicalFile
        val targetCanon = File(rootCanon, pipelineId).canonicalFile
        require(targetCanon.parentFile == rootCanon) {
            "非法的 Pipeline 目录越界: $pipelineId"
        }
    }

    fun rootDir(): File = pipelinesRoot

    fun exists(pipelineId: String): Boolean {
        val file = File(pipelineDir(pipelineId), "pipeline.json")
        return file.exists() && file.isFile
    }

    fun pipelineDir(pipelineId: String): File {
        validatePipelineId(pipelineId)
        return File(pipelinesRoot, pipelineId)
    }

    fun templatesDir(pipelineId: String): File = File(pipelineDir(pipelineId), "templates")

    fun save(pipeline: PipelinePackage) {
        val dir = pipelineDir(pipeline.id)
        if (!dir.exists() && !dir.mkdirs()) {
            throw IllegalStateException("无法创建 Pipeline 目录: ${dir.absolutePath}")
        }
        val targetFile = File(dir, "pipeline.json")
        val tempFile = File(dir, "pipeline.json.tmp")
        val payload = json.encodeToString(pipeline)
        tempFile.writeText(payload)
        try {
            try {
                Files.move(
                    tempFile.toPath(),
                    targetFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(
                    tempFile.toPath(),
                    targetFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING
                )
            }
        } catch (err: Exception) {
            tempFile.delete()
            throw IllegalStateException("原子写入 pipeline.json 失败: ${err.message}", err)
        }
    }

    fun load(pipelineId: String): PipelinePackage {
        val file = File(pipelineDir(pipelineId), "pipeline.json")
        if (!file.exists()) {
            throw IllegalStateException("找不到 Pipeline 配置: $pipelineId")
        }
        return try {
            json.decodeFromString(PipelinePackage.serializer(), file.readText())
        } catch (err: SerializationException) {
            throw IllegalStateException("Pipeline [$pipelineId] 配置 JSON 解析失败: ${err.message}", err)
        } catch (err: IllegalArgumentException) {
            throw IllegalStateException("Pipeline [$pipelineId] 配置参数无效: ${err.message}", err)
        }
    }

    fun listAll(): List<PipelinePackage> {
        if (!pipelinesRoot.exists()) return emptyList()
        val dirs = pipelinesRoot.listFiles()
            ?.filter { it.isDirectory && File(it, "pipeline.json").exists() }
            ?: return emptyList()
        return dirs.map { dir -> load(dir.name) }
            .sortedWith(
                compareByDescending<PipelinePackage> { it.pinned }
                    .thenByDescending { it.lastUsedAtMs }
                    .thenBy { it.effectiveDisplayName() }
            )
    }

    fun updateRunPolicy(pipelineId: String, runPolicy: PipelineRunPolicy): PipelinePackage {
        val current = load(pipelineId)
        val updated = current.copy(runPolicy = runPolicy)
        save(updated)
        return updated
    }

    fun updateMetadata(pipelineId: String, displayName: String, pinned: Boolean): PipelinePackage {
        val current = load(pipelineId)
        val cleanName = displayName.trim().ifEmpty { current.name }
        val updated = current.copy(displayName = cleanName, pinned = pinned)
        save(updated)
        return updated
    }

    fun touchLastUsed(
        pipelineId: String,
        nowMs: Long = System.currentTimeMillis()
    ): PipelinePackage {
        val current = load(pipelineId)
        val updated = current.copy(lastUsedAtMs = nowMs)
        save(updated)
        return updated
    }

    fun deletePipeline(pipelineId: String): Boolean {
        val dir = pipelineDir(pipelineId)
        if (!dir.exists()) return false
        return dir.deleteRecursively()
    }

    fun listSnapshotRecords(pipelineId: String): List<PipelineSnapshotRecord> {
        validatePipelineId(pipelineId)
        val snapshotsRoot = File(pipelineDir(pipelineId), "snapshots")
        if (!snapshotsRoot.exists() || !snapshotsRoot.isDirectory) return emptyList()
        val dirs = snapshotsRoot.listFiles()
            ?.filter { it.isDirectory && SNAPSHOT_ID_REGEX.matches(it.name) }
            ?: return emptyList()

        return dirs.sortedWith(
            compareBy(
                { parseSnapshotSortKey(it.name).first },
                { parseSnapshotSortKey(it.name).second }
            )
        ).map { snapDir ->
            val snapId = snapDir.name
            val sortKey = parseSnapshotSortKey(snapId)
            val snapJson = File(snapDir, "pipeline.json")
            val snapMetaFile = File(snapDir, "snapshot_meta.json")
            val snapTemplates = File(snapDir, "templates")

            val parsedMeta = if (snapMetaFile.isFile) {
                try {
                    json.decodeFromString(SnapshotMetadataFile.serializer(), snapMetaFile.readText())
                } catch (_: SerializationException) {
                    null
                }
            } else {
                null
            }
            val parsedPkg = if (snapJson.isFile) {
                try {
                    json.decodeFromString(PipelinePackage.serializer(), snapJson.readText())
                } catch (_: SerializationException) {
                    null
                } catch (_: IllegalArgumentException) {
                    null
                }
            } else {
                null
            }
            val templateCount = if (snapTemplates.isDirectory) {
                snapTemplates.walkTopDown().count { it.isFile }
            } else {
                0
            }
            val timestampMs = parsedMeta?.timestampMs?.takeIf { it > 0L }
                ?: sortKey.first.takeIf { it > 0L }
                ?: snapJson.lastModified()
            val fallbackSummary = if (parsedPkg != null) {
                "热修前全量备份（v${parsedPkg.version}）"
            } else {
                "历史全量备份"
            }
            PipelineSnapshotRecord(
                snapshotId = snapId,
                timestampMs = timestampMs,
                summary = parsedMeta?.summary?.takeIf { it.isNotBlank() } ?: fallbackSummary,
                templateCount = templateCount
            )
        }
    }

    private fun parseSnapshotSortKey(name: String): Pair<Long, Int> {
        val raw = name.removePrefix("v")
        val parts = raw.split('_')
        val ts = parts.getOrNull(0)?.toLongOrNull() ?: 0L
        val seq = parts.getOrNull(1)?.toIntOrNull() ?: 0
        return ts to seq
    }

    companion object {
        private val SNAPSHOT_ID_REGEX = Regex("^v[0-9]+(_[0-9]+)?$")
    }
}
