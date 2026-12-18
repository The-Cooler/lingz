package com.gameagent.assistant.core.config

import android.content.SharedPreferences
import android.content.res.Configuration
import com.gameagent.assistant.ui.ConfigHelpHints
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ThemeModeConfigAndOverlayTest {

    @Test
    fun `default AppConfig and empty AppConfigStore use FOLLOW_SYSTEM theme mode`() {
        assertEquals(ThemeMode.FOLLOW_SYSTEM, AppConfig().themeMode)

        val store = AppConfigStore(InMemorySharedPreferences())
        assertEquals(ThemeMode.FOLLOW_SYSTEM, store.load().themeMode)
    }

    @Test
    fun `AppConfigStore round trip and saveThemeMode persist FOLLOW_SYSTEM LIGHT DARK cleanly`() {
        val prefs = InMemorySharedPreferences()
        val store = AppConfigStore(prefs)

        ThemeMode.entries.forEach { mode ->
            store.saveThemeMode(mode)
            assertEquals(mode, store.load().themeMode)

            val fullConfig = AppConfig(
                mainModel = ModelEndpointConfig(
                    baseUrl = "https://api.openai.com/v1",
                    apiKey = "sk-test",
                    model = "gpt-4o",
                    supportsVision = true
                ),
                themeMode = mode
            )
            store.save(fullConfig)
            val loaded = store.load()
            assertEquals(mode, loaded.themeMode)
            assertEquals(mode, store.loadValidatedOrThrow().themeMode)
        }

        // Unknown persisted string falls back safely to FOLLOW_SYSTEM
        prefs.edit().putString("theme_mode", "UNKNOWN_MODE").apply()
        assertEquals(ThemeMode.FOLLOW_SYSTEM, store.load().themeMode)
    }

    @Test
    fun `resolveIsDarkTheme covers all three ThemeModes across light and dark system states`() {
        assertFalse(resolveIsDarkTheme(ThemeMode.FOLLOW_SYSTEM, systemNightModeActive = false))
        assertTrue(resolveIsDarkTheme(ThemeMode.FOLLOW_SYSTEM, systemNightModeActive = true))

        assertFalse(resolveIsDarkTheme(ThemeMode.LIGHT, systemNightModeActive = false))
        assertFalse(resolveIsDarkTheme(ThemeMode.LIGHT, systemNightModeActive = true))

        assertTrue(resolveIsDarkTheme(ThemeMode.DARK, systemNightModeActive = false))
        assertTrue(resolveIsDarkTheme(ThemeMode.DARK, systemNightModeActive = true))
    }

    @Test
    fun `isSystemDarkMode detects UI_MODE_NIGHT_YES bitmask accurately`() {
        assertTrue(isSystemDarkMode(Configuration.UI_MODE_NIGHT_YES or Configuration.UI_MODE_TYPE_NORMAL))
        assertFalse(isSystemDarkMode(Configuration.UI_MODE_NIGHT_NO or Configuration.UI_MODE_TYPE_NORMAL))
        assertFalse(isSystemDarkMode(Configuration.UI_MODE_NIGHT_UNDEFINED))
        assertFalse(isSystemDarkMode(null as Configuration?))
    }

    @Test
    fun `overlay html defines light and dark CSS variables applyTheme and zero banned copy`() {
        val candidates = listOf(
            File("src/main/assets/overlay/index.html"),
            File("app/src/main/assets/overlay/index.html")
        )
        val htmlFile = candidates.firstOrNull { it.exists() }
            ?: throw AssertionError("Cannot locate assets/overlay/index.html")
        val content = htmlFile.readText(Charsets.UTF_8)

        assertTrue(content.contains(":root[data-theme=\"dark\"]"))
        assertTrue(content.contains(":root[data-theme=\"light\"]"))
        assertTrue(content.contains("--hud-capsule-bg"))
        assertTrue(content.contains("--hud-card-bg"))
        assertTrue(content.contains("--hud-bubble-assistant-bg"))
        assertTrue(content.contains("--hud-input-bg"))
        assertTrue(content.contains("window.applyTheme = function(isDark)"))
        assertTrue(content.contains("setAttribute('data-theme', theme)"))

        val forbidden = listOf(
            "\u7701\u94b1",
            "\u7701\u5fc3",
            "\u96f6\u8d26\u5355",
            "\u6781\u901f\u7701\u94b1",
            "\u81ea\u52a8\u7cbe\u7075",
            "spoken" + "Feedback",
            "\u6d4b\u8bd5\u91c7\u56fe"
        )
        val textsToCheck = mutableListOf(content, ConfigHelpHints.THEME_MODE.title, ConfigHelpHints.THEME_MODE.summary)
        ThemeMode.entries.forEach { mode ->
            textsToCheck += mode.displayName
            textsToCheck += mode.description
        }
        textsToCheck.forEach { text ->
            forbidden.forEach { term ->
                assertFalse("Must not contain '$term' in: $text", text.contains(term, ignoreCase = true))
            }
        }
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = linkedMapOf<String, Any?>()

        override fun getAll(): MutableMap<String, *> = data.toMutableMap()
        override fun getString(key: String, defValue: String?): String? = data[key] as? String ?: defValue
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String): Boolean = data.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = linkedMapOf<String, Any?>()
            private var clearAll = false

            override fun putString(key: String, value: String?) = apply { pending[key] = value }
            override fun putStringSet(key: String, values: MutableSet<String>?) = apply { pending[key] = values }
            override fun putInt(key: String, value: Int) = apply { pending[key] = value }
            override fun putLong(key: String, value: Long) = apply { pending[key] = value }
            override fun putFloat(key: String, value: Float) = apply { pending[key] = value }
            override fun putBoolean(key: String, value: Boolean) = apply { pending[key] = value }
            override fun remove(key: String) = apply { pending[key] = null }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun apply() {
                if (clearAll) data.clear()
                for ((k, v) in pending) {
                    if (v == null) data.remove(k) else data[k] = v
                }
            }
        }
    }
}
