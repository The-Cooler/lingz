package com.gameagent.assistant.core.network

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.longOrNull

class ActionSchemaValidationException(
    val fieldErrors: List<String>,
    message: String = "动作格式校验失败：${fieldErrors.joinToString("；")}",
    cause: Throwable? = null
) : IllegalStateException(message, cause)

/**
 * Strong-typed VLM action JSON schema validator.
 *
 * Validates:
 * 1. Strict JSON object syntax (never silently accepts truncated/malformed JSON)
 * 2. Allowed `action` enum (`tap | swipe | back | wait | done | reply | need_manual_pin | take_over | read_playbook | call_shortcut`)
 * 3. Required fields per action (`tap.box`, `swipe.box` + `swipe.endBox`, `reply.reply` with optional `box`, `read_playbook.docIds` 1..2, `call_shortcut.shortcutId`)
 * 4. Coordinates strictly integer `[0..1000]` with `x1 <= x2, y1 <= y2`
 * 5. `confidence` finite float in `[0.0, 1.0]`
 * 6. Optional `appendNote` string validity
 */
object ActionSchemaValidator {

    private val strictJson = Json {
        ignoreUnknownKeys = true
        isLenient = false
    }

    fun extractJsonObject(raw: String): String {
        val trimmed = raw.trim()
        val fenceStart = trimmed.indexOf("```")
        val withoutFence = if (fenceStart >= 0) {
            val firstBrace = trimmed.indexOf('{', fenceStart)
            val lastBrace = trimmed.lastIndexOf('}')
            if (firstBrace in 0 until lastBrace) {
                trimmed.substring(firstBrace, lastBrace + 1)
            } else {
                trimmed
            }
        } else {
            val firstBrace = trimmed.indexOf('{')
            val lastBrace = trimmed.lastIndexOf('}')
            if (firstBrace in 0 until lastBrace) {
                trimmed.substring(firstBrace, lastBrace + 1)
            } else {
                trimmed
            }
        }
        return withoutFence.trim()
    }

    data class DecisionKeyMap(
        val thought: String,
        val action: String,
        val reply: String,
        val box: String,
        val endBox: String,
        val waitMs: String,
        val confidence: String,
        val docIds: String,
        val shortcutId: String,
        val shortcutArgs: String,
        val appendNote: String
    )

    private val STANDARD_KEYS = DecisionKeyMap(
        thought = "thought",
        action = "action",
        reply = "reply",
        box = "box",
        endBox = "endBox",
        waitMs = "waitMs",
        confidence = "confidence",
        docIds = "docIds",
        shortcutId = "shortcutId",
        shortcutArgs = "shortcutArgs",
        appendNote = "appendNote"
    )

    private val COMPACT_KEYS = DecisionKeyMap(
        thought = "t",
        action = "a",
        reply = "r",
        box = "b",
        endBox = "eb",
        waitMs = "w",
        confidence = "c",
        docIds = "d",
        shortcutId = "s",
        shortcutArgs = "args",
        appendNote = "n"
    )

    fun validateAndDecodeDecision(rawContent: String): VlmActionDecision =
        validateAndDecodeDecisionInternal(
            rawContent = rawContent,
            keys = STANDARD_KEYS,
            parseAction = VlmActionType::fromWireOrThrow,
            label = "VLM 动作决策"
        )

    fun validateAndDecodeCompactDecision(rawContent: String): VlmActionDecision =
        validateAndDecodeDecisionInternal(
            rawContent = rawContent,
            keys = COMPACT_KEYS,
            parseAction = VlmActionType::fromCompactWireOrThrow,
            label = "极速紧凑动作"
        )

