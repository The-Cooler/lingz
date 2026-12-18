package com.gameagent.assistant.core.diagnostics

import com.gameagent.assistant.core.config.AppConfig
import com.gameagent.assistant.core.config.ModelEndpointConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticsLogCollectorTest {

    @Test
    fun maskSecret_preservesThreePrefixAndThreeSuffixForLongKeysAndMasksShortKeysCompletely() {
        assertEquals("***", DiagnosticsLogCollector.maskSecret(""))
        assertEquals("***", DiagnosticsLogCollector.maskSecret("short"))
        assertEquals("***", DiagnosticsLogCollector.maskSecret("123456789"))
        assertEquals("123***890", DiagnosticsLogCollector.maskSecret("1234567890"))
        assertEquals("sk-***xyz", DiagnosticsLogCollector.maskSecret("sk-secret-value-xyz"))
    }

    @Test
    fun buildSanitizedReport_redactsAllFourConfiguredKeysAndInlineTokensWithZeroPlaintextLeak() {
        val mainKey = "sk-" + "main-prod-1234567890abcdef"
        val visionKey = "vision_" + "secret_key_abcdef987654"
        val dashKey = "ds-" + "key-998877665544"
        val whisperKey = "short9" // < 10 chars -> full "***"

        val config = AppConfig(
            mainModel = ModelEndpointConfig(
                baseUrl = "https://api.example.com/v1",
                apiKey = mainKey,
                model = "gpt-4o",
                supportsVision = true
            ),
            groundingModel = ModelEndpointConfig(
                baseUrl = "https://vision.example.com/v1",
                apiKey = visionKey,
                model = "qwen2.5-vl-72b",
                supportsVision = true
            ),
            dashscopeApiKey = dashKey,
            whisperApiKey = whisperKey
        )

        val secrets = DiagnosticsLogCollector.collectKnownSecrets(config)
        val collector = DiagnosticsLogCollector(maxCapacity = 200)
        collector.error(
            module = "Network",
            message = "请求失败 Authorization: Bearer $mainKey; header apiKey=\"$visionKey\"; ${"sk-"}inlineSecretToken999; dash=$dashKey; wh=$whisperKey; fallback=Bearer ${"unknown_bearer"}_token_999",
            knownSecrets = secrets
        )
        collector.warn(
            module = "Auth",
            message = """{"api_key":"${"secret_raw"}_token_123456","access_token":"${"tok_"}abc123456"}"""
        )

        val report = collector.buildSanitizedReport(
            appVersion = "2.0.0 (20)",
            sdkInt = 35,
            deviceModel = "Xiaomi 14",
            permissionsSummary = "无障碍=已开启, 通知=已开启",
            config = config
        )

        // Zero plaintext API keys anywhere in the report
        assertFalse(report.contains(mainKey))
        assertFalse(report.contains(visionKey))
        assertFalse(report.contains(dashKey))
        assertFalse(report.contains(whisperKey))
        assertFalse(report.contains("${"sk-"}inlineSecretToken999"))
        assertFalse(report.contains("${"unknown_bearer"}_token_999"))
        assertFalse(report.contains("${"secret_raw"}_token_123456"))
        assertFalse(report.contains("${"tok_"}abc123456"))

        // Masked representations and structural info are preserved
        assertTrue(report.contains("sk-***def"))
        assertTrue(report.contains("vis***654"))
        assertTrue(report.contains("ds-***544"))
        assertTrue(report.contains("Whisper语音密钥: ***"))
        assertTrue(report.contains("Bearer ***"))
        assertTrue(report.contains("sk-***"))
    }

    @Test
    fun ringBuffer_capsAtTwoHundredEntries() {
        val collector = DiagnosticsLogCollector(maxCapacity = 200)
        for (i in 1..250) {
            collector.info("Loop", "event #$i")
        }
        val entries = collector.snapshotEntries()
        assertEquals(200, entries.size)
        assertEquals("event #51", entries.first().message)
        assertEquals("event #250", entries.last().message)
    }
}
