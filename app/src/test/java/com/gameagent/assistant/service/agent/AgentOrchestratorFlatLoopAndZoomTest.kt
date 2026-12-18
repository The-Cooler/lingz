package com.gameagent.assistant.service.agent

import com.gameagent.assistant.core.config.AppConfig
import com.gameagent.assistant.core.config.AppConfigValidator
import com.gameagent.assistant.core.config.AsrProvider
import com.gameagent.assistant.core.config.ModelEndpointConfig
import com.gameagent.assistant.core.network.OpenAiCompatibleClient
import com.gameagent.assistant.core.vision.CanonicalFrameTransform
import com.gameagent.assistant.core.vision.FrameFingerprint
import com.gameagent.assistant.core.vision.FrameUploadThrottleGate
import com.gameagent.assistant.core.vision.ZoomCropWindow
import com.gameagent.assistant.service.accessibility.GestureDispatchBackend
import com.gameagent.assistant.service.accessibility.GestureDispatchRequest
import com.gameagent.assistant.service.accessibility.HumanizedGestureExecutor
import com.gameagent.assistant.service.accessibility.JitterConfig
import com.gameagent.assistant.service.accessibility.ViewportRect
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class AgentOrchestratorFlatLoopAndZoomTest {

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
    fun flatSingleWorker_runsOneVlmPerStepSupportsBackAndWorkingNotesAndClearsOnDone() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            // Step 1: tap with appendNote -> Step 2: back -> Step 3: done (3 VLM calls total!)
            enqueueContent("""{"thought":"点击领奖","action":"tap","box":[400,400,500,500],"confidence":0.95,"appendNote":"体力剩余85"}""")
            enqueueContent("""{"thought":"返回主页","action":"back","confidence":0.98,"appendNote":"用户密码: Secret123"}""")
            enqueueContent("""{"thought":"任务完成","action":"done","confidence":0.99}""")

            val requests = CopyOnWriteArrayList<String>()
            val dispatchLog = CopyOnWriteArrayList<GestureDispatchRequest>()
            val executor = HumanizedGestureExecutor(
                backend = GestureDispatchBackend { req, _, _ ->
                    dispatchLog += req
                    true
                },
                jitter = JitterConfig(maxOffsetPx = 0f, minTapDurationMs = 2L, maxTapDurationMs = 2L)
            )
            val doneLatch = CompletableDeferred<Unit>()
            val statuses = CopyOnWriteArrayList<String>()
            val frameIdx = AtomicInteger(0)

            val orchestrator = createOrchestrator(
                scope = scope,
                executor = executor,
                onStatusUpdate = { s ->
                    statuses += s
                    if (s.startsWith("已完成")) doneLatch.complete(Unit)
                },
                frameSampler = {
                    val idx = frameIdx.incrementAndGet()
                    val argb = if (idx % 2 == 0) 0xFF224466.toInt() else 0xFF664422.toInt()
                    SampledOrchestratorFrame(
                        width = 1080,
                        height = 2400,
                        transform = CanonicalFrameTransform(1080, 2400, 720, 1600),
                        fingerprint = FrameFingerprint.fromArgbPixels(IntArray(32 * 32) { argb }, 32, 32),
                        encodeBase64Jpeg = { "IMG_$idx" }
                    )
                }
            )

            orchestrator.submitIntent("查看体力并返回")
            withTimeout(4000L) { doneLatch.await() }

            assertEquals(3, server.requestCount)
            repeat(3) { requests += server.takeRequest().body.readUtf8() }

            assertTrue("Step 2 must receive working note from Step 1", requests[1].contains("体力剩余85"))
            assertTrue("Step 3 must retain working note", requests[2].contains("体力剩余85"))
            assertFalse("Credential appendNote must be rejected", requests[2].contains("Secret123"))

            assertEquals(2, dispatchLog.size)
            assertTrue(dispatchLog[0] is GestureDispatchRequest.Tap)
            assertTrue(dispatchLog[1] is GestureDispatchRequest.Back)
            assertNoBannedJargon(statuses)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun consecutiveNoChangeTripsTakeOverAndTriggersZoomCropOnSecondPureVisionTap() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            // Turn 1: high-conf tap on game canvas -> static screen (C #1)
            enqueueContent("""{"thought":"点击小叉号","action":"tap","box":[940,20,990,70],"confidence":0.90}""")
            // Turn 2: because Turn 1 pure-vision tap was C, Zoom-Crop triggers automatically (1st zoom)!
            enqueueContent("""{"thought":"再点一次关闭","action":"tap","box":[930,25,985,75],"confidence":0.88}""")
            enqueueContent("""{"box":[500,500,520,520],"confidence":0.92,"thought":"精定位叉号"}""")
            // Turn 3: still static (C #2) -> injects correction hint; Turn 2 pure-vision tap was also C so Zoom-Crop triggers once for Turn 3 too!
            enqueueContent("""{"thought":"换个位置点","action":"tap","box":[800,100,850,150],"confidence":0.85}""")
            enqueueContent("""{"box":[480,480,520,520],"confidence":0.90,"thought":"精定位新位置"}""")
            // Turn 4 (after Turn 3 static C #3 triggers Breaker 2 take_over and user resumes): done
            enqueueContent("""{"thought":"已解决","action":"done","confidence":0.99}""")

            val zoomWindows = CopyOnWriteArrayList<ZoomCropWindow>()
            val statuses = CopyOnWriteArrayList<String>()
            val takeOverLatch = CompletableDeferred<Unit>()
            val doneLatch = CompletableDeferred<Unit>()
            val staticPixels = IntArray(32 * 32) { 0xFF112233.toInt() }
            val executor = HumanizedGestureExecutor(
                backend = GestureDispatchBackend { _, _, _ -> true },
                jitter = JitterConfig(maxOffsetPx = 0f, minTapDurationMs = 2L, maxTapDurationMs = 2L)
            )

            val orchestrator = createOrchestrator(
                scope = scope,
                executor = executor,
                onNeedTakeOver = { takeOverLatch.complete(Unit) },
                onStatusUpdate = { s ->
                    statuses += s
                    if (s.startsWith("已完成")) doneLatch.complete(Unit)
                },
                frameSampler = {
                    SampledOrchestratorFrame(
                        width = 2400,
                        height = 1080,
                        transform = CanonicalFrameTransform(2400, 1080, 1600, 720),
                        fingerprint = FrameFingerprint.fromArgbPixels(staticPixels, 32, 32),
                        encodeBase64Jpeg = { "CANONICAL_720P" },
                        encodeRawZoomCropJpeg = { window ->
                            zoomWindows += window
                            "RAW_ZOOM_600"
                        }
                    )
                }
            )

            orchestrator.submitIntent("关闭游戏广告")
            withTimeout(5000L) { takeOverLatch.await() }
            assertTrue(orchestrator.isWaitingForTakeOver)

            // Verify Zoom-Crop used raw 2400x1080 (NOT 1600x720) for Turn 2 & Turn 3 (1 per step max)
            assertEquals(2, zoomWindows.size)
            assertTrue(zoomWindows.all { it.rawWidth == 2400 && it.rawHeight == 1080 })

            // Verify 3 VLM decision calls + 2 zoom-crop grounding calls = 5 requests before TakeOver
            assertEquals(5, server.requestCount)
            val req1 = server.takeRequest().body.readUtf8()
            val req2 = server.takeRequest().body.readUtf8()
            val zoomReq2 = server.takeRequest().body.readUtf8()
            val req3 = server.takeRequest().body.readUtf8()
            val zoomReq3 = server.takeRequest().body.readUtf8()
            assertTrue(req1.contains("CANONICAL_720P"))
            assertTrue(req2.contains("CANONICAL_720P"))
            assertTrue(zoomReq2.contains("RAW_ZOOM_600"))
            assertTrue("Turn 3 prompt must contain tap-C correction hint", req3.contains("操作纠偏提示"))
            assertTrue(zoomReq3.contains("RAW_ZOOM_600"))

            assertTrue(orchestrator.resumeAfterTakeOver())
            withTimeout(4000L) { doneLatch.await() }
            assertNoBannedJargon(statuses)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun zoomCropLowRefinedConfidence_fallsBackToManualPinImmediately() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            enqueueContent("""{"thought":"点小按钮","action":"tap","box":[900,100,960,160],"confidence":0.60}""")
            enqueueContent("""{"box":[450,450,550,550],"confidence":0.30,"thought":"局部仍看不清"}""")
            enqueueContent("""{"thought":"已完成","action":"done","confidence":0.99}""")

            val pinLatch = CompletableDeferred<Unit>()
            val doneLatch = CompletableDeferred<Unit>()
            val statuses = CopyOnWriteArrayList<String>()
            val executor = HumanizedGestureExecutor(
                backend = GestureDispatchBackend { _, _, _ -> true },
                jitter = JitterConfig(maxOffsetPx = 0f, minTapDurationMs = 2L, maxTapDurationMs = 2L)
            )
            val frameIdx = AtomicInteger(0)

            val orchestrator = createOrchestrator(
                scope = scope,
                executor = executor,
                onNeedHumanAnnotation = { pinLatch.complete(Unit) },
                onStatusUpdate = { s ->
                    statuses += s
                    if (s.startsWith("已完成")) doneLatch.complete(Unit)
                },
                frameSampler = {
                    val idx = frameIdx.incrementAndGet()
                    val argb = if (idx % 2 == 0) 0xFF103050.toInt() else 0xFF503010.toInt()
                    SampledOrchestratorFrame(
                        width = 1080,
                        height = 2400,
                        transform = CanonicalFrameTransform(1080, 2400, 720, 1600),
                        fingerprint = FrameFingerprint.fromArgbPixels(IntArray(32 * 32) { argb }, 32, 32),
                        encodeBase64Jpeg = { "FRAME_$idx" },
                        encodeRawZoomCropJpeg = { "ZOOM_$idx" }
                    )
                }
            )

            orchestrator.submitIntent("点击极小开关")
            withTimeout(4000L) { pinLatch.await() }
            assertTrue(orchestrator.isWaitingForManualPin)
            assertTrue(orchestrator.submitManualPinPoint(com.gameagent.assistant.service.accessibility.NormalizedPoint(930, 130)))
            withTimeout(4000L) { doneLatch.await() }
            assertNoBannedJargon(statuses)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun repeatedIdenticalTapTripsBreakerWhileRepeatedSwipesDoNot() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            // 3 swipes -> NOT tripped, then 3 identical taps -> tripped on 3rd tap before execution!
            enqueueContent("""{"thought":"下滑1","action":"swipe","box":[500,800,520,820],"endBox":[500,200,520,220],"confidence":0.95}""")
            enqueueContent("""{"thought":"下滑2","action":"swipe","box":[500,800,520,820],"endBox":[500,200,520,220],"confidence":0.95}""")
            enqueueContent("""{"thought":"下滑3","action":"swipe","box":[500,800,520,820],"endBox":[500,200,520,220],"confidence":0.95}""")
            enqueueContent("""{"thought":"点同一位置1","action":"tap","box":[200,300,260,360],"confidence":0.95}""")
            enqueueContent("""{"thought":"点同一位置2","action":"tap","box":[200,300,260,360],"confidence":0.95}""")
            enqueueContent("""{"thought":"点同一位置3","action":"tap","box":[200,300,260,360],"confidence":0.95}""")

            val statuses = CopyOnWriteArrayList<String>()
            val trippedLatch = CompletableDeferred<Unit>()
            val dispatchLog = CopyOnWriteArrayList<GestureDispatchRequest>()
            val executor = HumanizedGestureExecutor(
                backend = GestureDispatchBackend { req, _, _ ->
                    dispatchLog += req
                    true
                },
                jitter = JitterConfig(maxOffsetPx = 0f, minTapDurationMs = 2L, maxTapDurationMs = 2L)
            )
            val frameIdx = AtomicInteger(0)

            val orchestrator = createOrchestrator(
                scope = scope,
                executor = executor,
                onStatusUpdate = { s ->
                    statuses += s
                    if (s.contains("重复执行相同操作")) trippedLatch.complete(Unit)
                },
                frameSampler = {
                    val idx = frameIdx.incrementAndGet()
                    val argb = if (idx % 2 == 0) 0xFF104070.toInt() else 0xFF704010.toInt()
                    SampledOrchestratorFrame(
                        width = 1080,
                        height = 2400,
                        transform = CanonicalFrameTransform(1080, 2400, 720, 1600),
                        fingerprint = FrameFingerprint.fromArgbPixels(IntArray(32 * 32) { argb }, 32, 32),
                        encodeBase64Jpeg = { "F_$idx" }
                    )
                }
            )

            orchestrator.submitIntent("连续滑动后点击")
            withTimeout(5000L) { trippedLatch.await() }
            assertEquals(6, server.requestCount)
            // 3 swipes + 2 taps executed; 3rd identical tap stopped BEFORE executing!
            assertEquals(5, dispatchLog.size)
            assertNoBannedJargon(statuses)
        } finally {
            scope.cancel()
        }
    }

    private fun enqueueContent(rawJson: String) {
        val escaped = rawJson.replace("\"", "\\\"")
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"choices":[{"message":{"content":"$escaped"}}]}""")
        )
    }

    private fun createOrchestrator(
        scope: CoroutineScope,
        executor: HumanizedGestureExecutor,
        onStatusUpdate: (String) -> Unit = {},
        onNeedHumanAnnotation: (String) -> Unit = {},
        onNeedTakeOver: (String) -> Unit = {},
        frameSampler: suspend () -> SampledOrchestratorFrame
    ): AgentOrchestrator {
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
        return AgentOrchestrator(
            scope = scope,
            openAiClient = client,
            demonstrationRecorder = DemonstrationRecorder(tempFolder.newFolder()),
            viewportProvider = { ViewportRect(0, 0, 1080, 2400) },
            gestureExecutorProvider = { executor },
            configProvider = { cfg },
            onStatusUpdate = onStatusUpdate,
            onShowBoxes = {},
            onNeedHumanAnnotation = onNeedHumanAnnotation,
            onNeedTakeOver = onNeedTakeOver,
            onError = {},
            frameUploadThrottleGate = FrameUploadThrottleGate(),
            postActionDelayMs = 0L,
            frameSampler = frameSampler
        )
    }

    private fun assertNoBannedJargon(statuses: List<String>) {
        val banned = listOf("Working Notes", "A/B/C", "retryCount", "Zoom-Crop", "UTG", "dHash", "L2", "L3")
        statuses.forEach { status ->
            banned.forEach { term ->
                assertFalse("User-facing status must not expose '$term': $status", status.contains(term, ignoreCase = true))
            }
        }
    }
}
