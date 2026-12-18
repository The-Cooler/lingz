package com.gameagent.assistant.service.agent

import com.gameagent.assistant.core.config.AppConfig
import com.gameagent.assistant.core.config.AppConfigValidator
import com.gameagent.assistant.core.config.AsrProvider
import com.gameagent.assistant.core.config.ModelEndpointConfig
import com.gameagent.assistant.core.network.OpenAiCompatibleClient
import com.gameagent.assistant.core.utg.UtgStore
import com.gameagent.assistant.core.vision.CanonicalFrameTransform
import com.gameagent.assistant.core.vision.FrameFingerprint
import com.gameagent.assistant.core.vision.FrameUploadThrottleGate
import com.gameagent.assistant.service.accessibility.A11ySnapshot
import com.gameagent.assistant.service.accessibility.CompactUiElement
import com.gameagent.assistant.service.accessibility.GestureDispatchBackend
import com.gameagent.assistant.service.accessibility.GestureDispatchRequest
import com.gameagent.assistant.service.accessibility.HumanizedGestureExecutor
import com.gameagent.assistant.service.accessibility.JitterConfig
import com.gameagent.assistant.service.accessibility.NormalizedBox
import com.gameagent.assistant.service.accessibility.PerceptionMode
import com.gameagent.assistant.service.accessibility.ViewportRect
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class SkydiveMultiTurnDialogueAndReplyTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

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
    fun multiTurnSubmitIntent_preservesTextHistoryPrunesOldImagesAndSupportsReplyAnnotationLifecycle() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            // Turn 1: User asks where daily reward is -> model returns REPLY with box (NO tap, sets Canvas highlight)
            val replyWithBox = """{"thought":"信封图标是邮箱","action":"reply","reply":"每日奖励在右上角信封内，已为您标出。","box":[820,40,940,140],"confidence":0.95}"""
                .replace("\"", "\\\"")
            // Turn 2: Follow-up on same screen -> model sees Turn 1 text & reply, executes TAP, clears highlight
            val followUpTap = """{"thought":"点击刚才标出的邮箱","action":"tap","reply":"好的，正在为您打开邮箱。","box":[820,40,940,140],"confidence":0.97}"""
                .replace("\"", "\\\"")
            val followUpDone = """{"thought":"已打开邮箱","action":"done","confidence":0.99}"""
                .replace("\"", "\\\"")

            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"choices":[{"message":{"content":"$replyWithBox"}}]}"""))
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"choices":[{"message":{"content":"$followUpTap"}}]}"""))
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"choices":[{"message":{"content":"$followUpDone"}}]}"""))

            val dispatchedGestures = CopyOnWriteArrayList<GestureDispatchRequest>()
            val executor = HumanizedGestureExecutor(
                backend = GestureDispatchBackend { req, _, _ ->
                    dispatchedGestures += req
                    true
                },
                jitter = JitterConfig(maxOffsetPx = 0f, minTapDurationMs = 5L, maxTapDurationMs = 5L)
            )

            val utgRoot = tempFolder.newFolder("utg")
            val utgStore = UtgStore(utgRoot)
            val currentPkg = AtomicReference("com.example.game")
            val frameIndex = AtomicInteger(0)

            val replies = CopyOnWriteArrayList<String>()
            val highlights = CopyOnWriteArrayList<Pair<NormalizedBox, String>>()
            val clearHighlightCount = AtomicInteger(0)
            var turn1Done = CompletableDeferred<Unit>()
            var turn2Done = CompletableDeferred<Unit>()

            val cfg = AppConfigValidator.validate(
                AppConfig(
                    mainModel = ModelEndpointConfig(
                        baseUrl = server.url("/v1").toString().trimEnd('/'),
                        apiKey = "sk-test",
                        model = "gpt-4o",
                        supportsVision = true
                    ),
                    asrProvider = AsrProvider.SHERPA_ONNX
                )
            )

            val orchestrator = AgentOrchestrator(
                scope = scope,
                openAiClient = client,
                demonstrationRecorder = DemonstrationRecorder(tempFolder.newFolder("rec")),
                viewportProvider = { ViewportRect(0, 0, 1000, 2000) },
                gestureExecutorProvider = { executor },
                configProvider = { cfg },
                onStatusUpdate = { status ->
                    if (status == "已回答并标出屏幕目标") turn1Done.complete(Unit)
                    if (status.startsWith("已完成")) turn2Done.complete(Unit)
                },
                onShowBoxes = {},
                onNeedHumanAnnotation = {},
                onNeedTakeOver = {},
                onError = { err -> throw AssertionError("Unexpected error: ${err.message}", err) },
                captureA11ySnapshot = { _, _ ->
                    A11ySnapshot(
                        packageName = currentPkg.get(),
                        activityName = "MainActivity",
                        elements = listOf(CompactUiElement(0, text = "邮箱", clickable = true, bounds = listOf(820, 40, 940, 140))),
                        perceptionMode = PerceptionMode.HYBRID_A11Y_AND_VISION,
                        degraded = false,
                        windowCount = 1
                    )
                },
                frameUploadThrottleGate = FrameUploadThrottleGate(),
                postActionDelayMs = 0L,
                foregroundPackageProvider = { currentPkg.get() to "MainActivity" },
                utgStore = utgStore,
                frameSampler = {
                    val idx = frameIndex.incrementAndGet()
                    val argb = if (idx % 2 == 0) 0xFF123456.toInt() else 0xFF654321.toInt()
                    val pixels = IntArray(32 * 32) { argb }
                    SampledOrchestratorFrame(
                        width = 1000,
                        height = 2000,
                        transform = CanonicalFrameTransform(1000, 2000, 720, 1440),
                        fingerprint = FrameFingerprint.fromArgbPixels(pixels, 32, 32),
                        encodeBase64Jpeg = { "FRAME_BASE64_TOKEN_$idx" }
                    )
                },
                onAssistantReply = { replies += it },
                onShowAnnotationHighlight = { box, label -> highlights += box to label },
                onClearAnnotationHighlight = { clearHighlightCount.incrementAndGet() }
            )

            // Execute Turn 1 (Chat + Annotate)
            orchestrator.submitIntent("每日奖励在哪里领？")
            withTimeout(4000L) { turn1Done.await() }

            assertEquals("REPLY must never inject any screen tap or swipe", 0, dispatchedGestures.size)
            assertFalse("REPLY must not record UTG edges", File(utgRoot, "com.example.game/utg.json").exists())
            assertEquals(listOf("每日奖励在右上角信封内，已为您标出。"), replies.toList())
            assertEquals(1, highlights.size)
            assertEquals(NormalizedBox(820, 40, 940, 140, "信封图标是邮箱"), highlights.single().first)

            val clearsBeforeTurn2 = clearHighlightCount.get()

            // Execute Turn 2 (Follow-up Act): must clear old highlight AND preserve Turn 1 text context AND keep only 1 latest image
            orchestrator.submitIntent("帮我点开它")
            withTimeout(4000L) { turn2Done.await() }

            assertTrue("New submitIntent must clear previous screen annotation", clearHighlightCount.get() > clearsBeforeTurn2)
            assertEquals(1, dispatchedGestures.size)
            assertEquals(
                listOf("每日奖励在右上角信封内，已为您标出。", "好的，正在为您打开邮箱。"),
                replies.toList()
            )

            server.takeRequest() // req 1
            val req2Body = server.takeRequest().body.readUtf8()
            val req3Body = server.takeRequest().body.readUtf8()

            // Verify Turn 2 preserves Turn 1 user question and assistant reply in text history
            assertTrue("Turn 2 must retain Turn 1 user text", req2Body.contains("每日奖励在哪里领？"))
            assertTrue("Turn 2 must retain Turn 1 assistant reply", req2Body.contains("每日奖励在右上角信封内，已为您标出。"))
            // Verify single-image sliding window: strictly 1 image_url (FRAME_BASE64_TOKEN_2) and zero FRAME_BASE64_TOKEN_1
            assertFalse("Turn 2 must prune FRAME_BASE64_TOKEN_1", req2Body.contains("FRAME_BASE64_TOKEN_1"))
            assertTrue("Turn 2 must carry FRAME_BASE64_TOKEN_2", req2Body.contains("FRAME_BASE64_TOKEN_2"))
            assertEquals(1, countImageUrlParts(req2Body))

            assertFalse("Turn 3 must prune FRAME_BASE64_TOKEN_1", req3Body.contains("FRAME_BASE64_TOKEN_1"))
            assertFalse("Turn 3 must prune FRAME_BASE64_TOKEN_2", req3Body.contains("FRAME_BASE64_TOKEN_2"))
            assertTrue("Turn 3 must carry FRAME_BASE64_TOKEN_3", req3Body.contains("FRAME_BASE64_TOKEN_3"))
            assertEquals(1, countImageUrlParts(req3Body))

            // Verify foreground app switch clears active annotation highlight
            val replyAgain = """{"thought":"按钮在这里","action":"reply","reply":"点这里进入活动","box":[100,200,300,400],"confidence":0.95}"""
                .replace("\"", "\\\"")
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"choices":[{"message":{"content":"$replyAgain"}}]}"""))
            turn1Done = CompletableDeferred()
            orchestrator.submitIntent("活动入口在哪？")
            withTimeout(4000L) { turn1Done.await() }
            val clearsBeforePkgSwitch = clearHighlightCount.get()
            orchestrator.onForegroundPackageChanged("com.other.app")
            assertEquals("Package switch must clear annotation highlight", clearsBeforePkgSwitch + 1, clearHighlightCount.get())

            // Verify explicit clearConversation() wipes text history for next session
            orchestrator.clearConversation()
            val postClearDone = """{"thought":"干净会话","action":"done","confidence":0.99}""".replace("\"", "\\\"")
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"choices":[{"message":{"content":"$postClearDone"}}]}"""))
            turn2Done = CompletableDeferred()
            orchestrator.submitIntent("全新开始")
            withTimeout(4000L) { turn2Done.await() }
            server.takeRequest() // replyAgain
            val postClearReq = server.takeRequest().body.readUtf8()
            assertFalse(
                "clearConversation() must clear prior dialogue text history",
                postClearReq.contains("每日奖励在哪里领？")
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun overlayHtml_compliesWithSkydiveHudAndBrandCopyRedlines() {
        val candidates = listOf(
            File("src/main/assets/overlay/index.html"),
            File("app/src/main/assets/overlay/index.html")
        )
        val htmlFile = candidates.firstOrNull { it.exists() }
            ?: throw AssertionError("Cannot locate assets/overlay/index.html")
        val content = htmlFile.readText(Charsets.UTF_8)

        val forbiddenTerms = listOf(
            "\u7701\u94b1",
            "\u7701\u5fc3",
            "\u96f6\u8d26\u5355",
            "\u6781\u901f\u7701\u94b1",
            "\u81ea\u52a8\u7cbe\u7075",
            "spoken" + "Feedback",
            "\u6d4b\u8bd5\u91c7\u56fe",
            "getUserMedia",
            "UTG",
            "dHash",
            "BFS",
            "OrtSession",
            "JSON Schema"
        )
        forbiddenTerms.forEach { term ->
            assertFalse("Overlay HTML must not contain '$term'", content.contains(term, ignoreCase = true))
        }
        assertTrue(content.contains("toolsDrawer"))
        assertTrue(content.contains("chatStream"))
        assertTrue(content.contains("annotationBanner"))
        assertTrue(content.contains("clearAnnotationHighlight"))
        assertTrue(content.contains("clearConversation"))
    }

    private fun countImageUrlParts(rawRequestBody: String): Int {
        val root = json.parseToJsonElement(rawRequestBody).jsonObject
        val messages = root["messages"]!!.jsonArray
        return messages.sumOf { msg ->
            msg.jsonObject["content"]!!.jsonArray.count { part ->
                part.jsonObject["type"]?.jsonPrimitive?.content == "image_url"
            }
        }
    }
}
