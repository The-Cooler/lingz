package com.gameagent.assistant.core.shortcut

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TrajectoryCleanerTest {

    @Test
    fun `drops no-change clicks when beforeNodeId equals afterNodeId or noStateChange is true`() {
        val raw = listOf(
            step(1, "n_home", "n_home", "tap", noStateChange = false),
            step(2, "n_home", "n_mail", "tap", noStateChange = true),
            step(3, "n_home", "n_shop", "tap", noStateChange = false),
            step(4, "n_shop", "n_shop", "tap", noStateChange = false),
            step(5, "n_shop", "n_confirm", "tap", noStateChange = false)
        )

        val cleaned = TrajectoryCleaner.clean(raw)

        assertEquals(3, cleaned.droppedNoChangeCount)
        assertEquals(2, cleaned.steps.size)
        assertEquals("n_home" to "n_shop", cleaned.steps[0].beforeNodeId to cleaned.steps[0].afterNodeId)
        assertEquals("n_shop" to "n_confirm", cleaned.steps[1].beforeNodeId to cleaned.steps[1].afterNodeId)
        assertEquals(listOf(1, 2), cleaned.steps.map { it.stepIndex })
    }

    @Test
    fun `folds A to B to A and nested round-trip loops deterministically`() {
        val raw = listOf(
            step(1, "n_home", "n_bag", "tap"),
            step(2, "n_bag", "n_detail", "tap"),
            step(3, "n_detail", "n_bag", "tap"), // A -> B -> A loop back to n_bag
            step(4, "n_bag", "n_shop", "tap"),
            step(5, "n_shop", "n_item", "tap"),
            step(6, "n_item", "n_preview", "tap"),
            step(7, "n_preview", "n_item", "tap"),
            step(8, "n_item", "n_shop", "tap"), // nested loop back to n_shop
            step(9, "n_shop", "n_checkout", "tap")
        )

        val cleaned = TrajectoryCleaner.clean(raw)

        assertEquals(6, cleaned.foldedLoopStepsCount)
        assertEquals(3, cleaned.steps.size)
        assertEquals(
            listOf("n_home" to "n_bag", "n_bag" to "n_shop", "n_shop" to "n_checkout"),
            cleaned.steps.map { it.beforeNodeId to it.afterNodeId }
        )
        assertEquals(listOf(1, 2, 3), cleaned.steps.map { it.stepIndex })
    }

    @Test
    fun `strips incidental popup dismissal steps both at start and mid-flow`() {
        val raw = listOf(
            // Startup ad popup closed before entering main flow
            step(1, "n_ad_popup", "n_home", "tap", isPopupDismissal = true),
            // Tap enters shop, but an incidental gift popup appears (n_popup)
            step(2, "n_home", "n_popup", "tap"),
            // Closing popup reveals n_shop -> bridges n_home -> n_shop directly
            step(3, "n_popup", "n_shop", "tap", beforeSummary = "限时礼包广告弹窗", thought = "关闭广告弹窗"),
            // In-place popup A -> P -> A also cancels out
            step(4, "n_shop", "n_ad2", "tap"),
            step(5, "n_ad2", "n_shop", "tap", isPopupDismissal = true),
            step(6, "n_shop", "n_buy_done", "tap")
        )

        val cleaned = TrajectoryCleaner.clean(raw)

        assertTrue(cleaned.strippedPopupStepsCount >= 4)
        assertEquals(2, cleaned.steps.size)
        assertEquals("n_home" to "n_shop", cleaned.steps[0].beforeNodeId to cleaned.steps[0].afterNodeId)
        assertEquals("n_shop" to "n_buy_done", cleaned.steps[1].beforeNodeId to cleaned.steps[1].afterNodeId)
    }

    private fun step(
        idx: Int,
        before: String,
        after: String,
        action: String,
        noStateChange: Boolean = false,
        isPopupDismissal: Boolean = false,
        beforeSummary: String = "",
        thought: String = ""
    ) = RecordedTrajectoryStep(
        stepIndex = idx,
        beforeNodeId = before,
        afterNodeId = after,
        actionType = action,
        selector = ShortcutSelector(text = "btn_$idx"),
        noStateChange = noStateChange,
        isPopupDismissal = isPopupDismissal,
        beforeSummary = beforeSummary,
        thought = thought
    )
}
