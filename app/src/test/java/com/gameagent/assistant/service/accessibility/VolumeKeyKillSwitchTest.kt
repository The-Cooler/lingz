package com.gameagent.assistant.service.accessibility

import com.gameagent.assistant.core.config.AppConfig
import com.gameagent.assistant.core.config.AsrProvider
import com.gameagent.assistant.core.config.KillSwitchTriggerMode
import com.gameagent.assistant.core.config.ModelEndpointConfig
import com.gameagent.assistant.core.config.ValidatedConfig
import com.gameagent.assistant.core.network.OpenAiCompatibleClient
import com.gameagent.assistant.service.capture.GlobalKillSwitchController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class VolumeKeyKillSwitchTest {

    @Test
    fun `long press triggers at or above 600ms and short press does not false trigger`() {
        var now = 1000L
        val triggered = mutableListOf<KillSwitchTriggerMode>()
        val detector = VolumeKeyKillSwitchDetector(
            initialMode = KillSwitchTriggerMode.VOLUME_DOWN_LONG_PRESS,
            clock = { now },
            onKillSwitchTriggered = { triggered += it }
        )

        // Short press (350ms) -> must NOT trigger
        assertFalse(detector.onKeyEvent(VolumeKeyKillSwitchDetector.KEYCODE_VOLUME_DOWN, HardwareKeyAction.DOWN))
        now += 350L
        assertFalse(detector.onKeyEvent(VolumeKeyKillSwitchDetector.KEYCODE_VOLUME_DOWN, HardwareKeyAction.UP))
        assertTrue(triggered.isEmpty())

        // Long press (600ms) -> triggers on UP
        now = 2000L
        assertFalse(detector.onKeyEvent(VolumeKeyKillSwitchDetector.KEYCODE_VOLUME_DOWN, HardwareKeyAction.DOWN))
        now += 600L
        assertTrue(detector.onKeyEvent(VolumeKeyKillSwitchDetector.KEYCODE_VOLUME_DOWN, HardwareKeyAction.UP))
        assertEquals(listOf(KillSwitchTriggerMode.VOLUME_DOWN_LONG_PRESS), triggered)

        // Unrelated key (VOLUME_UP = 24) -> ignored
        now = 4000L
        assertFalse(detector.onKeyEvent(24, HardwareKeyAction.DOWN))
        now += 1000L
        assertFalse(detector.onKeyEvent(24, HardwareKeyAction.UP))
        assertEquals(1, triggered.size)
    }

    @Test
    fun `long press timeout callback fires immediately while held and does not double fire on release`() {
        var now = 1000L
        val triggered = mutableListOf<KillSwitchTriggerMode>()
        val detector = VolumeKeyKillSwitchDetector(
            initialMode = KillSwitchTriggerMode.VOLUME_DOWN_LONG_PRESS,
            clock = { now },
            onKillSwitchTriggered = { triggered += it }
        )

        detector.onKeyEvent(VolumeKeyKillSwitchDetector.KEYCODE_VOLUME_DOWN, HardwareKeyAction.DOWN)
        assertEquals(600L, detector.remainingLongPressMs())

        // Early wakeup 1ms before threshold (599ms): must NOT trigger and reports remaining 1ms
        now += 599L
        assertFalse(detector.checkLongPressTimeout())
        assertEquals(1L, detector.remainingLongPressMs())
        assertTrue(triggered.isEmpty())

        // Rescheduled wakeup at 600ms: triggers immediately and clears remaining wait
        now += 1L
        assertTrue(detector.checkLongPressTimeout())
        assertNull(detector.remainingLongPressMs())
        assertEquals(listOf(KillSwitchTriggerMode.VOLUME_DOWN_LONG_PRESS), triggered)

        // Subsequent UP must consume but NOT trigger a second time
        now += 200L
        assertTrue(detector.onKeyEvent(VolumeKeyKillSwitchDetector.KEYCODE_VOLUME_DOWN, HardwareKeyAction.UP))
        assertEquals(1, triggered.size)
        assertNull(detector.remainingLongPressMs())
    }

    @Test
    fun `double press triggers within 400ms window and ignores expired intervals or repeats`() {
        var now = 1000L
        val triggered = mutableListOf<KillSwitchTriggerMode>()
        val detector = VolumeKeyKillSwitchDetector(
            initialMode = KillSwitchTriggerMode.VOLUME_DOWN_DOUBLE_PRESS,
            clock = { now },
            onKillSwitchTriggered = { triggered += it }
        )

        // First press
        assertFalse(detector.onKeyEvent(VolumeKeyKillSwitchDetector.KEYCODE_VOLUME_DOWN, HardwareKeyAction.DOWN))
        // Hardware auto-repeat must NOT trigger double press
        now += 100L
        assertFalse(
            detector.onKeyEvent(
                VolumeKeyKillSwitchDetector.KEYCODE_VOLUME_DOWN,
                HardwareKeyAction.DOWN,
                repeatCount = 1
            )
        )
        assertFalse(detector.onKeyEvent(VolumeKeyKillSwitchDetector.KEYCODE_VOLUME_DOWN, HardwareKeyAction.UP))

        // Second press after 401ms -> expired, must NOT trigger
        now = 1401L
        assertFalse(detector.onKeyEvent(VolumeKeyKillSwitchDetector.KEYCODE_VOLUME_DOWN, HardwareKeyAction.DOWN))
        assertTrue(triggered.isEmpty())

        // Third press 350ms after second press -> triggers!
        now = 1751L
        assertTrue(detector.onKeyEvent(VolumeKeyKillSwitchDetector.KEYCODE_VOLUME_DOWN, HardwareKeyAction.DOWN))
        assertEquals(listOf(KillSwitchTriggerMode.VOLUME_DOWN_DOUBLE_PRESS), triggered)
    }

    @Test
    fun `dynamic trigger mode switching resets pending press state cleanly`() {
        var now = 1000L
        val triggered = mutableListOf<KillSwitchTriggerMode>()
        val detector = VolumeKeyKillSwitchDetector(
            initialMode = KillSwitchTriggerMode.VOLUME_DOWN_LONG_PRESS,
            clock = { now },
            onKillSwitchTriggered = { triggered += it }
        )

        // Start a hold in LONG_PRESS, then switch to DOUBLE_PRESS
        detector.onKeyEvent(VolumeKeyKillSwitchDetector.KEYCODE_VOLUME_DOWN, HardwareKeyAction.DOWN)
        detector.setTriggerMode(KillSwitchTriggerMode.VOLUME_DOWN_DOUBLE_PRESS)
        now += 700L
        assertFalse(detector.onKeyEvent(VolumeKeyKillSwitchDetector.KEYCODE_VOLUME_DOWN, HardwareKeyAction.UP))
        assertTrue(triggered.isEmpty())

        // Now double press triggers in new mode
        now = 2000L
        assertFalse(detector.onKeyEvent(VolumeKeyKillSwitchDetector.KEYCODE_VOLUME_DOWN, HardwareKeyAction.DOWN))
        now = 2250L
        assertTrue(detector.onKeyEvent(VolumeKeyKillSwitchDetector.KEYCODE_VOLUME_DOWN, HardwareKeyAction.DOWN))
        assertEquals(listOf(KillSwitchTriggerMode.VOLUME_DOWN_DOUBLE_PRESS), triggered)

        // Switch back to LONG_PRESS -> double press no longer triggers, long press does
        detector.setTriggerMode(KillSwitchTriggerMode.VOLUME_DOWN_LONG_PRESS)
        now = 3000L
        assertFalse(detector.onKeyEvent(VolumeKeyKillSwitchDetector.KEYCODE_VOLUME_DOWN, HardwareKeyAction.DOWN))
        now = 3100L
        assertFalse(detector.onKeyEvent(VolumeKeyKillSwitchDetector.KEYCODE_VOLUME_DOWN, HardwareKeyAction.UP))
        now = 3200L
        assertFalse(detector.onKeyEvent(VolumeKeyKillSwitchDetector.KEYCODE_VOLUME_DOWN, HardwareKeyAction.DOWN))
        now = 3300L
        assertFalse(detector.onKeyEvent(VolumeKeyKillSwitchDetector.KEYCODE_VOLUME_DOWN, HardwareKeyAction.UP))
        assertEquals(1, triggered.size)

        now = 4000L
        assertFalse(detector.onKeyEvent(VolumeKeyKillSwitchDetector.KEYCODE_VOLUME_DOWN, HardwareKeyAction.DOWN))
        now = 4650L
        assertTrue(detector.onKeyEvent(VolumeKeyKillSwitchDetector.KEYCODE_VOLUME_DOWN, HardwareKeyAction.UP))
        assertEquals(
            listOf(
                KillSwitchTriggerMode.VOLUME_DOWN_DOUBLE_PRESS,
                KillSwitchTriggerMode.VOLUME_DOWN_LONG_PRESS
            ),
            triggered
        )
    }

    @Test
    fun `kill switch trigger clears pending gesture queue cancels in-flight OkHttp call and aborts Fast and Slow paths`() =
        runBlocking {
            val server = MockWebServer()
            val requestArrived = CompletableDeferred<Unit>()
            val releaseServerLatch = CountDownLatch(1)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    requestArrived.complete(Unit)
                    releaseServerLatch.await(10, TimeUnit.SECONDS)
                    return MockResponse().setResponseCode(200).setBody("{}")
                }
            }
            server.start()
            try {

                val openAiClient = OpenAiCompatibleClient()
                val gestureEntered = CompletableDeferred<Unit>()
                val gestureExecutor = HumanizedGestureExecutor(
                    backend = GestureDispatchBackend { _, onRegisterCancellation, _ ->
                        suspendCancellableCoroutine { cont ->
                            onRegisterCancellation(cont)
                            gestureEntered.complete(Unit)
                        }
                    },
                    jitter = JitterConfig(maxOffsetPx = 0f)
                )

                val fastStopped = AtomicBoolean(false)
                val slowStopReason = AtomicReference<String?>(null)
                val uiBannerReason = AtomicReference<String?>(null)

                val controller = GlobalKillSwitchController(
                    cancelPendingGestures = { gestureExecutor.cancelPendingGestures() },
                    cancelInFlightNetwork = { openAiClient.cancelInFlight() },
                    stopFastPath = { fastStopped.set(true) },
                    stopSlowPath = { reason -> slowStopReason.set(reason) },
                    onKillSwitchActivated = { _, reason -> uiBannerReason.set(reason) }
                )

                var now = 5000L
                val detector = VolumeKeyKillSwitchDetector(
                    initialMode = KillSwitchTriggerMode.VOLUME_DOWN_DOUBLE_PRESS,
                    clock = { now },
                    onKillSwitchTriggered = { mode -> controller.trigger(mode) }
                )

                val viewport = ViewportRect(width = 1080, height = 1920)
                val pendingGesture = async(Dispatchers.Default) {
                    gestureExecutor.tap(NormalizedPoint(500, 500), viewport, applyJitter = false)
                }
                val queuedGesture = async(Dispatchers.Default) {
                    gestureEntered.await()
                    gestureExecutor.tap(NormalizedPoint(600, 600), viewport, applyJitter = false)
                }

                val base = server.url("/v1").toString().trimEnd('/')
                val endpoint = ModelEndpointConfig(base, "sk-key", "gpt-4o")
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

                val httpCancelled = CompletableDeferred<Boolean>()
                val httpJob = launch(Dispatchers.IO) {
                    try {
                        openAiClient.decideNextAction(cfg, "ZmFrZQ==", "打开背包")
                        httpCancelled.complete(false)
                    } catch (_: CancellationException) {
                        httpCancelled.complete(true)
                    }
                }

                // Wait until gesture is in-flight and HTTP request reached MockWebServer
                withTimeout(3000L) {
                    gestureEntered.await()
                    requestArrived.await()
                    delay(50L)
                }

                // Trigger Volume-Down double press Kill Switch
                detector.onKeyEvent(VolumeKeyKillSwitchDetector.KEYCODE_VOLUME_DOWN, HardwareKeyAction.DOWN)
                now += 180L
                val consumed = detector.onKeyEvent(
                    VolumeKeyKillSwitchDetector.KEYCODE_VOLUME_DOWN,
                    HardwareKeyAction.DOWN
                )
                assertTrue(consumed)

                withTimeout(3000L) {
                    assertFalse(pendingGesture.await())
                    assertFalse(queuedGesture.await())
                    assertTrue(httpCancelled.await())
                    httpJob.join()
                }

                assertTrue(fastStopped.get())
                assertTrue(slowStopReason.get().orEmpty().contains("急停"))
                assertTrue(uiBannerReason.get().orEmpty().contains("双击急停"))
            } finally {
                releaseServerLatch.countDown()
                server.shutdown()
            }
        }

    @Test
    fun `manifest and accessibility xml declare hardware key filtering and local HTTP cleartext support`() {
        val a11yXml = java.io.File("src/main/res/xml/accessibility_service_config.xml").readText()
        assertTrue(
            "accessibility_service_config.xml must declare android:canRequestFilterKeyEvents=\"true\"",
            a11yXml.contains("android:canRequestFilterKeyEvents=\"true\"")
        )
        assertTrue(
            "accessibility_service_config.xml must declare flagRequestFilterKeyEvents",
            a11yXml.contains("flagRequestFilterKeyEvents")
        )
        assertTrue(
            "accessibility_service_config.xml must declare android:canTakeScreenshot=\"true\"",
            a11yXml.contains("android:canTakeScreenshot=\"true\"")
        )

        val manifestXml = java.io.File("src/main/AndroidManifest.xml").readText()
        assertTrue(
            "AndroidManifest.xml must bind networkSecurityConfig for local Ollama / LAN HTTP",
            manifestXml.contains("android:networkSecurityConfig=\"@xml/network_security_config\"")
        )
        val netSecXml = java.io.File("src/main/res/xml/network_security_config.xml").readText()
        assertTrue(
            "network_security_config.xml must permit cleartextTraffic for local/LAN endpoints",
            netSecXml.contains("cleartextTrafficPermitted=\"true\"")
        )
    }
}
