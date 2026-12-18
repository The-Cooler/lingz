package com.gameagent.assistant.service.accessibility

import kotlinx.serialization.Serializable

enum class A11yWindowType {
    APPLICATION,
    SYSTEM,
    ACCESSIBILITY_OVERLAY,
    INPUT_METHOD,
    SPLIT_SCREEN_DIVIDER,
    UNKNOWN
}

data class A11yBoundsRaw(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
)

/**
 * Pure-Kotlin representation of an AccessibilityNodeInfo node so tree pruning,
 * depth-128 capping, and cycle detection run cleanly in JVM unit tests without Android mocks.
 *
 * Intentionally NOT a `data class` so cyclic parent-child references in tests cannot cause
 * infinite recursion in `equals`/`hashCode`/`toString`.
 */
class A11yNodeRaw(
    val text: String = "",
    val contentDesc: String = "",
    val className: String = "",
    val viewId: String = "",
    val packageName: String = "",
    val clickable: Boolean = false,
    val checkable: Boolean = false,
    val checked: Boolean = false,
    val scrollable: Boolean = false,
    val editable: Boolean = false,
    val enabled: Boolean = true,
    val visibleToUser: Boolean = true,
    val boundsInScreen: A11yBoundsRaw = A11yBoundsRaw(0, 0, 0, 0),
    val identityKey: Any? = null,
    val children: MutableList<A11yNodeRaw> = mutableListOf()
)

data class A11yWindowRaw(
    val windowId: Int,
    val type: A11yWindowType,
    val layer: Int,
    val packageName: String = "",
    val title: String = "",
    val isActive: Boolean = false,
    val isFocused: Boolean = false,
    val root: A11yNodeRaw? = null
)

@Serializable
data class CompactUiElement(
    val index: Int,
    val text: String = "",
    val contentDesc: String = "",
    val clickable: Boolean = false,
    val scrollable: Boolean = false,
    val editable: Boolean = false,
    val viewId: String = "",
    val bounds: List<Int>,
    val className: String = "",
    val checkable: Boolean = false,
    val checked: Boolean = false
) {
    init {
        require(bounds.size == 4) { "CompactUiElement bounds must have 4 ints, got ${bounds.size}" }
        require(bounds.all { it in 0..NormalizedPoint.NORMALIZED_MAX }) {
            "CompactUiElement bounds must be in [0..1000], got $bounds"
        }
        require(bounds[0] <= bounds[2] && bounds[1] <= bounds[3]) {
            "CompactUiElement bounds invalid (x1<=x2, y1<=y2): $bounds"
        }
    }
}

enum class PerceptionMode {
    HYBRID_A11Y_AND_VISION,
    PURE_VISION
}

@Serializable
data class A11ySnapshot(
    val packageName: String = "",
    val activityName: String = "",
    val elements: List<CompactUiElement> = emptyList(),
    val perceptionMode: PerceptionMode = PerceptionMode.PURE_VISION,
    val degraded: Boolean = false,
    val degradedReason: String? = null,
    val truncatedByDepth: Boolean = false,
    val truncatedByMaxNodes: Boolean = false,
    val windowCount: Int = 0,
    val capturedAtMs: Long = 0L
) {
    /**
     * Formats the pruned accessibility tree into a compact prompt block bounded by [maxChars].
     * Returns an empty string when operating in [PerceptionMode.PURE_VISION] or [degraded] state
     * so verbose/empty trees are never injected into the VLM prompt.
     */
    fun toCompactPromptSummary(maxChars: Int = DEFAULT_MAX_PROMPT_CHARS): String {
        if (degraded || perceptionMode == PerceptionMode.PURE_VISION || elements.isEmpty() || maxChars <= 0) {
            return ""
        }
        val sb = StringBuilder()
        val header = buildString {
            append("app=").append(packageName.ifBlank { "unknown" })
            if (activityName.isNotBlank()) {
                append(" act=").append(activityName)
            }
            append(" windows=").append(windowCount)
            if (truncatedByDepth) append(" depthCap=128")
            if (truncatedByMaxNodes) append(" nodeCap")
        }
        if (header.length > maxChars) {
            return header.take(maxChars)
        }
        sb.append(header)

        for (el in elements) {
            val line = buildString {
                append("\n[").append(el.index).append("] ")
                append("bounds=").append(el.bounds)
                if (el.clickable) append(" clickable")
                if (el.scrollable) append(" scrollable")
                if (el.editable) append(" editable")
                if (el.text.isNotBlank()) {
                    append(" text=\"").append(el.text.replace('\n', ' ')).append("\"")
                }
                if (el.contentDesc.isNotBlank()) {
                    append(" desc=\"").append(el.contentDesc.replace('\n', ' ')).append("\"")
                }
                if (el.viewId.isNotBlank()) {
                    append(" id=").append(el.viewId)
                }
            }
            if (sb.length + line.length > maxChars) {
                break
            }
            sb.append(line)
        }
        return sb.toString()
    }

    companion object {
        const val DEFAULT_MAX_PROMPT_CHARS = 2400

        fun degraded(
            reason: String,
            packageName: String = "",
            activityName: String = "",
            capturedAtMs: Long = System.currentTimeMillis()
        ): A11ySnapshot = A11ySnapshot(
            packageName = packageName,
            activityName = activityName,
            elements = emptyList(),
            perceptionMode = PerceptionMode.PURE_VISION,
            degraded = true,
            degradedReason = reason,
            windowCount = 0,
            capturedAtMs = capturedAtMs
        )
    }
}
