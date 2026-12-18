package com.gameagent.assistant.ui

import com.gameagent.assistant.core.config.AppConfig
import com.gameagent.assistant.core.config.AsrProvider
import com.gameagent.assistant.core.config.MainModelPresets
import com.gameagent.assistant.core.config.ModelEndpointConfig
import com.gameagent.assistant.core.config.VoiceMode
import com.gameagent.assistant.core.diagnostics.DiagnosticsLogCollector
import com.gameagent.assistant.core.network.CompactProtocolIncompatibleException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigHelpHintsTest {

    @Test
    fun allHelpHints_haveUniqueKeysAndConcisePlainLanguageDescriptions() {
        val keys = ConfigHelpHints.ALL.map { it.key }
        assertEquals("Help hint keys must be unique", keys.size, keys.toSet().size)
        assertTrue("Expected at least 25 config help hints", ConfigHelpHints.ALL.size >= 25)

        ConfigHelpHints.ALL.forEach { hint ->
            assertTrue("Title must not be blank: ${hint.key}", hint.title.isNotBlank())
            assertTrue("Summary must not be blank: ${hint.key}", hint.summary.isNotBlank())
            assertTrue(
                "Summary for ${hint.key} should stay concise (<= 65 chars), actual=${hint.summary.length}",
                hint.summary.length <= 65
            )
        }
    }

    @Test
    fun mainPresetResolution_neverDoubleHighlightsAndClearsOllamaKey() {
        assertNull(resolveSelectedMainPresetId("", explicitCustomSelected = false))
        assertEquals("custom", resolveSelectedMainPresetId("", explicitCustomSelected = true))
        assertEquals("zhipu", resolveSelectedMainPresetId("https://open.bigmodel.cn/api/paas/v4/", false))
        assertEquals("custom", resolveSelectedMainPresetId("https://my-proxy.example.com/v1", false))

        val ollamaPreset = MainModelPresets.ALL.first { it.id == "ollama" }
        val deepseekPreset = MainModelPresets.ALL.first { it.id == "deepseek" }
        val ollamaKey = applyMainPresetApiKey(ollamaPreset, "")
        assertEquals("ollama", ollamaKey)
        assertEquals("", applyMainPresetApiKey(deepseekPreset, ollamaKey))
        assertEquals("sk-real-key", applyMainPresetApiKey(deepseekPreset, "sk-real-key"))
    }

    @Test
    fun userFacingHintsAndSummaries_useSeriousEngineeringTerminologyWithoutColloquialismsOrJargon() {
        val bannedColloquial = listOf(
            "\u7701\u94b1",
            "\u7701\u5fc3",
            "\u96f6\u8d26\u5355",
            "\u6781\u901f\u7701\u94b1"
        )
        val bannedJargon = listOf(
            "UTG", "dHash", "BFS", "OrtSession", "A11yReadGate",
            "EncryptedSharedPreferences", "Working Notes", "Zip Slip",
            "JSON Schema", "hitCount", "failCount", "\u81ea\u52a8\u7cbe\u7075", "已加载模型数量"
        )

        val textsToCheck = mutableListOf<Pair<String, String>>()
        ConfigHelpHints.ALL.forEach { hint ->
            textsToCheck += "hint.title(${hint.key})" to hint.title
            textsToCheck += "hint.summary(${hint.key})" to hint.summary
        }

        textsToCheck += "compactProtocolException" to CompactProtocolIncompatibleException.DEFAULT_USER_MESSAGE
        textsToCheck += "compactSummaryOn" to buildCompactProtocolSummary(true)
        textsToCheck += "compactSummaryOff" to buildCompactProtocolSummary(false)
        textsToCheck += "visionSummaryEnabled" to buildVisionModelModeSummary(visionModelEnabled = true, mainSupportsVision = false)
        textsToCheck += "visionSummaryUnified" to buildVisionModelModeSummary(visionModelEnabled = false, mainSupportsVision = true)
        textsToCheck += "visionSummaryBlocked" to buildVisionModelModeSummary(visionModelEnabled = false, mainSupportsVision = false)

        val cfgMainOnly = AppConfig(
            mainModel = ModelEndpointConfig("https://api.openai.com/v1", "sk-1", "gpt-4o", supportsVision = true),
            visionModelEnabled = false,
            compactActionProtocolEnabled = true
        )
        val cfgLanVision = AppConfig(
            mainModel = ModelEndpointConfig("https://api.deepseek.com/v1", "sk-1", "deepseek-chat", supportsVision = false),
            visionModelEnabled = true,
            groundingModel = ModelEndpointConfig("http://192.168.1.100:8000/v1", "", "UI-TARS-7B", supportsVision = true),
            compactActionProtocolEnabled = true,
            voiceMode = VoiceMode.PUSH_TO_TALK,
            asrProvider = AsrProvider.SHERPA_ONNX
        )
        textsToCheck += "workbenchAiMainOnly" to buildWorkbenchAiSummary(cfgMainOnly)
        textsToCheck += "workbenchAiLanVision" to buildWorkbenchAiSummary(cfgLanVision)
        textsToCheck += "workbenchVoice" to buildWorkbenchVoiceSummary(cfgLanVision)
        textsToCheck += "diagnosticsReport" to DiagnosticsLogCollector().buildSanitizedReport(
            appVersion = "1.0.0",
            sdkInt = 35,
            deviceModel = "TestDevice",
            permissionsSummary = "无障碍=已开启",
            config = cfgLanVision
        )

        textsToCheck.forEach { (label, text) ->
            assertTrue("$label must not be blank", text.isNotBlank())
            bannedColloquial.forEach { term ->
                assertFalse("$label must not contain colloquial '$term': $text", text.contains(term))
            }
            bannedJargon.forEach { jargon ->
                assertFalse("$label must not expose jargon '$jargon': $text", text.contains(jargon, ignoreCase = true))
            }
        }

        assertTrue(buildWorkbenchAiSummary(cfgMainOnly).contains("主模型统一处理"))
        assertTrue(buildWorkbenchAiSummary(cfgMainOnly).contains("紧凑输出协议"))
        assertTrue(buildWorkbenchAiSummary(cfgLanVision).contains("本地/局域网服务"))
        assertTrue(buildCompactProtocolSummary(true).contains("紧凑输出协议"))
    }
}