    private fun validateAndDecodeDecisionInternal(
        rawContent: String,
        keys: DecisionKeyMap,
        parseAction: (String) -> VlmActionType,
        label: String
    ): VlmActionDecision {
        val root = parseJsonObjectOrThrow(rawContent, label = label)
        val errors = mutableListOf<String>()

        val thoughtElement = root[keys.thought]
        val thought = when {
            thoughtElement == null || thoughtElement is JsonNull -> ""
            thoughtElement is JsonPrimitive && thoughtElement.isString -> thoughtElement.content
            else -> {
                errors += "字段 ${keys.thought} 必须为字符串或 null"
                ""
            }
        }

        val actionRaw = extractRequiredStringField(root, keys.action, errors)
        val actionType = if (actionRaw != null) {
            try {
                parseAction(actionRaw)
            } catch (e: IllegalArgumentException) {
                errors += (e.message ?: "字段 ${keys.action} 非法: $actionRaw")
                null
            }
        } else {
            null
        }

        val confidence = parseConfidence(root[keys.confidence], keys.confidence, errors)
        val waitMs = parseWaitMs(root[keys.waitMs], keys.waitMs, errors)
        val parsedReply = parseOptionalStringField(root[keys.reply], fieldName = keys.reply, errors = errors)
        val parsedBox = parseOptionalBox(root[keys.box], fieldName = keys.box, errors = errors)
        val parsedEndBox = parseOptionalBox(root[keys.endBox], fieldName = keys.endBox, errors = errors)
        val parsedDocIds = parseOptionalDocIds(root[keys.docIds], fieldName = keys.docIds, errors = errors)
        val parsedShortcutId = parseOptionalStringField(root[keys.shortcutId], fieldName = keys.shortcutId, errors = errors)
        val parsedShortcutArgs = parseOptionalStringMap(root[keys.shortcutArgs], fieldName = keys.shortcutArgs, errors = errors)
        val parsedAppendNote = parseOptionalStringField(root[keys.appendNote], fieldName = keys.appendNote, errors = errors)

        if (actionType != null) {
            when (actionType) {
                VlmActionType.TAP -> {
                    if (parsedBox == null && !hasErrorForField(errors, keys.box)) {
                        errors += "${keys.action}=\"tap\" 必须提供有效的 ${keys.box}: [x1, y1, x2, y2]"
                    }
                }
                VlmActionType.SWIPE -> {
                    if (parsedBox == null && !hasErrorForField(errors, keys.box)) {
                        errors += "${keys.action}=\"swipe\" 必须提供有效的起点 ${keys.box}: [x1, y1, x2, y2]"
                    }
                    if (parsedEndBox == null && !hasErrorForField(errors, keys.endBox)) {
                        errors += "${keys.action}=\"swipe\" 必须提供有效的终点 ${keys.endBox}: [x1, y1, x2, y2]"
                    }
                }
                VlmActionType.READ_PLAYBOOK -> {
                    if (!hasErrorForField(errors, keys.docIds)) {
                        val cleanIds = parsedDocIds.orEmpty().map { it.trim() }.filter { it.isNotEmpty() }
                        if (cleanIds.isEmpty()) {
                            errors += "${keys.action}=\"${actionRaw}\" 必须提供 1~2 个非空 ${keys.docIds}"
                        } else if (cleanIds.size > 2) {
                            errors += "${keys.action}=\"${actionRaw}\" 的 ${keys.docIds} 最多允许 2 项，当前为 ${cleanIds.size} 项"
                        }
                    }
                }
                VlmActionType.CALL_SHORTCUT -> {
                    if (!hasErrorForField(errors, keys.shortcutId) && parsedShortcutId.isNullOrBlank()) {
                        errors += "${keys.action}=\"${actionRaw}\" 必须提供非空 ${keys.shortcutId}"
                    }
                }
                VlmActionType.REPLY -> {
                    if (!hasErrorForField(errors, keys.reply) && parsedReply.isNullOrBlank()) {
                        errors += "${keys.action}=\"${actionRaw}\" 必须提供非空 ${keys.reply}"
                    }
                }
                VlmActionType.BACK,
                VlmActionType.WAIT,
                VlmActionType.DONE,
                VlmActionType.NEED_MANUAL_PIN,
                VlmActionType.TAKE_OVER -> Unit
            }
        }

        if (errors.isNotEmpty() || actionType == null) {
            throw ActionSchemaValidationException(
                fieldErrors = errors.ifEmpty { listOf("未知格式校验错误") }
            )
        }

        return try {
            VlmActionDecision(
                thought = thought,
                action = actionType.wireName,
                reply = parsedReply,
                box = parsedBox?.toList(),
                endBox = parsedEndBox?.toList(),
                waitMs = waitMs,
                confidence = confidence,
                docIds = parsedDocIds,
                shortcutId = parsedShortcutId,
                shortcutArgs = parsedShortcutArgs,
                appendNote = parsedAppendNote
            )
        } catch (e: IllegalArgumentException) {
            throw ActionSchemaValidationException(
                fieldErrors = listOf(e.message ?: "动作对象构造校验失败"),
                cause = e
            )
        }
    }

