package com.gameagent.assistant.core.network

import com.gameagent.assistant.core.config.AppConfig
import com.gameagent.assistant.core.config.AppConfigValidator
import com.gameagent.assistant.core.config.AsrProvider
import com.gameagent.assistant.core.config.ModelEndpointConfig
import com.gameagent.assistant.core.config.ValidatedConfig
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SlidingVisualContextAndRoutingTest {

    private lateinit var server: MockWebServer
    private lateinit var client: OpenAiCompatibleClient
    private val json = Json { ignoreUnknownKeys = true }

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
    fun slidingVisualContext_threeRoundsKeepExactlyOneLatestImageAndPruneOldBase64() = runTest {
        val capturedRequestBodies = mutableListOf<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                capturedRequestBodies += body
                val stepNum = capturedRequestBodies.size
                val contentJson = if (stepNum < 3) {
                    """{"thought":"第${stepNum}步点击","action":"tap","box":[100,200,300,400],"endBox":null,"waitMs":500,"confidence":0.95}"""
                } else {
                    """{"thought":"任务完成","action":"done","box":null,"endBox":null,"waitMs":0,"confidence":0.99}"""
                }
                val escaped = contentJson.replace("\"", "\\\"")
                return MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"choices":[{"message":{"role":"assistant","content":"$escaped"}}]}""")
            }
        }

        val cfg = AppConfigValidator.validate(
            AppConfig(
                mainModel = ModelEndpointConfig(
                    baseUrl = server.url("/main/v1").toString().trimEnd('/'),
                    apiKey = "k-main",
                    model = "gpt-4o",
                    supportsVision = true
                ),
                asrProvider = AsrProvider.SHERPA_ONNX
            )
        )

        val slidingContext = SlidingVisualContext(maxHistoryTurns = 6)
        val img1 = "BASE64_IMAGE_FRAME_ONE_UNIQUE_TOKEN_1111"
        val img2 = "BASE64_IMAGE_FRAME_TWO_UNIQUE_TOKEN_2222"
        val img3 = "BASE64_IMAGE_FRAME_THREE_UNIQUE_TOKEN_3333"

        client.decideNextAction(cfg, img1, "打开商城", slidingContext = slidingContext)
        slidingContext.updateLastExecutionResult("tapped_shop")
        client.decideNextAction(cfg, img2, "打开商城", slidingContext = slidingContext)
        slidingContext.updateLastExecutionResult("tapped_pack")
        client.decideNextAction(cfg, img3, "打开商城", slidingContext = slidingContext)

        assertEquals(3, capturedRequestBodies.size)
        val expectedImages = listOf(img1, img2, img3)

        capturedRequestBodies.forEachIndexed { roundIdx, rawBody ->
            val root = json.parseToJsonElement(rawBody).jsonObject
            val messages = root["messages"]!!.jsonArray

            var imageUrlPartCount = 0
            val foundImageUrls = mutableListOf<String>()
            for (msgEl in messages) {
                val contentArr = msgEl.jsonObject["content"]!!.jsonArray
                for (partEl in contentArr) {
                    val partObj = partEl.jsonObject
                    if (partObj["type"]?.jsonPrimitive?.content == "image_url") {
                        imageUrlPartCount++
                        foundImageUrls += partObj["image_url"]!!.jsonObject["url"]!!.jsonPrimitive.content
                    }
                }
            }

            // Strictly 1 image_url in every single turn!
            assertEquals("Round ${roundIdx + 1} must contain exactly 1 image_url", 1, imageUrlPartCount)
            assertTrue(foundImageUrls.single().contains(expectedImages[roundIdx]))

            // Old Base64 images must NEVER appear anywhere in later rounds
            for (prevIdx in 0 until roundIdx) {
                assertFalse(
                    "Round ${roundIdx + 1} leaked old image from round ${prevIdx + 1}",
                    rawBody.contains(expectedImages[prevIdx])
                )
            }
        }

        // Round 3 request must preserve pure-text thoughts & execution summaries from rounds 1 & 2
        assertTrue(capturedRequestBodies[2].contains("第1步点击"))
        assertTrue(capturedRequestBodies[2].contains("tapped_shop"))
        assertTrue(capturedRequestBodies[2].contains("第2步点击"))
        assertTrue(capturedRequestBodies[2].contains("tapped_pack"))
    }

    @Test
    fun singleSwitchRouting_routesToMainWhenDisabledAndExclusivelyToVisionWithoutSilentFallbackWhenEnabled() = runTest {
        val pathsCalled = mutableListOf<String>()
        var failVisionOnce = false
        val mainResponseContent = """{"thought":"主模型直接命中","action":"tap","box":[400,500,600,700],"confidence":0.92}"""
        val visionResponseContent = """{"thought":"独立视觉命中","action":"tap","box":[710,810,890,910],"confidence":0.96}"""

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                pathsCalled += path
                return when {
                    path.startsWith("/main") -> {
                        val esc = mainResponseContent.replace("\"", "\\\"")
                        MockResponse().setResponseCode(200)
                            .setBody("""{"choices":[{"message":{"content":"$esc"}}]}""")
                    }
                    path.startsWith("/vision") -> {
                        if (failVisionOnce) {
                            failVisionOnce = false
                            MockResponse().setResponseCode(500).setBody("""{"error":"vision_down"}""")
                        } else {
                            val esc = visionResponseContent.replace("\"", "\\\"")
                            MockResponse().setResponseCode(200)
                                .setBody("""{"choices":[{"message":{"content":"$esc"}}]}""")
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val mainEp = ModelEndpointConfig(server.url("/main/v1").toString().trimEnd('/'), "k-m", "gpt-4o", supportsVision = true)
        val visionEp = ModelEndpointConfig(server.url("/vision/v1").toString().trimEnd('/'), "k-v", "ui-tars-7b", supportsVision = true)

        // Case 1: visionModelEnabled = false -> ONLY mainModel called (even if groundingModel is populated)
        val cfgMainOnly = AppConfigValidator.validate(
            AppConfig(
                mainModel = mainEp,
                visionModelEnabled = false,
                groundingModel = visionEp,
                asrProvider = AsrProvider.SHERPA_ONNX
            )
        )
        val d1 = client.decideNextAction(cfgMainOnly, "IMG", "点击开始")
        assertEquals(GroundingBox(400, 500, 600, 700), d1.targetBoxOrNull())
        assertEquals(listOf("/main/v1/chat/completions"), pathsCalled)

        // Case 2: visionModelEnabled = true -> ONLY visionModel called
        pathsCalled.clear()
        val cfgVisionEnabled = AppConfigValidator.validate(
            AppConfig(
                mainModel = mainEp,
                visionModelEnabled = true,
                groundingModel = visionEp,
                asrProvider = AsrProvider.SHERPA_ONNX
            )
        )
        val d2 = client.decideNextAction(cfgVisionEnabled, "IMG", "点击开始")
        assertEquals(GroundingBox(710, 810, 890, 910), d2.targetBoxOrNull())
        assertEquals(listOf("/vision/v1/chat/completions"), pathsCalled)

        // Case 3: visionModelEnabled = true and vision endpoint fails -> Fail-Loud, NEVER silently falls back to mainModel
        pathsCalled.clear()
        failVisionOnce = true
        var visionErr: Throwable? = null
        try {
            client.decideNextAction(cfgVisionEnabled, "IMG", "点击开始")
        } catch (t: Throwable) {
            visionErr = t
        }
        assertTrue(visionErr is OpenAiApiException)
        assertEquals(listOf("/vision/v1/chat/completions"), pathsCalled)

        // Case 4: visionModelEnabled = false and mainModel.supportsVision = false -> Fail-Loud
        pathsCalled.clear()
        val badValidated = ValidatedConfig(
            mainModel = mainEp.copy(supportsVision = false),
            effectiveGroundingModel = mainEp.copy(supportsVision = false),
            visionModelEnabled = false,
            asrProvider = AsrProvider.SHERPA_ONNX,
            dashscopeWsEndpoint = AppConfig.DEFAULT_DASHSCOPE_WS_ENDPOINT,
            dashscopeApiKey = "",
            dashscopeModel = AppConfig.DEFAULT_DASHSCOPE_MODEL,
            enableAec = false,
            sherpaDownloadUrl = ""
        )
        var noVisionErr: Throwable? = null
        try {
            client.decideNextAction(badValidated, "IMG", "点击开始")
        } catch (t: Throwable) {
            noVisionErr = t
        }
        assertTrue(noVisionErr is IllegalStateException)
        assertTrue(pathsCalled.isEmpty())
    }

    @Test
    fun visionModelEnabled_routesDecideToVisionAndPlanningToMain() = runTest {
        val pathsAndModels = mutableListOf<Pair<String, String>>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                val reqObj = json.parseToJsonElement(request.body.readUtf8()).jsonObject
                val model = reqObj["model"]!!.jsonPrimitive.content
                pathsAndModels += path to model

                val reply = when {
                    path.startsWith("/vision") -> """{"thought":"视觉模型定位","action":"tap","box":[200,300,400,500],"confidence":0.93}"""
                    reqObj["messages"].toString().contains("轨迹蒸馏编译器助手") -> {
                        """{"name":"循环","timeout_ms":20000,"entry_node_id":"n1","nodes":[{"id":"n1","name":"点","source_step_index":1,"next_node_ids":[]}]}"""
                    }
                    else -> {
                        """{"recovery_action":{"thought":"关窗","action":"tap","box":[800,50,900,150],"confidence":0.9},"patch_summary":"调阈值","patch_ops":{}}"""
                    }
                }
                val esc = reply.replace("\"", "\\\"")
                return MockResponse().setResponseCode(200)
                    .setBody("""{"choices":[{"message":{"content":"$esc"}}]}""")
            }
        }

        val cfg = AppConfigValidator.validate(
            AppConfig(
                mainModel = ModelEndpointConfig(server.url("/main/v1").toString().trimEnd('/'), "k-m", "gpt-4o-planner", supportsVision = true),
                visionModelEnabled = true,
                groundingModel = ModelEndpointConfig(server.url("/vision/v1").toString().trimEnd('/'), "k-v", "autoglm-phone-9b", supportsVision = true),
                asrProvider = AsrProvider.SHERPA_ONNX
            )
        )

        val decision = client.decideNextAction(cfg, "IMG", "点击登录")
        assertEquals(GroundingBox(200, 300, 400, 500), decision.targetBoxOrNull())
        assertEquals("/vision/v1/chat/completions" to "autoglm-phone-9b", pathsAndModels.last())

        val induced = client.induceTrajectoryGraph(cfg, "[]")
        assertTrue(induced.contains("entry_node_id"))
        assertEquals("/main/v1/chat/completions" to "gpt-4o-planner", pathsAndModels.last())

        val hotPatch = client.proposeHotPatch(cfg, "IMG", "{}", "修一下", "n1")
        assertTrue(hotPatch.contains("patch_summary"))
        assertEquals("/main/v1/chat/completions" to "gpt-4o-planner", pathsAndModels.last())
    }

    @Test
    fun proposeHotPatch_omitsScreenshotWhenMainModelDoesNotSupportVision() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"choices":[{"message":{"content":"{\"recovery_action\":{\"thought\":\"文本修复\",\"action\":\"tap\",\"box\":[100,100,200,200],\"confidence\":0.9},\"patch_summary\":\"降阈值\",\"patch_ops\":{}}"}}]}"""
            )
        )

        val cfg = AppConfigValidator.validate(
            AppConfig(
                mainModel = ModelEndpointConfig(server.url("/main/v1").toString().trimEnd('/'), "k-m", "deepseek-r1", supportsVision = false),
                visionModelEnabled = true,
                groundingModel = ModelEndpointConfig(server.url("/vision/v1").toString().trimEnd('/'), "k-v", "ui-tars-7b", supportsVision = true),
                asrProvider = AsrProvider.SHERPA_ONNX
            )
        )

        val patch = client.proposeHotPatch(cfg, "SHOULD_NOT_BE_SENT_BASE64", "{}", "调低阈值", "n_btn")
        assertTrue(patch.contains("patch_summary"))

        val recorded = server.takeRequest()
        val bodyStr = recorded.body.readUtf8()
        val reqMessages = json.parseToJsonElement(bodyStr).jsonObject["messages"]!!.jsonArray
        val imagePartCount = reqMessages.sumOf { msg ->
            msg.jsonObject["content"]!!.jsonArray.count { part ->
                part.jsonObject["type"]?.jsonPrimitive?.content == "image_url"
            }
        }
        assertEquals("Text-only mainModel must not receive any image_url part", 0, imagePartCount)
        assertFalse("Text-only mainModel must not receive Base64 image", bodyStr.contains("SHOULD_NOT_BE_SENT_BASE64"))
        assertTrue(bodyStr.contains("supportsVision=false"))
    }
}
