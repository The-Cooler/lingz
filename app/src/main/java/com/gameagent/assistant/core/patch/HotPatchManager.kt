package com.gameagent.assistant.core.patch

import android.graphics.Bitmap
import android.util.Base64
import com.gameagent.assistant.core.config.ValidatedConfig
import com.gameagent.assistant.core.network.GroundingBox
import com.gameagent.assistant.core.network.OpenAiCompatibleClient
import com.gameagent.assistant.core.network.VlmActionDecision
import com.gameagent.assistant.core.pipeline.MatchCondition
import com.gameagent.assistant.core.pipeline.MatcherType
import com.gameagent.assistant.core.pipeline.PipelineAction
import com.gameagent.assistant.core.pipeline.PipelineNode
import com.gameagent.assistant.core.pipeline.PipelinePackage
import com.gameagent.assistant.core.pipeline.PipelineRepository
import com.gameagent.assistant.core.pipeline.PipelineTimeoutSnapshot
import com.gameagent.assistant.core.pipeline.SnapshotMetadataFile
import com.gameagent.assistant.core.pipeline.StateNode
import com.gameagent.assistant.core.pipeline.StructuralFingerprint
import com.gameagent.assistant.core.vision.ExtractedTemplateFeature
import com.gameagent.assistant.core.vision.OpenCvMatcher
import com.gameagent.assistant.service.accessibility.A11ySnapshot
import com.gameagent.assistant.service.accessibility.PerceptionMode
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.io.ByteArrayOutputStream
import java.io.File

@Serializable
data class ThresholdAdjustment(
    @SerialName("node_id")
    val nodeId: String,
    @SerialName("new_threshold")
    val newThreshold: Double
)

@Serializable
data class WaitAdjustment(
    @SerialName("node_id")
    val nodeId: String,
    @SerialName("new_wait_ms")
    val newWaitMs: Long
)

@Serializable
data class TemplateRecropOp(
    @SerialName("node_id")
    val nodeId: String,
    @SerialName("new_box")
    val newBox: GroundingBox,
    @SerialName("new_threshold")
    val newThreshold: Double? = null,
    @SerialName("green_mask")
    val greenMask: Boolean? = null
)

@Serializable
data class JumpBackPatchSpec(
    val node: PipelineNode,
    @SerialName("attach_to_parent_node_id")
    val attachToParentNodeId: String? = null,
    val global: Boolean = false
)

@Serializable
data class PipelinePatchOps(
    val summary: String = "",
    @SerialName("upsert_nodes")
    val upsertNodes: List<StateNode> = emptyList(),
    @SerialName("upsert_pipeline_nodes")
    val upsertPipelineNodes: List<PipelineNode> = emptyList(),
    @SerialName("add_jump_back_nodes")
    val addJumpBackNodes: List<JumpBackPatchSpec> = emptyList(),
    @SerialName("remove_node_ids")
    val removeNodeIds: List<String> = emptyList(),
    @SerialName("threshold_adjustments")
    val thresholdAdjustments: List<ThresholdAdjustment> = emptyList(),
    @SerialName("wait_adjustments")
    val waitAdjustments: List<WaitAdjustment> = emptyList(),
    @SerialName("wait_freezes_adjustments")
    val waitFreezesAdjustments: Map<String, Long> = emptyMap(),
    @SerialName("recrop_templates")
    val recropTemplates: List<TemplateRecropOp> = emptyList(),
    @SerialName("refresh_fingerprints")
    val refreshFingerprints: List<String> = emptyList(),
    @SerialName("entry_node_id")
    val entryNodeId: String? = null,
    @SerialName("timeout_ms")
    val timeoutMs: Long? = null
) {
    fun affectedNodeIds(): List<String> = buildList {
        upsertNodes.forEach { add(it.id) }
        upsertPipelineNodes.forEach { add(it.id) }
        addJumpBackNodes.forEach {
            add(it.node.id)
            it.attachToParentNodeId?.takeIf { parent -> parent.isNotBlank() }?.let(::add)
        }
        removeNodeIds.forEach { add(it) }
        thresholdAdjustments.forEach { add(it.nodeId) }
        waitAdjustments.forEach { add(it.nodeId) }
        waitFreezesAdjustments.keys.forEach { add(it) }
        recropTemplates.forEach { add(it.nodeId) }
        refreshFingerprints.forEach { add(it) }
    }.distinct()

    fun totalOperationCount(): Int =
        upsertNodes.size +
            upsertPipelineNodes.size +
            addJumpBackNodes.size +
            removeNodeIds.size +
            thresholdAdjustments.size +
            waitAdjustments.size +
            waitFreezesAdjustments.size +
            recropTemplates.size +
            refreshFingerprints.size +
            (if (entryNodeId != null) 1 else 0) +
            (if (timeoutMs != null) 1 else 0)
}

@Serializable
data class HotPatchProposal(
    @SerialName("recovery_action")
    val recoveryAction: VlmActionDecision? = null,
    @SerialName("patch_summary")
    val patchSummary: String = "",
    @SerialName("patch_ops")
    val patchOps: PipelinePatchOps,
    @SerialName("target_pipeline_id")
    val targetPipelineId: String? = null
)

/**
 * Self-Healing & Versioned Incremental Hot-Patch manager with:
 * - Strict incremental diff application (in-place stale rule replacement + [JumpBack] head insertion)
 * - Live OpenCV 720p template recropping + high-contrast color re-extraction from failure screenshot
 * - StructuralFingerprint in-place refresh from live A11ySnapshot
 * - Mandatory immutable versioned snapshot (`snapshots/v<timestamp>/`) verified byte-for-byte BEFORE any edit
 * - 1-tap byte-for-byte rollback to any historical snapshot + strict target pipeline isolation
 */