    fun validateAndDecodeGrounding(rawContent: String): GroundingOnlyResult {
        val root = parseJsonObjectOrThrow(rawContent, label = "局部精定位")
        val errors = mutableListOf<String>()

        val boxEl = root["box"]
        val parsedBox = if (boxEl == null || boxEl is JsonNull) {
            errors += "缺少必填字段 box: [x1, y1, x2, y2]"
            null
        } else {
            parseOptionalBox(boxEl, fieldName = "box", errors = errors)
        }

        val confidence = parseConfidence(root["confidence"], "confidence", errors)
        val thought = parseOptionalStringField(root["thought"], fieldName = "thought", errors = errors).orEmpty()

        if (errors.isNotEmpty() || parsedBox == null) {
            throw ActionSchemaValidationException(
                fieldErrors = errors.ifEmpty { listOf("精定位结果缺少有效坐标框") }
            )
        }

        return try {
            GroundingOnlyResult(
                box = parsedBox.toList(),
                confidence = confidence,
                thought = thought
            )
        } catch (e: IllegalArgumentException) {
            throw ActionSchemaValidationException(
                fieldErrors = listOf(e.message ?: "精定位坐标校验失败"),
                cause = e
            )
        }
    }

    private fun parseJsonObjectOrThrow(rawContent: String, label: String): JsonObject {
        val cleaned = extractJsonObject(rawContent)
        if (!cleaned.startsWith("{") || !cleaned.endsWith("}")) {
            throw ActionSchemaValidationException(
                fieldErrors = listOf("$label 响应不是合法的 JSON 对象（缺少起止大括号）")
            )
        }
        val element = try {
            strictJson.parseToJsonElement(cleaned)
        } catch (e: SerializationException) {
            throw ActionSchemaValidationException(
                fieldErrors = listOf("$label JSON 语法解析失败: ${e.message ?: "语法错误"}"),
                cause = e
            )
        } catch (e: IllegalArgumentException) {
            throw ActionSchemaValidationException(
                fieldErrors = listOf("$label JSON 语法非法: ${e.message ?: "格式错误"}"),
                cause = e
            )
        }
        if (element !is JsonObject) {
            throw ActionSchemaValidationException(
                fieldErrors = listOf("$label 根节点必须为 JSON 对象")
            )
        }
        return element
    }

    private fun extractRequiredStringField(
        root: JsonObject,
        fieldName: String,
        errors: MutableList<String>
    ): String? {
        val el = root[fieldName]
        if (el == null || el is JsonNull) {
            errors += "缺少必填字段 $fieldName"
            return null
        }
        if (el !is JsonPrimitive || !el.isString) {
            errors += "字段 $fieldName 必须为字符串"
            return null
        }
        val value = el.content.trim()
        if (value.isEmpty()) {
            errors += "字段 $fieldName 不能为空"
            return null
        }
        return value
    }

    private fun parseOptionalStringField(
        el: JsonElement?,
        fieldName: String,
        errors: MutableList<String>
    ): String? {
        if (el == null || el is JsonNull) return null
        if (el !is JsonPrimitive || !el.isString) {
            errors += "字段 $fieldName 必须为字符串或 null"
            return null
        }
        return el.content
    }

