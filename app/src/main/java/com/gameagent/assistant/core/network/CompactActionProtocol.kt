package com.gameagent.assistant.core.network

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Thrown when the active model repeatedly fails to comply with the compact short-key
 * action protocol under 「紧凑输出协议」. Surfaces a plain-language Fail-Loud prompt
 * guiding the user to switch back to standard protocol instead of silently degrading.
 */
class CompactProtocolIncompatibleException(
    val fieldErrors: List<String>,
    val lastRawResponse: String,
    message: String = DEFAULT_USER_MESSAGE,
    cause: Throwable? = null
) : IllegalStateException(message, cause) {
    companion object {
        const val DEFAULT_USER_MESSAGE =
            "当前接入的模型连续多次未能按「紧凑输出协议」输出有效动作，请在「模型中心」关闭「紧凑输出协议」并切回标准协议后重试。"
    }
}

/**
 * Deterministic bijective compact action protocol for 「紧凑输出协议」.
 *
 * Strictly maps every field 1-to-1 with [VlmActionDecision] and shares the exact same
 * [ActionSchemaValidator] strong-typed validation layer:
 * - `t` <-> `thought` (optional, <= 12 chars short tag)
 * - `a` <-> `action` (`tap`/`swipe`/`back`/`wait`/`done`/`reply`/`pin`/`takeover`/`doc`/`sc`)
 * - `r` <-> `reply` (optional conversational reply; required when `a="reply"`)
 * - `b` <-> `box` (`[0..1000]`)
 * - `eb` <-> `endBox` (`[0..1000]`)
 * - `w` <-> `waitMs`
 * - `c` <-> `confidence`
 * - `d` <-> `docIds` (<= 2 items)
 * - `s` <-> `shortcutId`
 * - `args` <-> `shortcutArgs`
 * - `n` <-> `appendNote`
 */
object CompactActionProtocol {

    const val KEY_THOUGHT = "t"
    const val KEY_ACTION = "a"
    const val KEY_REPLY = "r"
    const val KEY_BOX = "b"
    const val KEY_END_BOX = "eb"
    const val KEY_WAIT_MS = "w"
    const val KEY_CONFIDENCE = "c"
    const val KEY_DOC_IDS = "d"
    const val KEY_SHORTCUT_ID = "s"
    const val KEY_SHORTCUT_ARGS = "args"
    const val KEY_APPEND_NOTE = "n"

    const val MAX_COMPACT_STEP_TOKEN_BUDGET = 25

    private val compactSerializer = Json {
        encodeDefaults = false
        prettyPrint = false
    }

    private val TOKEN_CHUNK_REGEX = Regex(
        """\{"|":"|","|":\[|\],"|":|[A-Za-z_]+|\d{1,3}(?:\.\d{1,3})?|[\u4E00-\u9FFF]{1,2}|[{}\[\]:,"']|\S"""
    )

    fun encode(decision: VlmActionDecision): String {
        val actionType = decision.actionType()
        val obj = buildJsonObject {
            if (decision.thought.isNotBlank()) {
                put(KEY_THOUGHT, decision.thought)
            }
            put(KEY_ACTION, actionType.compactWireName)
            decision.reply?.let { replyText ->
                put(KEY_REPLY, replyText)
            }
            decision.box?.let { coords ->
                put(KEY_BOX, buildJsonArray { coords.forEach { add(JsonPrimitive(it)) } })
            }
            decision.endBox?.let { coords ->
                put(KEY_END_BOX, buildJsonArray { coords.forEach { add(JsonPrimitive(it)) } })
            }
            if (actionType == VlmActionType.WAIT || decision.waitMs != 1000L) {
                put(KEY_WAIT_MS, decision.waitMs)
            }
            if (decision.confidence != 1.0f) {
                put(KEY_CONFIDENCE, decision.confidence)
            }
            decision.docIds?.let { docs ->
                put(KEY_DOC_IDS, JsonArray(docs.map { JsonPrimitive(it) }))
            }
            decision.shortcutId?.let { scId ->
                put(KEY_SHORTCUT_ID, scId)
            }
            decision.shortcutArgs?.let { scArgs ->
                put(
                    KEY_SHORTCUT_ARGS,
                    JsonObject(scArgs.mapValues { (_, v) -> JsonPrimitive(v) })
                )
            }
            decision.appendNote?.let { note ->
                put(KEY_APPEND_NOTE, note)
            }
        }
        return compactSerializer.encodeToString(JsonObject.serializer(), obj)
    }

    fun decodeAndValidate(rawContent: String): VlmActionDecision =
        ActionSchemaValidator.validateAndDecodeCompactDecision(rawContent)

    /**
     * Estimates BPE-like token count for compact JSON payloads (used to enforce <= 25 Token budget).
     */
    fun estimateTokenCount(compactJson: String): Int {
        val cleaned = compactJson.trim()
        if (cleaned.isEmpty()) return 0
        return TOKEN_CHUNK_REGEX.findAll(cleaned).count()
    }

    fun buildCompactSystemPrompt(): String = """
        你是手机 GUI 智能体（紧凑输出协议）。请根据当前屏幕截图、精简控件树与用户指令，仅输出一个最简紧凑 JSON 对象（严禁输出多余解释或长段落）。
        坐标严格使用 [0..1000] 归一化整数数组 [x1, y1, x2, y2]（满足 x1 <= x2, y1 <= y2）。
        紧凑短键映射（省略值为 null 或无用的键，以压低字数）：
        - a (必填): "tap" | "swipe" | "back" | "wait" | "done" | "reply"(仅回复/可选框选标注) | "pin"(人工标点) | "takeover"(人工接管) | "doc"(读攻略) | "sc"(快捷动作)
        - r: 可选对话回复文本（a="reply" 时必填；其他动作可附带阶段反馈）
        - b: [x1,y1,x2,y2]（tap/swipe 起点必填；a="reply" 时可选用于屏幕框选标注目标而不点击）
        - eb: [x1,y1,x2,y2]（swipe 终点必填）
        - w: 等待毫秒整数（wait 时使用）
        - c: [0.0..1.0] 置信度
        - t: 可选短标签（<=12字，可省略）
        - d: ["doc_id"]（a="doc" 时填 1~2 篇攻略 ID）
        - s: "shortcut_id"（a="sc" 时必填）
        - args: {"k":"v"}（a="sc" 时参数）
        - n: 可选跨页关键事实（<=80字，禁隐私）
        典型输出示例（<=25 Token）：
        {"a":"tap","b":[820,860,940,930],"c":0.95}
        安全规则：置信度 < 0.45 或找不到目标输出 {"a":"pin","c":0.2,"t":"需标点"}；遇到验证码/登录/支付弹窗输出 {"a":"takeover","t":"需人工处理"}。
    """.trimIndent()

    fun buildCompactRepairInstruction(errorMessage: String): String =
        "你上一次输出的紧凑动作 JSON 未通过校验：$errorMessage\n" +
            "请严格使用紧凑短键（a/r/b/eb/w/c/t/d/s/args/n）及紧凑动作名（tap/swipe/back/wait/done/reply/pin/takeover/doc/sc），仅输出一个合法 JSON 对象。"
}
