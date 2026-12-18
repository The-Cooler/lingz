package com.gameagent.assistant.core.memory

import com.gameagent.assistant.core.config.ValidatedConfig
import com.gameagent.assistant.core.network.OpenAiCompatibleClient
import com.gameagent.assistant.core.shortcut.ShortcutStore
import kotlinx.serialization.json.Json

data class MemoryStepTrace(
    val stepIndex: Int,
    val action: String,
    val thought: String,
    val executionResult: String,
    val wasCorrected: Boolean = false
)

class TaskMemorySession internal constructor(
    val packageName: String,
    val activityName: String,
    val appDisplayName: String,
    val userIntent: String,
    val memoryView: TaskMemoryView,
    val explicitRememberRequested: Boolean
) {
    private val loadedPlaybooksMap = linkedMapOf<String, String>()
    private val traces = mutableListOf<MemoryStepTrace>()

    var successfulActionSteps: Int = 0
        private set

    var hadCorrectionOrRetry: Boolean = false
        private set

    var hasEnteredSensitiveZone: Boolean = false
        private set

    val loadedDocIds: List<String>
        get() = loadedPlaybooksMap.keys.toList()

    fun markSensitiveZoneEntered() {
        hasEnteredSensitiveZone = true
    }

    fun currentPromptContext(): String = memoryView.toPromptContext(loadedPlaybooksMap)

    fun recordLoadedPlaybooks(docs: Map<String, String>) {
        docs.forEach { (docId, body) ->
            loadedPlaybooksMap[docId] = body
        }
    }

    fun recordStep(
        action: String,
        thought: String,
        executionResult: String,
        succeeded: Boolean,
        wasCorrected: Boolean = false
    ) {
        if (succeeded) {
            successfulActionSteps += 1
        } else {
            hadCorrectionOrRetry = true
        }
        if (wasCorrected) {
            hadCorrectionOrRetry = true
        }
        traces += MemoryStepTrace(
            stepIndex = traces.size + 1,
            action = action,
            thought = thought.replace('\n', ' ').trim().take(120),
            executionResult = executionResult.replace('\n', ' ').trim().take(120),
            wasCorrected = wasCorrected
        )
    }

    fun snapshotTraces(): List<MemoryStepTrace> = traces.toList()

    fun shouldTriggerSummary(): Boolean =
        successfulActionSteps >= MIN_STEPS_FOR_SUMMARY ||
            hadCorrectionOrRetry ||
            explicitRememberRequested

    companion object {
        const val MIN_STEPS_FOR_SUMMARY = 3
    }
}

/**
 * 协调任务期两步按需披露与任务结束后受控纯文本总结写入。
 */
