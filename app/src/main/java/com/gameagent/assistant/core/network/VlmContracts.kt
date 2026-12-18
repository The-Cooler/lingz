package com.gameagent.assistant.core.network

import com.gameagent.assistant.service.accessibility.NormalizedBox
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

enum class VlmActionType(
    val wireName: String,
    val compactWireName: String
) {
    TAP("tap", "tap"),
    SWIPE("swipe", "swipe"),
    BACK("back", "back"),
    WAIT("wait", "wait"),
    DONE("done", "done"),
    REPLY("reply", "reply"),
    NEED_MANUAL_PIN("need_manual_pin", "pin"),
    TAKE_OVER("take_over", "takeover"),
    READ_PLAYBOOK("read_playbook", "doc"),
    CALL_SHORTCUT("call_shortcut", "sc");

    companion object {
        fun fromWireOrThrow(raw: String): VlmActionType {
            val normalized = raw.trim().lowercase()
            return entries.firstOrNull { it.wireName == normalized }
                ?: throw IllegalArgumentException(
                    "不支持的 VLM action 类型: '$raw'（仅允许 tap | swipe | back | wait | done | reply | need_manual_pin | take_over | read_playbook | call_shortcut）"
                )
        }

        fun fromCompactWireOrThrow(raw: String): VlmActionType {
            val normalized = raw.trim().lowercase()
            return entries.firstOrNull { it.compactWireName == normalized }
                ?: throw IllegalArgumentException(
                    "不支持的紧凑动作类型 a='$raw'（仅允许 tap | swipe | back | wait | done | reply | pin | takeover | doc | sc）"
                )
        }
    }
}

@Serializable
data class GroundingBox(
    val x1: Int,
    val y1: Int,
    val x2: Int,
    val y2: Int
) {
    init {
        require(x1 in 0..1000 && y1 in 0..1000 && x2 in 0..1000 && y2 in 0..1000) {
            "归一化坐标框必须在 [0..1000] 范围内，当前: [$x1, $y1, $x2, $y2]"
        }
        require(x1 <= x2 && y1 <= y2) {
            "归一化坐标框无效 (x1<=x2, y1<=y2)，当前: [$x1, $y1, $x2, $y2]"
        }
    }

    fun toNormalizedBox(label: String = ""): NormalizedBox = NormalizedBox(
        x1 = x1,
        y1 = y1,
        x2 = x2,
        y2 = y2,
        label = label
    )

    fun toList(): List<Int> = listOf(x1, y1, x2, y2)

    companion object {
        fun fromList(coords: List<Int>): GroundingBox {
            require(coords.size == 4) { "归一化坐标框数组长度必须为 4，当前: $coords" }
            return GroundingBox(coords[0], coords[1], coords[2], coords[3])
        }
    }
}

/**
 * Strict VLM action output schema per action-protocol.md (no TTS fields):
 * {
 *   "thought": "...",
 *   "action": "tap | swipe | back | wait | done | reply | need_manual_pin | take_over | read_playbook | call_shortcut",
 *   "reply": "...",
 *   "box": [x1, y1, x2, y2],
 *   "endBox": [x1, y1, x2, y2],
 *   "waitMs": 1000,
 *   "confidence": 0.92,
 *   "docIds": ["..."],
 *   "shortcutId": "...",
 *   "shortcutArgs": {},
 *   "appendNote": "..."
 * }
 */
@Serializable
data class VlmActionDecision(
    val thought: String = "",
    val action: String,
    val reply: String? = null,
    val box: List<Int>? = null,
    val endBox: List<Int>? = null,
    val waitMs: Long = 1000L,
    val confidence: Float = 1.0f,
    val docIds: List<String>? = null,
    val shortcutId: String? = null,
    val shortcutArgs: Map<String, String>? = null,
    val appendNote: String? = null
) {
    init {
        val resolvedAction = VlmActionType.fromWireOrThrow(action)
        box?.let { GroundingBox.fromList(it) }
        endBox?.let { GroundingBox.fromList(it) }
        require(!confidence.isNaN() && confidence in 0.0f..1.0f) {
            "VLM confidence 必须在 [0.0, 1.0] 范围内，当前: $confidence"
        }
        if (resolvedAction == VlmActionType.REPLY) {
            require(!reply.isNullOrBlank()) {
                "reply 动作必须提供非空 reply 文本"
            }
        }
        if (resolvedAction == VlmActionType.READ_PLAYBOOK) {
            val cleanIds = docIds.orEmpty().map { it.trim() }.filter { it.isNotEmpty() }
            require(cleanIds.isNotEmpty()) {
                "read_playbook 动作必须提供至少 1 个 docId"
            }
        }
        if (resolvedAction == VlmActionType.CALL_SHORTCUT) {
            require(!shortcutId.isNullOrBlank()) {
                "call_shortcut 动作必须提供有效的 shortcutId"
            }
        }
    }

    fun actionType(): VlmActionType = VlmActionType.fromWireOrThrow(action)

    fun targetBoxOrNull(): GroundingBox? = box?.let { GroundingBox.fromList(it) }

    fun endBoxOrNull(): GroundingBox? = endBox?.let { GroundingBox.fromList(it) }

    fun resolvedDocIds(maxCount: Int = 2): List<String> =
        docIds.orEmpty()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(maxCount.coerceIn(1, 2))

    fun resolvedShortcutArgs(): Map<String, String> = shortcutArgs.orEmpty()
}

@Serializable
data class GroundingOnlyResult(
    val box: List<Int>,
    val confidence: Float = 1.0f,
    val thought: String = ""
) {
    init {
        GroundingBox.fromList(box)
        require(!confidence.isNaN() && confidence in 0.0f..1.0f) {
            "Visual Grounding confidence 必须在 [0.0, 1.0] 范围内，当前: $confidence"
        }
    }

    fun toGroundingBox(): GroundingBox = GroundingBox.fromList(box)
}

@Serializable
data class OpenAiChatRequest(
    val model: String,
    val messages: List<OpenAiMessage>,
    val temperature: Double = 0.1,
    @SerialName("max_tokens")
    val maxTokens: Int = 1024
)

@Serializable
data class OpenAiMessage(
    val role: String,
    val content: List<OpenAiContentPart>
)

@Serializable
data class OpenAiContentPart(
    val type: String,
    val text: String? = null,
    @SerialName("image_url")
    val imageUrl: OpenAiImageUrl? = null
)

@Serializable
data class OpenAiImageUrl(
    val url: String
)

@Serializable
data class OpenAiChatResponse(
    val choices: List<OpenAiChoice> = emptyList()
)

@Serializable
data class OpenAiChoice(
    val message: OpenAiResponseMessage? = null
)

@Serializable
data class OpenAiResponseMessage(
    val role: String = "assistant",
    val content: String? = null
)

class OpenAiApiException(
    val statusCode: Int,
    val responseBody: String,
    message: String = "模型接口请求失败 (HTTP $statusCode): $responseBody"
) : IllegalStateException(message)
