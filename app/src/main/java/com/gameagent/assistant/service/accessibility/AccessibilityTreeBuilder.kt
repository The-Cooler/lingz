package com.gameagent.assistant.service.accessibility

import java.util.IdentityHashMap
import kotlin.math.roundToInt

/**
 * Prunes raw multi-window accessibility trees into compact, prompt-safe [A11ySnapshot]s:
 * - Enforces iterative DFS with `MAX_DEPTH = 128` cap to prevent stack overflow.
 * - Tracks both object identity (`IdentityHashMap`) and optional `identityKey` to break cycles.
 * - Strips invisible / zero-area / redundant layout containers and game rendering surfaces.
 * - Normalizes bounds to `[0..1000]` and caps element count + per-item text length.
 * - Automatically selects [PerceptionMode.PURE_VISION] when no meaningful UI elements exist
 *   (typical for games rendered on SurfaceView/GLSurfaceView).
 */
object AccessibilityTreeBuilder {

    const val MAX_DEPTH = 128
    const val DEFAULT_MAX_ELEMENTS = 60
    const val DEFAULT_MAX_TEXT_LENGTH = 80
    private const val DEFAULT_MAX_VIEW_ID_LENGTH = 60

    private val GAME_SURFACE_CLASS_SUFFIXES = listOf(
        "SurfaceView",
        "GLSurfaceView",
        "TextureView",
        "UnityPlayer",
        "Cocos2dxGLSurfaceView"
    )

    fun build(
        windows: List<A11yWindowRaw>,
        screenWidth: Int,
        screenHeight: Int,
        foregroundPackageName: String = "",
        foregroundActivityName: String = "",
        maxDepth: Int = MAX_DEPTH,
        maxElements: Int = DEFAULT_MAX_ELEMENTS,
        maxTextLength: Int = DEFAULT_MAX_TEXT_LENGTH,
        capturedAtMs: Long = System.currentTimeMillis()
    ): A11ySnapshot {
        require(screenWidth > 0 && screenHeight > 0) {
            "Screen dimensions must be positive: ${screenWidth}x${screenHeight}"
        }
        require(maxDepth > 0) { "maxDepth must be positive: $maxDepth" }
        require(maxElements > 0) { "maxElements must be positive: $maxElements" }

        val elements = mutableListOf<CompactUiElement>()
        val visitedRefs = IdentityHashMap<A11yNodeRaw, Boolean>()
        val visitedKeys = HashSet<Any>()
        var truncatedByDepth = false
        var truncatedByMaxNodes = false

        for (window in windows) {
            val root = window.root ?: continue
            val stack = ArrayDeque<Pair<A11yNodeRaw, Int>>()
            stack.addLast(root to 0)

            while (stack.isNotEmpty()) {
                if (elements.size >= maxElements) {
                    truncatedByMaxNodes = true
                    break
                }

                val (node, depth) = stack.removeLast()
                if (depth >= maxDepth) {
                    truncatedByDepth = true
                    continue
                }

                if (visitedRefs.containsKey(node)) {
                    continue
                }
                val identityKey = node.identityKey
                if (identityKey != null && !visitedKeys.add(identityKey)) {
                    continue
                }
                visitedRefs[node] = true

                if (!node.visibleToUser) {
                    continue
                }

                val compact = toCompactElementIfMeaningful(
                    node = node,
                    index = elements.size,
                    screenWidth = screenWidth,
                    screenHeight = screenHeight,
                    maxTextLength = maxTextLength
                )
                if (compact != null) {
                    elements += compact
                    if (elements.size >= maxElements) {
                        truncatedByMaxNodes = true
                        break
                    }
                }

                // Push children in reverse order so iterative DFS preserves natural child order.
                for (i in node.children.lastIndex downTo 0) {
                    stack.addLast(node.children[i] to (depth + 1))
                }
            }

            if (truncatedByMaxNodes) {
                break
            }
        }

        val resolvedPackage = foregroundPackageName.ifBlank {
            windows.firstOrNull { it.packageName.isNotBlank() }?.packageName.orEmpty()
        }
        val mode = if (elements.isEmpty()) {
            PerceptionMode.PURE_VISION
        } else {
            PerceptionMode.HYBRID_A11Y_AND_VISION
        }

        return A11ySnapshot(
            packageName = resolvedPackage,
            activityName = foregroundActivityName,
            elements = elements,
            perceptionMode = mode,
            degraded = false,
            degradedReason = null,
            truncatedByDepth = truncatedByDepth,
            truncatedByMaxNodes = truncatedByMaxNodes,
            windowCount = windows.size,
            capturedAtMs = capturedAtMs
        )
    }

    private fun toCompactElementIfMeaningful(
        node: A11yNodeRaw,
        index: Int,
        screenWidth: Int,
        screenHeight: Int,
        maxTextLength: Int
    ): CompactUiElement? {
        val rawBounds = node.boundsInScreen
        if (rawBounds.right <= rawBounds.left || rawBounds.bottom <= rawBounds.top) {
            return null
        }
        if (rawBounds.right <= 0 || rawBounds.bottom <= 0 ||
            rawBounds.left >= screenWidth || rawBounds.top >= screenHeight
        ) {
            return null
        }

        val text = node.text.trim().take(maxTextLength)
        val desc = node.contentDesc.trim().take(maxTextLength)

        if (isGameSurfaceShell(node, text, desc)) {
            return null
        }

        val hasMeaningfulSignal = text.isNotEmpty() ||
            desc.isNotEmpty() ||
            node.clickable ||
            node.scrollable ||
            node.editable ||
            node.checkable

        if (!hasMeaningfulSignal) {
            return null
        }

        val x1 = ((rawBounds.left.toFloat() / screenWidth.toFloat()) * 1000f)
            .roundToInt().coerceIn(0, NormalizedPoint.NORMALIZED_MAX)
        val y1 = ((rawBounds.top.toFloat() / screenHeight.toFloat()) * 1000f)
            .roundToInt().coerceIn(0, NormalizedPoint.NORMALIZED_MAX)
        val x2 = ((rawBounds.right.toFloat() / screenWidth.toFloat()) * 1000f)
            .roundToInt().coerceIn(x1, NormalizedPoint.NORMALIZED_MAX)
        val y2 = ((rawBounds.bottom.toFloat() / screenHeight.toFloat()) * 1000f)
            .roundToInt().coerceIn(y1, NormalizedPoint.NORMALIZED_MAX)

        val compactViewId = node.viewId
            .substringAfterLast('/')
            .trim()
            .take(DEFAULT_MAX_VIEW_ID_LENGTH)

        return CompactUiElement(
            index = index,
            text = text,
            contentDesc = desc,
            clickable = node.clickable,
            scrollable = node.scrollable,
            editable = node.editable,
            viewId = compactViewId,
            bounds = listOf(x1, y1, x2, y2),
            className = node.className.trim(),
            checkable = node.checkable,
            checked = node.checked
        )
    }

    private fun isGameSurfaceShell(node: A11yNodeRaw, text: String, desc: String): Boolean {
        if (text.isNotEmpty() || desc.isNotEmpty()) return false
        val cls = node.className
        if (cls.isBlank()) return false
        return GAME_SURFACE_CLASS_SUFFIXES.any { suffix ->
            cls.endsWith(suffix) || cls.contains("UnityPlayer") || cls.contains("Unreal")
        }
    }
}
