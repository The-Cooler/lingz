package com.gameagent.assistant.service.audio

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit

class OpenAiWhisperRecognizerTest {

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
    fun buildWavBytes_createsValidStandard44ByteRiffPcmHeader() {
        val pcmSamples = shortArrayOf(0, 1000, -1000, 32767, -32768)
        val pcmBytes = ByteArray(pcmSamples.size * 2)
        val bb = ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN)
        pcmSamples.forEach { bb.putShort(it) }

        val wav = OpenAiWhisperRecognizer.buildWavBytes(pcmBytes)
        assertEquals(44 + pcmBytes.size, wav.size)

        val header = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        val riff = ByteArray(4).also { header.get(it) }
        assertEquals("RIFF", String(riff, Charsets.US_ASCII))
        assertEquals(36 + pcmBytes.size, header.int)

        val wave = ByteArray(4).also { header.get(it) }
        assertEquals("WAVE", String(wave, Charsets.US_ASCII))

        val fmt = ByteArray(4).also { header.get(it) }
        assertEquals("fmt ", String(fmt, Charsets.US_ASCII))
        assertEquals(16, header.int) // PCM Subchunk1Size
        assertEquals(1, header.short.toInt()) // AudioFormat = 1 (PCM)
        assertEquals(1, header.short.toInt()) // Mono
        assertEquals(16000, header.int) // 16kHz
        assertEquals(32000, header.int) // ByteRate = 16000 * 1 * 16 / 8
        assertEquals(2, header.short.toInt()) // BlockAlign
        assertEquals(16, header.short.toInt()) // BitsPerSample

