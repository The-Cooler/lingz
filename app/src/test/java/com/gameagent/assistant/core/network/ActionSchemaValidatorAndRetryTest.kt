package com.gameagent.assistant.core.network

import com.gameagent.assistant.core.config.AppConfig
import com.gameagent.assistant.core.config.AsrProvider
import com.gameagent.assistant.core.config.ModelEndpointConfig
import com.gameagent.assistant.core.config.ValidatedConfig
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ActionSchemaValidatorAndRetryTest {

    private lateinit var server: MockWebServer
    private lateinit var client: OpenAiCompatibleClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = OpenAiCompatibleClient()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun validator_supportsAllNineActionsAndAppendNote() {
        val cases = listOf(
            """{"thought":"点确定","action":"tap","box":[100,200,300,400],"confidence":0.95,"appendNote":"体力剩余80"}""" to VlmActionType.TAP,
            """{"thought":"上滑","action":"swipe","box":[500,800,520,820],"endBox":[500,200,520,220],"confidence":0.9}""" to VlmActionType.SWIPE,
            """{"thought":"返回","action":"back","confidence":0.99}""" to VlmActionType.BACK,
            """{"thought":"等待加载","action":"wait","waitMs":1200,"confidence":0.9}""" to VlmActionType.WAIT,
            """{"thought":"完成","action":"done","confidence":1.0}""" to VlmActionType.DONE,
            """{"thought":"看不清","action":"need_manual_pin","confidence":0.2}""" to VlmActionType.NEED_MANUAL_PIN,
            """{"thought":"验证码","action":"take_over","confidence":0.99}""" to VlmActionType.TAKE_OVER,
            """{"thought":"读攻略","action":"read_playbook","docIds":["daily_mail","boss_tip"],"confidence":0.9}""" to VlmActionType.READ_PLAYBOOK,
            """{"thought":"用快捷","action":"call_shortcut","shortcutId":"enter_stage","shortcutArgs":{"stage":"3"},"confidence":0.92}""" to VlmActionType.CALL_SHORTCUT,
            """{"thought":"回答位置","action":"reply","reply":"邮箱图标在右上角，已标出。","box":[820,40,940,150],"confidence":0.96}""" to VlmActionType.REPLY,
            """{"thought":"纯文字回答","action":"reply","reply":"当前页面有 3 个任务可领取。","box":null,"confidence":0.93}""" to VlmActionType.REPLY
        )
        cases.forEach { (raw, expectedType) ->
            val decoded = ActionSchemaValidator.validateAndDecodeDecision(raw)
            assertEquals(expectedType, decoded.actionType())
        }

        val tapWithNote = ActionSchemaValidator.validateAndDecodeDecision(cases.first().first)
        assertEquals("体力剩余80", tapWithNote.appendNote)

        val replyWithBox = ActionSchemaValidator.validateAndDecodeDecision(cases[9].first)
        assertEquals("邮箱图标在右上角，已标出。", replyWithBox.reply)
        assertEquals(GroundingBox(820, 40, 940, 150), replyWithBox.targetBoxOrNull())

        val replyTextOnly = ActionSchemaValidator.validateAndDecodeDecision(cases[10].first)
        assertEquals("当前页面有 3 个任务可领取。", replyTextOnly.reply)
        assertEquals(null, replyTextOnly.targetBoxOrNull())

        val tapWithFeedback = ActionSchemaValidator.validateAndDecodeDecision(
            """{"thought":"点开始","action":"tap","reply":"正在为您进入副本","box":[100,200,300,400],"confidence":0.94}"""
        )
        assertEquals(VlmActionType.TAP, tapWithFeedback.actionType())
        assertEquals("正在为您进入副本", tapWithFeedback.reply)
    }

    @Test
    fun validator_rejectsMalformedJsonUnknownActionOutOfBoundsAndMissingRequiredFields() {
        val invalidPayloads = listOf(
            "好的，我帮你点击右上角",
            """{"action":"tap","box":[10,20,30,40]""",
            """{"action":"fly","box":[10,20,30,40]}""",
            """{"action":"tap","box":null,"confidence":0.9}""",
            """{"action":"tap","box":[100,200,1050,900],"confidence":0.9}""",
            """{"action":"tap","box":[500,200,400,300],"confidence":0.9}""",
            """{"action":"tap","box":[100.5,200,300,400],"confidence":0.9}""",
            """{"action":"swipe","box":[100,200,300,400],"endBox":null,"confidence":0.9}""",
            """{"action":"read_playbook","docIds":[],"confidence":0.9}""",
            """{"action":"read_playbook","docIds":["a","b","c"],"confidence":0.9}""",
            """{"action":"call_shortcut","shortcutId":"  ","confidence":0.9}""",
            """{"action":"back","confidence":1.2}""",
            """{"action":"reply","confidence":0.95}""",
            """{"action":"reply","reply":"  ","confidence":0.95}""",
            """{"action":"reply","reply":"在这里","box":[900,40,1050,150],"confidence":0.95}""",
            """{"action":"reply","reply":"在这里","box":[500,200,400,300],"confidence":0.95}"""
        )

        invalidPayloads.forEach { payload ->
            val err = assertThrows(ActionSchemaValidationException::class.java) {
                ActionSchemaValidator.validateAndDecodeDecision(payload)
            }
            assertTrue("Expected non-empty fieldErrors for: $payload", err.fieldErrors.isNotEmpty())
        }
    }

    @Test
    fun client_retriesWithPreciseFieldErrorAndSucceedsOnSecondAttempt() = runTest {
        // Attempt 1: out-of-bounds box [1050]
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"choices":[{"message":{"content":"{\"thought\":\"点击关闭\",\"action\":\"tap\",\"box\":[900,50,1050,120],\"confidence\":0.9}"}}]}"""
            )
        )
        // Attempt 2: fixed normalized box [900, 50, 980, 120]
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"choices":[{"message":{"content":"{\"thought\":\"点击关闭\",\"action\":\"tap\",\"box\":[900,50,980,120],\"confidence\":0.91,\"appendNote\":\"已关闭弹窗\"}"}}]}"""
            )
        )

        val cfg = testConfig()
        val decision = client.decideNextAction(cfg, "BASE64_IMG", "关闭弹窗")

        assertEquals(VlmActionType.TAP, decision.actionType())
        assertEquals(GroundingBox(900, 50, 980, 120), decision.targetBoxOrNull())
        assertEquals("已关闭弹窗", decision.appendNote)
        assertEquals(2, server.requestCount)

        server.takeRequest()
        val retryBody = server.takeRequest().body.readUtf8()
        assertTrue("Retry prompt must carry exact field error", retryBody.contains("1050") || retryBody.contains("box[2]"))
        assertTrue("Retry request must retain screenshot", retryBody.contains("BASE64_IMG"))
    }

    @Test
    fun client_retriesAtMostTwiceThenFailsLoudAfterThreeInvalidResponses() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"choices":[{"message":{"content":"不是JSON"}}]}"""
            )
        )
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"choices":[{"message":{"content":"{\"action\":\"swipe\",\"box\":[10,10,20,20]}"}}]}"""
            )
        )
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"choices":[{"message":{"content":"{\"action\":\"tap\",\"box\":[10,10,1200,200]}"}}]}"""
            )
        )

        val cfg = testConfig()
        var thrown: ActionSchemaValidationException? = null
        try {
            client.decideNextAction(cfg, "BASE64_IMG", "点确定")
        } catch (e: ActionSchemaValidationException) {
            thrown = e
        }

        assertNotNull(thrown)
        assertEquals("Must try initial + 2 retries = 3 requests max", 3, server.requestCount)
        assertTrue(thrown!!.message!!.contains("3 次"))
    }

    private fun testConfig(): ValidatedConfig {
        val base = server.url("/v1").toString().trimEnd('/')
        val ep = ModelEndpointConfig(base, "sk-test", "gpt-4o", supportsVision = true)
        return ValidatedConfig(
            mainModel = ep,
            effectiveGroundingModel = ep,
            asrProvider = AsrProvider.SHERPA_ONNX,
            dashscopeWsEndpoint = AppConfig.DEFAULT_DASHSCOPE_WS_ENDPOINT,
            dashscopeApiKey = "",
            dashscopeModel = AppConfig.DEFAULT_DASHSCOPE_MODEL,
            enableAec = false,
            sherpaDownloadUrl = ""
        )
    }
}
