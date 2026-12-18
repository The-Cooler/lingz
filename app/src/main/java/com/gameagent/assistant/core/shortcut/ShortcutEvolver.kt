package com.gameagent.assistant.core.shortcut

import com.gameagent.assistant.core.config.ValidatedConfig
import com.gameagent.assistant.core.memory.AppMemoryStore
import com.gameagent.assistant.core.memory.SensitiveAppBlacklist
import com.gameagent.assistant.core.network.OpenAiCompatibleClient
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class LlmShortcutDistillPayload(
    val shouldCreate: Boolean = true,
    val reason: String = "",
    val shortcut: LlmShortcutDraft? = null
)

@Serializable
data class LlmShortcutDraft(
    val id: String = "",
    val name: String = "",
    val intentKeywords: List<String> = emptyList(),
    val precondition: String = "",
    val entryNodeIds: List<String> = emptyList(),
    val arguments: List<String> = emptyList(),
    val steps: List<LlmShortcutStepDraft> = emptyList()
)

@Serializable
data class LlmShortcutStepDraft(
    val sourceStepOrder: Int? = null,
    val order: Int = 0,
    val expectedNodeId: String = "",
    val actionType: String = "",
    val selector: ShortcutSelector? = null,
    val argumentsMap: Map<String, String> = emptyMap(),
    val waitMs: Long = 800L,
    val expectedNextNodeId: String = ""
)

data class ShortcutEvolutionResult(
    val triggered: Boolean,
    val saved: Boolean = false,
    val occurrenceCount: Int = 0,
    val shortcutId: String? = null,
    val cleanedResult: CleanedTrajectoryResult? = null,
    val reason: String = "",
    val rejectedByPrivacy: Boolean = false
)

/**
 * Evolves reusable parameterized shortcuts from cleaned execution trajectories:
 * 1. Runs zero-LLM deterministic [TrajectoryCleaner.clean] first.
 * 2. Tracks recurrence frequency of `(startNodeId -> endNodeId)` per app.
 * 3. Fires AT MOST ONE pure-text LLM distillation request (0 images) ONLY when recurrence >= 2
 *    or the user explicitly requests saving as a shortcut, then atomically merges into `shortcuts.json`.
 */