        val dataTag = ByteArray(4).also { header.get(it) }
        assertEquals("data", String(dataTag, Charsets.US_ASCII))
        assertEquals(pcmBytes.size, header.int)
        assertArrayEquals(pcmBytes, wav.copyOfRange(44, wav.size))
    }

    @Test
    fun normalizeTranscriptionsUrl_avoidsDuplicatePathAndAppendsWhenMissing() {
        assertEquals(
            "https://api.openai.com/v1/audio/transcriptions",
            OpenAiWhisperRecognizer.normalizeTranscriptionsUrl("https://api.openai.com/v1")
        )
        assertEquals(
            "https://api.openai.com/v1/audio/transcriptions",
            OpenAiWhisperRecognizer.normalizeTranscriptionsUrl("https://api.openai.com/v1/")
        )
        assertEquals(
            "https://api.openai.com/v1/audio/transcriptions",
            OpenAiWhisperRecognizer.normalizeTranscriptionsUrl("https://api.openai.com/v1/audio/transcriptions")
        )
        assertEquals(
            "http://127.0.0.1:8080/custom/audio/transcriptions",
            OpenAiWhisperRecognizer.normalizeTranscriptionsUrl("http://127.0.0.1:8080/custom/audio/transcriptions/")
        )
    }

    @Test
    fun finishSession_postsMultipartWavAndEmitsFinalResult() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"text":"打开背包领取奖励"}""")
        )

        val base = server.url("/v1").toString().trimEnd('/')
        val recognizer = OpenAiWhisperRecognizer(
            endpoint = base,
            apiKey = "example-key",
            model = "FunAudioLLM/SenseVoiceSmall"
        )

        val resultDeferred = async(start = CoroutineStart.UNDISPATCHED) {
            recognizer.events.first()
        }

        recognizer.startSession()
        recognizer.feedAudio(ShortArray(512) { idx -> (idx * 10).toShort() })
        recognizer.finishSession()

        val event = resultDeferred.await()
        assertEquals(AsrEvent.FinalResult("打开背包领取奖励"), event)

        val recorded = server.takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals("/v1/audio/transcriptions", recorded.path)
        assertEquals("Bearer example-key", recorded.getHeader("Authorization"))
        val contentType = recorded.getHeader("Content-Type").orEmpty()
        assertTrue(contentType.startsWith("multipart/form-data"))

        val rawBody = recorded.body.readByteArray()
        val bodyStr = String(rawBody, Charsets.ISO_8859_1)
        assertTrue(bodyStr.contains("name=\"model\""))
        assertTrue(bodyStr.contains("FunAudioLLM/SenseVoiceSmall"))
        assertTrue(bodyStr.contains("name=\"file\"; filename=\"speech.wav\""))
        assertTrue(bodyStr.contains("RIFF"))
        assertTrue(bodyStr.contains("WAVEfmt "))
    }

    @Test
    fun http401And500AndMissingConfigAndEmptyAudio_failLoudWithErrorAndException() = runTest {
        // 1. Missing API key
        val missingKeyRecognizer = OpenAiWhisperRecognizer(
            endpoint = server.url("/v1").toString(),
            apiKey = "   ",
            model = "whisper-1"
        )
        var missingErr: IllegalStateException? = null
        try {
            missingKeyRecognizer.startSession()
        } catch (e: IllegalStateException) {
            missingErr = e
        }
        assertTrue(missingErr?.message?.contains("Whisper API Key") == true)

        // 2. Empty audio on finishSession
        val emptyAudioRecognizer = OpenAiWhisperRecognizer(
            endpoint = server.url("/v1/audio/transcriptions").toString(),
            apiKey = "sk-ok",
            model = "whisper-1"
        )
        val emptyErrEvent = async(start = CoroutineStart.UNDISPATCHED) {
            emptyAudioRecognizer.events.first()
        }
        emptyAudioRecognizer.startSession()
        var emptyException: IllegalStateException? = null
        try {
            emptyAudioRecognizer.finishSession()
        } catch (e: IllegalStateException) {
            emptyException = e
        }
        assertTrue(emptyException != null)
        assertTrue(emptyErrEvent.await() is AsrEvent.Error)

        // 3. HTTP 401 and HTTP 500
        for (code in listOf(401, 500)) {
            server.enqueue(MockResponse().setResponseCode(code).setBody("""{"error":"server_$code"}"""))
            val recognizer = OpenAiWhisperRecognizer(
                endpoint = server.url("/v1/audio/transcriptions").toString(),
                apiKey = "sk-bad",
                model = "whisper-1"
            )
            val errEv = async(start = CoroutineStart.UNDISPATCHED) {
                recognizer.events.first()
            }
            recognizer.startSession()
            recognizer.feedAudio(ShortArray(320) { 42 })
            var httpEx: IllegalStateException? = null
            try {
                recognizer.finishSession()
            } catch (e: IllegalStateException) {
                httpEx = e
            }
            assertTrue("Expected HTTP $code exception", httpEx?.message?.contains("HTTP $code") == true)
            val emitted = errEv.await()
            assertTrue(emitted is AsrEvent.Error && emitted.message.contains("HTTP $code"))
        }
    }

    @Test
    fun cancel_immediatelyAbortsInFlightHttpCall() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"text":"不应返回"}""")
                .setBodyDelay(5, TimeUnit.SECONDS)
        )

        val recognizer = OpenAiWhisperRecognizer(
            endpoint = server.url("/v1/audio/transcriptions").toString(),
            apiKey = "sk-cancel",
            model = "whisper-1"
        )
        recognizer.startSession()
        recognizer.feedAudio(ShortArray(512) { 100 })

        val finished = CompletableDeferred<Throwable?>()
        val job = launch(Dispatchers.IO) {
            try {
                recognizer.finishSession()
                finished.complete(null)
            } catch (t: Throwable) {
                finished.complete(t)
            }
        }

        val req = server.takeRequest(2, TimeUnit.SECONDS)
        assertTrue(req != null)

        val startCancelMs = System.currentTimeMillis()
        recognizer.cancel()
        val thrown = withTimeout(2_000L) { finished.await() }
        val elapsedMs = System.currentTimeMillis() - startCancelMs
        job.join()

        assertTrue("Expected CancellationException, got $thrown", thrown is CancellationException)
        assertTrue("Cancel took too long: ${elapsedMs}ms", elapsedMs < 2000L)
    }

    @Test
    fun cancelAtResponseBoundary_doesNotEmitFinalResultOrError() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"text":"取消后不应发出"}""")
        )

        val emittedEvents = java.util.concurrent.CopyOnWriteArrayList<AsrEvent>()
        lateinit var recognizerRef: OpenAiWhisperRecognizer
        val canceledOnRead = java.util.concurrent.atomic.AtomicBoolean(false)
        val boundaryClient = okhttp3.OkHttpClient.Builder()
            .addInterceptor { chain ->
                val response = chain.proceed(chain.request())
                val contentType = response.body?.contentType()
                val text = response.body?.string().orEmpty()
                val wrappedBody = object : okhttp3.ResponseBody() {
                    override fun contentType() = contentType
                    override fun contentLength() = text.toByteArray().size.toLong()
                    override fun source(): okio.BufferedSource {
                        if (canceledOnRead.compareAndSet(false, true)) {
                            recognizerRef.cancel()
                        }
                        return okio.Buffer().writeUtf8(text)
                    }
                }
                response.newBuilder().body(wrappedBody).build()
            }
            .build()

        recognizerRef = OpenAiWhisperRecognizer(
            endpointProvider = { server.url("/v1/audio/transcriptions").toString() },
            apiKeyProvider = { "sk-boundary" },
            modelProvider = { "whisper-1" },
            httpClient = boundaryClient
        )
        val collectJob = launch {
            recognizerRef.events.collect { emittedEvents += it }
        }

        recognizerRef.startSession()
        recognizerRef.feedAudio(ShortArray(512) { 55 })
        try {
            recognizerRef.finishSession()
        } catch (_: CancellationException) {
            // Also acceptable if OkHttp throws IOException("Canceled") during body read
        }
        kotlinx.coroutines.delay(50L)

        assertTrue("Canceled at response boundary must emit nothing, got: $emittedEvents", emittedEvents.isEmpty())
        collectJob.cancel()
    }

    @Test
    fun testConfiguration_succeedsOn200AndFailsLoudOn401And404() = runTest {
        val base = server.url("/v1").toString().trimEnd('/')

        // 1. Success (200 OK)
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"text":""}"""))
        val ok = OpenAiWhisperRecognizer(base, "sk-ok", "whisper-1").testConfiguration()
        assertTrue("Expected success, got ${ok.message}", ok.success)
        assertEquals(200, ok.httpCode)

        // 2. 401 Unauthorized
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"invalid_api_key"}"""))
        val authFail = OpenAiWhisperRecognizer(base, "sk-bad", "whisper-1").testConfiguration()
        assertEquals(false, authFail.success)
        assertEquals(401, authFail.httpCode)
        assertTrue(authFail.message.contains("401"))

        // 3. 404 Not Found
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"error":"not_found"}"""))
        val notFound = OpenAiWhisperRecognizer(base, "sk-ok", "whisper-1").testConfiguration()
        assertEquals(false, notFound.success)
        assertEquals(404, notFound.httpCode)
        assertTrue(notFound.message.contains("404"))
    }
}
