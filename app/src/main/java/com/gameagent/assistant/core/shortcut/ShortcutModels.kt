package com.gameagent.assistant.core.shortcut

import com.gameagent.assistant.core.utg.UtgEdge
import kotlinx.serialization.Serializable

@Serializable
data class ShortcutSelector(
    val resId: String? = null,
    val text: String? = null,
    val desc: String? = null,
    val normBounds: List<Float>? = null,
    val normCenter: List<Float>? = null,
    val endNormCenter: List<Float>? = null,
    val patchDhash: String? = null,
    val className: String? = null
) {
    init {
        if (normCenter != null) {
            require(normCenter.size == 2) {
                "ShortcutSelector.normCenter must have 2 floats [x, y], got ${normCenter.size}"
            }
            require(normCenter[0] in 0f..1f && normCenter[1] in 0f..1f) {
                "ShortcutSelector.normCenter must be in [0f..1f], got $normCenter"
            }
        }
        if (endNormCenter != null) {
            require(endNormCenter.size == 2) {
                "ShortcutSelector.endNormCenter must have 2 floats [x, y], got ${endNormCenter.size}"
            }
            require(endNormCenter[0] in 0f..1f && endNormCenter[1] in 0f..1f) {
                "ShortcutSelector.endNormCenter must be in [0f..1f], got $endNormCenter"
            }
        }
        if (normBounds != null) {
            require(normBounds.size == 4) {
                "ShortcutSelector.normBounds must have 4 floats [x1, y1, x2, y2], got ${normBounds.size}"
            }
            require(normBounds.all { it in 0f..1f }) {
                "ShortcutSelector.normBounds must be in [0f..1f], got $normBounds"
            }
            require(normBounds[0] <= normBounds[2] && normBounds[1] <= normBounds[3]) {
                "ShortcutSelector.normBounds invalid (x1<=x2, y1<=y2): $normBounds"
            }
        }
    }
}

@Serializable
data class ShortcutStep(
    val order: Int,
    val expectedNodeId: String,
    val actionType: String,
    val selector: ShortcutSelector? = null,
    val argumentsMap: Map<String, String> = emptyMap(),
    val waitMs: Long = 800L,
    val expectedNextNodeId: String,
    val successCount: Int = 0,
    val failCount: Int = 0
)

@Serializable
data class ShortcutDefinition(
    val id: String,
    val name: String,
    val intentKeywords: List<String> = emptyList(),
    val precondition: String = "",
    val entryNodeIds: List<String> = emptyList(),
    val arguments: List<String> = emptyList(),
    val steps: List<ShortcutStep> = emptyList(),
    val successCount: Int = 0,
    val failCount: Int = 0,
    val lastUsedAt: Long = 0L,
    val updatedAt: Long = 0L
) {
    val totalAttempts: Int
        get() = (successCount + failCount).coerceAtLeast(0)

    val failureRate: Double
        get() = if (totalAttempts <= 0) 0.0 else failCount.toDouble() / totalAttempts.toDouble()
}

@Serializable
data class ShortcutRouteStat(
    val startNodeId: String,
    val endNodeId: String,
    val occurrenceCount: Int = 0,
    val intentSamples: List<String> = emptyList(),
    val lastSeenAt: Long = 0L
)

@Serializable
data class ShortcutLibrary(
    val schemaVersion: Int = 1,
    val packageName: String = "",
    val shortcuts: List<ShortcutDefinition> = emptyList(),
    val routeStats: List<ShortcutRouteStat> = emptyList()
)

data class ShortcutSummary(
    val id: String,
    val name: String,
    val precondition: String,
    val arguments: List<String>,
    val intentKeywords: List<String>,
    val entryNodeIds: List<String>,
    val stepCount: Int
)

data class ShortcutUpsertResult(
    val saved: Boolean,
    val skippedReason: String? = null,
    val shortcutId: String? = null,
    val evictedIds: List<String> = emptyList(),
    val rejectedByPrivacy: Boolean = false
)

sealed class ArgumentResolutionResult {
    data class Success(val resolvedMap: Map<String, String>) : ArgumentResolutionResult()
    data class MissingArguments(
        val missingArgs: List<String>,
        val reason: String
    ) : ArgumentResolutionResult()
}

/**
 * Resolves mixed dynamic arguments + fixed literal constants for parameterized shortcuts:
 * - If an `argumentsMap` value matches a name in `shortcut.arguments` (or contains `{{argName}}`),
 *   it is substituted with the runtime `providedArgs` value.
 * - Otherwise it is preserved verbatim as a fixed literal constant.
 * - Missing required dynamic arguments fail loudly instead of guessing defaults.
 */
object ShortcutArgumentResolver {
    private val TEMPLATE_VAR_REGEX = Regex("""\{\{\s*([A-Za-z0-9_.-]+)\s*\}\}""")

