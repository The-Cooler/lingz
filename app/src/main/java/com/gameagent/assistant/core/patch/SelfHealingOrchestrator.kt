package com.gameagent.assistant.core.patch

import com.gameagent.assistant.core.config.ValidatedConfig
import com.gameagent.assistant.core.network.OpenAiCompatibleClient
import com.gameagent.assistant.core.network.VlmActionDecision
import com.gameagent.assistant.core.network.VlmActionType
import com.gameagent.assistant.core.pipeline.PipelinePackage
import com.gameagent.assistant.core.pipeline.StructuralFingerprint
import com.gameagent.assistant.service.accessibility.A11ySnapshot
import com.gameagent.assistant.service.accessibility.HumanizedGestureExecutor
import com.gameagent.assistant.service.accessibility.NormalizedBox
import com.gameagent.assistant.service.accessibility.NormalizedPoint
import com.gameagent.assistant.service.accessibility.PerceptionMode
import com.gameagent.assistant.service.accessibility.ViewportRect
import kotlinx.coroutines.delay

/**
 * Pure-Kotlin snapshot of an `on_error` failure scene containing:
 * - Target [pipeline] & [failedNodeId] & [failureReason]
 * - 720p canonical screenshot ([screenshotBase64Jpeg])
 * - Compact accessibility tree ([a11ySnapshot]) and derived [currentFingerprint]
 */
data class SelfHealingContext(
    val pipeline: PipelinePackage,
    val failedNodeId: String,
    val failureReason: String,
    val screenshotBase64Jpeg: String,
    val a11ySnapshot: A11ySnapshot? = null,
    val currentFingerprint: StructuralFingerprint? = a11ySnapshot?.let { snap ->
        if (!snap.degraded && snap.perceptionMode == PerceptionMode.HYBRID_A11Y_AND_VISION) {
            StructuralFingerprint.fromA11ySnapshot(snap)
        } else {
            null
        }
    }
) {
    val pipelineId: String
        get() = pipeline.id

    val compactUiTreeSummary: String
        get() = a11ySnapshot?.toCompactPromptSummary().orEmpty()
}

data class SelfHealingResult(
    val proposal: HotPatchProposal,
    val recoveryDecision: VlmActionDecision,
    val recoveryExecuted: Boolean,
    val requiresManualAttention: Boolean,
    val manualAttentionReason: String?,
    val recoveryActionSummary: String
) {
    val affectedNodeIds: List<String>
        get() = proposal.patchOps.affectedNodeIds()

    val totalOpCount: Int
        get() = proposal.patchOps.totalOperationCount()
}

/**
 * Two-stage `on_error` Self-Healing orchestrator:
 * 1. Stage 1 (One-shot Recovery): Routes 720p screenshot + compact A11y tree through
 *    [OpenAiCompatibleClient.decideNextAction] honoring the active vision model configuration,
 *    executes `tap` / `swipe` / `wait` via [HumanizedGestureExecutor] to clear blocking UI, or
 *    honestly records `need_manual_pin` / `take_over` without crashing.
 * 2. Stage 2 (Incremental Patch Proposal): Calls main model via
 *    [HotPatchManager.requestHotPatch] with target `pipeline.json`, failure context, Stage 1
 *    recovery context, compact UI tree, and (if `mainModel.supportsVision`) 720p screenshot to
 *    produce structured [PipelinePatchOps] pending user confirmation.
 */
