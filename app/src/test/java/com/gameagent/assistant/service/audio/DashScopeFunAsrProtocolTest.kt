package com.gameagent.assistant.service.audio

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

class DashScopeFunAsrProtocolTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun startSession_failsLoudWhenApiKeyOrEndpointOrModelMissing() = runTest {
        val missingKey = DashScopeFunAsrRecognizer(apiKeyProvider = { "   " })
        var keyErr: IllegalStateException? = null
        try {
            missingKey.startSession()
        } catch (e: IllegalStateException) {
            keyErr = e
        }
        assertTrue(keyErr?.message?.contains("DashScope API Key") == true)

        val badEndpoint = DashScopeFunAsrRecognizer(
            apiKeyProvider = { "sk-ok" },
            wsUrl = "https://not-websocket"
        )
        var urlErr: IllegalStateException? = null
        try {
            badEndpoint.startSession()
        } catch (e: IllegalStateException) {
            urlErr = e
        }
        assertTrue(urlErr?.message?.contains("Endpoint") == true)

        val blankModel = DashScopeFunAsrRecognizer(
            apiKeyProvider = { "sk-ok" },
            modelName = ""
        )
        var modelErr: IllegalStateException? = null
        try {
            blankModel.startSession()
        } catch (e: IllegalStateException) {
            modelErr = e
        }
        assertTrue(modelErr?.message?.contains("Model") == true)
    }

    @Test
    fun handleServerMessage_emitsPartialAndFinalAndError() = runTest {
        val recognizer = DashScopeFunAsrRecognizer(apiKeyProvider = { "test-key" })
        val started = CompletableDeferred<Unit>()

        recognizer.handleServerMessage("""{"header":{"event":"task-started"}}""", started)
        assertTrue(started.isCompleted)

        val partialJob = launch(start = CoroutineStart.UNDISPATCHED) {
            val ev = recognizer.events.first()
            assertEquals(AsrEvent.PartialResult("点开始"), ev)
        }
        recognizer.handleServerMessage(
            """{"header":{"event":"result-generated"},"payload":{"output":{"sentence":{"text":"点开始","sentence_end":false}}}}"""
        )
        partialJob.join()

        val finalJob = launch(start = CoroutineStart.UNDISPATCHED) {
            val ev = recognizer.events.first()
            assertEquals(AsrEvent.FinalResult("点开始挑战"), ev)
        }
        recognizer.handleServerMessage(
            """{"header":{"event":"result-generated"},"payload":{"output":{"sentence":{"text":"点开始挑战","sentence_end":true}}}}"""
        )
        finalJob.join()

        val errJob = launch(start = CoroutineStart.UNDISPATCHED) {
            val ev = recognizer.events.first()
            assertTrue(ev is AsrEvent.Error && ev.message.contains("InvalidApiKey"))
        }
        recognizer.handleServerMessage(
            """{"header":{"event":"task-failed","error_message":"InvalidApiKey"}}"""
        )
        errJob.join()
    }

    @Test
    fun websocketSession_sendsRunTaskBinaryAudioAndFinishTaskOverMockWebServer() = runBlocking {
        val runTaskReceived = CompletableDeferred<String>()
        val binaryReceived = CompletableDeferred<ByteArray>()
        val finishTaskReceived = CompletableDeferred<String>()

        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    val root = Json.parseToJsonElement(text).jsonObject
                    val action = root["header"]?.jsonObject?.get("action")?.jsonPrimitive?.content
                    if (action == "run-task") {
                        runTaskReceived.complete(text)
                        webSocket.send("""{"header":{"event":"task-started"}}""")
                    } else if (action == "finish-task") {
                        finishTaskReceived.complete(text)
                        webSocket.send(
                            """{"header":{"event":"result-generated"},"payload":{"output":{"sentence":{"text":"挑战首领","sentence_end":true}}}}"""
                        )
                        webSocket.close(1000, "done")
                    }
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    binaryReceived.complete(bytes.toByteArray())
                    webSocket.send(
                        """{"header":{"event":"result-generated"},"payload":{"output":{"sentence":{"text":"挑战","sentence_end":false}}}}"""
                    )
                }
            })
        )

        val wsUrl = server.url("/api-ws/v1/inference/").toString().replaceFirst("http://", "ws://")
        val recognizer = DashScopeFunAsrRecognizer(
            apiKeyProvider = { "sk-dash-live" },
            wsUrl = wsUrl,
            modelName = "paraformer-realtime-v2"
        )

        val partialDeferred = async(start = CoroutineStart.UNDISPATCHED) {
            recognizer.events.first { it is AsrEvent.PartialResult }
        }
        withTimeout(5_000L) {
            recognizer.startSession()
        }
        val upgradeReq = server.takeRequest(2, TimeUnit.SECONDS)
        assertEquals("Bearer sk-dash-live", upgradeReq?.getHeader("Authorization"))

        val runJson = Json.parseToJsonElement(withTimeout(5_000L) { runTaskReceived.await() }).jsonObject
        assertEquals("run-task", runJson["header"]?.jsonObject?.get("action")?.jsonPrimitive?.content)
        assertEquals("paraformer-realtime-v2", runJson["payload"]?.jsonObject?.get("model")?.jsonPrimitive?.content)

        recognizer.feedAudio(shortArrayOf(100, -200, 300))
        val pcmBytes = withTimeout(5_000L) { binaryReceived.await() }
        assertEquals(6, pcmBytes.size)
        assertEquals(AsrEvent.PartialResult("挑战"), withTimeout(5_000L) { partialDeferred.await() })

        val finalDeferred = async(start = CoroutineStart.UNDISPATCHED) {
            recognizer.events.first { it is AsrEvent.FinalResult }
        }
        recognizer.finishSession()
        val finishJson = Json.parseToJsonElement(withTimeout(5_000L) { finishTaskReceived.await() }).jsonObject
        assertEquals("finish-task", finishJson["header"]?.jsonObject?.get("action")?.jsonPrimitive?.content)
        assertEquals(AsrEvent.FinalResult("挑战首领"), withTimeout(5_000L) { finalDeferred.await() })

        recognizer.cancel()
    }

    @Test
    fun handshakeTimeoutAndActiveCancel_closeWebSocketWithoutSpuriousErrorEvents() = runBlocking {
        val serverClosed = CompletableDeferred<Int>()
        val emittedErrors = java.util.concurrent.CopyOnWriteArrayList<AsrEvent.Error>()

        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, "ack")
                    serverClosed.complete(code)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    serverClosed.complete(code)
                }
            })
        )

        val wsUrl = server.url("/api-ws/v1/inference/").toString().replaceFirst("http://", "ws://")
        val recognizer = DashScopeFunAsrRecognizer(
            apiKeyProvider = { "sk-timeout" },
            wsUrl = wsUrl,
            modelName = "paraformer-realtime-v2",
            handshakeTimeoutMs = 150L
        )
        val collectJob = launch {
            recognizer.events.collect { ev ->
                if (ev is AsrEvent.Error) emittedErrors += ev
            }
        }

        var timedOut: Throwable? = null
        try {
            recognizer.startSession()
        } catch (t: Throwable) {
            timedOut = t
        }
        assertTrue(timedOut is kotlinx.coroutines.TimeoutCancellationException)
        assertEquals(1000, withTimeout(2_000L) { serverClosed.await() })
        kotlinx.coroutines.delay(50L)
        assertTrue("Timeout cancel must not emit stale Error: $emittedErrors", emittedErrors.isEmpty())

        // Second session: active cancel() closes WebSocket and suppresses stale failure errors
        val secondClosed = CompletableDeferred<Int>()
        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    webSocket.send("""{"header":{"event":"task-started"}}""")
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, "ack2")
                    secondClosed.complete(code)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    secondClosed.complete(code)
                }
            })
        )
        recognizer.startSession()
        recognizer.cancel()
        assertEquals(1000, withTimeout(2_000L) { secondClosed.await() })
        kotlinx.coroutines.delay(50L)
        assertTrue("Active cancel must not emit Error: $emittedErrors", emittedErrors.isEmpty())
        collectJob.cancel()
    }

    @Test
    fun testConfiguration_succeedsOnTaskStartedAndFailsLoudOn401OrMissingConfig() = runBlocking {
        // 1. Missing API key fails immediately without network
        val missing = DashScopeFunAsrRecognizer(apiKeyProvider = { "" }).testConfiguration()
        assertEquals(false, missing.success)
        assertTrue(missing.message.contains("API Key"))

        // 2. Successful run-task -> task-started handshake closes WebSocket cleanly
        val serverClosed = CompletableDeferred<Int>()
        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    val root = Json.parseToJsonElement(text).jsonObject
                    val action = root["header"]?.jsonObject?.get("action")?.jsonPrimitive?.content
                    if (action == "run-task") {
                        webSocket.send("""{"header":{"event":"task-started"}}""")
                    }
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, "ack")
                    serverClosed.complete(code)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    serverClosed.complete(code)
                }
            })
        )
        val wsUrl = server.url("/api-ws/v1/inference/").toString().replaceFirst("http://", "ws://")
        val okRecognizer = DashScopeFunAsrRecognizer(
            apiKeyProvider = { "sk-dash-valid" },
            wsUrl = wsUrl,
            modelName = "paraformer-realtime-v2"
        )
        val okResult = withTimeout(5_000L) { okRecognizer.testConfiguration() }
        assertTrue("Expected success, got: ${okResult.message}", okResult.success)
        assertEquals(1000, withTimeout(2_000L) { serverClosed.await() })

        // 3. HTTP 401 unauthorized fails loud with 401 message
        server.enqueue(MockResponse().setResponseCode(401).setBody("Unauthorized"))
        val badRecognizer = DashScopeFunAsrRecognizer(
            apiKeyProvider = { "sk-dash-bad" },
            wsUrl = wsUrl,
            modelName = "paraformer-realtime-v2"
        )
        val failResult = withTimeout(5_000L) { badRecognizer.testConfiguration() }
        assertEquals(false, failResult.success)
        assertEquals(401, failResult.httpCode)
        assertTrue("Expected 401 message, got: ${failResult.message}", failResult.message.contains("401"))
    }
}
