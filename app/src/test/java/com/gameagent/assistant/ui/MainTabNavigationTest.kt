package com.gameagent.assistant.ui

import com.gameagent.assistant.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Test

class MainTabNavigationTest {

    @Test
    fun mainTabEntries_haveExpectedFourTabsAndUniqueVectorIcons() {
        val entries = MainTab.entries
        assertEquals(4, entries.size)
        assertEquals(
            listOf("工作台", "任务库", "模型中心", "设置"),
            entries.map { it.title }
        )

        assertEquals(R.drawable.ic_tab_workbench, MainTab.WORKBENCH.iconRes)
        assertEquals(R.drawable.ic_tab_tasks, MainTab.TASK_LIBRARY.iconRes)
        assertEquals(R.drawable.ic_tab_models, MainTab.MODEL_CENTER.iconRes)
        assertEquals(R.drawable.ic_tab_settings, MainTab.SETTINGS.iconRes)

        val iconIds = entries.map { it.iconRes }
        iconIds.forEach { iconId ->
            assertNotEquals("Tab iconRes must be a valid non-zero drawable id", 0, iconId)
        }
        assertEquals("Each MainTab must bind to a distinct icon resource", entries.size, iconIds.toSet().size)
    }

    @Test
    fun mainTab_doesNotRetainRedundantBadgeTextProperty() {
        val fieldNames = MainTab::class.java.declaredFields.map { it.name }
        val methodNames = MainTab::class.java.declaredMethods.map { it.name }

        assertFalse("MainTab must not expose badgeText field", "badgeText" in fieldNames)
        assertFalse("MainTab must not expose getBadgeText getter", "getBadgeText" in methodNames)
    }
}
