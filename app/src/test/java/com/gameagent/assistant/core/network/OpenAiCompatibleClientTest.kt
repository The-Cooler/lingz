package com.gameagent.assistant.core.network

import com.gameagent.assistant.core.config.AppConfig
import com.gameagent.assistant.core.config.AsrProvider
import com.gameagent.assistant.core.config.ModelEndpointConfig
import com.gameagent.assistant.core.config.ValidatedConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import java.io.ByteArrayInputStream
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class OpenAiCompatibleClientTest {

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
    fun decideNextAction_routesExclusivelyByVisionModelEnabledSwitch() = runTest {
        val visionBody = """
            {
              "choices": [{
                "message": {
                  "role": "assistant",
                  "content": "```json\n{\"thought\":\"点击开始挑战\",\"action\":\"tap\",\"box\":[720,810,910,920],\"endBox\":null,\"waitMs\":500,\"confidence\":0.98}\n```"
                }
              }]
            }
        """.trimIndent()
        val mainHotPatchBody = """
            {
              "choices": [{
                "message": {
                  "role": "assistant",
                  "content": "{\"patch_summary\":\"调整阈值\",\"patch_ops\":{}}"
                }
              }]
            }
        """.trimIndent()

        server.enqueue(MockResponse().setResponseCode(200).setBody(visionBody))
        server.enqueue(MockResponse().setResponseCode(200).setBody(mainHotPatchBody))

        val base = server.url("/v1").toString().trimEnd('/')
        val visionEp = ModelEndpointConfig(base, "k-vision", "ui-tars-7b", supportsVision = true)
        val cfg = ValidatedConfig(
            mainModel = ModelEndpointConfig(base, "k-main", "deepseek-chat", supportsVision = false),
            effectiveGroundingModel = visionEp,
            visionModelEnabled = true,
            visionModel = visionEp,
            asrProvider = AsrProvider.DASHSCOPE_FUNASR,
            dashscopeWsEndpoint = AppConfig.DEFAULT_DASHSCOPE_WS_ENDPOINT,
            dashscopeApiKey = "ds-key",
            dashscopeModel = AppConfig.DEFAULT_DASHSCOPE_MODEL,
            enableAec = true,
            sherpaDownloadUrl = ""
        )

        val decision = client.decideNextAction(cfg, "ZmFrZUJhc2U2NA==", "开始挑战")
        assertEquals("tap", decision.action)
        assertEquals(VlmActionType.TAP, decision.actionType())
        assertEquals(GroundingBox(720, 810, 910, 920), decision.targetBoxOrNull())
        assertEquals(0.98f, decision.confidence, 1e-4f)

        val hotPatch = client.proposeHotPatch(cfg, "ZmFrZUJhc2U2NA==", "{}", "调低阈值", "n1")
        assertTrue(hotPatch.contains("patch_summary"))

        val req1 = server.takeRequest()
        val req2 = server.takeRequest()
        assertEquals("Bearer k-vision", req1.getHeader("Authorization"))
        assertEquals("Bearer k-main", req2.getHeader("Authorization"))
    }

    @Test
    fun decideNextAction_failsLoudOnHttpError() = runTest {
        server.enqueue(MockResponse().setResponseCode(401).setBody("{\"error\":\"invalid_api_key\"}"))
        val base = server.url("/v1").toString().trimEnd('/')
        val endpoint = ModelEndpointConfig(base, "bad-key", "gpt-4o")
        val cfg = ValidatedConfig(
            mainModel = endpoint,
            effectiveGroundingModel = endpoint,
            asrProvider = AsrProvider.SHERPA_ONNX,
            dashscopeWsEndpoint = AppConfig.DEFAULT_DASHSCOPE_WS_ENDPOINT,
            dashscopeApiKey = "",
            dashscopeModel = AppConfig.DEFAULT_DASHSCOPE_MODEL,
            enableAec = false,
            sherpaDownloadUrl = ""
        )

        var thrown: OpenAiApiException? = null
        try {
            client.decideNextAction(cfg, "ZmFrZUJhc2U2NA==", "点确定")
        } catch (e: OpenAiApiException) {
            thrown = e
        }
        assertEquals(401, thrown?.statusCode)
    }

    @Test
    fun vlmContract_supportsTakeOverAndRejectsOutOfBoundsOrUnknownAction() = runTest {
        assertEquals(VlmActionType.TAKE_OVER, VlmActionType.fromWireOrThrow("take_over"))
        assertEquals(VlmActionType.NEED_MANUAL_PIN, VlmActionType.fromWireOrThrow("need_manual_pin"))
        assertEquals(VlmActionType.SWIPE, VlmActionType.fromWireOrThrow("swipe"))

        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"choices":[{"message":{"content":"{\"thought\":\"遇到登录验证码\",\"action\":\"take_over\",\"box\":null,\"endBox\":null,\"waitMs\":0,\"confidence\":0.99}"}}]}"""
            )
        )
        val base = server.url("/v1").toString().trimEnd('/')
        val endpoint = ModelEndpointConfig(base, "k-main", "gpt-4o")
        val cfg = ValidatedConfig(
            mainModel = endpoint,
            effectiveGroundingModel = endpoint,
            asrProvider = AsrProvider.SHERPA_ONNX,
            dashscopeWsEndpoint = AppConfig.DEFAULT_DASHSCOPE_WS_ENDPOINT,
            dashscopeApiKey = "",
            dashscopeModel = AppConfig.DEFAULT_DASHSCOPE_MODEL,
            enableAec = false,
            sherpaDownloadUrl = ""
        )
        val takeOverDecision = client.decideNextAction(cfg, "ZmFrZUJhc2U2NA==", "继续任务")
        assertEquals(VlmActionType.TAKE_OVER, takeOverDecision.actionType())

        // Out-of-bounds pixel coordinates (e.g. 1280 > 1000) must retry up to 2 times and fail loud
        repeat(3) {
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"choices":[{"message":{"content":"{\"thought\":\"越界\",\"action\":\"tap\",\"box\":[100,200,1280,900],\"confidence\":0.9}"}}]}"""
                )
            )
        }
        var outOfBoundsErr: IllegalStateException? = null
        try {
            client.decideNextAction(cfg, "ZmFrZUJhc2U2NA==", "点按钮")
        } catch (e: IllegalStateException) {
            outOfBoundsErr = e
        }
        assertTrue(outOfBoundsErr != null)
    }

    @Test
    fun groundingBox_rejectsOutOfBoundsCoordinates() {
        assertThrows(IllegalArgumentException::class.java) {
            GroundingBox(-1, 0, 100, 100)
        }
        assertThrows(IllegalArgumentException::class.java) {
            GroundingBox(500, 100, 400, 200)
        }
    }

    @Test
    fun solidRed16x16PngBytes_decodesAsValidPureRed16x16PngInPureJvm() {
        val bytes = OpenAiCompatibleClient.buildSolidRed16x16PngBytes()
        val img = ImageIO.read(ByteArrayInputStream(bytes))
        assertEquals(16, img.width)
        assertEquals(16, img.height)
        for (y in 0 until 16) {
            for (x in 0 until 16) {
                val rgb = img.getRGB(x, y) and 0x00FFFFFF
                assertEquals(0xFF0000, rgb)
            }
        }
    }

    @Test
    fun testConnection_twoStepProbeDetectsVisionRecognition4xxRejectionAndSilentImageDrop() = runTest {
        val base = server.url("/v1").toString().trimEnd('/')

        // 1. Text OK + 16x16 PNG recognized as red -> supportsVision = true
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"choices":[{"message":{"role":"assistant","content":"OK"}}]}""")
        )
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"choices":[{"message":{"role":"assistant","content":"红色"}}]}""")
        )
        val okRes = client.testConnection(ModelEndpointConfig(base, "sk-ok", "gpt-4o"))
        assertTrue(okRes.success)
        assertEquals(true, okRes.supportsVision)
        assertTrue(okRes.latencyMs >= 0L)
        assertEquals(200, okRes.httpCode)
        assertTrue(okRes.message.contains("已确认支持图像输入"))

        val textReq = server.takeRequest()
        val visionReq = server.takeRequest()
        assertEquals("/v1/chat/completions", textReq.path)
        assertEquals("Bearer sk-ok", textReq.getHeader("Authorization"))
        val visionBody = visionReq.body.readUtf8()
        assertTrue(visionBody.contains("data:image/png;base64,${OpenAiCompatibleClient.RED_16X16_PNG_BASE64}"))
        assertTrue(visionBody.contains("\"max_tokens\":16"))

        // 2. Text OK + 4xx rejecting multimodal image_url -> success = true, supportsVision = false
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"choices":[{"message":{"role":"assistant","content":"OK"}}]}""")
        )
        server.enqueue(
            MockResponse().setResponseCode(400)
                .setBody("""{"error":{"message":"image_url is not supported by this model"}}""")
        )
        val rejectImgRes = client.testConnection(ModelEndpointConfig(base, "sk-ok", "deepseek-chat"))
        assertTrue(rejectImgRes.success)
        assertEquals(false, rejectImgRes.supportsVision)
        assertTrue(rejectImgRes.message.contains("文本连通正常"))
        assertTrue(rejectImgRes.message.contains("不支持图像输入"))
        server.takeRequest()
        server.takeRequest()

        // 3a. Text OK + 200 OK but model says cannot see image (gateway stripped image_url) -> supportsVision = false
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"choices":[{"message":{"role":"assistant","content":"OK"}}]}""")
        )
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"choices":[{"message":{"role":"assistant","content":"我没有看到图片，请提供图片后再试。"}}]}""")
        )
        val strippedRes = client.testConnection(ModelEndpointConfig(base, "sk-ok", "proxy-model"))
        assertTrue(strippedRes.success)
        assertEquals(false, strippedRes.supportsVision)
        assertTrue(strippedRes.message.contains("疑似网关未透传图像"))
        server.takeRequest()
        server.takeRequest()

        // 3b. Text OK + 200 OK with false-positive substring "rendered" or wrong color -> supportsVision = false
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"choices":[{"message":{"role":"assistant","content":"OK"}}]}""")
        )
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"choices":[{"message":{"role":"assistant","content":"No image was rendered."}}]}""")
        )
        val falsePositiveGuardRes = client.testConnection(ModelEndpointConfig(base, "sk-ok", "proxy-model"))
        assertTrue(falsePositiveGuardRes.success)
        assertEquals(false, falsePositiveGuardRes.supportsVision)
        server.takeRequest()
        server.takeRequest()
    }

    @Test
    fun testConnection_privateEndpointAllowsBlankKeyOmitsAuthHeaderAndGivesTroubleshootingOnFailure() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"choices":[{"message":{"role":"assistant","content":"OK"}}]}""")
        )
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"choices":[{"message":{"role":"assistant","content":"Red"}}]}""")
        )
        val localBase = "http://127.0.0.1:${server.port}/v1"
        val res = client.testConnection(ModelEndpointConfig(localBase, "", "qwen2.5vl:7b"))
        assertTrue(res.success)
        assertEquals(true, res.supportsVision)

        val r1 = server.takeRequest()
        val r2 = server.takeRequest()
        assertNull("Blank API key on private HTTP must omit Authorization header", r1.getHeader("Authorization"))
        assertNull("Blank API key on private HTTP must omit Authorization header", r2.getHeader("Authorization"))

        // Offline private endpoint gives 0.0.0.0 + firewall troubleshooting
        server.shutdown()
        val offlineRes = client.testConnection(ModelEndpointConfig(localBase, "", "qwen2.5vl:7b"))
        assertFalse(offlineRes.success)
        assertTrue(offlineRes.message.contains("0.0.0.0"))
        assertTrue(offlineRes.message.contains("防火墙"))
    }

    @Test
    fun testConnection_translates401And404And429Errors() = runTest {
        val base = server.url("/v1").toString().trimEnd('/')
        val endpoint = ModelEndpointConfig(base, "sk-bad", "gpt-4o")

        server.enqueue(MockResponse().setResponseCode(401).setBody("{}"))
        val res401 = client.testConnection(endpoint)
        assertFalse(res401.success)
        assertEquals(401, res401.httpCode)
        assertTrue(res401.message.contains("密钥无效"))

        server.enqueue(MockResponse().setResponseCode(404).setBody("{}"))
        val res404 = client.testConnection(endpoint)
        assertFalse(res404.success)
        assertEquals(404, res404.httpCode)
        assertTrue(res404.message.contains("不存在"))

        server.enqueue(MockResponse().setResponseCode(429).setBody("{}"))
        val res429 = client.testConnection(endpoint)
        assertFalse(res429.success)
        assertEquals(429, res429.httpCode)
        assertTrue(res429.message.contains("余额不足") || res429.message.contains("频率受限"))
    }

    @Test
    fun testConnection_failsFastOnMissingOrInvalidEndpointParams() = runTest {
        val missingUrl = client.testConnection(ModelEndpointConfig("", "sk-1", "gpt-4o"))
        assertFalse(missingUrl.success)
        assertTrue(missingUrl.message.contains("接口地址"))

        val badScheme = client.testConnection(ModelEndpointConfig("ftp://bad.local/v1", "sk-1", "gpt-4o"))
        assertFalse(badScheme.success)
        assertTrue(badScheme.message.contains("http://"))

        val missingKey = client.testConnection(ModelEndpointConfig("https://api.example.com/v1", "", "gpt-4o"))
        assertFalse(missingKey.success)
        assertTrue(missingKey.message.contains("API Key"))

        val missingModel = client.testConnection(ModelEndpointConfig("https://api.example.com/v1", "sk-1", ""))
        assertFalse(missingModel.success)
        assertTrue(missingModel.message.contains("模型名称"))

        assertEquals(0, server.requestCount)
    }

    @Test
    fun testConnection_cancelsUnderlyingOkHttpCallImmediatelyOnCoroutineCancel() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeadersDelay(5, TimeUnit.SECONDS)
                .setBody("""{"choices":[{"message":{"role":"assistant","content":"OK"}}]}""")
        )
        val slowHttpClient = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()
        val slowClient = OpenAiCompatibleClient(slowHttpClient)
        val base = server.url("/v1").toString().trimEnd('/')
        val job = async(Dispatchers.Default) {
            slowClient.testConnection(ModelEndpointConfig(base, "sk-ok", "gpt-4o"))
        }
        val req = server.takeRequest(5, TimeUnit.SECONDS)
        assertEquals("/v1/chat/completions", req?.path)
        val startNs = System.nanoTime()
        job.cancelAndJoin()
        val cancelElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
        assertTrue(job.isCancelled)
        assertTrue("Expected immediate cancellation (<2000ms), actual=${cancelElapsedMs}ms", cancelElapsedMs < 2_000L)
        slowHttpClient.dispatcher.executorService.shutdown()
    }
}
