package com.gameagent.assistant.core.utg

import com.gameagent.assistant.core.config.AppConfig
import com.gameagent.assistant.core.config.AppConfigValidator
import com.gameagent.assistant.core.config.AsrProvider
import com.gameagent.assistant.core.config.ModelEndpointConfig
import com.gameagent.assistant.core.memory.AppMemoryStore
import com.gameagent.assistant.core.network.OpenAiCompatibleClient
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
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class UtgStoreAndNavigatorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `utgStore rejects self-loops on unchanged state and prunes zombie edges`() {
        val root = tempFolder.newFolder("utg_root")
        val store = UtgStore(root)
        val pkg = "com.example.game"

        val fpA = UtgFingerprintEngine.fromA11ySnapshot(
            sampleA11y(pkg, "MainActivity", "首页", "btn_mail")
        )
        val fpA2 = UtgFingerprintEngine.fromA11ySnapshot(
            sampleA11y(pkg, "MainActivity", "首页", "btn_mail")
        )
        val fpB = UtgFingerprintEngine.fromA11ySnapshot(
            sampleA11y(pkg, "MailActivity", "邮箱", "btn_claim")
        )
        val selector = UtgSelector(normCenter = listOf(0.8f, 0.2f), viewId = "btn_mail")

        // Same stateId -> must NEVER write self-loop edge
        val noChangeRes = store.recordTransition(pkg, fpA, "tap", selector, fpA2, timestampMs = 100L)
        assertTrue(noChangeRes.recorded)
        assertTrue(noChangeRes.noStateChange)
        assertTrue(store.loadGraph(pkg).edges.isEmpty())

        // Game canvas dHash hamming <= 3 without grid change -> must NEVER write self-loop edge
        val buf1 = makePatternBuffer(180, 320, seed = 1)
        val buf2 = makePatternBuffer(180, 320, seed = 1)
        val gameFp1 = UtgFingerprintEngine.fromPixelBuffer(buf1, pkg, "Game")
        val gameFp2 = UtgFingerprintEngine.fromPixelBuffer(buf2, pkg, "Game")
        val gameNoChange = store.recordTransition(pkg, gameFp1, "tap", selector, gameFp2, timestampMs = 200L)
        assertTrue(gameNoChange.noStateChange)
        assertTrue(store.loadGraph(pkg).edges.none { it.fromId == it.toId })

        // Valid transition A -> B creates 1 edge
        val validRes = store.recordTransition(pkg, fpA, "tap", selector, fpB, timestampMs = 300L)
        assertTrue(validRes.recorded)
        assertFalse(validRes.noStateChange)
        val graph1 = store.loadGraph(pkg)
        assertEquals(1, graph1.edges.size)
        val edge = graph1.edges.first()

        // Fail 3 times -> success=1, fail=3 => rate=0.25 < 0.3 => zombie edge pruned!
        assertFalse(store.recordEdgeFailure(pkg, edge, timestampMs = 400L)) // fail=1, rate=0.5
        assertFalse(store.recordEdgeFailure(pkg, edge, timestampMs = 500L)) // fail=2, rate=0.333
        assertTrue(store.recordEdgeFailure(pkg, edge, timestampMs = 600L))  // fail=3, rate=0.25 -> pruned!
        assertTrue("Zombie edge must be removed from utg.json", store.loadGraph(pkg).edges.isEmpty())
    }

    @Test
    fun `utgStore enforces 200 nodes and 500 edges hard quota with LRU eviction and respects blacklist`() {
        val root = tempFolder.newFolder("utg_quota")
        val store = UtgStore(root)
        val appMemoryStore = AppMemoryStore(root, onPackageCleared = { store.clearAppUtg(it) })
        val pkg = "com.example.quota"

        // Sensitive app blacklist must never read or write utg.json
        val alipayFp1 = UtgFingerprintEngine.fromA11ySnapshot(sampleA11y("com.eg.android.AlipayGphone", "Home", "首页"))
        val alipayFp2 = UtgFingerprintEngine.fromA11ySnapshot(sampleA11y("com.eg.android.AlipayGphone", "Bill", "账单"))
        val sensitiveRes = store.recordTransition(
            "com.eg.android.AlipayGphone",
            alipayFp1,
            "tap",
            UtgSelector(listOf(0.5f, 0.5f)),
            alipayFp2
        )
        assertFalse(sensitiveRes.recorded)
        assertFalse(File(root, "com.eg.android.AlipayGphone/utg.json").exists())

        // Seed 205 nodes and 510 edges
        val nodes = (1..205).map { i ->
            UtgNode(
                nodeId = "n_$i",
                structureId = "s_$i",
                stateId = "st_$i",
                renderMode = UtgRenderMode.A11Y_TREE,
                lastSeenAt = i.toLong()
            )
        }
        val edges = (1..510).map { i ->
            val fromIdx = ((i - 1) % 200) + 6 // avoid first 5 nodes that will be evicted
            val toIdx = ((i) % 200) + 6
            UtgEdge(
                fromId = "n_$fromIdx",
                toId = "n_$toIdx",
                actionType = "tap",
                selector = UtgSelector(listOf(0.1f, (i % 90 + 5) / 100f)),
                successCount = 2,
                failCount = 0,
                lastUsedAt = i.toLong()
            )
        }
        assertTrue(store.saveGraph(pkg, UtgGraph(packageName = pkg, nodes = nodes, edges = edges)))

        val loaded = store.loadGraph(pkg)
        assertEquals(UtgStore.MAX_NODES_PER_APP, loaded.nodes.size)
        assertEquals(UtgStore.MAX_EDGES_PER_APP, loaded.edges.size)
        assertFalse("Oldest LRU nodes n_1..n_5 must be evicted", loaded.nodes.any { it.nodeId == "n_1" })
        assertTrue("Most recent node n_205 must survive", loaded.nodes.any { it.nodeId == "n_205" })

        // AppMemoryStore.clearAppMemory must also remove utg.json
        assertTrue(File(root, "$pkg/utg.json").isFile)
        appMemoryStore.clearAppMemory(pkg)
        assertFalse(File(root, "$pkg/utg.json").exists())
        assertTrue(store.loadGraph(pkg).nodes.isEmpty())

        // Per-app memoryEnabled = false must block UTG read/write
        val disabledPkg = "com.example.disabled_utg"
        appMemoryStore.setMemoryEnabled(disabledPkg, enabled = false)
        val fpDisabled1 = UtgFingerprintEngine.fromA11ySnapshot(sampleA11y(disabledPkg, "A", "页A"))
        val fpDisabled2 = UtgFingerprintEngine.fromA11ySnapshot(sampleA11y(disabledPkg, "B", "页B"))
        val disabledRes = store.recordTransition(
            disabledPkg,
            fpDisabled1,
            "tap",
            UtgSelector(listOf(0.5f, 0.5f)),
            fpDisabled2
        )
        assertFalse(disabledRes.recorded)
        assertFalse(File(root, "$disabledPkg/utg.json").exists())
    }

    @Test
    fun `utgNavigator BFS finds shortest healthy path in under 1ms and aborts immediately on hop mismatch`() = runBlocking {
        val root = tempFolder.newFolder("utg_nav")
        val store = UtgStore(root)
        val navigator = UtgNavigator(store)
        val pkg = "com.example.nav"

        val nStart = nodeFromA11y("n_start", pkg, "MainActivity", "首页", "btn_1")
        val nBrokenMid = nodeFromA11y("n_broken", pkg, "BrokenActivity", "失效中转", "btn_2")
        val nMid1 = nodeFromA11y("n_mid1", pkg, "BagActivity", "背包", "btn_3")
        val nMid2 = nodeFromA11y("n_mid2", pkg, "ShopActivity", "商城", "btn_4")
        val nTarget = nodeFromA11y("n_target", pkg, "MailActivity", "邮箱", "btn_5")

        // Short 2-hop path n_start -> n_broken -> n_target has low-success edge (1 success, 2 fail -> 0.33 < 0.5)
        // Healthy 3-hop path: n_start -> n_mid1 -> n_mid2 -> n_target
        val eBroken1 = UtgEdge("n_start", "n_broken", "tap", UtgSelector(listOf(0.2f, 0.2f)), successCount = 1, failCount = 2, lastUsedAt = 10L)
        val eBroken2 = UtgEdge("n_broken", "n_target", "tap", UtgSelector(listOf(0.3f, 0.3f)), successCount = 5, failCount = 0, lastUsedAt = 10L)

        val e1 = UtgEdge("n_start", "n_mid1", "tap", UtgSelector(listOf(0.4f, 0.4f)), successCount = 5, failCount = 0, lastUsedAt = 20L)
        val e2 = UtgEdge("n_mid1", "n_mid2", "tap", UtgSelector(listOf(0.5f, 0.5f)), successCount = 5, failCount = 0, lastUsedAt = 20L)
        val e3 = UtgEdge("n_mid2", "n_target", "tap", UtgSelector(listOf(0.6f, 0.6f)), successCount = 5, failCount = 0, lastUsedAt = 20L)

        val graph = UtgGraph(
            packageName = pkg,
            nodes = listOf(nStart, nBrokenMid, nMid1, nMid2, nTarget),
            edges = listOf(eBroken1, eBroken2, e1, e2, e3)
        )
        store.saveGraph(pkg, graph)

        // Warm up JIT once, then measure BFS latency
        navigator.findShortestPath(graph, "n_start", "n_target")
        val t0 = System.nanoTime()
        val path = navigator.findShortestPath(graph, "n_start", "n_target")
        val elapsedNs = System.nanoTime() - t0
        assertNotNull(path)
        assertEquals(listOf("n_mid1", "n_mid2", "n_target"), path!!.map { it.toId })
        assertTrue("BFS must finish in < 1ms, took ${elapsedNs / 1_000_000.0}ms", elapsedNs < 1_000_000L)

        // Hop 1 reaches n_mid1, Hop 2 hits unexpected popup -> must abort immediately without running Hop 3!
        val executedHops = mutableListOf<String>()
        val popupFp = UtgFingerprintEngine.fromA11ySnapshot(
            sampleA11y(pkg, "PopupDialog", "限时礼包广告弹窗", "btn_close_ad")
        )
        val mid1Fp = UtgFingerprintEngine.fromA11ySnapshot(
            sampleA11y(pkg, "BagActivity", "背包", "btn_3")
        )

        val result = navigator.navigateAlongPath(
            packageName = pkg,
            path = path,
            executeEdge = { edge ->
                executedHops += edge.toId
                true
            },
            captureCurrentFingerprint = {
                when (executedHops.size) {
                    1 -> mid1Fp
                    else -> popupFp
                }
            }
        )

        assertTrue("Mismatch result expected, got $result", result is UtgNavigationResult.Mismatch)
        val mismatch = result as UtgNavigationResult.Mismatch
        assertEquals(1, mismatch.failedHopIndex)
        assertEquals("n_mid2", mismatch.expectedNodeId)
        assertEquals("Hop 3 must NEVER execute after hop 2 mismatch", listOf("n_mid1", "n_mid2"), executedHops)
        val updatedEdge2 = store.loadGraph(pkg).edges.first { it.fromId == "n_mid1" && it.toId == "n_mid2" }
        assertEquals(1, updatedEdge2.failCount)
    }

    @Test
    fun `orchestrator passively records utg transitions on real tap and skips sensitive apps`() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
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
            val client = OpenAiCompatibleClient()
            val utgRoot = tempFolder.newFolder("orch_utg")
            val utgStore = UtgStore(utgRoot)
            val pkg = "com.example.orchgame"

            val snapHome = sampleA11y(pkg, "MainActivity", "主城", "btn_bag")
            val snapBag = sampleA11y(pkg, "BagActivity", "背包", "btn_use")

            val esc1 = """{"thought":"点背包","action":"tap","box":[400,400,600,600],"confidence":0.95}""".replace("\"", "\\\"")
            val esc2 = """{"thought":"完成","action":"done","confidence":0.99}""".replace("\"", "\\\"")
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"choices":[{"message":{"content":"$esc1"}}]}"""))
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"choices":[{"message":{"content":"$esc2"}}]}"""))

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val doneLatch = CompletableDeferred<Unit>()
                val executor = HumanizedGestureExecutor(
                    backend = GestureDispatchBackend { _, _, _ -> true },
                    jitter = JitterConfig(maxOffsetPx = 0f, minTapDurationMs = 2L, maxTapDurationMs = 2L)
                )
                val a11yCalls = AtomicInteger(0)
                val frameIdx = AtomicInteger(0)
                val orchestrator = AgentOrchestrator(
                    scope = scope,
                    openAiClient = client,
                    demonstrationRecorder = DemonstrationRecorder(tempFolder.newFolder("rec")),
                    viewportProvider = { ViewportRect(0, 0, 1000, 2000) },
                    gestureExecutorProvider = { executor },
                    configProvider = { cfg },
                    onStatusUpdate = { s -> if (s.startsWith("已完成")) doneLatch.complete(Unit) },
                    onShowBoxes = {},
                    onNeedHumanAnnotation = {},
                    onNeedTakeOver = {},
                    onError = {},
                    captureA11ySnapshot = { _, _ ->
                        if (a11yCalls.incrementAndGet() == 1) snapHome else snapBag
                    },
                    frameUploadThrottleGate = FrameUploadThrottleGate(),
                    postActionDelayMs = 0L,
                    foregroundPackageProvider = { pkg to "MainActivity" },
                    utgStore = utgStore,
                    frameSampler = {
                        val idx = frameIdx.incrementAndGet()
                        val buf = makePatternBuffer(180, 320, seed = idx)
                        SampledOrchestratorFrame(
                            width = 1000,
                            height = 2000,
                            transform = CanonicalFrameTransform(1000, 2000, 720, 1440),
                            fingerprint = FrameFingerprint.fromArgbPixels(buf.argbPixels, 180, 320),
                            encodeBase64Jpeg = { "FAKE_JPEG_$idx" },
                            pixelBuffer = buf,
                            sampleAfterPixelBuffer = { makePatternBuffer(180, 320, seed = idx + 10) }
                        )
                    }
                )

                orchestrator.submitIntent("打开背包")
                withTimeout(5000L) { doneLatch.await() }

                val graph = utgStore.loadGraph(pkg)
                assertEquals(2, graph.nodes.size)
                assertEquals(1, graph.edges.size)
                assertEquals("tap", graph.edges.first().actionType)
                assertTrue(graph.edges.first().selector.patchDhash.length == 16)

                // Sensitive foreground app must NEVER create utg.json during Orchestrator tap
                val sensitivePkg = "com.eg.android.AlipayGphone"
                val escSens1 = """{"thought":"点支付","action":"tap","box":[400,400,600,600],"confidence":0.95}""".replace("\"", "\\\"")
                val escSens2 = """{"thought":"完成","action":"done","confidence":0.99}""".replace("\"", "\\\"")
                server.enqueue(MockResponse().setResponseCode(200).setBody("""{"choices":[{"message":{"content":"$escSens1"}}]}"""))
                server.enqueue(MockResponse().setResponseCode(200).setBody("""{"choices":[{"message":{"content":"$escSens2"}}]}"""))

                val sensLatch = CompletableDeferred<Unit>()
                val sensOrchestrator = AgentOrchestrator(
                    scope = scope,
                    openAiClient = client,
                    demonstrationRecorder = DemonstrationRecorder(tempFolder.newFolder("rec_sens")),
                    viewportProvider = { ViewportRect(0, 0, 1000, 2000) },
                    gestureExecutorProvider = { executor },
                    configProvider = { cfg },
                    onStatusUpdate = { s -> if (s.startsWith("已完成")) sensLatch.complete(Unit) },
                    onShowBoxes = {},
                    onNeedHumanAnnotation = {},
                    onNeedTakeOver = {},
                    onError = {},
                    captureA11ySnapshot = { _, _ -> sampleA11y(sensitivePkg, "PayActivity", "付款") },
                    frameUploadThrottleGate = FrameUploadThrottleGate(),
                    postActionDelayMs = 0L,
                    foregroundPackageProvider = { sensitivePkg to "PayActivity" },
                    utgStore = utgStore,
                    frameSampler = {
                        val idx = frameIdx.incrementAndGet()
                        val buf = makePatternBuffer(180, 320, seed = idx)
                        SampledOrchestratorFrame(
                            width = 1000,
                            height = 2000,
                            transform = CanonicalFrameTransform(1000, 2000, 720, 1440),
                            fingerprint = FrameFingerprint.fromArgbPixels(buf.argbPixels, 180, 320),
                            encodeBase64Jpeg = { "FAKE_JPEG_$idx" },
                            pixelBuffer = buf,
                            sampleAfterPixelBuffer = { makePatternBuffer(180, 320, seed = idx + 10) }
                        )
                    }
                )
                sensOrchestrator.submitIntent("去付款")
                withTimeout(5000L) { sensLatch.await() }
                assertFalse(File(utgRoot, "$sensitivePkg/utg.json").exists())
            } finally {
                scope.cancel()
            }
        } finally {
            server.shutdown()
        }
    }

    private fun sampleA11y(pkg: String, act: String, text: String, viewId: String = "v1"): A11ySnapshot {
        return A11ySnapshot(
            packageName = pkg,
            activityName = "$pkg.$act",
            perceptionMode = PerceptionMode.HYBRID_A11Y_AND_VISION,
            degraded = false,
            windowCount = 1,
            elements = listOf(
                CompactUiElement(
                    index = 0,
                    text = text,
                    clickable = true,
                    viewId = viewId,
                    bounds = listOf(100, 100, 300, 200),
                    className = "android.widget.Button"
                )
            )
        )
    }

    private fun nodeFromA11y(nodeId: String, pkg: String, act: String, text: String, viewId: String): UtgNode {
        val fp = UtgFingerprintEngine.fromA11ySnapshot(sampleA11y(pkg, act, text, viewId))
        return UtgNode(
            nodeId = nodeId,
            structureId = fp.structureId,
            stateId = fp.stateId,
            renderMode = UtgRenderMode.A11Y_TREE,
            activity = fp.activity
        )
    }

    private fun makePatternBuffer(w: Int, h: Int, seed: Int): PixelBuffer {
        val pixels = IntArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val r = ((x * seed + y) * 7) and 0xFF
                val g = ((y * 5 + x) * seed) and 0xFF
                val b = ((x xor y) + seed * 17) and 0xFF
                pixels[y * w + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return PixelBuffer(w, h, pixels)
    }
}
