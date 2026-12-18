package com.gameagent.assistant.core.memory

import com.gameagent.assistant.core.shortcut.ShortcutSummary
import kotlinx.serialization.Serializable

@Serializable
data class AppMemoryMeta(
    val packageName: String,
    val appDisplayName: String = "",
    val renderMode: String = "UNKNOWN",
    val lastActiveAt: Long = 0L,
    val memoryEnabled: Boolean = true
)

@Serializable
data class PlaybookIndexEntry(
    val docId: String,
    val title: String,
    val summary: String,
    val keywords: List<String> = emptyList(),
    val updatedAt: Long = 0L,
    val lastUsedAt: Long = 0L,
    val hitCount: Int = 0,
    val failCount: Int = 0,
    val needsRevision: Boolean = false
)

@Serializable
data class AppMemoryIndex(
    val schemaVersion: Int = 1,
    val entries: List<PlaybookIndexEntry> = emptyList()
)

/**
 * 任务期间持有的不可变只读记忆子集视图。
 * 严格与磁盘全量持久化库隔离：没有任何落盘或覆写全量文件的能力，彻底杜绝子集覆写丢失未选中记忆。
 */
data class TaskMemoryView(
    val packageName: String,
    val appDisplayName: String,
    val overview: String,
    val tips: List<String>,
    val topEntries: List<PlaybookIndexEntry>,
    val shortcuts: List<ShortcutSummary> = emptyList()
) {
    fun isEmpty(): Boolean =
        overview.isBlank() && tips.isEmpty() && topEntries.isEmpty() && shortcuts.isEmpty()

    fun toPromptContext(loadedPlaybooks: Map<String, String> = emptyMap()): String {
        if (isEmpty() && loadedPlaybooks.isEmpty()) return ""
        return buildString {
            val label = appDisplayName.ifBlank { packageName }
            append("目标应用: ").append(label).append(" (").append(packageName).append(")")
            if (overview.isNotBlank()) {
                append("\n[应用界面常识]\n").append(overview)
            }
            if (tips.isNotEmpty()) {
                append("\n[避坑提示]")
                tips.forEach { tip ->
                    append("\n- ").append(tip)
                }
            }
            if (shortcuts.isNotEmpty()) {
                append("\n[可用快捷动作（若符合当前任务，请返回 action=\"call_shortcut\" + shortcutId + shortcutArgs 一步执行）]")
                shortcuts.forEach { sc ->
                    append("\n- [").append(sc.id).append("] ").append(sc.name)
                    if (sc.precondition.isNotBlank()) {
                        append(" | 前置: ").append(sc.precondition)
                    }
                    if (sc.arguments.isNotEmpty()) {
                        append(" | 参数: ").append(sc.arguments.joinToString(", "))
                    }
                    append(" (").append(sc.stepCount).append("步)")
                }
            }
            if (topEntries.isNotEmpty()) {
                append("\n[可用操作攻略目录（如需详细步骤，请返回 action=\"read_playbook\" + docIds，单次最多 2 篇）]")
                topEntries.forEach { entry ->
                    append("\n[").append(entry.docId).append("] ")
                        .append(entry.title).append(" - ").append(entry.summary)
                    if (entry.needsRevision) {
                        append("（待结合本次成功经验原地修订）")
                    }
                }
            }
            if (loadedPlaybooks.isNotEmpty()) {
                append("\n[已按需加载的攻略正文]")
                loadedPlaybooks.forEach { (docId, body) ->
                    append("\n--- ").append(docId).append(" ---\n").append(body)
                }
            }
        }
    }
}

data class PlaybookUpsertItem(
    val docId: String,
    val title: String,
    val summary: String,
    val keywords: List<String> = emptyList(),
    val content: String
)

data class AppMemoryUpsertRequest(
    val appDisplayName: String? = null,
    val renderMode: String? = null,
    val overviewUpdate: String? = null,
    val addOrUpdateTips: List<String> = emptyList(),
    val replaceTips: List<String>? = null,
    val playbookUpserts: List<PlaybookUpsertItem> = emptyList(),
    val deletePlaybookDocIds: List<String> = emptyList(),
    val timestampMs: Long = System.currentTimeMillis()
)

data class AppMemoryUpsertResult(
    val skipped: Boolean,
    val skipReason: String? = null,
    val updatedDocIds: List<String> = emptyList(),
    val evictedDocIds: List<String> = emptyList(),
    val rejectedItems: List<String> = emptyList(),
    val privacyWarnings: List<PrivacySanitizer.PrivacyFinding> = emptyList()
)

data class PlaybookUiItem(
    val docId: String,
    val title: String,
    val summary: String,
    val content: String,
    val needsRevision: Boolean
)

data class AppMemoryUiSummary(
    val packageName: String,
    val displayName: String,
    val memoryEnabled: Boolean,
    val overview: String,
    val tips: List<String>,
    val playbooks: List<PlaybookUiItem>,
    val lastActiveAt: Long
)

@Serializable
data class LlmMemorySummaryPayload(
    val overviewUpdate: String? = null,
    val tips: List<String> = emptyList(),
    val playbooks: List<LlmPlaybookDraft> = emptyList()
)

@Serializable
data class LlmPlaybookDraft(
    val op: String = "upsert",
    val docId: String,
    val title: String = "",
    val summary: String = "",
    val keywords: List<String> = emptyList(),
    val content: String = ""
)