class ShortcutEvolver(
    private val shortcutStore: ShortcutStore,
    private val openAiClient: OpenAiCompatibleClient,
    private val configProvider: () -> ValidatedConfig,
    private val blacklistProvider: () -> List<String> = { SensitiveAppBlacklist.DEFAULT_RULES }
) {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    suspend fun evolveFromTrajectory(
        packageName: String,
        userIntent: String,
        rawSteps: List<RecordedTrajectoryStep>,
        activityName: String = "",
        explicitTrigger: Boolean = false,
        timestampMs: Long = System.currentTimeMillis()
    ): ShortcutEvolutionResult {
        val cleanPkg = packageName.trim()
        if (cleanPkg.isEmpty()) {
            return ShortcutEvolutionResult(triggered = false, reason = "包名为空")
        }
        if (SensitiveAppBlacklist.isSensitive(cleanPkg, activityName, blacklistProvider())) {
            return ShortcutEvolutionResult(triggered = false, reason = "命中敏感应用黑名单，跳过捷径进化")
        }

        val cleaned = TrajectoryCleaner.clean(rawSteps)
        if (cleaned.steps.isEmpty()) {
            return ShortcutEvolutionResult(
                triggered = false,
                cleanedResult = cleaned,
                reason = "清洗后无有效状态转移步骤"
            )
        }
        if (cleaned.steps.size > ShortcutStore.MAX_STEPS_PER_SHORTCUT) {
            return ShortcutEvolutionResult(
                triggered = false,
                cleanedResult = cleaned,
                reason = "清洗后步数 (${cleaned.steps.size}) 超过快捷动作 ${ShortcutStore.MAX_STEPS_PER_SHORTCUT} 步上限"
            )
        }

        val startNodeId = cleaned.steps.first().beforeNodeId
        val endNodeId = cleaned.steps.last().afterNodeId
        if (startNodeId == endNodeId) {
            return ShortcutEvolutionResult(
                triggered = false,
                cleanedResult = cleaned,
                reason = "起止节点相同 ($startNodeId)，无有效净推进"
            )
        }

        val routeStat = shortcutStore.recordRouteSuccess(
            packageName = cleanPkg,
            startNodeId = startNodeId,
            endNodeId = endNodeId,
            intentSample = userIntent,
            timestampMs = timestampMs,
            activityName = activityName
        ) ?: return ShortcutEvolutionResult(
            triggered = false,
            cleanedResult = cleaned,
            reason = "单应用记忆已关闭或不可写"
        )

        val isExplicit = explicitTrigger || isExplicitShortcutIntent(userIntent)
        if (routeStat.occurrenceCount < MIN_RECURRENCE_THRESHOLD && !isExplicit) {
            return ShortcutEvolutionResult(
                triggered = false,
                occurrenceCount = routeStat.occurrenceCount,
                cleanedResult = cleaned,
                reason = "同类链路复现次数为 ${routeStat.occurrenceCount}，未达到触发阈值 $MIN_RECURRENCE_THRESHOLD"
            )
        }

        val existingShortcuts = shortcutStore.listShortcuts(cleanPkg, activityName)
        val promptText = buildDistillPrompt(
            packageName = cleanPkg,
            userIntent = userIntent,
            routeStat = routeStat,
            cleanedSteps = cleaned.steps,
            existingShortcuts = existingShortcuts
        )
        val rawJson = openAiClient.distillParameterizedShortcut(
            config = configProvider(),
            distillPromptText = promptText
        )
        val payload = json.decodeFromString(LlmShortcutDistillPayload.serializer(), rawJson)
        if (!payload.shouldCreate || payload.shortcut == null) {
            return ShortcutEvolutionResult(
                triggered = true,
                saved = false,
                occurrenceCount = routeStat.occurrenceCount,
                cleanedResult = cleaned,
                reason = payload.reason.ifBlank { "模型判定当前链路暂不适合模板化" }
            )
        }

        val definition = assembleShortcutDefinition(
            draft = payload.shortcut,
            cleanedSteps = cleaned.steps,
            fallbackStartNode = startNodeId,
            fallbackEndNode = endNodeId,
            timestampMs = timestampMs
        ) ?: return ShortcutEvolutionResult(
            triggered = true,
            saved = false,
            occurrenceCount = routeStat.occurrenceCount,
            cleanedResult = cleaned,
            reason = "蒸馏结果缺少有效步骤或超过 12 步上限"
        )

        val upsertRes = shortcutStore.upsertShortcut(
            packageName = cleanPkg,
            shortcut = definition,
            timestampMs = timestampMs,
            activityName = activityName
        )
        return ShortcutEvolutionResult(
            triggered = true,
            saved = upsertRes.saved,
            occurrenceCount = routeStat.occurrenceCount,
            shortcutId = upsertRes.shortcutId,
            cleanedResult = cleaned,
            reason = upsertRes.skippedReason.orEmpty(),
            rejectedByPrivacy = upsertRes.rejectedByPrivacy
        )
    }

    private fun assembleShortcutDefinition(
        draft: LlmShortcutDraft,
        cleanedSteps: List<RecordedTrajectoryStep>,
        fallbackStartNode: String,
        fallbackEndNode: String,
        timestampMs: Long
    ): ShortcutDefinition? {
        val rawId = draft.id.trim().ifBlank { "sc_${fallbackStartNode}_to_${fallbackEndNode}" }
        val safeId = sanitizeShortcutId(rawId)
        val stepByOrder = cleanedSteps.associateBy { it.stepIndex }

        val assembledSteps = if (draft.steps.isNotEmpty()) {
            draft.steps.mapIndexedNotNull { idx, stepDraft ->
                val targetOrder = stepDraft.sourceStepOrder ?: (idx + 1)
                val real = stepByOrder[targetOrder]
                if (real != null) {
                    val mergedSelector = mergeSelectors(real.selector, stepDraft.selector)
                    ShortcutStep(
                        order = idx + 1,
                        expectedNodeId = real.beforeNodeId,
                        actionType = real.actionType.ifBlank { stepDraft.actionType },
                        selector = mergedSelector,
                        argumentsMap = stepDraft.argumentsMap,
                        waitMs = stepDraft.waitMs.coerceIn(0L, 15_000L),
                        expectedNextNodeId = real.afterNodeId
                    )
                } else if (stepDraft.expectedNodeId.isNotBlank() && stepDraft.expectedNextNodeId.isNotBlank()) {
                    ShortcutStep(
                        order = idx + 1,
                        expectedNodeId = stepDraft.expectedNodeId.trim(),
                        actionType = stepDraft.actionType.trim().lowercase().ifBlank { "tap" },
                        selector = stepDraft.selector,
                        argumentsMap = stepDraft.argumentsMap,
                        waitMs = stepDraft.waitMs.coerceIn(0L, 15_000L),
                        expectedNextNodeId = stepDraft.expectedNextNodeId.trim()
                    )
                } else {
                    null
                }
            }
        } else {
            cleanedSteps.map { real ->
                ShortcutStep(
                    order = real.stepIndex,
                    expectedNodeId = real.beforeNodeId,
                    actionType = real.actionType,
                    selector = real.selector,
                    argumentsMap = emptyMap(),
                    waitMs = real.waitMs,
                    expectedNextNodeId = real.afterNodeId
                )
            }
        }

        if (assembledSteps.isEmpty() || assembledSteps.size > ShortcutStore.MAX_STEPS_PER_SHORTCUT) {
            return null
        }

        val entryIds = draft.entryNodeIds
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .ifEmpty { listOf(assembledSteps.first().expectedNodeId) }

        return ShortcutDefinition(
            id = safeId,
            name = draft.name.trim().ifBlank { safeId },
            intentKeywords = draft.intentKeywords,
            precondition = draft.precondition.trim(),
            entryNodeIds = entryIds,
            arguments = draft.arguments,
            steps = assembledSteps,
            updatedAt = timestampMs,
            lastUsedAt = timestampMs
        )
    }

    private fun mergeSelectors(real: ShortcutSelector?, draft: ShortcutSelector?): ShortcutSelector? {
        if (real == null) return draft
        if (draft == null) return real
        return real.copy(
            resId = real.resId ?: draft.resId,
            text = draft.text?.takeIf { it.contains("{{") } ?: real.text ?: draft.text,
            desc = draft.desc?.takeIf { it.contains("{{") } ?: real.desc ?: draft.desc,
            normBounds = real.normBounds ?: draft.normBounds,
            normCenter = real.normCenter ?: draft.normCenter,
            endNormCenter = real.endNormCenter ?: draft.endNormCenter,
            patchDhash = real.patchDhash ?: draft.patchDhash,
            className = real.className ?: draft.className
        )
    }

    private fun sanitizeShortcutId(raw: String): String {
        val cleaned = raw.replace(Regex("[^A-Za-z0-9_-]"), "_").trim('_')
        val bounded = cleaned.take(64)
        if (bounded.isNotEmpty() && AppMemoryStore.isValidDocId(bounded)) {
            return bounded
        }
        return "sc_${System.currentTimeMillis()}"
    }

    private fun buildDistillPrompt(
        packageName: String,
        userIntent: String,
        routeStat: ShortcutRouteStat,
        cleanedSteps: List<RecordedTrajectoryStep>,
        existingShortcuts: List<ShortcutDefinition>
    ): String = buildString {
        append("应用包名: ").append(packageName)
        append("\n当前用户指令: ").append(userIntent)
        append("\n链路起止节点: ").append(routeStat.startNodeId).append(" -> ").append(routeStat.endNodeId)
        append("\n同类链路成功复现次数: ").append(routeStat.occurrenceCount)
        if (routeStat.intentSamples.isNotEmpty()) {
            append("\n历史相似指令样本: ").append(routeStat.intentSamples.joinToString(" | "))
        }
        if (existingShortcuts.isNotEmpty()) {
            append("\n已有快捷动作列表（可同路径原地更新复用 id）:")
            existingShortcuts.forEach { sc ->
                append("\n- id=").append(sc.id)
                    .append(" name=").append(sc.name)
                    .append(" entry=").append(sc.entryNodeIds.joinToString(","))
                    .append(" args=").append(sc.arguments.joinToString(","))
            }
        }
        append("\n\n清洗后纯文本轨迹步骤 (共 ").append(cleanedSteps.size).append(" 步):")
        cleanedSteps.forEach { step ->
            append("\n").append(step.stepIndex)
                .append(". [").append(step.beforeNodeId).append(" -> ").append(step.afterNodeId).append("]")
                .append(" action=").append(step.actionType)
            step.selector?.let { sel ->
                if (!sel.resId.isNullOrBlank()) append(" resId=").append(sel.resId)
                if (!sel.text.isNullOrBlank()) append(" text=\"").append(sel.text).append("\"")
                if (!sel.desc.isNullOrBlank()) append(" desc=\"").append(sel.desc).append("\"")
                if (sel.normCenter != null) append(" normCenter=").append(sel.normCenter)
                if (!sel.patchDhash.isNullOrBlank()) append(" patchDhash=").append(sel.patchDhash)
            }
            if (!step.inputText.isNullOrBlank()) append(" inputText=\"").append(step.inputText).append("\"")
            if (step.thought.isNotBlank()) append(" thought=").append(step.thought)
        }
    }

    companion object {
        const val MIN_RECURRENCE_THRESHOLD = 2

        private val EXPLICIT_SHORTCUT_KEYWORDS = listOf(
            "沉淀为快捷动作",
            "沉淀快捷动作",
            "生成快捷动作",
            "存为快捷动作",
            "保存快捷动作",
            "设为快捷动作",
            "保存为快捷",
            "记住这个快捷"
        )

        fun isExplicitShortcutIntent(intentText: String): Boolean {
            val normalized = intentText.trim().lowercase()
            if (normalized.isEmpty()) return false
            return EXPLICIT_SHORTCUT_KEYWORDS.any { normalized.contains(it) }
        }
    }
}
