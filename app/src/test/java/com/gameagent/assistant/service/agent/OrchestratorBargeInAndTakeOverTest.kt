package com.gameagent.assistant.service.agent

import com.gameagent.assistant.core.config.AppConfig
import com.gameagent.assistant.core.config.AppConfigValidator
import com.gameagent.assistant.core.config.AsrProvider
import com.gameagent.assistant.core.config.ModelEndpointConfig
import com.gameagent.assistant.core.config.ValidatedConfig
import com.gameagent.assistant.core.network.OpenAiCompatibleClient
import com.gameagent.assistant.core.vision.CanonicalFrameTransform
import com.gameagent.assistant.core.vision.FrameFingerprint
import com.gameagent.assistant.core.vision.FrameUploadThrottleGate
import com.gameagent.assistant.service.accessibility.GestureDispatchBackend
import com.gameagent.assistant.service.accessibility.GestureDispatchRequest
import com.gameagent.assistant.service.accessibility.HumanizedGestureExecutor
import com.gameagent.assistant.service.accessibility.JitterConfig
import com.gameagent.assistant.service.accessibility.NormalizedPoint
import com.gameagent.assistant.service.accessibility.ViewportRect
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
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
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class OrchestratorBargeInAndTakeOverTest {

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
    fun bargeIn_cancelsBlockingHttpCallAndClearsPendingGestureQueueImmediately() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            // 1. Verify Barge-in cancels in-flight blocking HTTP call immediately
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"choices":[{"message":{"content":"{\"thought\":\"太晚了\",\"action\":\"done\",\"confidence\":0.9}"}}]}""")
                    .setBodyDelay(5, TimeUnit.SECONDS)
            )

            val dispatchedGestures = CopyOnWriteArrayList<GestureDispatchRequest>()
            val executor = HumanizedGestureExecutor(
                backend = GestureDispatchBackend { req, _, _ ->
                    dispatchedGestures += req
                    true
                },
                jitter = JitterConfig(maxOffsetPx = 0f, minTapDurationMs = 10L, maxTapDurationMs = 10L)
            )

            val errors = CopyOnWriteArrayList<Throwable>()
            val statuses = CopyOnWriteArrayList<String>()
            val orchestrator = createTestOrchestrator(
                scope = scope,
                executor = executor,
                onStatusUpdate = { statuses += it },
                onError = { errors += it }
            )

            orchestrator.submitIntent("去打日常副本")
            val recordedReq = server.takeRequest(2, TimeUnit.SECONDS)
            assertTrue("Expected in-flight VLM HTTP request", recordedReq != null)

            val startCancelMs = System.currentTimeMillis()
            orchestrator.onBargeIn()
            val cancelElapsedMs = System.currentTimeMillis() - startCancelMs
            assertTrue("Barge-in took too long: ${cancelElapsedMs}ms", cancelElapsedMs < 1000L)
            assertTrue("Barge-in must not report cancellation as error: $errors", errors.isEmpty())
            assertTrue(statuses.any { it.contains("语音打断") })

            // 2. Verify Barge-in clears pending gesture continuation AND prevents queued gestures from executing
            val firstGestureInFlight = CompletableDeferred<Unit>()
            val executedIds = CopyOnWriteArrayList<Int>()
            val blockingBackend = object : GestureDispatchBackend {
                val seq = AtomicInteger(0)
                override suspend fun dispatch(
                    request: GestureDispatchRequest,
                    onRegisterCancellation: (kotlinx.coroutines.CancellableContinuation<Boolean>) -> Unit,
                    isStillValid: () -> Boolean
                ): Boolean {
                    val idx = seq.incrementAndGet()
                    executedIds += idx
                    return kotlinx.coroutines.suspendCancellableCoroutine { cont ->
                        if (!isStillValid()) {
                            cont.resumeWith(Result.success(false))
                            return@suspendCancellableCoroutine
                        }
                        onRegisterCancellation(cont)
                        firstGestureInFlight.complete(Unit)
                    }
                }
            }
            val queuedExecutor = HumanizedGestureExecutor(
                backend = blockingBackend,
                jitter = JitterConfig(maxOffsetPx = 0f, minTapDurationMs = 10L, maxTapDurationMs = 10L)
            )
            val queueOrchestrator = createTestOrchestrator(
                scope = scope,
                executor = queuedExecutor
            )

            val viewport = ViewportRect(0, 0, 1000, 2000)
            val g1 = async { queuedExecutor.tap(NormalizedPoint(100, 100), viewport, applyJitter = false) }
            firstGestureInFlight.await()
            val g2 = async { queuedExecutor.tap(NormalizedPoint(200, 200), viewport, applyJitter = false) }

            // Allow g2 to queue on dispatchMutex before Barge-in
            kotlinx.coroutines.delay(40L)
            queueOrchestrator.onBargeIn()

            assertFalse(withTimeout(1000L) { g1.await() })
            assertFalse(withTimeout(1000L) { g2.await() })
            assertEquals("Queued 2nd gesture must never dispatch after Barge-in", listOf(1), executedIds.toList())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun needManualPin_suspendsLoopExecutesPinTapRecordsSampleAndResumesToDone() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"choices":[{"message":{"content":"{\"thought\":\"找不到隐蔽入口\",\"action\":\"need_manual_pin\",\"box\":null,\"confidence\":0.2}"}}]}"""
                )
            )
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"choices":[{"message":{"content":"{\"thought\":\"已进入目标页面\",\"action\":\"done\",\"box\":null,\"confidence\":0.98}"}}]}"""
                )
            )

            val tappedCoords = CopyOnWriteArrayList<Pair<Float, Float>>()
            val executor = HumanizedGestureExecutor(
                backend = GestureDispatchBackend { req, _, _ ->
                    if (req is GestureDispatchRequest.Tap) {
                        tappedCoords += req.x to req.y
                    }
                    true
                },
                jitter = JitterConfig(maxOffsetPx = 0f, minTapDurationMs = 5L, maxTapDurationMs = 5L)
            )

            val pinPrompts = CopyOnWriteArrayList<String>()
            val statuses = CopyOnWriteArrayList<String>()
            val recordedActions = CopyOnWriteArrayList<Pair<String, NormalizedPoint?>>()
            val pinPrompted = CompletableDeferred<Unit>()
            val doneReached = CompletableDeferred<Unit>()

            val orchestrator = createTestOrchestrator(
                scope = scope,
                executor = executor,
                onNeedHumanAnnotation = { reason ->
                    pinPrompts += reason
                    pinPrompted.complete(Unit)
                },
                onStatusUpdate = { status ->
                    statuses += status
                    if (status.startsWith("已完成")) {
                        doneReached.complete(Unit)
                    }
                },
                onRecordAction = { source, _, _, _, pt ->
                    recordedActions += source to pt
                }
            )

            orchestrator.submitIntent("进入活动副本")
            withTimeout(3000L) { pinPrompted.await() }
            assertTrue(orchestrator.isWaitingForManualPin)
            assertTrue(pinPrompts.single().contains("找不到隐蔽入口"))

            // User picks (400, 600) in normalized space on viewport 1000x2000 -> (400px, 1200px)
            assertTrue(orchestrator.submitManualPinPoint(NormalizedPoint(400, 600)))

            withTimeout(3000L) { doneReached.await() }
            assertFalse(orchestrator.isWaitingForManualPin)
            assertEquals(1, tappedCoords.size)
            assertEquals(400f, tappedCoords.first().first, 1f)
            assertEquals(1200f, tappedCoords.first().second, 1f)
            assertEquals(listOf("HUMAN_ANNOTATION" to NormalizedPoint(400, 600)), recordedActions.toList())
            assertEquals(2, server.requestCount)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun takeOver_suspendsResumesOnUserConfirmAndReleasesCleanlyOnEmergencyStop() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            // Part A: TAKE_OVER -> resumeAfterTakeOver() -> continues to DONE
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"choices":[{"message":{"content":"{\"thought\":\"出现滑块验证码，请人工验证\",\"action\":\"take_over\",\"box\":null,\"confidence\":0.99}"}}]}"""
                )
            )
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"choices":[{"message":{"content":"{\"thought\":\"验证已通过，任务结束\",\"action\":\"done\",\"box\":null,\"confidence\":0.97}"}}]}"""
                )
            )

            val executor = HumanizedGestureExecutor(
                backend = GestureDispatchBackend { _, _, _ -> true },
                jitter = JitterConfig(maxOffsetPx = 0f, minTapDurationMs = 5L, maxTapDurationMs = 5L)
            )

            val takeOverReasons = CopyOnWriteArrayList<String>()
            val takeOverPrompted = CompletableDeferred<Unit>()
            val doneReached = CompletableDeferred<Unit>()

            val orchestrator = createTestOrchestrator(
                scope = scope,
                executor = executor,
                onNeedTakeOver = { reason ->
                    takeOverReasons += reason
                    takeOverPrompted.complete(Unit)
                },
                onStatusUpdate = { status ->
                    if (status.startsWith("已完成")) {
                        doneReached.complete(Unit)
                    }
                }
            )

            orchestrator.submitIntent("登录账号")
            withTimeout(3000L) { takeOverPrompted.await() }
            assertTrue(orchestrator.isWaitingForTakeOver)
            assertTrue(takeOverReasons.single().contains("滑块验证码"))

            assertTrue(orchestrator.resumeAfterTakeOver())
            withTimeout(3000L) { doneReached.await() }
            assertFalse(orchestrator.isWaitingForTakeOver)
            assertEquals(2, server.requestCount)

            // Part B: TAKE_OVER -> emergencyStop() releases CompletableDeferred cleanly without deadlock
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"choices":[{"message":{"content":"{\"thought\":\"需要支付确认\",\"action\":\"take_over\",\"box\":null,\"confidence\":0.99}"}}]}"""
                )
            )
            val secondTakeOver = CompletableDeferred<Unit>()
            val errors = CopyOnWriteArrayList<Throwable>()
            val orchestrator2 = createTestOrchestrator(
                scope = scope,
                executor = executor,
                onNeedTakeOver = { secondTakeOver.complete(Unit) },
                onError = { errors += it }
            )
            orchestrator2.submitIntent("买月卡")
            withTimeout(3000L) { secondTakeOver.await() }
            assertTrue(orchestrator2.isWaitingForTakeOver)

            orchestrator2.emergencyStop("物理音量键急停")
            assertFalse(orchestrator2.isWaitingForTakeOver)
            assertFalse(orchestrator2.resumeAfterTakeOver())
            assertTrue(errors.isEmpty())

            // Part C: Barge-in during NEED_MANUAL_PIN exits annotation mode via onCancelHumanAnnotation
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"choices":[{"message":{"content":"{\"thought\":\"等待标点\",\"action\":\"need_manual_pin\",\"box\":null,\"confidence\":0.2}"}}]}"""
                )
            )
            val thirdPin = CompletableDeferred<Unit>()
            val annotationExited = AtomicInteger(0)
            val orchestrator3 = createTestOrchestrator(
                scope = scope,
                executor = executor,
                onNeedHumanAnnotation = { thirdPin.complete(Unit) },
                onCancelHumanAnnotation = { annotationExited.incrementAndGet() }
            )
            orchestrator3.submitIntent("去商店")
            withTimeout(3000L) { thirdPin.await() }
            assertTrue(orchestrator3.isWaitingForManualPin)
            val countBeforeBargeIn = annotationExited.get()
            orchestrator3.onBargeIn()
            assertFalse(orchestrator3.isWaitingForManualPin)
            assertTrue(
                "Barge-in must invoke onCancelHumanAnnotation to exit annotation overlay",
                annotationExited.get() > countBeforeBargeIn
            )

            // Part D: Text submitIntent -> onBargeIn() during TAKE_OVER triggers onCancelTakeOver and runs new intent
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"choices":[{"message":{"content":"{\"thought\":\"需要人工登录\",\"action\":\"take_over\",\"box\":null,\"confidence\":0.99}"}}]}"""
                )
            )
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"choices":[{"message":{"content":"{\"thought\":\"新指令完成\",\"action\":\"done\",\"box\":null,\"confidence\":0.98}"}}]}"""
                )
            )
            val fourthTakeOver = CompletableDeferred<Unit>()
            val newDoneReached = CompletableDeferred<Unit>()
            val takeOverCanceledCount = AtomicInteger(0)
            val orchestrator4 = createTestOrchestrator(
                scope = scope,
                executor = executor,
                onNeedTakeOver = { fourthTakeOver.complete(Unit) },
                onCancelTakeOver = { takeOverCanceledCount.incrementAndGet() },
                onStatusUpdate = { status ->
                    if (status == "已完成: 新指令完成") {
                        newDoneReached.complete(Unit)
                    }
                }
            )
            orchestrator4.submitIntent("登录领奖")
            withTimeout(3000L) { fourthTakeOver.await() }
            assertTrue(orchestrator4.isWaitingForTakeOver)
            val cancelsBefore = takeOverCanceledCount.get()

            orchestrator4.submitIntent("跳过登录直接领日常")
            withTimeout(3000L) { newDoneReached.await() }
            assertFalse(orchestrator4.isWaitingForTakeOver)
            assertTrue(
                "submitIntent must invoke onCancelTakeOver to hide takeoverBox",
                takeOverCanceledCount.get() > cancelsBefore
            )
        } finally {
            scope.cancel()
        }
    }

    private fun createTestOrchestrator(
        scope: CoroutineScope,
        executor: HumanizedGestureExecutor,
        onStatusUpdate: (String) -> Unit = {},
        onNeedHumanAnnotation: (String) -> Unit = {},
        onNeedTakeOver: (String) -> Unit = {},
        onCancelHumanAnnotation: () -> Unit = {},
        onCancelTakeOver: () -> Unit = {},
        onError: (Throwable) -> Unit = {},
        onRecordAction: (String, String, String, Any?, NormalizedPoint?) -> Unit = { _, _, _, _, _ -> }
    ): AgentOrchestrator {
        val frameIndex = AtomicInteger(0)
        val cfg: ValidatedConfig = AppConfigValidator.validate(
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
            viewportProvider = { ViewportRect(0, 0, 1000, 2000) },
            gestureExecutorProvider = { executor },
            configProvider = { cfg },
            onStatusUpdate = onStatusUpdate,
            onShowBoxes = {},
            onNeedHumanAnnotation = onNeedHumanAnnotation,
            onNeedTakeOver = onNeedTakeOver,
            onCancelHumanAnnotation = onCancelHumanAnnotation,
            onCancelTakeOver = onCancelTakeOver,
            onError = onError,
            frameUploadThrottleGate = FrameUploadThrottleGate(),
            postActionDelayMs = 0L,
            frameSampler = {
                val idx = frameIndex.incrementAndGet()
                val argb = if (idx % 2 == 0) 0xFF204060.toInt() else 0xFF602040.toInt()
                val pixels = IntArray(32 * 32) { argb }
                SampledOrchestratorFrame(
                    width = 1000,
                    height = 2000,
                    transform = CanonicalFrameTransform(1000, 2000, 720, 1440),
                    fingerprint = FrameFingerprint.fromArgbPixels(pixels, 32, 32),
                    encodeBase64Jpeg = { "FAKE_JPEG_FRAME_$idx" },
                    recordAfterAction = { src, intent, act, box, pt ->
                        onRecordAction(src, intent, act, box, pt)
                    }
                )
            }
        )
    }
}