class SelfHealingOrchestrator(
    private val openAiClient: OpenAiCompatibleClient,
    private val hotPatchManager: HotPatchManager,
    private val gestureExecutorProvider: () -> HumanizedGestureExecutor?,
    private val viewportProvider: () -> ViewportRect,
    private val delayFn: suspend (Long) -> Unit = { delay(it) },
    private val onStatusUpdate: (String) -> Unit = {},
    private val onShowBoxes: (List<NormalizedBox>) -> Unit = {}
) {
    suspend fun runSelfHealing(
        config: ValidatedConfig,
        context: SelfHealingContext,
        userInstruction: String
    ): SelfHealingResult {
        val cleanInstruction = userInstruction.trim()
        require(cleanInstruction.isNotEmpty()) { "异常自愈修复说明不能为空" }

        onStatusUpdate("阶段 1/2：按视觉路由执行一次性接管定位...")
        val recoveryIntent = buildString {
            append("本地状态机在节点 ${context.failedNodeId} 触发 on_error 暂停。")
            if (context.failureReason.isNotBlank()) {
                append("失败原因: ${context.failureReason}。")
            }
            append("请先根据用户要求「$cleanInstruction」执行一次性现场接管恢复操作（若需人工介入则返回 need_manual_pin 或 take_over）。")
        }
        val historySummary = "pipeline=${context.pipelineId}, failedNode=${context.failedNodeId}, reason=${context.failureReason}"

        val recoveryDecision = openAiClient.decideNextAction(
            config = config,
            screenshotBase64Jpeg = context.screenshotBase64Jpeg,
            userIntent = recoveryIntent,
            historySummary = historySummary,
            uiTreeSummary = context.compactUiTreeSummary
        )

        var recoveryExecuted = false
        var requiresManualAttention = false
        var manualAttentionReason: String? = null
        val recoveryActionSummary: String

        when (recoveryDecision.actionType()) {
            VlmActionType.TAP -> {
                val box = recoveryDecision.targetBoxOrNull()
                if (box != null) {
                    val executor = gestureExecutorProvider()
                        ?: throw IllegalStateException("无障碍服务未连接，无法执行现场接管点击动作。")
                    val viewport = viewportProvider()
                    val clampedBox = box.toNormalizedBox("自愈接管点击")
                    onShowBoxes(listOf(clampedBox))
                    val pt = NormalizedPoint(
                        x = ((box.x1 + box.x2) / 2).coerceIn(0, 1000),
                        y = ((box.y1 + box.y2) / 2).coerceIn(0, 1000)
                    )
                    val ok = executor.tap(
                        point = pt,
                        viewport = viewport,
                        targetClampBox = clampedBox
                    )
                    onShowBoxes(emptyList())
                    if (!ok) {
                        throw IllegalStateException("一次性接管点击手势执行失败 (${pt.x}, ${pt.y})")
                    }
                    recoveryExecuted = true
                    recoveryActionSummary = "已执行一次性接管 tap box=${box.toList()} center=(${pt.x},${pt.y}) thought=${recoveryDecision.thought}"
                } else {
                    requiresManualAttention = true
                    manualAttentionReason = recoveryDecision.thought.ifBlank { "视觉模型未返回有效点击坐标" }
                    recoveryActionSummary = "接管阶段 tap 缺少坐标，转为仅生成补丁: $manualAttentionReason"
                }
            }
            VlmActionType.SWIPE -> {
                val startBox = recoveryDecision.targetBoxOrNull()
                val endBox = recoveryDecision.endBoxOrNull()
                if (startBox != null && endBox != null) {
                    val executor = gestureExecutorProvider()
                        ?: throw IllegalStateException("无障碍服务未连接，无法执行现场接管滑动动作。")
                    val viewport = viewportProvider()
                    onShowBoxes(
                        listOf(
                            startBox.toNormalizedBox("接管滑动起点"),
                            endBox.toNormalizedBox("接管滑动终点")
                        )
                    )
                    val startPt = NormalizedPoint(
                        x = ((startBox.x1 + startBox.x2) / 2).coerceIn(0, 1000),
                        y = ((startBox.y1 + startBox.y2) / 2).coerceIn(0, 1000)
                    )
                    val endPt = NormalizedPoint(
                        x = ((endBox.x1 + endBox.x2) / 2).coerceIn(0, 1000),
                        y = ((endBox.y1 + endBox.y2) / 2).coerceIn(0, 1000)
                    )
                    val ok = executor.swipe(start = startPt, end = endPt, viewport = viewport)
                    onShowBoxes(emptyList())
                    if (!ok) {
                        throw IllegalStateException("一次性接管滑动手势执行失败")
                    }
                    recoveryExecuted = true
                    recoveryActionSummary = "已执行一次性接管 swipe box=${startBox.toList()} endBox=${endBox.toList()} thought=${recoveryDecision.thought}"
                } else {
                    requiresManualAttention = true
                    manualAttentionReason = recoveryDecision.thought.ifBlank { "视觉模型未返回完整滑动起止坐标" }
                    recoveryActionSummary = "接管阶段 swipe 缺少完整坐标，转为仅生成补丁: $manualAttentionReason"
                }
            }
            VlmActionType.BACK -> {
                val executor = gestureExecutorProvider()
                    ?: throw IllegalStateException("无障碍服务未连接，无法执行现场接管返回动作。")
                val ok = executor.back()
                if (!ok) {
                    throw IllegalStateException("一次性接管系统返回动作执行失败")
                }
                recoveryExecuted = true
                recoveryActionSummary = "已执行一次性接管 back thought=${recoveryDecision.thought}"
            }
            VlmActionType.WAIT -> {
                val waitMs = recoveryDecision.waitMs.coerceIn(100L, 10_000L)
                onStatusUpdate("阶段 1/2：执行一次性接管等待 (${waitMs}ms)...")
                delayFn(waitMs)
                recoveryExecuted = true
                recoveryActionSummary = "已执行一次性接管 wait=${waitMs}ms thought=${recoveryDecision.thought}"
            }
            VlmActionType.DONE -> {
                recoveryExecuted = false
                recoveryActionSummary = "视觉模型判定无需额外接管动作 (done): ${recoveryDecision.thought}"
            }
            VlmActionType.REPLY -> {
                requiresManualAttention = true
                manualAttentionReason = recoveryDecision.reply?.takeIf { it.isNotBlank() }
                    ?: "现场接管阶段返回文本回复，需人工确认"
                onStatusUpdate("接管阶段回复：$manualAttentionReason，继续生成增量补丁...")
                recoveryActionSummary = "接管阶段返回 reply ($manualAttentionReason)，未执行自动触控"
            }
            VlmActionType.NEED_MANUAL_PIN, VlmActionType.TAKE_OVER -> {
                requiresManualAttention = true
                manualAttentionReason = recoveryDecision.thought.ifBlank {
                    "视觉模型返回 ${recoveryDecision.action}，需要人工关注"
                }
                onStatusUpdate("接管需要人工确认 (${recoveryDecision.action})：$manualAttentionReason，继续生成增量补丁...")
                recoveryActionSummary = "接管阶段返回 ${recoveryDecision.action} ($manualAttentionReason)，未执行自动触控"
            }
            VlmActionType.READ_PLAYBOOK -> {
                requiresManualAttention = true
                manualAttentionReason = "现场接管阶段不支持读取攻略文档"
                recoveryActionSummary = "接管阶段返回 read_playbook，未执行自动触控"
            }
            VlmActionType.CALL_SHORTCUT -> {
                requiresManualAttention = true
                manualAttentionReason = "现场接管阶段不支持直接调用快捷动作"
                recoveryActionSummary = "接管阶段返回 call_shortcut，未执行自动触控"
            }
        }

        onStatusUpdate("阶段 2/2：调用主模型生成增量热修补丁...")
        val proposal = hotPatchManager.requestHotPatch(
            config = config,
            context = context,
            userInstruction = cleanInstruction,
            recoveryDecision = recoveryDecision,
            recoveryActionSummary = recoveryActionSummary
        )

        return SelfHealingResult(
            proposal = proposal,
            recoveryDecision = recoveryDecision,
            recoveryExecuted = recoveryExecuted,
            requiresManualAttention = requiresManualAttention,
            manualAttentionReason = manualAttentionReason,
            recoveryActionSummary = recoveryActionSummary
        )
    }
}
