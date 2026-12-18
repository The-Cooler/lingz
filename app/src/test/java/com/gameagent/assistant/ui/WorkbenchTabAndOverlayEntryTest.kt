package com.gameagent.assistant.ui

import android.webkit.JavascriptInterface
import com.gameagent.assistant.core.config.AppConfig
import com.gameagent.assistant.core.config.AsrProvider
import com.gameagent.assistant.core.config.ModelEndpointConfig
import com.gameagent.assistant.core.config.VoiceMode
import com.gameagent.assistant.overlay.OverlayJsBridge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class WorkbenchTabAndOverlayEntryTest {

    @Test
    fun `workbenchTab removes onSubmitTextCommand parameter and quick text command box`() {
        val workbenchMethods = Class.forName("com.gameagent.assistant.ui.WorkbenchTabKt")
            .declaredMethods
            .filter { it.name == "WorkbenchTab" }
        assertTrue("Expected compiled WorkbenchTab composable method", workbenchMethods.isNotEmpty())

        workbenchMethods.forEach { method ->
            val function1Count = method.parameterTypes.count { it == kotlin.Function1::class.java }
            assertEquals(
                "WorkbenchTab must only accept 1 Function1 callback (onQuickRunPipeline), not onSubmitTextCommand",
                1,
                function1Count
            )
        }

        val workbenchSource = locateRepoFile("src/main/java/com/gameagent/assistant/ui/WorkbenchTab.kt").readText(Charsets.UTF_8)
        val mainActivitySource = locateRepoFile("src/main/java/com/gameagent/assistant/ui/MainActivity.kt").readText(Charsets.UTF_8)

        assertFalse("WorkbenchTab.kt must not retain onSubmitTextCommand", workbenchSource.contains("onSubmitTextCommand"))
        assertFalse("WorkbenchTab.kt must not retain quickCommand state", workbenchSource.contains("quickCommand"))
        assertFalse("WorkbenchTab.kt must not retain 快捷文字指令 card", workbenchSource.contains("快捷文字指令"))
        assertFalse("WorkbenchTab.kt must not retain unused OutlinedTextField import", workbenchSource.contains("OutlinedTextField"))
        assertTrue("WorkbenchTab.kt must retain service control and quick tasks", workbenchSource.contains("快捷运行我的任务"))

        assertFalse("MainActivity.kt must not pass onSubmitTextCommand", mainActivitySource.contains("onSubmitTextCommand"))
    }

    @Test
    fun `buildWorkbenchAiSummary covers all model routing states`() {
        val blankMain = AppConfig(mainModel = ModelEndpointConfig())
        assertEquals("尚未接入主模型，请先前往「模型中心」配置", buildWorkbenchAiSummary(blankMain))

        val incompleteVision = AppConfig(
            mainModel = ModelEndpointConfig("https://api.deepseek.com/v1", "sk-1", "deepseek-chat", supportsVision = false),
            visionModelEnabled = true,
            groundingModel = ModelEndpointConfig("", "", "", supportsVision = false),
            compactActionProtocolEnabled = true
        )
        assertEquals(
            "独立视觉协同（待补全有效配置）· 规划：deepseek-chat · 紧凑输出协议",
            buildWorkbenchAiSummary(incompleteVision)
        )

        val lanVision = AppConfig(
            mainModel = ModelEndpointConfig("https://api.deepseek.com/v1", "sk-1", "deepseek-chat", supportsVision = false),
            visionModelEnabled = true,
            groundingModel = ModelEndpointConfig("http://192.168.1.20:8000/v1", "", "UI-TARS-7B", supportsVision = true),
            compactActionProtocolEnabled = false
        )
        assertEquals(
            "看屏（本地/局域网服务）：UI-TARS-7B · 规划总结：deepseek-chat",
            buildWorkbenchAiSummary(lanVision)
        )

        val publicVision = lanVision.copy(
            groundingModel = ModelEndpointConfig("https://api.openai.com/v1", "sk-v", "gpt-4o-mini", supportsVision = true),
            compactActionProtocolEnabled = true
        )
        assertEquals(
            "看屏（独立视觉协同）：gpt-4o-mini · 规划总结：deepseek-chat · 紧凑输出协议",
            buildWorkbenchAiSummary(publicVision)
        )

        val unifiedMain = AppConfig(
            mainModel = ModelEndpointConfig("https://api.openai.com/v1", "sk-1", "gpt-4o", supportsVision = true),
            visionModelEnabled = false,
            compactActionProtocolEnabled = false
        )
        assertEquals("主模型统一处理：gpt-4o", buildWorkbenchAiSummary(unifiedMain))

        val textOnlyMainWithoutVision = AppConfig(
            mainModel = ModelEndpointConfig("https://api.deepseek.com/v1", "sk-1", "deepseek-chat", supportsVision = false),
            visionModelEnabled = false,
            compactActionProtocolEnabled = true
        )
        assertEquals(
            "deepseek-chat（不支持图像输入，请开启独立视觉模型） · 紧凑输出协议",
            buildWorkbenchAiSummary(textOnlyMainWithoutVision)
        )
    }

    @Test
    fun `buildWorkbenchVoiceSummary covers all voice modes and ASR engines`() {
        assertEquals(
            "纯文字模式（不占麦克风）",
            buildWorkbenchVoiceSummary(AppConfig(voiceMode = VoiceMode.TEXT_ONLY))
        )
        assertEquals(
            "按住悬浮胶囊说话（本地离线语音）",
            buildWorkbenchVoiceSummary(
                AppConfig(voiceMode = VoiceMode.PUSH_TO_TALK, asrProvider = AsrProvider.SHERPA_ONNX)
            )
        )
        assertEquals(
            "按住悬浮胶囊说话（云端语音）",
            buildWorkbenchVoiceSummary(
                AppConfig(voiceMode = VoiceMode.PUSH_TO_TALK, asrProvider = AsrProvider.DASHSCOPE_FUNASR)
            )
        )
        assertEquals(
            "持续监听自动断句（本地离线语音）",
            buildWorkbenchVoiceSummary(
                AppConfig(voiceMode = VoiceMode.CONTINUOUS_VAD, asrProvider = AsrProvider.SHERPA_ONNX)
            )
        )
        assertEquals(
            "持续监听自动断句（云端语音）",
            buildWorkbenchVoiceSummary(
                AppConfig(voiceMode = VoiceMode.CONTINUOUS_VAD, asrProvider = AsrProvider.OPENAI_WHISPER_COMPATIBLE)
            )
        )
    }

    @Test
    fun `desktop capsule dialogue button expands skydive overlay and focuses input cleanly`() {
        var openedTextCommand = false
        val focusableTransitions = mutableListOf<Boolean>()
        val submittedCommands = mutableListOf<String>()

        val bridge = OverlayJsBridge(
            onToggleAnnotation = {},
            onToggleCollapse = {},
            onOpenTextCommand = { openedTextCommand = true },
            onToggleVoice = {},
            onStartPushToTalk = {},
            onStopPushToTalk = {},
            onToggleRecording = {},
            onSubmitCommand = { submittedCommands += it },
            onSetInputFocusable = { focusableTransitions += it },
            onConfirmPatch = {},
            onRollbackPatch = {},
            onEmergencyStop = {},
            onStopService = {}
        )

        listOf("openTextCommand", "setInputFocusable", "submitCommand").forEach { methodName ->
            val method = OverlayJsBridge::class.java.declaredMethods.firstOrNull { it.name == methodName }
            assertNotNull("OverlayJsBridge must declare $methodName", method)
            assertTrue(
                "$methodName must be annotated with @JavascriptInterface",
                method!!.isAnnotationPresent(JavascriptInterface::class.java)
            )
        }

        bridge.openTextCommand()
        bridge.setInputFocusable(true)
        bridge.submitCommand("帮我领每日奖励")
        bridge.setInputFocusable(false)

        assertTrue("openTextCommand() must trigger callback", openedTextCommand)
        assertEquals(listOf(true, false), focusableTransitions)
        assertEquals(listOf("帮我领每日奖励"), submittedCommands)

        val overlayHtml = locateRepoFile("src/main/assets/overlay/index.html").readText(Charsets.UTF_8)
        assertTrue(overlayHtml.contains("""id="capsuleQuickBtn""""))
        assertTrue(overlayHtml.contains("""onclick="handleQuickBtnClick(event)">对话</button>"""))
        assertTrue(overlayHtml.contains("AndroidBridge.openTextCommand()"))
        assertTrue(overlayHtml.contains("window.focusCommandInput = function()"))
        assertTrue(overlayHtml.contains("document.getElementById('cmdInput')"))
        assertTrue(overlayHtml.contains("""onfocus="AndroidBridge.setInputFocusable(true)""""))
        assertTrue(overlayHtml.contains("""onblur="AndroidBridge.setInputFocusable(false)""""))

        val overlayControllerSource = locateRepoFile("src/main/java/com/gameagent/assistant/overlay/OverlayController.kt")
            .readText(Charsets.UTF_8)
        assertTrue(overlayControllerSource.contains("private fun openTextCommandPanel()"))
        assertTrue(overlayControllerSource.contains("setCollapsedInternal(false)"))
        assertTrue(overlayControllerSource.contains("setWebCardFocusable(true)"))
        assertTrue(overlayControllerSource.contains("window.focusCommandInput()"))

        val serviceSource = locateRepoFile("src/main/java/com/gameagent/assistant/service/capture/AgentForegroundService.kt")
            .readText(Charsets.UTF_8)
        assertTrue(serviceSource.contains("ACTION_SUBMIT_COMMAND"))
        assertTrue(serviceSource.contains("EXTRA_COMMAND_TEXT"))
        assertTrue(serviceSource.contains("handleUserCommand(cmd)"))
    }

    private fun locateRepoFile(appRelativePath: String): File {
        val candidates = listOf(
            File(appRelativePath),
            File("app/$appRelativePath")
        )
        return candidates.firstOrNull { it.exists() }
            ?: throw AssertionError("Cannot locate $appRelativePath from ${File(".").absolutePath}")
    }
}