class AppMemoryManager(
    val store: AppMemoryStore,
    private val openAiClient: OpenAiCompatibleClient,
    private val configProvider: () -> ValidatedConfig,
    private val blacklistProvider: () -> List<String> = { SensitiveAppBlacklist.DEFAULT_RULES },
    private val appDisplayNameResolver: (String) -> String = { it },
    private val shortcutStore: ShortcutStore? = null
) {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    fun isSensitiveForeground(packageName: String, activityName: String): Boolean {
        val cleanPkg = packageName.trim()
        if (cleanPkg.isEmpty()) return false
        return SensitiveAppBlacklist.isSensitive(cleanPkg, activityName, blacklistProvider())
    }

    fun prepareTaskSession(
        packageName: String,
        activityName: String,
        userIntent: String
    ): TaskMemorySession? {
        val cleanPkg = packageName.trim()
        if (cleanPkg.isEmpty()) return null
        val rules = blacklistProvider()
        if (SensitiveAppBlacklist.isSensitive(cleanPkg, activityName, rules)) {
            return null
        }
        val displayName = appDisplayNameResolver(cleanPkg).ifBlank { cleanPkg }
        val baseView = store.buildTaskMemoryView(
            packageName = cleanPkg,
            userIntent = userIntent,
            blacklistRules = rules,
            activityName = activityName,
            appDisplayName = displayName
        ) ?: return null
        val shortcutSummaries = shortcutStore?.listTaskShortcutSummaries(
            packageName = cleanPkg,
            userIntent = userIntent,
            activityName = activityName
        ).orEmpty()
        val view = if (shortcutSummaries.isNotEmpty()) {
            baseView.copy(shortcuts = shortcutSummaries)
        } else {
            baseView
        }

        return TaskMemorySession(
            packageName = view.packageName,
            activityName = activityName,
            appDisplayName = view.appDisplayName,
            userIntent = userIntent,
            memoryView = view,
            explicitRememberRequested = isExplicitRememberIntent(userIntent)
        )
    }

    fun loadPlaybooksForTask(
        session: TaskMemorySession?,
        docIds: List<String>
    ): Map<String, String> {
        if (session == null || docIds.isEmpty()) return emptyMap()
        val safeDocIds = docIds.map { it.trim() }
            .filter { AppMemoryStore.isValidDocId(it) }
            .distinct()
            .take(AppMemoryStore.MAX_READ_PLAYBOOKS_PER_CALL)
        if (safeDocIds.isEmpty()) return emptyMap()
        val loaded = store.readPlaybooks(
            packageName = session.packageName,
            docIds = safeDocIds,
            maxDocs = AppMemoryStore.MAX_READ_PLAYBOOKS_PER_CALL,
            blacklistRules = blacklistProvider(),
            activityName = session.activityName
        )
        session.recordLoadedPlaybooks(loaded)
        return loaded
    }

    suspend fun finishTask(
        session: TaskMemorySession?,
        succeeded: Boolean,
        renderMode: String? = null
    ): AppMemoryUpsertResult? {
        if (session == null) return null
        val rules = blacklistProvider()
        if (SensitiveAppBlacklist.isSensitive(session.packageName, session.activityName, rules)) {
            return AppMemoryUpsertResult(skipped = true, skipReason = "命中敏感应用黑名单")
        }

        val loadedIds = session.loadedDocIds
        if (loadedIds.isNotEmpty()) {
            store.recordPlaybookOutcome(
                packageName = session.packageName,
                docIds = loadedIds,
                success = succeeded,
                blacklistRules = rules,
                activityName = session.activityName
            )
        }

        if (!succeeded || session.hasEnteredSensitiveZone || !session.shouldTriggerSummary()) {
            return AppMemoryUpsertResult(
                skipped = true,
                skipReason = when {
                    !succeeded -> "任务未成功完成，跳过总结写入"
                    session.hasEnteredSensitiveZone -> "任务中途进入过敏感区域，跳过总结写入以防隐私混入"
                    else -> "未达到总结写入门槛"
                }
            )
        }

        val existingEntries = store.readFullIndexEntries(
            packageName = session.packageName,
            blacklistRules = rules,
            activityName = session.activityName
        )
        val existingTips = store.readTips(session.packageName)
        val existingOverview = store.readOverview(session.packageName)

        val summaryPrompt = buildSummaryPrompt(
            session = session,
            existingEntries = existingEntries,
            existingTips = existingTips,
            existingOverview = existingOverview
        )
        val rawJson = openAiClient.summarizeAppMemory(
            config = configProvider(),
            summaryPromptText = summaryPrompt
        )
        val payload = json.decodeFromString(LlmMemorySummaryPayload.serializer(), rawJson)

        val upsertItems = mutableListOf<PlaybookUpsertItem>()
        val deleteDocIds = mutableListOf<String>()
        for (draft in payload.playbooks) {
            val cleanDocId = draft.docId.trim()
            if (!AppMemoryStore.isValidDocId(cleanDocId)) {
                continue
            }
            when (draft.op.trim().lowercase()) {
                "delete", "remove" -> {
                    deleteDocIds += cleanDocId
                }
                "upsert", "create", "update", "" -> {
                    if (draft.title.isNotBlank() && draft.content.isNotBlank()) {
                        upsertItems += PlaybookUpsertItem(
                            docId = cleanDocId,
                            title = draft.title,
                            summary = draft.summary,
                            keywords = draft.keywords,
                            content = draft.content
                        )
                    }
                }
            }
        }

        return store.upsert(
            packageName = session.packageName,
            request = AppMemoryUpsertRequest(
                appDisplayName = session.appDisplayName,
                renderMode = renderMode,
                overviewUpdate = payload.overviewUpdate?.takeIf { it.isNotBlank() },
                addOrUpdateTips = payload.tips,
                playbookUpserts = upsertItems,
                deletePlaybookDocIds = deleteDocIds
            ),
            blacklistRules = rules,
            activityName = session.activityName
        )
    }

    private fun buildSummaryPrompt(
        session: TaskMemorySession,
        existingEntries: List<PlaybookIndexEntry>,
        existingTips: List<String>,
        existingOverview: String
    ): String = buildString {
        append("应用包名: ").append(session.packageName)
        append("\n应用名称: ").append(session.appDisplayName)
        append("\n用户目标: ").append(session.userIntent)
        append("\n是否人工纠偏/试错后成功: ").append(session.hadCorrectionOrRetry)
        append("\n用户显式要求记住: ").append(session.explicitRememberRequested)

        val revisionCandidates = existingEntries
            .filter { it.needsRevision && it.docId in session.loadedDocIds }
            .map { it.docId }
        if (revisionCandidates.isNotEmpty()) {
            append("\n待原地修订的失效攻略 docId: ").append(revisionCandidates.joinToString(", "))
        }

        append("\n\n当前已有全量攻略目录 (优先 update 已有 docId，避免新建碎片文件):")
        if (existingEntries.isEmpty()) {
            append("\n(暂无)")
        } else {
            existingEntries.forEach { entry ->
                append("\n- [").append(entry.docId).append("] ")
                    .append(entry.title).append(" - ").append(entry.summary)
                if (entry.needsRevision) append(" (待修订)")
            }
        }

        if (existingOverview.isNotBlank()) {
            append("\n\n当前界面常识:\n").append(existingOverview)
        }
        if (existingTips.isNotEmpty()) {
            append("\n\n当前避坑提示:")
            existingTips.forEach { append("\n- ").append(it) }
        }

        append("\n\n本次纯文本操作轨迹:")
        session.snapshotTraces().forEach { step ->
            append("\n").append(step.stepIndex).append(". action=").append(step.action)
            if (step.thought.isNotBlank()) append(" | thought=").append(step.thought)
            if (step.executionResult.isNotBlank()) append(" | result=").append(step.executionResult)
            if (step.wasCorrected) append(" | [人工纠偏]")
        }
    }

    companion object {
        private val EXPLICIT_REMEMBER_KEYWORDS = listOf(
            "记住这个操作",
            "记住操作",
            "记住这个流程",
            "记住流程",
            "记住这个步骤",
            "帮我记住",
            "记下来"
        )

        fun isExplicitRememberIntent(intentText: String): Boolean {
            val normalized = intentText.trim().lowercase()
            if (normalized.isEmpty()) return false
            return EXPLICIT_REMEMBER_KEYWORDS.any { normalized.contains(it) }
        }
    }
}
