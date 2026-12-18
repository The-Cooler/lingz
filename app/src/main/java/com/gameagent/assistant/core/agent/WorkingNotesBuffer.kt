package com.gameagent.assistant.core.agent

import com.gameagent.assistant.core.memory.PrivacySanitizer

/**
 * Task-scoped lightweight in-memory working notes buffer.
 *
 * - Hard limit: [maxEntries] (default 10) entries per task with FIFO eviction.
 * - Single entry length limit: [maxNoteChars] (default 80) characters.
 * - Passes every note through [PrivacySanitizer.sanitizeForMemory] and rejects credentials outright.
 * - Automatically cleared on task completion, interruption, or emergency stop.
 */
class WorkingNotesBuffer(
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val maxNoteChars: Int = DEFAULT_MAX_NOTE_CHARS
) {
    data class AppendResult(
        val added: Boolean,
        val note: String = "",
        val rejectedByPrivacy: Boolean = false,
        val reason: String = ""
    )

    private val entries = ArrayDeque<String>()

    init {
        require(maxEntries >= 1) { "maxEntries 必须 >= 1: $maxEntries" }
        require(maxNoteChars >= 1) { "maxNoteChars 必须 >= 1: $maxNoteChars" }
    }

    @Synchronized
    fun append(rawNote: String?): AppendResult {
        val raw = rawNote?.replace(WHITESPACE_NEWLINE_REGEX, " ")?.trim().orEmpty()
        if (raw.isEmpty()) {
            return AppendResult(added = false, reason = "empty")
        }

        val sanitized = PrivacySanitizer.sanitizeForMemory(raw, fileName = "working_notes")
        if (sanitized.rejected) {
            return AppendResult(
                added = false,
                rejectedByPrivacy = true,
                reason = sanitized.rejectReason ?: "检测到高敏凭据，拒绝写入任务备忘"
            )
        }

        val cleanNote = sanitized.sanitizedText
            .replace(WHITESPACE_NEWLINE_REGEX, " ")
            .trim()
            .take(maxNoteChars)
        if (cleanNote.isEmpty()) {
            return AppendResult(added = false, reason = "blank_after_sanitize")
        }

        if (entries.lastOrNull() == cleanNote) {
            return AppendResult(added = false, note = cleanNote, reason = "duplicate_last")
        }

        while (entries.size >= maxEntries) {
            entries.removeFirst()
        }
        entries.addLast(cleanNote)
        return AppendResult(added = true, note = cleanNote)
    }

    @Synchronized
    fun snapshot(): List<String> = entries.toList()

    @Synchronized
    fun size(): Int = entries.size

    @Synchronized
    fun clear() {
        entries.clear()
    }

    @Synchronized
    fun formatPromptBlock(): String {
        if (entries.isEmpty()) return ""
        return buildString {
            append("[跨页关键备忘（仅本任务有效，共 ").append(entries.size).append(" 条）]")
            entries.forEachIndexed { index, item ->
                append("\n").append(index + 1).append(". ").append(item)
            }
        }
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES = 10
        const val DEFAULT_MAX_NOTE_CHARS = 80
        private val WHITESPACE_NEWLINE_REGEX = Regex("""[\r\n\t]+""")
    }
}