    fun validateRequiredArguments(
        shortcut: ShortcutDefinition,
        providedArgs: Map<String, String>
    ): ArgumentResolutionResult {
        val declared = shortcut.arguments
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()

        val requiredNames = LinkedHashSet<String>()
        requiredNames.addAll(declared)

        for (step in shortcut.steps) {
            step.argumentsMap.values.forEach { rawVal ->
                val trimmed = rawVal.trim()
                if (trimmed in declared) {
                    requiredNames.add(trimmed)
                }
                TEMPLATE_VAR_REGEX.findAll(rawVal).forEach { m ->
                    requiredNames.add(m.groupValues[1])
                }
            }
            listOfNotNull(step.selector?.text, step.selector?.desc, step.selector?.resId).forEach { tmpl ->
                TEMPLATE_VAR_REGEX.findAll(tmpl).forEach { m ->
                    requiredNames.add(m.groupValues[1])
                }
            }
        }

        val normalizedProvided = normalizeProvided(providedArgs)
        val missing = requiredNames.filter { name ->
            normalizedProvided[name].isNullOrBlank()
        }
        if (missing.isNotEmpty()) {
            return ArgumentResolutionResult.MissingArguments(
                missingArgs = missing,
                reason = "快捷动作 '${shortcut.id}' 缺少必填动态参数: ${missing.joinToString(", ")}"
            )
        }
        return ArgumentResolutionResult.Success(normalizedProvided)
    }

    fun resolveStepArguments(
        shortcut: ShortcutDefinition,
        step: ShortcutStep,
        providedArgs: Map<String, String>
    ): ArgumentResolutionResult {
        val declared = shortcut.arguments
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()
        val normalizedProvided = normalizeProvided(providedArgs)
        val resolved = linkedMapOf<String, String>()
        val missing = LinkedHashSet<String>()

        for ((key, rawValue) in step.argumentsMap) {
            val trimmedVal = rawValue.trim()
            if (trimmedVal in declared) {
                val supplied = normalizedProvided[trimmedVal]
                if (supplied.isNullOrBlank()) {
                    missing += trimmedVal
                } else {
                    resolved[key] = supplied
                }
                continue
            }

            if (TEMPLATE_VAR_REGEX.containsMatchIn(rawValue)) {
                val replaced = TEMPLATE_VAR_REGEX.replace(rawValue) { match ->
                    val argName = match.groupValues[1]
                    val supplied = normalizedProvided[argName]
                    if (supplied.isNullOrBlank()) {
                        missing += argName
                        ""
                    } else {
                        supplied
                    }
                }
                if (missing.isEmpty()) {
                    resolved[key] = replaced
                }
                continue
            }

            // Fixed literal constant
            resolved[key] = rawValue
        }

        listOfNotNull(step.selector?.text, step.selector?.desc, step.selector?.resId).forEach { tmpl ->
            TEMPLATE_VAR_REGEX.findAll(tmpl).forEach { match ->
                val argName = match.groupValues[1]
                if (normalizedProvided[argName].isNullOrBlank()) {
                    missing += argName
                }
            }
        }

        if (missing.isNotEmpty()) {
            val missingList = missing.toList()
            return ArgumentResolutionResult.MissingArguments(
                missingArgs = missingList,
                reason = "快捷动作 '${shortcut.id}' 第 ${step.order} 步缺少必填动态参数: ${missingList.joinToString(", ")}"
            )
        }
        return ArgumentResolutionResult.Success(resolved)
    }

    fun resolveTemplateString(
        rawTemplate: String?,
        declaredArgs: Set<String>,
        providedArgs: Map<String, String>
    ): String? {
        val raw = rawTemplate?.trim() ?: return null
        if (raw.isEmpty()) return null
        val normalizedProvided = normalizeProvided(providedArgs)
        if (raw in declaredArgs) {
            return normalizedProvided[raw]?.takeIf { it.isNotBlank() }
        }
        if (TEMPLATE_VAR_REGEX.containsMatchIn(raw)) {
            return TEMPLATE_VAR_REGEX.replace(raw) { match ->
                normalizedProvided[match.groupValues[1]].orEmpty()
            }.trim().takeIf { it.isNotEmpty() }
        }
        return raw
    }

    private fun normalizeProvided(providedArgs: Map<String, String>): Map<String, String> {
        val out = linkedMapOf<String, String>()
        providedArgs.forEach { (k, v) ->
            val cleanKey = k.trim()
            if (cleanKey.isNotEmpty()) {
                out[cleanKey] = v.trim()
            }
        }
        return out
    }
}

data class UtgOutgoingEdgeHint(
    val fromNodeId: String,
    val toNodeId: String,
    val targetSummary: String,
    val actionType: String,
    val targetText: String,
    val targetViewId: String,
    val normCenter: List<Float>,
    val successRate: Double
) {
    companion object {
        fun fromEdge(edge: UtgEdge, targetSummary: String): UtgOutgoingEdgeHint = UtgOutgoingEdgeHint(
            fromNodeId = edge.fromId,
            toNodeId = edge.toId,
            targetSummary = targetSummary,
            actionType = edge.actionType,
            targetText = edge.selector.text,
            targetViewId = edge.selector.viewId,
            normCenter = edge.selector.normCenter,
            successRate = edge.successRate
        )
    }
}