    private fun parseConfidence(
        el: JsonElement?,
        fieldName: String,
        errors: MutableList<String>
    ): Float {
        if (el == null || el is JsonNull) return 1.0f
        if (el !is JsonPrimitive || el.isString) {
            errors += "字段 $fieldName 必须为 [0.0, 1.0] 范围内的数字"
            return 1.0f
        }
        val parsed = el.floatOrNull
        if (parsed == null || parsed.isNaN() || parsed.isInfinite() || parsed !in 0.0f..1.0f) {
            errors += "字段 $fieldName 必须在 [0.0, 1.0] 范围内，当前: ${el.content}"
            return 1.0f
        }
        return parsed
    }

    private fun parseWaitMs(
        el: JsonElement?,
        fieldName: String,
        errors: MutableList<String>
    ): Long {
        if (el == null || el is JsonNull) return 1000L
        if (el !is JsonPrimitive || el.isString) {
            errors += "字段 $fieldName 必须为非负整数"
            return 1000L
        }
        val parsed = el.longOrNull
        if (parsed == null || parsed < 0L) {
            errors += "字段 $fieldName 必须为非负整数，当前: ${el.content}"
            return 1000L
        }
        return parsed
    }

    private fun parseOptionalBox(
        el: JsonElement?,
        fieldName: String,
        errors: MutableList<String>
    ): GroundingBox? {
        if (el == null || el is JsonNull) return null
        if (el !is JsonArray) {
            errors += "字段 $fieldName 必须为长度 4 的整数数组 [x1, y1, x2, y2]"
            return null
        }
        if (el.size != 4) {
            errors += "字段 $fieldName 长度必须为 4，当前长度为 ${el.size}: $el"
            return null
        }
        val coords = IntArray(4)
        for (i in 0 until 4) {
            val item = el[i]
            if (item !is JsonPrimitive || item.isString) {
                errors += "字段 $fieldName[$i] 必须为 [0..1000] 整数，当前: $item"
                return null
            }
            val rawText = item.content.trim()
            val intVal = rawText.toIntOrNull()
            if (intVal == null) {
                errors += "字段 $fieldName[$i] 必须为整数（禁止小数），当前: $rawText"
                return null
            }
            if (intVal !in 0..1000) {
                errors += "字段 $fieldName[$i] 超出 [0..1000] 归一化边界，当前: $intVal"
                return null
            }
            coords[i] = intVal
        }
        if (coords[0] > coords[2] || coords[1] > coords[3]) {
            errors += "字段 $fieldName 无效，必须满足 x1 <= x2 且 y1 <= y2，当前: [${coords.joinToString(", ")}]"
            return null
        }
        return GroundingBox(coords[0], coords[1], coords[2], coords[3])
    }

    private fun parseOptionalDocIds(
        el: JsonElement?,
        fieldName: String,
        errors: MutableList<String>
    ): List<String>? {
        if (el == null || el is JsonNull) return null
        if (el !is JsonArray) {
            errors += "字段 $fieldName 必须为字符串数组"
            return null
        }
        val result = mutableListOf<String>()
        el.forEachIndexed { idx, item ->
            if (item !is JsonPrimitive || !item.isString) {
                errors += "字段 $fieldName[$idx] 必须为字符串"
                return null
            }
            result += item.content
        }
        return result
    }

    private fun parseOptionalStringMap(
        el: JsonElement?,
        fieldName: String,
        errors: MutableList<String>
    ): Map<String, String>? {
        if (el == null || el is JsonNull) return null
        if (el !is JsonObject) {
            errors += "字段 $fieldName 必须为键值对对象或 null"
            return null
        }
        val result = linkedMapOf<String, String>()
        for ((k, v) in el) {
            if (v !is JsonPrimitive || v is JsonNull) {
                errors += "字段 $fieldName[\"$k\"] 必须为字符串或基本类型值"
                return null
            }
            val content = v.contentOrNull
            if (content == null) {
                errors += "字段 $fieldName[\"$k\"] 不能为空值"
                return null
            }
            result[k] = content
        }
        return result
    }

    private fun hasErrorForField(errors: List<String>, fieldName: String): Boolean =
        errors.any { it.contains(fieldName) }
}
