package com.gameagent.assistant.core.shortcut

import com.gameagent.assistant.core.config.AppConfig
import com.gameagent.assistant.core.config.AppConfigValidator
import com.gameagent.assistant.core.config.AsrProvider
import com.gameagent.assistant.core.config.ModelEndpointConfig
import com.gameagent.assistant.core.memory.AppMemoryManager
import com.gameagent.assistant.core.memory.AppMemoryStore
import com.gameagent.assistant.core.memory.AppMemoryUpsertRequest
import com.gameagent.assistant.core.memory.PlaybookUpsertItem
import com.gameagent.assistant.core.network.OpenAiCompatibleClient
import com.gameagent.assistant.core.network.VlmActionDecision
import com.gameagent.assistant.core.network.VlmActionType
import com.gameagent.assistant.core.utg.PixelBuffer
import com.gameagent.assistant.core.utg.UtgEdge
import com.gameagent.assistant.core.utg.UtgFingerprintEngine
import com.gameagent.assistant.core.utg.UtgGraph
import com.gameagent.assistant.core.utg.UtgNavigator
import com.gameagent.assistant.core.utg.UtgNode
import com.gameagent.assistant.core.utg.UtgRenderMode
import com.gameagent.assistant.core.utg.UtgSelector
import com.gameagent.assistant.core.utg.UtgStore
import com.gameagent.assistant.core.vision.CanonicalFrameTransform
import com.gameagent.assistant.core.vision.FrameFingerprint
import com.gameagent.assistant.core.vision.FrameUploadThrottleGate
import com.gameagent.assistant.service.accessibility.A11ySnapshot
import com.gameagent.assistant.service.accessibility.CompactUiElement
import com.gameagent.assistant.service.accessibility.GestureDispatchBackend
import com.gameagent.assistant.service.accessibility.HumanizedGestureExecutor
import com.gameagent.assistant.service.accessibility.JitterConfig
import com.gameagent.assistant.service.accessibility.PerceptionMode
import com.gameagent.assistant.service.accessibility.ViewportRect
import com.gameagent.assistant.service.agent.AgentOrchestrator
import com.gameagent.assistant.service.agent.DemonstrationRecorder
import com.gameagent.assistant.service.agent.SampledOrchestratorFrame
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class ShortcutOrchestratorIntegrationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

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
    fun `vlm contract accepts call_shortcut and rejects missing shortcutId`() {
        assertEquals(VlmActionType.CALL_SHORTCUT, VlmActionType.fromWireOrThrow("call_shortcut"))
        val ok = VlmActionDecision(
            thought = "直接调用快捷动作",
            action = "call_shortcut",
            shortcutId = "enter_daily_stage",
            shortcutArgs = mapOf("stage_name" to "3")
        )
        assertEquals("enter_daily_stage", ok.shortcutId)
        assertEquals(mapOf("stage_name" to "3"), ok.resolvedShortcutArgs())

        var threw = false
        try {
            VlmActionDecision(action = "call_shortcut", shortcutId = " ")
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue(threw)
    }

    @Test
    fun `orchestrator injects shortcut summary, runs call_shortcut, falls back to L2 on mismatch, and evolves after 2 runs`() = runBlocking {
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
        val root = tempFolder.newFolder("orch_shortcut_root")
        val memStore = AppMemoryStore(root)
        val utgStore = UtgStore(root)
        val scStore = ShortcutStore(root)
        val pkg = "com.example.orchsc"

        memStore.upsert(
            pkg,
            AppMemoryUpsertRequest(
                appDisplayName = "测试应用",
                addOrUpdateTips = listOf("确认弹窗请点确定按钮"),
                playbookUpserts = listOf(
                    PlaybookUpsertItem("daily_guide", "日常攻略", "进日常选关卡", content = "进入后若遇确认框点确定")
                )
            )
        )

        val snapHome = a11ySnap(pkg, "Home", CompactUiElement(0, text = "日常", viewId = "btn_daily", clickable = true, bounds = listOf(100, 100, 300, 200)))
        val snapDaily = a11ySnap(pkg, "Daily", CompactUiElement(0, text = "第3关", viewId = "btn_s3", clickable = true, bounds = listOf(200, 300, 400, 400)))
        val snapMissing = a11ySnap(pkg, "DailyChanged", CompactUiElement(0, text = "活动维护中", viewId = "btn_notice", clickable = true, bounds = listOf(200, 300, 400, 400)))
        val snapDone = a11ySnap(pkg, "Done", CompactUiElement(0, text = "已完成", bounds = listOf(100, 100, 200, 200)))

        val nHome = nodeFromA11y("n_home", snapHome, "主页")
        val nDaily = nodeFromA11y("n_daily", snapDaily, "日常列表")
        val nDone = nodeFromA11y("n_done", snapDone, "完成")

        utgStore.saveGraph(
            pkg,
            UtgGraph(
                packageName = pkg,
                nodes = listOf(nHome, nDaily, nDone),
                edges = listOf(UtgEdge("n_home", "n_daily", "tap", UtgSelector(listOf(0.2f, 0.15f), viewId = "btn_daily")))
            )
        )

        val sc = ShortcutDefinition(
            id = "enter_daily_stage",
            name = "进入日常关卡",
            intentKeywords = listOf("日常", "关卡"),
            entryNodeIds = listOf("n_home"),
            arguments = listOf("stage_name"),
            steps = listOf(
                ShortcutStep(1, "n_home", "tap", ShortcutSelector(resId = "btn_daily", text = "日常"), expectedNextNodeId = "n_daily"),
                ShortcutStep(2, "n_daily", "tap", ShortcutSelector(text = "{{stage_name}}"), argumentsMap = mapOf("stage" to "stage_name"), expectedNextNodeId = "n_done")
            )
        )
        assertTrue(scStore.upsertShortcut(pkg, sc).saved)

        // Turn 1: VLM calls call_shortcut -> Step 1 succeeds (Home -> DailyChanged), Step 2 mismatches because "第3关" missing!
        // Turn 2: VLM receives L2FallbackContext + executes tap -> Done
        val resp1 = """{"thought":"一步调用快捷动作","action":"call_shortcut","shortcutId":"enter_daily_stage","shortcutArgs":{"stage_name":"第3关"},"confidence":0.95}""".replace("\"", "\\\"")
        val resp2 = """{"thought":"降级后点击公告继续","action":"tap","box":[200,300,400,400],"confidence":0.95}""".replace("\"", "\\\"")
        val resp3 = """{"thought":"已完成","action":"done","confidence":0.99}""".replace("\"", "\\\"")
        val resp4Summary = """{"overviewUpdate":null,"tips":[],"playbooks":[]}""".replace("\"", "\\\"")
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"choices":[{"message":{"content":"$resp1"}}]}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"choices":[{"message":{"content":"$resp2"}}]}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"choices":[{"message":{"content":"$resp3"}}]}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"choices":[{"message":{"content":"$resp4Summary"}}]}"""))

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val tapCount = AtomicInteger(0)
            val executor = HumanizedGestureExecutor(
                backend = GestureDispatchBackend { _, _, _ ->
                    tapCount.incrementAndGet()
                    true
                },
                jitter = JitterConfig(maxOffsetPx = 0f, minTapDurationMs = 2L, maxTapDurationMs = 2L)
            )
            val appMemMgr = AppMemoryManager(memStore, client, { cfg }, shortcutStore = scStore)
            val evolver = ShortcutEvolver(scStore, client, { cfg })
            val engine = TieredExecutionEngine(scStore, utgStore, UtgNavigator(utgStore), memStore)

            val doneLatch = CompletableDeferred<Unit>()
            val statusUpdates = CopyOnWriteArrayList<String>()
            val frameStep = AtomicInteger(0)
            val orchestrator = AgentOrchestrator(
                scope = scope,
                openAiClient = client,
                demonstrationRecorder = DemonstrationRecorder(tempFolder.newFolder("rec_orch")),
                viewportProvider = { ViewportRect(0, 0, 1000, 2000) },
                gestureExecutorProvider = { executor },
                configProvider = { cfg },
                onStatusUpdate = { s ->
                    statusUpdates += s
                    if (s.startsWith("已完成")) doneLatch.complete(Unit)
                },
                onShowBoxes = {},
                onNeedHumanAnnotation = {},
                onNeedTakeOver = {},
                onError = {},
                captureA11ySnapshot = { _, _ ->
                    when (frameStep.get()) {
                        1 -> snapHome
                        2 -> snapMissing // after shortcut step 1, screen has no "第3关"!
                        3 -> snapMissing // turn 2 VLM frame
                        4 -> snapDone // after turn 2 tap
                        else -> snapDone
                    }
                },
                frameUploadThrottleGate = FrameUploadThrottleGate(),
                postActionDelayMs = 0L,
                appMemoryManager = appMemMgr,
                foregroundPackageProvider = { pkg to "Home" },
                utgStore = utgStore,
                shortcutStore = scStore,
                shortcutEvolver = evolver,
                tieredExecutionEngine = engine,
                frameSampler = {
                    val idx = frameStep.incrementAndGet()
                    val buf = makeBuffer(64, 64, seed = idx)
                    SampledOrchestratorFrame(
                        width = 1000,
                        height = 2000,
                        transform = CanonicalFrameTransform(1000, 2000, 720, 1440),
                        fingerprint = FrameFingerprint.fromArgbPixels(buf.argbPixels, 64, 64),
                        encodeBase64Jpeg = { "IMG_$idx" },
                        pixelBuffer = buf
                    )
                }
            )

            orchestrator.submitIntent("进入日常第3关")
            withTimeout(5000L) { doneLatch.await() }
            val part1Deadline = System.currentTimeMillis() + 3000L
            while (server.requestCount < 4 && System.currentTimeMillis() < part1Deadline) {
                delay(20L)
            }
            assertEquals(4, server.requestCount)

            // Verify Turn 1 prompt injected shortcut summary & Turn 2 prompt injected L2 fallback context
            val req1 = server.takeRequest().body.readUtf8()
            assertTrue("Step 1 must inject enter_daily_stage shortcut summary", req1.contains("enter_daily_stage"))

            val req2 = server.takeRequest().body.readUtf8()
            assertTrue("Step 2 must inject L2 fallback block", req2.contains("L2 记忆增强降级上下文"))
            assertTrue("Step 2 must inject tips.md", req2.contains("确认弹窗请点确定按钮"))
            assertTrue("Step 2 must inject playbook hint", req2.contains("daily_guide"))

            // Shortcut failed on step 2 -> failCount incremented, step 2 NOT executed (only step 1 + VLM recovery tap = 2 taps)
            assertEquals(1, scStore.getShortcut(pkg, "enter_daily_stage")!!.failCount)
            assertEquals(2, tapCount.get())

            // Verify user-facing status updates never leak internal technical jargon
            val bannedTerms = listOf("L1", "L2", "L3", "UTG", "patchDhash", "hamming", "dHash", "enter_daily_stage")
            assertTrue("Expected fallback status message in statusUpdates", statusUpdates.any { it.contains("快捷动作未匹配当前界面") })
            for (status in statusUpdates) {
                for (term in bannedTerms) {
                    assertFalse(
                        "User-facing status update must not expose '$term': $status",
                        status.contains(term, ignoreCase = true)
                    )
                }
            }

            // Unknown page L3 writeback + 2nd run evolution
            val l3Pkg = "com.example.l3evolve"
            val l3Snap1 = a11ySnap(l3Pkg, "Start", CompactUiElement(0, text = "打开", viewId = "v_open", clickable = true, bounds = listOf(100, 100, 300, 200)))
            val l3Snap2 = a11ySnap(l3Pkg, "End", CompactUiElement(0, text = "完成页", clickable = true, bounds = listOf(100, 100, 300, 200)))

            val tapOpen = """{"thought":"点打开","action":"tap","box":[100,100,300,200],"confidence":0.95}""".replace("\"", "\\\"")
            val doneL3 = """{"thought":"完成","action":"done","confidence":0.99}""".replace("\"", "\\\"")
            val distilled = """{"shouldCreate":true,"reason":"可复用","shortcut":{"id":"open_l3","name":"打开页面","intentKeywords":["打开"],"precondition":"在起点","entryNodeIds":[],"arguments":[],"steps":[{"sourceStepOrder":1,"actionType":"tap","argumentsMap":{},"waitMs":400}]}}""".replace("\"", "\\\"")

            // Run 1 (unknown page -> L3 writes utg.json, occurrence=1 -> no distill)
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"choices":[{"message":{"content":"$tapOpen"}}]}"""))
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"choices":[{"message":{"content":"$doneL3"}}]}"""))
            // Run 2 (occurrence=2 -> triggers 1 pure-text distill)
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"choices":[{"message":{"content":"$tapOpen"}}]}"""))
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"choices":[{"message":{"content":"$doneL3"}}]}"""))
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"choices":[{"message":{"content":"$distilled"}}]}"""))

            // Drain the 3rd (done) and 4th (memory summary) requests from Part 1
            server.takeRequest()
            server.takeRequest()

            repeat(2) { runIdx ->
                val l3Latch = CompletableDeferred<Unit>()
                val l3A11yCalls = AtomicInteger(0)
                val l3Step = AtomicInteger(0)
                val l3Orch = AgentOrchestrator(
                    scope = scope,
                    openAiClient = client,
                    demonstrationRecorder = DemonstrationRecorder(tempFolder.newFolder("rec_l3_$runIdx")),
                    viewportProvider = { ViewportRect(0, 0, 1000, 2000) },
                    gestureExecutorProvider = { executor },
                    configProvider = { cfg },
                    onStatusUpdate = { s -> if (s.startsWith("已完成")) l3Latch.complete(Unit) },
                    onShowBoxes = {},
                    onNeedHumanAnnotation = {},
                    onNeedTakeOver = {},
                    onError = {},
                    captureA11ySnapshot = { _, _ -> if (l3A11yCalls.incrementAndGet() == 1) l3Snap1 else l3Snap2 },
                    frameUploadThrottleGate = FrameUploadThrottleGate(),
                    postActionDelayMs = 0L,
                    foregroundPackageProvider = { l3Pkg to "Start" },
                    utgStore = utgStore,
                    shortcutStore = scStore,
                    shortcutEvolver = evolver,
                    tieredExecutionEngine = engine,
                    frameSampler = {
                        val idx = l3Step.incrementAndGet()
                        val buf = makeBuffer(64, 64, seed = idx + runIdx * 10)
                        SampledOrchestratorFrame(
                            width = 1000,
                            height = 2000,
                            transform = CanonicalFrameTransform(1000, 2000, 720, 1440),
                            fingerprint = FrameFingerprint.fromArgbPixels(buf.argbPixels, 64, 64),
                            encodeBase64Jpeg = { "L3_$idx" },
                            pixelBuffer = buf
                        )
                    }
                )
                l3Orch.submitIntent("打开目标页")
                withTimeout(5000L) { l3Latch.await() }
                val expectedTotalReqs = if (runIdx == 0) 6 else 9
                val waitDeadline = System.currentTimeMillis() + 3000L
                while (server.requestCount < expectedTotalReqs && System.currentTimeMillis() < waitDeadline) {
                    delay(20L)
                }
            }

            assertEquals(9, server.requestCount)
            // Verify the 9th request (shortcut distillation) is pure text with 0 images
            repeat(4) { server.takeRequest() }
            val distillReqBody = server.takeRequest().body.readUtf8()
            val distillMsgs = Json { ignoreUnknownKeys = true }
                .parseToJsonElement(distillReqBody).jsonObject["messages"]!!.jsonArray
            val distillImageCount = distillMsgs.sumOf { msg ->
                msg.jsonObject["content"]!!.jsonArray.count { part ->
                    part.jsonObject["type"]?.jsonPrimitive?.content == "image_url"
                }
            }
            assertEquals("Shortcut distillation must send 0 image_url parts", 0, distillImageCount)
            assertFalse("Shortcut distillation must NOT carry base64 image data", distillReqBody.contains("L3_"))
            assertFalse(utgStore.loadGraph(l3Pkg).edges.isEmpty())
            val saveDeadline = System.currentTimeMillis() + 2000L
            while (scStore.getShortcut(l3Pkg, "open_l3") == null && System.currentTimeMillis() < saveDeadline) {
                delay(20L)
            }
            assertNotNull("2nd successful trajectory must evolve shortcut into shortcuts.json", scStore.getShortcut(l3Pkg, "open_l3"))
            assertTrue(File(root, "$l3Pkg/shortcuts.json").isFile)
        } finally {
            scope.cancel()
        }
    }

    private fun a11ySnap(pkg: String, act: String, vararg elements: CompactUiElement) = A11ySnapshot(
        packageName = pkg,
        activityName = "$pkg.$act",
        perceptionMode = PerceptionMode.HYBRID_A11Y_AND_VISION,
        degraded = false,
        windowCount = 1,
        elements = elements.toList()
    )

    private fun nodeFromA11y(id: String, snap: A11ySnapshot, summary: String): UtgNode {
        val fp = UtgFingerprintEngine.fromA11ySnapshot(snap)
        return UtgNode(
            nodeId = id,
            structureId = fp.structureId,
            stateId = fp.stateId,
            renderMode = UtgRenderMode.A11Y_TREE,
            activity = fp.activity,
            summary = summary
        )
    }

    private fun makeBuffer(w: Int, h: Int, seed: Int): PixelBuffer {
        val pixels = IntArray(w * h) { i ->
            val v = (i * 13 + seed * 37) and 0xFF
            (0xFF shl 24) or (v shl 16) or (((v + 40) and 0xFF) shl 8) or ((255 - v) and 0xFF)
        }
        return PixelBuffer(w, h, pixels)
    }
}