class HotPatchManager(
    private val pipelineRepository: PipelineRepository,
    private val openAiClient: OpenAiCompatibleClient
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
        isLenient = true
    }

    suspend fun requestHotPatch(
        config: ValidatedConfig,
        snapshot: PipelineTimeoutSnapshot,
        userInstruction: String
    ): HotPatchProposal {
        val context = snapshot.toSelfHealingContext()
        return requestHotPatch(
            config = config,
            context = context,
            userInstruction = userInstruction,
            recoveryDecision = null,
            recoveryActionSummary = ""
        )
    }

    suspend fun requestHotPatch(
        config: ValidatedConfig,
        context: SelfHealingContext,
        userInstruction: String,
        recoveryDecision: VlmActionDecision? = null,
        recoveryActionSummary: String = ""
    ): HotPatchProposal {
        pipelineRepository.validatePipelineId(context.pipelineId)
        val currentJson = json.encodeToString(context.pipeline)
        val fingerprintSummary = context.currentFingerprint?.let { fp ->
            "pkg=${fp.packageName}, act=${fp.activityName}, elements=${fp.elementSignatures.size}"
        }.orEmpty()

        val rawProposal = openAiClient.proposeHotPatch(
            config = config,
            screenshotBase64Jpeg = context.screenshotBase64Jpeg,
            pipelineJson = currentJson,
            userInstruction = userInstruction,
            failedNodeId = context.failedNodeId,
            failureReason = context.failureReason,
            uiTreeSummary = context.compactUiTreeSummary,
            recoveryActionSummary = recoveryActionSummary,
            currentFingerprintSummary = fingerprintSummary
        )
        return parseHotPatchProposal(
            rawProposal = rawProposal,
            expectedPipelineId = context.pipelineId,
            fallbackRecoveryAction = recoveryDecision
        )
    }

    internal fun parseHotPatchProposal(
        rawProposal: String,
        expectedPipelineId: String? = null,
        fallbackRecoveryAction: VlmActionDecision? = null
    ): HotPatchProposal {
        val root = try {
            json.parseToJsonElement(rawProposal)
        } catch (err: SerializationException) {
            throw IllegalStateException("增量热修补丁 JSON 解析失败: ${err.message}\n$rawProposal", err)
        }
        val rootObj = root as? JsonObject
            ?: throw IllegalStateException("增量热修补丁根节点必须为 JSON Object: $rawProposal")

        val declaredTargetId = rootObj.firstString("target_pipeline_id", "targetPipelineId", "pipeline_id", "pipelineId")
        if (!declaredTargetId.isNullOrBlank() && expectedPipelineId != null && declaredTargetId != expectedPipelineId) {
            throw IllegalStateException(
                "增量热修拒绝执行：补丁试图修改非目标任务包 '$declaredTargetId'（当前仅允许修改 '$expectedPipelineId'）"
            )
        }

        val recoveryActionEl = rootObj["recovery_action"] ?: rootObj["recoveryAction"]
        val parsedRecovery = if (recoveryActionEl != null && recoveryActionEl !is JsonNull) {
            try {
                json.decodeFromJsonElement(VlmActionDecision.serializer(), recoveryActionEl)
            } catch (err: Exception) {
                throw IllegalStateException("热修 recovery_action 字段无效: ${err.message}", err)
            }
        } else {
            fallbackRecoveryAction
        }

        val opsElement = rootObj["patch_ops"] ?: rootObj["patchOps"] ?: rootObj
        val opsObj = opsElement as? JsonObject
            ?: throw IllegalStateException("增量热修补丁缺少有效的 patch_ops 对象: $rawProposal")

        val topSummary = rootObj.firstString("patch_summary", "patchSummary", "summary").orEmpty()
        val opsSummary = opsObj.firstString("summary", "patch_summary", "patchSummary").orEmpty()
        val finalSummary = topSummary.ifBlank { opsSummary }

        val parsedOps = parsePipelinePatchOps(opsObj, finalSummary)
        if (finalSummary.isBlank() && parsedOps.totalOperationCount() == 0) {
            throw IllegalStateException("增量热修补丁为空，未包含任何补丁操作或摘要。")
        }

        return HotPatchProposal(
            recoveryAction = parsedRecovery,
            patchSummary = finalSummary.ifBlank { "增量热修补丁 (${parsedOps.totalOperationCount()} 项变更)" },
            patchOps = parsedOps,
            targetPipelineId = declaredTargetId ?: expectedPipelineId
        )
    }

    private fun parsePipelinePatchOps(obj: JsonObject, fallbackSummary: String): PipelinePatchOps {
        val upsertNodes = (obj["upsert_nodes"] ?: obj["upsertNodes"])?.let { el ->
            json.decodeFromJsonElement(kotlinx.serialization.builtins.ListSerializer(StateNode.serializer()), el)
        } ?: emptyList()

        val upsertPipelineNodes = (obj["upsert_pipeline_nodes"] ?: obj["upsertPipelineNodes"])?.let { el ->
            json.decodeFromJsonElement(kotlinx.serialization.builtins.ListSerializer(PipelineNode.serializer()), el)
        } ?: emptyList()

        val addJumpBackNodes = parseJumpBackSpecs(obj["add_jump_back_nodes"] ?: obj["addJumpBackNodes"])

        val removeNodeIds = (obj["remove_node_ids"] ?: obj["removeNodeIds"])?.let { el ->
            val arr = el as? JsonArray ?: throw IllegalStateException("remove_node_ids 必须为数组")
            arr.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }
        } ?: emptyList()

        val thresholdAdjustments = parseThresholdAdjustments(
            obj["threshold_adjustments"] ?: obj["thresholdAdjustments"]
        )
        val waitAdjustments = parseWaitAdjustments(
            obj["wait_adjustments"] ?: obj["waitAdjustments"]
        )
        val waitFreezesAdjustments = parseWaitFreezesAdjustments(
            obj["wait_freezes_adjustments"] ?: obj["waitFreezesAdjustments"]
        )
        val recropTemplates = parseRecropTemplates(
            obj["recrop_templates"] ?: obj["recropTemplates"]
        )
        val refreshFingerprints = (obj["refresh_fingerprints"] ?: obj["refreshFingerprints"])?.let { el ->
            val arr = el as? JsonArray ?: throw IllegalStateException("refresh_fingerprints 必须为数组")
            arr.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }
        } ?: emptyList()

        val entryNodeId = obj.firstString("entry_node_id", "entryNodeId")?.takeIf { it.isNotBlank() }
        val timeoutMs = (obj["timeout_ms"] ?: obj["timeoutMs"])?.let { (it as? JsonPrimitive)?.longOrNull }

        return PipelinePatchOps(
            summary = obj.firstString("summary")?.ifBlank { fallbackSummary } ?: fallbackSummary,
            upsertNodes = upsertNodes,
            upsertPipelineNodes = upsertPipelineNodes,
            addJumpBackNodes = addJumpBackNodes,
            removeNodeIds = removeNodeIds,
            thresholdAdjustments = thresholdAdjustments,
            waitAdjustments = waitAdjustments,
            waitFreezesAdjustments = waitFreezesAdjustments,
            recropTemplates = recropTemplates,
            refreshFingerprints = refreshFingerprints,
            entryNodeId = entryNodeId,
            timeoutMs = timeoutMs
        )
    }

    private fun parseJumpBackSpecs(element: JsonElement?): List<JumpBackPatchSpec> {
        if (element == null || element is JsonNull) return emptyList()
        val arr = element as? JsonArray
            ?: throw IllegalStateException("add_jump_back_nodes 必须为数组")
        return arr.map { item ->
            val itemObj = item as? JsonObject
                ?: throw IllegalStateException("add_jump_back_nodes 元素必须为 JSON 对象")
            val nodeEl = itemObj["node"]
            if (nodeEl != null && nodeEl is JsonObject) {
                val node = json.decodeFromJsonElement(PipelineNode.serializer(), nodeEl)
                val parentId = itemObj.firstString("attach_to_parent_node_id", "attachToParentNodeId")
                    ?.takeIf { it.isNotBlank() }
                val isGlobal = (itemObj["global"] as? JsonPrimitive)?.booleanOrNull ?: false
                JumpBackPatchSpec(node = node, attachToParentNodeId = parentId, global = isGlobal)
            } else {
                // Allow shorthand PipelineNode directly in add_jump_back_nodes
                val node = json.decodeFromJsonElement(PipelineNode.serializer(), itemObj)
                val parentId = itemObj.firstString("attach_to_parent_node_id", "attachToParentNodeId")
                    ?.takeIf { it.isNotBlank() }
                val isGlobal = (itemObj["global"] as? JsonPrimitive)?.booleanOrNull ?: (parentId == null)
                JumpBackPatchSpec(node = node, attachToParentNodeId = parentId, global = isGlobal)
            }
        }
    }

    private fun parseThresholdAdjustments(element: JsonElement?): List<ThresholdAdjustment> {
        if (element == null || element is JsonNull) return emptyList()
        return when (element) {
            is JsonObject -> element.entries.map { (nodeId, valueEl) ->
                val v = (valueEl as? JsonPrimitive)?.doubleOrNull
                    ?: throw IllegalStateException("threshold_adjustments[$nodeId] 必须为数字")
                ThresholdAdjustment(nodeId = nodeId, newThreshold = v)
            }
            is JsonArray -> element.map { item ->
                val obj = item as? JsonObject
                    ?: throw IllegalStateException("threshold_adjustments 数组元素必须为对象")
                val nodeId = obj.firstString("node_id", "nodeId")
                    ?: throw IllegalStateException("threshold_adjustments 缺少 node_id")
                val v = ((obj["new_threshold"] ?: obj["newThreshold"] ?: obj["threshold"]) as? JsonPrimitive)?.doubleOrNull
                    ?: throw IllegalStateException("threshold_adjustments($nodeId) 缺少有效阈值数字")
                ThresholdAdjustment(nodeId = nodeId, newThreshold = v)
            }
            else -> throw IllegalStateException("threshold_adjustments 必须为对象或数组")
        }
    }

    private fun parseWaitAdjustments(element: JsonElement?): List<WaitAdjustment> {
        if (element == null || element is JsonNull) return emptyList()
        return when (element) {
            is JsonObject -> element.entries.map { (nodeId, valueEl) ->
                val v = (valueEl as? JsonPrimitive)?.longOrNull
                    ?: throw IllegalStateException("wait_adjustments[$nodeId] 必须为整数毫秒")
                WaitAdjustment(nodeId = nodeId, newWaitMs = v)
            }
            is JsonArray -> element.map { item ->
                val obj = item as? JsonObject
                    ?: throw IllegalStateException("wait_adjustments 数组元素必须为对象")
                val nodeId = obj.firstString("node_id", "nodeId")
                    ?: throw IllegalStateException("wait_adjustments 缺少 node_id")
                val v = ((obj["new_wait_ms"] ?: obj["newWaitMs"] ?: obj["waitMs"]) as? JsonPrimitive)?.longOrNull
                    ?: throw IllegalStateException("wait_adjustments($nodeId) 缺少有效毫秒值")
                WaitAdjustment(nodeId = nodeId, newWaitMs = v)
            }
            else -> throw IllegalStateException("wait_adjustments 必须为对象或数组")
        }
    }

    private fun parseWaitFreezesAdjustments(element: JsonElement?): Map<String, Long> {
        if (element == null || element is JsonNull) return emptyMap()
        return when (element) {
            is JsonObject -> buildMap {
                for ((nodeId, valueEl) in element.entries) {
                    val v = (valueEl as? JsonPrimitive)?.longOrNull
                        ?: throw IllegalStateException("wait_freezes_adjustments[$nodeId] 必须为整数毫秒")
                    put(nodeId, v)
                }
            }
            is JsonArray -> buildMap {
                for (item in element) {
                    val obj = item as? JsonObject
                        ?: throw IllegalStateException("wait_freezes_adjustments 数组元素必须为对象")
                    val nodeId = obj.firstString("node_id", "nodeId")
                        ?: throw IllegalStateException("wait_freezes_adjustments 缺少 node_id")
                    val v = ((obj["new_wait_freezes_ms"] ?: obj["newWaitFreezesMs"] ?: obj["waitFreezesMs"]) as? JsonPrimitive)?.longOrNull
                        ?: throw IllegalStateException("wait_freezes_adjustments($nodeId) 缺少有效毫秒值")
                    put(nodeId, v)
                }
            }
            else -> throw IllegalStateException("wait_freezes_adjustments 必须为对象或数组")
        }
    }

    private fun parseRecropTemplates(element: JsonElement?): List<TemplateRecropOp> {
        if (element == null || element is JsonNull) return emptyList()
        val arr = element as? JsonArray
            ?: throw IllegalStateException("recrop_templates 必须为数组")
        return arr.map { item ->
            val obj = item as? JsonObject
                ?: throw IllegalStateException("recrop_templates 元素必须为对象")
            val nodeId = obj.firstString("node_id", "nodeId")
                ?: throw IllegalStateException("recrop_templates 缺少 node_id")
            val boxEl = obj["new_box"] ?: obj["newBox"] ?: obj["box"]
                ?: throw IllegalStateException("recrop_templates($nodeId) 缺少 new_box/box")
            val box = parseGroundingBox(boxEl)
            val newThreshold = ((obj["new_threshold"] ?: obj["newThreshold"] ?: obj["threshold"]) as? JsonPrimitive)?.doubleOrNull
            val greenMask = ((obj["green_mask"] ?: obj["greenMask"]) as? JsonPrimitive)?.booleanOrNull
            TemplateRecropOp(
                nodeId = nodeId,
                newBox = box,
                newThreshold = newThreshold,
                greenMask = greenMask
            )
        }
    }

    private fun parseGroundingBox(el: JsonElement): GroundingBox {
        return when (el) {
            is JsonArray -> {
                val coords = el.map {
                    (it as? JsonPrimitive)?.intOrNull
                        ?: throw IllegalStateException("归一化坐标框数组元素必须为整数: $el")
                }
                GroundingBox.fromList(coords)
            }
            is JsonObject -> json.decodeFromJsonElement(GroundingBox.serializer(), el)
            else -> throw IllegalStateException("归一化坐标框必须为 [x1,y1,x2,y2] 或 {x1,y1,x2,y2}: $el")
        }
    }

    fun applyProposal(
        pipelineId: String,
        proposal: HotPatchProposal,
        failureScreenshot: Bitmap?,
        currentA11ySnapshot: A11ySnapshot? = null
    ): String = applyPatch(
        pipelineId = pipelineId,
        proposal = proposal,
        failureScreenshot = failureScreenshot,
        currentA11ySnapshot = currentA11ySnapshot
    )

    fun applyPatch(
        pipelineId: String,
        proposal: HotPatchProposal,
        failureScreenshot: Bitmap?,
        currentA11ySnapshot: A11ySnapshot? = null
    ): String {
        if (!proposal.targetPipelineId.isNullOrBlank() && proposal.targetPipelineId != pipelineId) {
            throw IllegalStateException(
                "热修目标不匹配：补丁目标为 '${proposal.targetPipelineId}'，拒绝写入 '$pipelineId'"
            )
        }
        if (proposal.patchOps.recropTemplates.isNotEmpty()) {
            val bmp = failureScreenshot
                ?: throw IllegalStateException("热修包含重切模板指令，但缺少故障现场截图。")
            if (bmp.isRecycled) {
                throw IllegalStateException("故障现场截图已回收，无法重切模板。")
            }
        }
        val templatesDir = pipelineRepository.templatesDir(pipelineId)
        return applyPatchWithRecropHandler(
            pipelineId = pipelineId,
            ops = proposal.patchOps,
            currentA11ySnapshot = currentA11ySnapshot,
            recropHandler = { op ->
                validateSafeNodeId(op.nodeId)
                val bmp = failureScreenshot
                    ?: throw IllegalStateException("热修包含重切模板指令 (${op.nodeId})，但缺少故障现场截图。")
                if (bmp.isRecycled) {
                    throw IllegalStateException("故障现场截图已回收，无法为节点 ${op.nodeId} 重切模板。")
                }
                val outFile = File(templatesDir, "${op.nodeId}.png")
                require(outFile.canonicalFile.parentFile == templatesDir.canonicalFile) {
                    "非法的模板输出路径越界: ${op.nodeId}"
                }
                OpenCvMatcher.cropCoreTemplateAndExtractColors(
                    bitmap = bmp,
                    normalizedBox = op.newBox,
                    outputFile = outFile
                )
            }
        )
    }

    internal fun applyPatchWithRecropHandler(
        pipelineId: String,
        ops: PipelinePatchOps,
        currentA11ySnapshot: A11ySnapshot? = null,
        recropHandler: (TemplateRecropOp) -> ExtractedTemplateFeature
    ): String {
        pipelineRepository.validatePipelineId(pipelineId)
        val current = pipelineRepository.load(pipelineId)
        // Validate preconditions BEFORE snapshot & BEFORE touching any template file
        validatePatchPreconditions(current, ops, currentA11ySnapshot)

        // Mandatory immutable snapshot backup BEFORE modifying pipeline.json or templates/
        val snapshotId = createImmutableSnapshotOrThrow(pipelineId, ops.summary)

        try {
            val patched = applyIncrementalOps(
                current = current,
                ops = ops,
                currentA11ySnapshot = currentA11ySnapshot,
                recropHandler = recropHandler
            )
            pipelineRepository.save(patched)
            return snapshotId
        } catch (err: Throwable) {
            try {
                rollbackToSnapshot(pipelineId, snapshotId)
            } catch (rbErr: Throwable) {
                err.addSuppressed(rbErr)
            }
            throw err
        }
    }

    internal fun validateSafeNodeId(nodeId: String) {
        require(nodeId.isNotBlank()) { "节点 ID 不能为空" }
        require(nodeId != "." && nodeId != ".." && !nodeId.contains("..")) {
            "非法的节点 ID (禁止路径穿越): $nodeId"
        }
        require(!nodeId.contains('/') && !nodeId.contains('\\') && !nodeId.contains('\u0000')) {
            "非法的节点 ID (禁止路径分隔符): $nodeId"
        }
    }

    private fun validatePatchPreconditions(
        current: PipelinePackage,
        ops: PipelinePatchOps,
        currentA11ySnapshot: A11ySnapshot?
    ) {
        val simulatedIds = linkedSetOf<String>()
        current.resolvePipelineNodes().forEach { simulatedIds += it.id }
        current.nodes.forEach { simulatedIds += it.id }
        ops.removeNodeIds.forEach { id ->
            validateSafeNodeId(id)
            simulatedIds.remove(id)
        }
        ops.upsertNodes.forEach { node ->
            validateSafeNodeId(node.id)
            simulatedIds += node.id
        }
        ops.upsertPipelineNodes.forEach { node ->
            validateSafeNodeId(node.id)
            simulatedIds += node.id
        }
        ops.addJumpBackNodes.forEach { spec ->
            validateSafeNodeId(spec.node.id)
            simulatedIds += spec.node.id
            spec.attachToParentNodeId?.takeIf { it.isNotBlank() }?.let { parentId ->
                validateSafeNodeId(parentId)
                if (parentId !in simulatedIds) {
                    throw IllegalStateException("add_jump_back_nodes 引用了不存在的父节点: $parentId")
                }
            }
        }
        for (adj in ops.thresholdAdjustments) {
            validateSafeNodeId(adj.nodeId)
            if (adj.nodeId !in simulatedIds) {
                throw IllegalStateException("热修阈值调整引用了不存在的节点: ${adj.nodeId}")
            }
        }
        for (adj in ops.waitAdjustments) {
            validateSafeNodeId(adj.nodeId)
            if (adj.nodeId !in simulatedIds) {
                throw IllegalStateException("热修延时调整引用了不存在的节点: ${adj.nodeId}")
            }
        }
        for (nodeId in ops.waitFreezesAdjustments.keys) {
            validateSafeNodeId(nodeId)
            if (nodeId !in simulatedIds) {
                throw IllegalStateException("热修 wait_freezes 调整引用了不存在的节点: $nodeId")
            }
        }
        for (op in ops.recropTemplates) {
            validateSafeNodeId(op.nodeId)
            if (op.nodeId !in simulatedIds) {
                throw IllegalStateException("热修重切模板引用了不存在的节点: ${op.nodeId}")
            }
        }
        if (ops.refreshFingerprints.isNotEmpty()) {
            for (nodeId in ops.refreshFingerprints) {
                validateSafeNodeId(nodeId)
            }
            if (currentA11ySnapshot == null ||
                currentA11ySnapshot.degraded ||
                currentA11ySnapshot.perceptionMode != PerceptionMode.HYBRID_A11Y_AND_VISION
            ) {
                throw IllegalStateException(
                    "热修包含 refresh_fingerprints，但当前现场无有效常规 App 无障碍快照。"
                )
            }
            for (nodeId in ops.refreshFingerprints) {
                if (nodeId !in simulatedIds) {
                    throw IllegalStateException("热修刷新指纹引用了不存在的节点: $nodeId")
                }
            }
        }
        val finalEntry = ops.entryNodeId ?: current.entryNodeId
        validateSafeNodeId(finalEntry)
        if (finalEntry !in simulatedIds) {
            throw IllegalStateException("热修后入口节点 '$finalEntry' 不存在，已拒绝写入。")
        }
    }

    internal fun applyIncrementalOps(
        current: PipelinePackage,
        ops: PipelinePatchOps,
        recropHandler: (TemplateRecropOp) -> ExtractedTemplateFeature
    ): PipelinePackage = applyIncrementalOps(
        current = current,
        ops = ops,
        currentA11ySnapshot = null,
        recropHandler = recropHandler
    )

    internal fun applyIncrementalOps(
        current: PipelinePackage,
        ops: PipelinePatchOps,
        currentA11ySnapshot: A11ySnapshot?,
        recropHandler: (TemplateRecropOp) -> ExtractedTemplateFeature
    ): PipelinePackage {
        val pipelineMap = linkedMapOf<String, PipelineNode>()
        current.resolvePipelineNodes().forEach { pipelineMap[it.id] = it }

        val stateMap = linkedMapOf<String, StateNode>()
        current.nodes.forEach { stateMap[it.id] = it }
        pipelineMap.values.forEach { pNode ->
            if (pNode.id !in stateMap) {
                stateMap[pNode.id] = pNode.toStateNode()
            }
        }

        val globalJumpBacks = current.globalJumpBackNodeIds.toMutableList()

        // 1. Remove deleted nodes and purge dangling references
        if (ops.removeNodeIds.isNotEmpty()) {
            val removeSet = ops.removeNodeIds.toSet()
            removeSet.forEach { id ->
                pipelineMap.remove(id)
                stateMap.remove(id)
            }
            globalJumpBacks.removeAll(removeSet)
            for ((id, pNode) in pipelineMap.entries.toList()) {
                val nextClean = pNode.next.filterNot { it in removeSet }
                val jbClean = pNode.jumpBack.filterNot { it in removeSet }
                val errClean = pNode.onError.filterNot { it in removeSet }
                if (nextClean != pNode.next || jbClean != pNode.jumpBack || errClean != pNode.onError) {
                    pipelineMap[id] = pNode.copy(next = nextClean, jumpBack = jbClean, onError = errClean)
                }
            }
            for ((id, sNode) in stateMap.entries.toList()) {
                val nextClean = sNode.nextNodeIds.filterNot { it in removeSet }
                val jbClean = sNode.jumpBackNodeIds.filterNot { it in removeSet }
                val errClean = sNode.onErrorNodeIds.filterNot { it in removeSet }
                if (nextClean != sNode.nextNodeIds || jbClean != sNode.jumpBackNodeIds || errClean != sNode.onErrorNodeIds) {
                    stateMap[id] = sNode.copy(nextNodeIds = nextClean, jumpBackNodeIds = jbClean, onErrorNodeIds = errClean)
                }
            }
        }

        // 2a. Upsert legacy StateNodes (strictly IN-PLACE replacement — zero stale rule remnants)
        ops.upsertNodes.forEach { sNode ->
            stateMap[sNode.id] = sNode
            pipelineMap[sNode.id] = sNode.toPipelineNode()
        }

        // 2b. Upsert declarative PipelineNodes (strictly IN-PLACE replacement — zero stale rule remnants)
        ops.upsertPipelineNodes.forEach { pNode ->
            pipelineMap[pNode.id] = pNode
            stateMap[pNode.id] = pNode.toStateNode()
        }

        // 3. Add [JumpBack] interrupt nodes and insert at HEAD of parent jumpBack or globalJumpBackNodeIds (deduped)
        for (spec in ops.addJumpBackNodes) {
            val jbNode = spec.node
            pipelineMap[jbNode.id] = jbNode
            stateMap[jbNode.id] = jbNode.toStateNode()

            val parentId = spec.attachToParentNodeId?.takeIf { it.isNotBlank() }
            if (parentId != null) {
                val parentPipe = pipelineMap[parentId]
                    ?: throw IllegalStateException("add_jump_back_nodes 引用了不存在的父节点: $parentId")
                val newJumpBacks = (listOf(jbNode.id) + parentPipe.jumpBack).distinct()
                pipelineMap[parentId] = parentPipe.copy(jumpBack = newJumpBacks)
                stateMap[parentId]?.let { parentState ->
                    stateMap[parentId] = parentState.copy(jumpBackNodeIds = newJumpBacks)
                }
            }
            if (spec.global || parentId == null) {
                val updatedGlobal = (listOf(jbNode.id) + globalJumpBacks).distinct()
                globalJumpBacks.clear()
                globalJumpBacks.addAll(updatedGlobal)
            }
        }

        // 4. Adjust match thresholds on existing nodes (in-place)
        for (adj in ops.thresholdAdjustments) {
            val pTarget = pipelineMap[adj.nodeId]
                ?: throw IllegalStateException("热修阈值调整引用了不存在的节点: ${adj.nodeId}")
            val clamped = adj.newThreshold.coerceIn(0.30, 0.99)
            pipelineMap[adj.nodeId] = pTarget.copy(threshold = clamped)

            stateMap[adj.nodeId]?.let { sTarget ->
                val updatedConds = sTarget.matchConditions.map { cond ->
                    if (cond is MatchCondition.TemplateMatch) cond.copy(threshold = clamped) else cond
                }
                stateMap[adj.nodeId] = sTarget.copy(matchConditions = updatedConds)
            }
        }

        // 5. Adjust wait durations on existing nodes (in-place)
        for (adj in ops.waitAdjustments) {
            val pTarget = pipelineMap[adj.nodeId]
                ?: throw IllegalStateException("热修延时调整引用了不存在的节点: ${adj.nodeId}")
            val clampedMs = adj.newWaitMs.coerceIn(50L, 60_000L)
            pipelineMap[adj.nodeId] = pTarget.copy(waitMs = clampedMs)

            stateMap[adj.nodeId]?.let { sTarget ->
                val hasWait = sTarget.actions.any { it is PipelineAction.WaitAction }
                val updatedActions = if (hasWait) {
                    sTarget.actions.map { act ->
                        if (act is PipelineAction.WaitAction) act.copy(durationMs = clampedMs) else act
                    }
                } else {
                    sTarget.actions + PipelineAction.WaitAction(durationMs = clampedMs)
                }
                stateMap[adj.nodeId] = sTarget.copy(actions = updatedActions)
            }
        }

        // 6. Adjust wait_freezes durations on existing nodes (in-place)
        for ((nodeId, newFreezeMs) in ops.waitFreezesAdjustments) {
            val pTarget = pipelineMap[nodeId]
                ?: throw IllegalStateException("热修 wait_freezes 调整引用了不存在的节点: $nodeId")
            val clampedFreezeMs = newFreezeMs.coerceIn(0L, 60_000L)
            pipelineMap[nodeId] = pTarget.copy(waitFreezesMs = clampedFreezeMs)

            stateMap[nodeId]?.let { sTarget ->
                stateMap[nodeId] = sTarget.copy(waitFreezesMs = clampedFreezeMs)
            }
        }

        // 7. Re-crop template PNGs and purge stale template paths/selectors/color rules in-place
        for (op in ops.recropTemplates) {
            val pTarget = pipelineMap[op.nodeId]
                ?: throw IllegalStateException("热修重切模板引用了不存在的节点: ${op.nodeId}")
            val extracted = recropHandler(op)
            val expandedRoi = GroundingBox(
                x1 = (op.newBox.x1 - 40).coerceIn(0, 1000),
                y1 = (op.newBox.y1 - 40).coerceIn(0, 1000),
                x2 = (op.newBox.x2 + 40).coerceIn(0, 1000),
                y2 = (op.newBox.y2 + 40).coerceIn(0, 1000)
            )
            val sTarget = stateMap[op.nodeId]
            val existingThreshold = sTarget?.matchConditions
                ?.filterIsInstance<MatchCondition.TemplateMatch>()
                ?.firstOrNull()?.threshold
                ?: pTarget.threshold
            val finalThreshold = (op.newThreshold ?: existingThreshold).coerceIn(0.30, 0.99)
            val finalGreenMask = op.greenMask ?: pTarget.greenMask
            val updatedMatcherType = if (pTarget.matcherType == MatcherType.FEATURE) {
                MatcherType.FEATURE
            } else {
                MatcherType.TEMPLATE
            }

            // Replace in-place on PipelineNode and purge stale non-template match criteria
            pipelineMap[op.nodeId] = pTarget.copy(
                matcherType = updatedMatcherType,
                roi = expandedRoi.toList(),
                templatePath = extracted.templatePath,
                greenMask = finalGreenMask,
                threshold = finalThreshold,
                accessibilitySelector = null,
                fingerprint = null,
                colorRanges = emptyList(),
                action = if (pTarget.action == "wait") "tap" else pTarget.action,
                actionBox = op.newBox.toList()
            )

            if (sTarget != null) {
                val preservedOcr = sTarget.matchConditions.filterIsInstance<MatchCondition.OcrTextMatch>()
                val newConditions = buildList {
                    add(
                        MatchCondition.TemplateMatch(
                            templatePath = extracted.templatePath,
                            roi = expandedRoi,
                            threshold = finalThreshold,
                            greenMask = finalGreenMask
                        )
                    )
                    if (extracted.colorPoints.isNotEmpty()) {
                        add(
                            MatchCondition.MultiColorMatch(
                                roi = op.newBox,
                                points = extracted.colorPoints
                            )
                        )
                    }
                    addAll(preservedOcr)
                }
                val updatedActions = sTarget.actions.map { act ->
                    if (act is PipelineAction.ClickAction) act.copy(roi = op.newBox) else act
                }
                stateMap[op.nodeId] = sTarget.copy(
                    matchConditions = newConditions,
                    actions = updatedActions,
                    fingerprint = null
                )
            }
        }

        // 8. Refresh StructuralFingerprint in-place for regular App nodes using live A11ySnapshot
        if (ops.refreshFingerprints.isNotEmpty()) {
            val snap = currentA11ySnapshot
                ?: throw IllegalStateException("热修 refresh_fingerprints 缺少当前无障碍快照。")
            if (snap.degraded || snap.perceptionMode != PerceptionMode.HYBRID_A11Y_AND_VISION) {
                throw IllegalStateException("当前无障碍快照已降级或为纯视觉模式，无法刷新 StructuralFingerprint。")
            }
            for (nodeId in ops.refreshFingerprints) {
                val pTarget = pipelineMap[nodeId]
                    ?: throw IllegalStateException("热修刷新指纹引用了不存在的节点: $nodeId")
                val minJaccard = pTarget.fingerprint?.minJaccard ?: StructuralFingerprint.DEFAULT_MIN_JACCARD
                val freshFp = StructuralFingerprint.fromA11ySnapshot(snap, minJaccard = minJaccard)

                pipelineMap[nodeId] = pTarget.copy(fingerprint = freshFp)
                stateMap[nodeId]?.let { sTarget ->
                    val updatedConds = sTarget.matchConditions.map { cond ->
                        if (cond is MatchCondition.AccessibilityNodeMatch) {
                            cond.copy(fingerprint = freshFp)
                        } else {
                            cond
                        }
                    }
                    stateMap[nodeId] = sTarget.copy(
                        matchConditions = updatedConds,
                        fingerprint = freshFp
                    )
                }
            }
        }

        val finalEntry = ops.entryNodeId ?: current.entryNodeId
        if (finalEntry !in pipelineMap) {
            throw IllegalStateException("热修后入口节点 '$finalEntry' 不存在，已拒绝写入。")
        }

        val keepLegacyNodes = current.nodes.isNotEmpty() || ops.upsertNodes.isNotEmpty()
        val populatePipelineNodes = current.pipelineNodes.isNotEmpty() ||
            ops.upsertPipelineNodes.isNotEmpty() ||
            ops.addJumpBackNodes.isNotEmpty() ||
            ops.waitFreezesAdjustments.isNotEmpty() ||
            ops.refreshFingerprints.isNotEmpty() ||
            !keepLegacyNodes

        return current.copy(
            version = current.version + 1,
            timeoutMs = (ops.timeoutMs ?: current.timeoutMs).coerceIn(5_000L, 120_000L),
            entryNodeId = finalEntry,
            nodes = if (keepLegacyNodes) stateMap.values.toList() else emptyList(),
            pipelineNodes = if (populatePipelineNodes) pipelineMap.values.toList() else emptyList(),
            globalJumpBackNodeIds = globalJumpBacks.distinct()
        )
    }

    /**
     * Creates a verified, immutable snapshot directory `snapshots/v<timestamp>/` containing an exact
     * byte-for-byte copy of `pipeline.json` and `templates/`.
     * If any error occurs during backup, partial snapshot files are deleted and the exception is rethrown
     * so live `pipeline.json` and `templates/` are never modified without a valid backup.
     */
    fun createImmutableSnapshotOrThrow(
        pipelineId: String,
        summary: String = ""
    ): String {
        pipelineRepository.validatePipelineId(pipelineId)
        val pipeDir = pipelineRepository.pipelineDir(pipelineId)
        val srcJson = File(pipeDir, "pipeline.json")
        if (!srcJson.exists() || !srcJson.isFile) {
            throw IllegalStateException("无法创建不可变快照：找不到 ${srcJson.absolutePath}")
        }

        val snapshotsRoot = File(pipeDir, "snapshots")
        if (snapshotsRoot.exists() && !snapshotsRoot.isDirectory) {
            throw IllegalStateException("无法创建快照根目录，路径被非目录文件占用: ${snapshotsRoot.absolutePath}")
        }
        if (!snapshotsRoot.exists() && !snapshotsRoot.mkdirs()) {
            throw IllegalStateException("无法创建快照根目录: ${snapshotsRoot.absolutePath}")
        }

        val baseTs = System.currentTimeMillis()
        var seq = 0
        var snapshotId = "v$baseTs"
        while (File(snapshotsRoot, snapshotId).exists()) {
            seq++
            snapshotId = "v${baseTs}_$seq"
        }

        val snapDir = File(snapshotsRoot, snapshotId)
        try {
            if (!snapDir.mkdirs()) {
                throw IllegalStateException("无法创建不可变快照目录: ${snapDir.absolutePath}")
            }
            copyFileByteVerified(srcJson, File(snapDir, "pipeline.json"))

            val snapTemplates = File(snapDir, "templates")
            if (!snapTemplates.mkdirs()) {
                throw IllegalStateException("无法创建快照模板目录: ${snapTemplates.absolutePath}")
            }
            val srcTemplates = pipelineRepository.templatesDir(pipelineId)
            if (srcTemplates.exists()) {
                copyDirectoryByteVerified(srcTemplates, snapTemplates)
            }
            val meta = SnapshotMetadataFile(
                snapshotId = snapshotId,
                timestampMs = baseTs,
                summary = summary.trim()
            )
            File(snapDir, "snapshot_meta.json").writeText(json.encodeToString(meta))
        } catch (t: Throwable) {
            snapDir.deleteRecursively()
            throw t
        }
        return snapshotId
    }

    fun createSnapshot(pipeline: PipelinePackage): String {
        pipelineRepository.validatePipelineId(pipeline.id)
        val pipeDir = pipelineRepository.pipelineDir(pipeline.id)
        val srcJson = File(pipeDir, "pipeline.json")
        if (!srcJson.exists()) {
            pipelineRepository.save(pipeline)
        }
        return createImmutableSnapshotOrThrow(pipeline.id)
    }

    fun listSnapshotIds(pipelineId: String): List<String> {
        pipelineRepository.validatePipelineId(pipelineId)
        val snapshotsRoot = File(pipelineRepository.pipelineDir(pipelineId), "snapshots")
        if (!snapshotsRoot.exists() || !snapshotsRoot.isDirectory) return emptyList()
        return snapshotsRoot.listFiles()
            ?.filter { it.isDirectory && SNAPSHOT_ID_REGEX.matches(it.name) }
            ?.map { it.name }
            ?.sortedWith(compareBy({ parseSnapshotSortKey(it).first }, { parseSnapshotSortKey(it).second }))
            .orEmpty()
    }

    /**
     * Byte-for-byte rollback to any historical snapshot without mutating any historical snapshot directory.
     * Clears any extra/stale files added in later versions inside `templates/` so the live `pipeline.json`
     * and `templates/` match the target snapshot 100% byte-for-byte.
     */
    fun rollbackToSnapshot(pipelineId: String, snapshotId: String): PipelinePackage {
        pipelineRepository.validatePipelineId(pipelineId)
        validateSnapshotId(snapshotId)

        val pipeDir = pipelineRepository.pipelineDir(pipelineId)
        val snapDir = File(File(pipeDir, "snapshots"), snapshotId)
        val snapJson = File(snapDir, "pipeline.json")
        if (!snapDir.exists() || !snapDir.isDirectory || !snapJson.exists() || !snapJson.isFile) {
            throw IllegalStateException("快照 $snapshotId 不存在或已损坏，缺少 pipeline.json。")
        }

        // Parse target snapshot JSON first to ensure integrity before touching live files
        val parsedSnapshotPkg = try {
            json.decodeFromString(PipelinePackage.serializer(), snapJson.readText())
        } catch (err: Exception) {
            throw IllegalStateException("快照 $snapshotId 的 pipeline.json 校验失败: ${err.message}", err)
        }
        if (parsedSnapshotPkg.id != pipelineId) {
            throw IllegalStateException("快照 $snapshotId 所属 Pipeline ID 不匹配: ${parsedSnapshotPkg.id} != $pipelineId")
        }

        // Atomically replace live pipeline.json with exact snapshot bytes
        val liveJson = File(pipeDir, "pipeline.json")
        val tmpJson = File(pipeDir, "pipeline.json.rollback.tmp")
        try {
            copyFileByteVerified(snapJson, tmpJson)
            moveReplacing(tmpJson, liveJson)
        } catch (t: Throwable) {
            tmpJson.delete()
            throw t
        }

        // Completely replace live templates/ with exact snapshot templates/ contents
        val snapTemplates = File(snapDir, "templates")
        val dstTemplates = pipelineRepository.templatesDir(pipelineId)
        if (dstTemplates.exists() && !dstTemplates.deleteRecursively()) {
            throw IllegalStateException("回滚清理旧模板目录失败: ${dstTemplates.absolutePath}")
        }
        if (!dstTemplates.mkdirs()) {
            throw IllegalStateException("回滚重建模板目录失败: ${dstTemplates.absolutePath}")
        }
        if (snapTemplates.exists() && snapTemplates.isDirectory) {
            copyDirectoryByteVerified(snapTemplates, dstTemplates)
        }

        return pipelineRepository.load(pipelineId)
    }

    fun rollbackToLatestSnapshot(pipelineId: String): PipelinePackage {
        val latestId = listSnapshotIds(pipelineId).lastOrNull()
            ?: throw IllegalStateException("Pipeline ($pipelineId) 没有可回滚的历史快照。")
        return rollbackToSnapshot(pipelineId, latestId)
    }

    private fun validateSnapshotId(snapshotId: String) {
        require(snapshotId.isNotBlank() && SNAPSHOT_ID_REGEX.matches(snapshotId)) {
            "非法的快照 ID: $snapshotId"
        }
    }

    private fun copyFileByteVerified(src: File, dst: File) {
        dst.parentFile?.let { parent ->
            if (!parent.exists() && !parent.mkdirs()) {
                throw IllegalStateException("无法创建目录: ${parent.absolutePath}")
            }
        }
        val expectedBytes = src.readBytes()
        dst.writeBytes(expectedBytes)
        val actualBytes = dst.readBytes()
        if (!actualBytes.contentEquals(expectedBytes)) {
            throw IllegalStateException("文件复制字节校验失败: ${src.absolutePath} -> ${dst.absolutePath}")
        }
    }

    private fun copyDirectoryByteVerified(srcDir: File, dstDir: File) {
        val children = srcDir.listFiles() ?: return
        for (child in children) {
            val target = File(dstDir, child.name)
            if (child.isDirectory) {
                if (!target.exists() && !target.mkdirs()) {
                    throw IllegalStateException("无法创建模板子目录: ${target.absolutePath}")
                }
                copyDirectoryByteVerified(child, target)
            } else if (child.isFile) {
                copyFileByteVerified(child, target)
            }
        }
    }

    private fun moveReplacing(src: File, dst: File) {
        try {
            java.nio.file.Files.move(
                src.toPath(),
                dst.toPath(),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE
            )
        } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
            java.nio.file.Files.move(
                src.toPath(),
                dst.toPath(),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING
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

    private fun JsonObject.firstString(vararg keys: String): String? {
        for (k in keys) {
            val el = this[k]
            if (el is JsonPrimitive && el.isString) {
                return el.content
            }
        }
        return null
    }

    companion object {
        private val SNAPSHOT_ID_REGEX = Regex("^v[0-9]+(_[0-9]+)?$")
    }
}
