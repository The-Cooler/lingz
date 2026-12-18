package com.gameagent.assistant.service.audio

import com.gameagent.assistant.core.network.ConnectionTestResult
import com.gameagent.assistant.core.network.PrivateNetworkCleartextInterceptor
import com.gameagent.assistant.core.network.PrivateNetworkPolicy
import com.gameagent.assistant.core.network.PrivateNetworkPolicyException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

@Serializable
private data class WhisperTranscriptionResponse(
    val text: String? = null
)

/**
 * OpenAI Whisper-Compatible HTTP SpeechRecognizer.
 * Buffers 16kHz 16-bit mono PCM audio during VAD/PTT session, wraps a standard
 * 44-byte RIFF/WAV header on finishSession(), POSTs multipart/form-data to
 * `<baseUrl>/audio/transcriptions`, and emits [AsrEvent.FinalResult] or fails loud.
 */
class OpenAiWhisperRecognizer(
    private val endpointProvider: () -> String,
    private val apiKeyProvider: () -> String,
    private val modelProvider: () -> String,
    private val httpClient: OkHttpClient = defaultHttpClient()
) : SpeechRecognizer {

    constructor(
        endpoint: String,
        apiKey: String,
        model: String,
        httpClient: OkHttpClient = defaultHttpClient()
    ) : this(
        endpointProvider = { endpoint },
        apiKeyProvider = { apiKey },
        modelProvider = { model },
        httpClient = httpClient
    )

    private val json = Json { ignoreUnknownKeys = true }
    private val _events = MutableSharedFlow<AsrEvent>(
        replay = 0,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    override val events: Flow<AsrEvent> = _events.asSharedFlow()

    private val pcmLock = Any()
    private val pcmBuffer = ByteArrayOutputStream()
    private val activeCall = AtomicReference<Call?>(null)
    private val sessionGeneration = AtomicLong(0L)

    @Volatile
    private var activeSessionGen = 0L

    @Volatile
    private var sessionActive = false

    override suspend fun startSession() {
        validateEndpointUrl(endpointProvider())
        val apiKey = apiKeyProvider().trim()
        if (apiKey.isEmpty()) {
            val msg = "未配置 Whisper API Key，无法启动云端语音识别。"
            _events.tryEmit(AsrEvent.Error(msg))
            throw IllegalStateException(msg)
        }
        val model = modelProvider().trim()
        if (model.isEmpty()) {
            val msg = "未配置 Whisper Model 名称，无法启动云端语音识别。"
            _events.tryEmit(AsrEvent.Error(msg))
            throw IllegalStateException(msg)
        }

        cancel()
        synchronized(pcmLock) {
            pcmBuffer.reset()
            activeSessionGen = sessionGeneration.incrementAndGet()
            sessionActive = true
        }
    }

    override suspend fun feedAudio(pcm16: ShortArray) {
        if (!sessionActive || pcm16.isEmpty()) return
        val bytes = ByteArray(pcm16.size * 2)
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        for (sample in pcm16) {
            bb.putShort(sample)
        }
        synchronized(pcmLock) {
            if (sessionActive) {
                pcmBuffer.write(bytes)
            }
        }
    }

    override suspend fun finishSession(): Unit = withContext(Dispatchers.IO) {
        val pcmBytes: ByteArray
        val sessionGen: Long
        synchronized(pcmLock) {
            sessionActive = false
            sessionGen = activeSessionGen
            pcmBytes = pcmBuffer.toByteArray()
            pcmBuffer.reset()
        }

        if (sessionGen != sessionGeneration.get()) {
            return@withContext
        }

        if (pcmBytes.isEmpty()) {
            val msg = "Whisper 语音识别失败：未采集到任何 PCM 音频数据。"
            val err = IllegalStateException(msg)
            _events.tryEmit(AsrEvent.Error(msg, err))
            throw err
        }

        val url = normalizeTranscriptionsUrl(endpointProvider())
        val apiKey = apiKeyProvider().trim()
        val model = modelProvider().trim()
        if (apiKey.isEmpty() || model.isEmpty()) {
            val msg = "Whisper 配置不完整（API Key 或 Model 为空）。"
            val err = IllegalStateException(msg)
            _events.tryEmit(AsrEvent.Error(msg, err))
            throw err
        }

        val wavBytes = buildWavBytes(pcmBytes)
        val multipartBody = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("model", model)
            .addFormDataPart(
                name = "file",
                filename = "speech.wav",
                body = wavBytes.toRequestBody(WAV_MEDIA_TYPE)
            )
            .build()

        val request = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer $apiKey")
            .post(multipartBody)
            .build()

        if (sessionGen != sessionGeneration.get()) {
            return@withContext
        }

        val call = httpClient.newCall(request)
        activeCall.set(call)
        if (sessionGen != sessionGeneration.get()) {
            activeCall.compareAndSet(call, null)
            call.cancel()
            return@withContext
        }
        try {
            call.execute().use { response ->
                if (call.isCanceled() || sessionGen != sessionGeneration.get()) {
                    return@withContext
                }
                val respBody = response.body?.string().orEmpty()
                if (call.isCanceled() || sessionGen != sessionGeneration.get()) {
                    return@withContext
                }
                if (!response.isSuccessful) {
                    val msg = "Whisper ASR 请求失败 (HTTP ${response.code}): $respBody"
                    val err = IllegalStateException(msg)
                    if (!call.isCanceled() && sessionGen == sessionGeneration.get()) {
                        _events.tryEmit(AsrEvent.Error(msg, err))
                    }
                    throw err
                }
                val parsed = try {
                    json.decodeFromString(WhisperTranscriptionResponse.serializer(), respBody)
                } catch (e: SerializationException) {
                    if (call.isCanceled() || sessionGen != sessionGeneration.get()) {
                        return@withContext
                    }
                    val msg = "Whisper ASR 响应 JSON 解析失败: ${e.message}"
                    val err = IllegalStateException(msg, e)
                    _events.tryEmit(AsrEvent.Error(msg, err))
                    throw err
                }
                if (call.isCanceled() || sessionGen != sessionGeneration.get()) {
                    return@withContext
                }
                val text = parsed.text?.trim().orEmpty()
                if (text.isEmpty()) {
                    val msg = "Whisper ASR 返回空的转写文本。"
                    val err = IllegalStateException(msg)
                    _events.tryEmit(AsrEvent.Error(msg, err))
                    throw err
                }
                _events.tryEmit(AsrEvent.FinalResult(text))
            }
        } catch (e: IOException) {
            if (call.isCanceled() || sessionGen != sessionGeneration.get()) {
                throw CancellationException("Whisper 语音识别请求已被取消", e)
            }
            val msg = "Whisper ASR 网络请求失败: ${e.message ?: "未知 I/O 错误"}"
            val err = IllegalStateException(msg, e)
            _events.tryEmit(AsrEvent.Error(msg, err))
            throw err
        } finally {
            activeCall.compareAndSet(call, null)
        }
    }

    /**
     * Tests real HTTP `/audio/transcriptions` connectivity and credentials with a minimal silent WAV probe.
     * Supports coroutine cancellation and translates 401/404/network errors cleanly.
     */
    suspend fun testConfiguration(): ConnectionTestResult = withContext(Dispatchers.IO) {
        val rawEndpoint = endpointProvider().trim()
        if (rawEndpoint.isEmpty() ||
            (!rawEndpoint.startsWith("http://", ignoreCase = true) &&
                !rawEndpoint.startsWith("https://", ignoreCase = true))
        ) {
            return@withContext ConnectionTestResult(
                success = false,
                latencyMs = 0L,
                message = "Whisper 接口地址必须以 http:// 或 https:// 开头"
            )
        }
        try {
            PrivateNetworkPolicy.validateUrlOrThrow(rawEndpoint)
        } catch (e: PrivateNetworkPolicyException) {
            return@withContext ConnectionTestResult(
                success = false,
                latencyMs = 0L,
                message = e.message ?: "公网连接禁止明文 http://，请改用 https://"
            )
        }
        val apiKey = apiKeyProvider().trim()
        if (apiKey.isEmpty()) {
            return@withContext ConnectionTestResult(
                success = false,
                latencyMs = 0L,
                message = "请先填写 Whisper API Key"
            )
        }
        val model = modelProvider().trim()
        if (model.isEmpty()) {
            return@withContext ConnectionTestResult(
                success = false,
                latencyMs = 0L,
                message = "请先填写 Whisper 模型名称"
            )
        }

        val url = normalizeTranscriptionsUrl(rawEndpoint)
        // 0.2s (3200 samples @ 16kHz) silent PCM16 WAV probe so servers enforcing >=0.1s minimum accept it.
        val silentWav = buildWavBytes(ByteArray(3200 * 2))
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("model", model)
            .addFormDataPart(
                name = "file",
                filename = "probe.wav",
                body = silentWav.toRequestBody(WAV_MEDIA_TYPE)
            )
            .build()
        val request = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer $apiKey")
            .post(body)
            .build()

        val call = httpClient.newCall(request)
        val job = currentCoroutineContext()[Job]
        val cancelHandle = job?.invokeOnCompletion { cause ->
            if (cause is CancellationException) {
                call.cancel()
            }
        }

        val startMs = System.currentTimeMillis()
        try {
            call.execute().use { response ->
                val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                val respText = response.body?.string().orEmpty()
                when {
                    response.isSuccessful -> ConnectionTestResult(
                        success = true,
                        latencyMs = elapsed,
                        message = "Whisper 语音接口测试成功 (${elapsed}ms，模型 $model)",
                        httpCode = response.code
                    )
                    response.code == 401 || response.code == 403 -> ConnectionTestResult(
                        success = false,
                        latencyMs = elapsed,
                        message = "HTTP ${response.code} 密钥无效或无访问权限，请检查 Whisper API Key",
                        httpCode = response.code
                    )
                    response.code == 404 -> ConnectionTestResult(
                        success = false,
                        latencyMs = elapsed,
                        message = "HTTP 404 接口地址不存在，请检查是否包含 /v1",
                        httpCode = 404
                    )
                    else -> ConnectionTestResult(
                        success = false,
                        latencyMs = elapsed,
                        message = "HTTP ${response.code} 测试失败：${respText.take(180).ifBlank { response.message }}",
                        httpCode = response.code
                    )
                }
            }
        } catch (e: IOException) {
            if (call.isCanceled()) {
                throw CancellationException("Whisper 配置测试已取消", e)
            }
            val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
            ConnectionTestResult(
                success = false,
                latencyMs = elapsed,
                message = "连接失败：${e.message ?: "网络异常"}"
            )
        } finally {
            cancelHandle?.dispose()
        }
    }

    override fun cancel() {
        synchronized(pcmLock) {
            sessionGeneration.incrementAndGet()
            sessionActive = false
            pcmBuffer.reset()
        }
        activeCall.getAndSet(null)?.cancel()
    }

    companion object {
        private val WAV_MEDIA_TYPE = "audio/wav".toMediaType()
        private const val AUDIO_TRANSCRIPTIONS_SUFFIX = "/audio/transcriptions"

        fun validateEndpointUrl(rawUrl: String): String {
            val trimmed = rawUrl.trim().trimEnd('/')
            if (trimmed.isEmpty() ||
                (!trimmed.startsWith("http://", ignoreCase = true) &&
                    !trimmed.startsWith("https://", ignoreCase = true))
            ) {
                throw IllegalStateException("Whisper 兼容 Endpoint 必须以 http:// 或 https:// 开头: $rawUrl")
            }
            PrivateNetworkPolicy.validateUrlOrThrow(trimmed)
            return trimmed
        }

        fun normalizeTranscriptionsUrl(rawUrl: String): String {
            val trimmed = validateEndpointUrl(rawUrl)
            return if (trimmed.endsWith(AUDIO_TRANSCRIPTIONS_SUFFIX, ignoreCase = true)) {
                trimmed
            } else {
                "$trimmed$AUDIO_TRANSCRIPTIONS_SUFFIX"
            }
        }

        fun buildWavBytes(
            pcm16LeBytes: ByteArray,
            sampleRate: Int = SileroVadEngine.SAMPLE_RATE,
            channels: Int = 1,
            bitsPerSample: Int = 16
        ): ByteArray {
            val dataSize = pcm16LeBytes.size
            val chunkSize = 36 + dataSize
            val byteRate = sampleRate * channels * bitsPerSample / 8
            val blockAlign = channels * bitsPerSample / 8

            val header = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN)
            header.put('R'.code.toByte())
            header.put('I'.code.toByte())
            header.put('F'.code.toByte())
            header.put('F'.code.toByte())
            header.putInt(chunkSize)
            header.put('W'.code.toByte())
            header.put('A'.code.toByte())
            header.put('V'.code.toByte())
            header.put('E'.code.toByte())
            header.put('f'.code.toByte())
            header.put('m'.code.toByte())
            header.put('t'.code.toByte())
            header.put(' '.code.toByte())
            header.putInt(16) // Subchunk1Size for PCM
            header.putShort(1.toShort()) // AudioFormat = 1 (PCM)
            header.putShort(channels.toShort())
            header.putInt(sampleRate)
            header.putInt(byteRate)
            header.putShort(blockAlign.toShort())
            header.putShort(bitsPerSample.toShort())
            header.put('d'.code.toByte())
            header.put('a'.code.toByte())
            header.put('t'.code.toByte())
            header.put('a'.code.toByte())
            header.putInt(dataSize)
            header.put(pcm16LeBytes)
            return header.array()
        }

        private val sharedHttpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .followRedirects(false)
                .addInterceptor(PrivateNetworkCleartextInterceptor())
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(45, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .build()
        }

        fun defaultHttpClient(): OkHttpClient = sharedHttpClient
    }
}
