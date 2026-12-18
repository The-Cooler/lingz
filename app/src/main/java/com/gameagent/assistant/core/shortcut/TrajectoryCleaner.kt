package com.gameagent.assistant.core.shortcut

data class RecordedTrajectoryStep(
    val stepIndex: Int,
    val beforeNodeId: String,
    val afterNodeId: String,
    val actionType: String,
    val selector: ShortcutSelector? = null,
    val waitMs: Long = 800L,
    val noStateChange: Boolean = false,
    val isPopupDismissal: Boolean = false,
    val beforeSummary: String = "",
    val afterSummary: String = "",
    val inputText: String? = null,
    val thought: String = ""
)

data class CleanedTrajectoryResult(
    val steps: List<RecordedTrajectoryStep>,
    val droppedNoChangeCount: Int,
    val strippedPopupStepsCount: Int,
    val foldedLoopStepsCount: Int
)

/**
 * Deterministic zero-LLM local trajectory cleaner:
 * 1. Drops no-change clicks (`beforeNodeId == afterNodeId` or `noStateChange == true`).
 * 2. Strips incidental popup dismissal steps that briefly interrupted the main flow and returned
 *    to the underlying page node.
 * 3. Folds `A -> B -> A` (including nested `A -> B -> C -> B -> A`) round-trip loops via stack-based
 *    cycle elimination.
 */
object TrajectoryCleaner {

    private val POPUP_HINT_MARKERS = listOf(
        "popup",
        "dialog",
        "广告弹窗",
        "关闭弹窗",
        "关闭广告",
        "跳过广告",
        "限时礼包",
        "ad_close"
    )

    fun clean(rawSteps: List<RecordedTrajectoryStep>): CleanedTrajectoryResult {
        if (rawSteps.isEmpty()) {
            return CleanedTrajectoryResult(
                steps = emptyList(),
                droppedNoChangeCount = 0,
                strippedPopupStepsCount = 0,
                foldedLoopStepsCount = 0
            )
        }

        // Phase 1: Drop no-change clicks (beforeNodeId == afterNodeId or noStateChange)
        var droppedNoChange = 0
        val effectiveSteps = ArrayList<RecordedTrajectoryStep>(rawSteps.size)
        for (step in rawSteps) {
            val cleanBefore = step.beforeNodeId.trim()
            val cleanAfter = step.afterNodeId.trim()
            if (step.noStateChange || cleanBefore.isEmpty() || cleanAfter.isEmpty() || cleanBefore == cleanAfter) {
                droppedNoChange++
                continue
            }
            effectiveSteps += step.copy(beforeNodeId = cleanBefore, afterNodeId = cleanAfter)
        }

        // Phase 2: Strip incidental popup dismissal steps
        var strippedPopups = 0
        val afterPopupStripping = ArrayList<RecordedTrajectoryStep>(effectiveSteps.size)
        for (step in effectiveSteps) {
            if (isIncidentalPopupDismissal(step)) {
                strippedPopups++
                val prev = afterPopupStripping.lastOrNull()
                if (prev != null && prev.afterNodeId == step.beforeNodeId) {
                    if (prev.beforeNodeId == step.afterNodeId) {
                        // A -> P -> A: both popup entry and dismissal cancel out
                        afterPopupStripping.removeAt(afterPopupStripping.lastIndex)
                        strippedPopups++
                    } else {
                        // X -> P followed by P -> A: bridge previous step directly to A
                        afterPopupStripping[afterPopupStripping.lastIndex] = prev.copy(
                            afterNodeId = step.afterNodeId,
                            afterSummary = step.afterSummary.ifBlank { prev.afterSummary }
                        )
                    }
                }
                continue
            }
            afterPopupStripping += step
        }

        // Phase 3: Fold A -> B -> A (and nested) round-trip loops
        var foldedLoopCount = 0
        val finalSteps = ArrayList<RecordedTrajectoryStep>(afterPopupStripping.size)
        val segmentStack = ArrayList<RecordedTrajectoryStep>()
        val segmentNodes = ArrayList<String>()

        fun flushSegment() {
            if (segmentStack.isNotEmpty()) {
                finalSteps.addAll(segmentStack)
                segmentStack.clear()
            }
            segmentNodes.clear()
        }

        for (step in afterPopupStripping) {
            if (segmentStack.isEmpty()) {
                segmentStack.add(step)
                segmentNodes.add(step.beforeNodeId)
                segmentNodes.add(step.afterNodeId)
                continue
            }

            if (step.beforeNodeId != segmentNodes.last()) {
                flushSegment()
                segmentStack.add(step)
                segmentNodes.add(step.beforeNodeId)
                segmentNodes.add(step.afterNodeId)
                continue
            }

            val cycleIdx = segmentNodes.indexOf(step.afterNodeId)
            if (cycleIdx >= 0) {
                val removedCount = segmentStack.size - cycleIdx
                for (i in segmentStack.lastIndex downTo cycleIdx) {
                    segmentStack.removeAt(i)
                }
                while (segmentNodes.size > cycleIdx + 1) {
                    segmentNodes.removeAt(segmentNodes.lastIndex)
                }
                foldedLoopCount += removedCount + 1
                if (segmentStack.isEmpty()) {
                    segmentNodes.clear()
                }
            } else {
                segmentStack.add(step)
                segmentNodes.add(step.afterNodeId)
            }
        }
        flushSegment()

        val reindexed = finalSteps.mapIndexed { idx, step ->
            step.copy(stepIndex = idx + 1)
        }

        return CleanedTrajectoryResult(
            steps = reindexed,
            droppedNoChangeCount = droppedNoChange,
            strippedPopupStepsCount = strippedPopups,
            foldedLoopStepsCount = foldedLoopCount
        )
    }

    private fun isIncidentalPopupDismissal(step: RecordedTrajectoryStep): Boolean {
        if (step.isPopupDismissal) return true
        val corpus = buildString {
            append(step.beforeNodeId).append(' ')
            append(step.beforeSummary).append(' ')
            append(step.selector?.text.orEmpty()).append(' ')
            append(step.selector?.desc.orEmpty()).append(' ')
            append(step.selector?.resId.orEmpty()).append(' ')
            append(step.thought)
        }.lowercase()
        return POPUP_HINT_MARKERS.any { corpus.contains(it) }
    }
}
