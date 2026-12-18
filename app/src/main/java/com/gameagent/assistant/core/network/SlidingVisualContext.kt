package com.gameagent.assistant.core.network

/**
 * Single-Image Sliding Context Manager (Open-AutoGLM pattern):
 * - Retains only compact text history of previous turns (user intent + model thought + action result).
 * - Strictly prunes all historical `image_url` parts so every VLM request contains AT MOST ONE
 *   screenshot (the current latest frame in the newest user message).
 * - Bounds history by both turn count and character budget to prevent unbounded text growth.
 */
class SlidingVisualContext(
    private val maxHistoryTurns: Int = DEFAULT_MAX_HISTORY_TURNS,
    private val maxTotalHistoryChars: Int = DEFAULT_MAX_TOTAL_CHARS
) {
    data class VisualTurnRecord(
        val stepIndex: Int,
        val userSummary: String,
        val assistantThought: String,
        val executionSummary: String,
        val assistantReply: String = ""
    ) {
        fun toUserText(): String = userSummary
        fun toAssistantText(): String = buildString {
            if (assistantThought.isNotBlank()) {
                append("thought=").append(assistantThought)
            }
            if (assistantReply.isNotBlank()) {
                if (isNotEmpty()) append(" | ")
                append("reply=").append(assistantReply)
            }
            if (executionSummary.isNotBlank()) {
                if (isNotEmpty()) append(" | ")
                append("result=").append(executionSummary)
            }
        }.ifBlank { "result=recorded" }
    }

    private val historyTurns = ArrayDeque<VisualTurnRecord>()
    private var nextStepIndex = 1

    init {
        require(maxHistoryTurns >= 0) { "maxHistoryTurns 不能为负数: $maxHistoryTurns" }
        require(maxTotalHistoryChars >= 128) { "maxTotalHistoryChars 必须 >= 128: $maxTotalHistoryChars" }
    }

    @Synchronized
    fun turnCount(): Int = historyTurns.size

    @Synchronized
    fun snapshotTurns(): List<VisualTurnRecord> = historyTurns.toList()

    @Synchronized
    fun clear() {
        historyTurns.clear()
        nextStepIndex = 1
    }

    /**
     * Builds OpenAI chat messages where ALL historical turns contain text-only parts
     * (zero `image_url`), and ONLY the current latest user message carries the single
     * latest Base64 screenshot.
     */
    @Synchronized
    fun buildMessages(
        systemPrompt: String,
        currentUserText: String,
        currentScreenshotBase64Jpeg: String?
    ): List<OpenAiMessage> {
        val rawMessages = buildList {
            add(
                OpenAiMessage(
                    role = "system",
                    content = listOf(OpenAiContentPart(type = "text", text = systemPrompt))
                )
            )
            for (turn in historyTurns) {
                add(
                    OpenAiMessage(
                        role = "user",
                        content = listOf(OpenAiContentPart(type = "text", text = turn.toUserText()))
                    )
                )
                add(
                    OpenAiMessage(
                        role = "assistant",
                        content = listOf(OpenAiContentPart(type = "text", text = turn.toAssistantText()))
                    )
                )
            }
            val currentUserParts = buildList {
                add(OpenAiContentPart(type = "text", text = currentUserText))
                if (!currentScreenshotBase64Jpeg.isNullOrBlank()) {
                    add(
                        OpenAiContentPart(
                            type = "image_url",
                            imageUrl = OpenAiImageUrl(url = "data:image/jpeg;base64,$currentScreenshotBase64Jpeg")
                        )
                    )
                }
            }
            add(OpenAiMessage(role = "user", content = currentUserParts))
        }
        return pruneHistoricalImages(rawMessages)
    }

    /**
     * Records a completed reasoning turn as text-only history and enforces image pruning +
     * sliding window caps.
     */
    @Synchronized
    fun recordTurnAndPruneImages(
        userSummary: String,
        assistantThought: String,
        executionSummary: String,
        assistantReply: String = ""
    ) {
        if (maxHistoryTurns == 0) {
            historyTurns.clear()
            return
        }
        val step = nextStepIndex++
        val sanitizedUser = sanitizeText(userSummary).take(MAX_TURN_FIELD_CHARS)
        val sanitizedThought = sanitizeText(assistantThought).take(MAX_TURN_FIELD_CHARS)
        val sanitizedExec = sanitizeText(executionSummary).take(MAX_TURN_FIELD_CHARS)
        val sanitizedReply = sanitizeText(assistantReply).take(MAX_TURN_FIELD_CHARS)

        historyTurns.addLast(
            VisualTurnRecord(
                stepIndex = step,
                userSummary = "第${step}步: $sanitizedUser",
                assistantThought = sanitizedThought,
                executionSummary = sanitizedExec,
                assistantReply = sanitizedReply
            )
        )
        enforceLimitsLocked()
    }

    @Synchronized
    fun updateLastExecutionResult(executionSummary: String) {
        if (historyTurns.isEmpty()) return
        val last = historyTurns.removeLast()
        val updated = last.copy(
            executionSummary = sanitizeText(executionSummary).take(MAX_TURN_FIELD_CHARS)
        )
        historyTurns.addLast(updated)
        enforceLimitsLocked()
    }

    private fun enforceLimitsLocked() {
        while (historyTurns.size > maxHistoryTurns) {
            historyTurns.removeFirst()
        }
        while (historyTurns.size > 1 && totalHistoryCharsLocked() > maxTotalHistoryChars) {
            historyTurns.removeFirst()
        }
    }

    private fun totalHistoryCharsLocked(): Int =
        historyTurns.sumOf { it.toUserText().length + it.toAssistantText().length }

    private fun sanitizeText(raw: String): String =
        raw.replace(Regex("data:image/[^;\\s]+;base64,[A-Za-z0-9+/=]+"), "[pruned_image]")
            .replace('\n', ' ')
            .trim()

    companion object {
        const val DEFAULT_MAX_HISTORY_TURNS = 8
        const val DEFAULT_MAX_TOTAL_CHARS = 4096
        private const val MAX_TURN_FIELD_CHARS = 320

        /**
         * Defensive sanitizer ensuring only the final user message may carry `image_url` parts.
         */
        fun pruneHistoricalImages(messages: List<OpenAiMessage>): List<OpenAiMessage> {
            val lastUserIndex = messages.indexOfLast { it.role == "user" }
            return messages.mapIndexed { index, msg ->
                if (index == lastUserIndex) {
                    var keptOneImage = false
                    val cleanedParts = msg.content.filter { part ->
                        if (part.type == "image_url") {
                            if (keptOneImage) false else {
                                keptOneImage = true
                                true
                            }
                        } else {
                            true
                        }
                    }
                    msg.copy(content = cleanedParts)
                } else {
                    val textOnlyParts = msg.content.filter { it.type != "image_url" }
                    msg.copy(
                        content = textOnlyParts.ifEmpty {
                            listOf(OpenAiContentPart(type = "text", text = ""))
                        }
                    )
                }
            }
        }
    }
}
