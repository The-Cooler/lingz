package com.gameagent.assistant.service.audio

import com.gameagent.assistant.core.network.ConnectionTestResult
import com.gameagent.assistant.core.network.PrivateNetworkCleartextInterceptor
import com.gameagent.assistant.core.network.PrivateNetworkPolicy
import com.gameagent.assistant.core.network.PrivateNetworkPolicyException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

@Serializable
data class DashScopeEnvelope(
    val header: DashScopeHeader,
    val payload: DashScopePayload
)

@Serializable
data class DashScopeHeader(
    val action: String,
    val task_id: String,
    val streaming: String = "duplex"
)

@Serializable
data class DashScopePayload(
    val task_group: String? = null,
    val task: String? = null,
    val function: String? = null,
    val model: String? = null,
    val parameters: DashScopeAsrParams? = null,
    val input: JsonObject = JsonObject(emptyMap())
)

@Serializable
data class DashScopeAsrParams(
    val format: String = "pcm",
    val sample_rate: Int = 16000
)

/**
 * Aliyun DashScope FunASR / Paraformer real-time streaming WebSocket recognizer.
 * Thread-safe across OkHttp WebSocket callback threads and coroutines.
 * Closes half-open WebSockets on handshake timeout/cancellation and ignores stale callbacks after [cancel].
 */
class DashScopeFunAsrRecognizer internal constructor(
    private val apiKeyProvider: () -> String,
    private val wsUrl: String = DEFAULT_WS_URL,
    private val modelName: String = "paraformer-realtime-v2",
    private val httpClient: OkHttpClient = defaultWsClient(),
    private val handshakeTimeoutMs: Long = DEFAULT_HANDSHAKE_TIMEOUT_MS
) : SpeechRecognizer {

    constructor(
        apiKeyProvider: () -> String,
        wsUrl: String = DEFAULT_WS_URL,
        modelName: String = "paraformer-realtime-v2",
        httpClient: OkHttpClient = defaultWsClient()
    ) : this(
        apiKeyProvider = apiKeyProvider,
        wsUrl = wsUrl,
        modelName = modelName,
        httpClient = httpClient,
        handshakeTimeoutMs = DEFAULT_HANDSHAKE_TIMEOUT_MS
    )

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val _events = MutableSharedFlow<AsrEvent>(
        replay = 0,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    override val events: Flow<AsrEvent> = _events.asSharedFlow()

    private val sessionLock = Any()
    private val sessionGeneration = AtomicLong(0L)

    @Volatile
    private var webSocket: WebSocket? = null

    @Volatile
    private var currentTaskId: String = ""

    @Volatile
    private var taskStartedDeferred: CompletableDeferred<Unit>? = null

    override suspend fun startSession() {
        val cleanUrl = wsUrl.trim()
        if (cleanUrl.isEmpty() ||
            (!cleanUrl.startsWith("ws://", ignoreCase = true) &&
                !cleanUrl.startsWith("wss://", ignoreCase = true))
        ) {
            throw IllegalStateException("DashScope WebSocket Endpoint 无效（必须以 ws:// 或 wss:// 开头）: $wsUrl")
        }
        PrivateNetworkPolicy.validateUrlOrThrow(cleanUrl)
        val apiKey = apiKeyProvider().trim()
        if (apiKey.isEmpty()) {
            throw IllegalStateException("未配置阿里云 DashScope API Key，无法启动实时语音识别。")
        }
        val cleanModel = modelName.trim()
        if (cleanModel.isEmpty()) {
            throw IllegalStateException("未配置阿里云 DashScope ASR Model 名称，无法启动实时语音识别。")
        }
        cancel()

        val taskId = UUID.randomUUID().toString().replace("-", "")
        val started = CompletableDeferred<Unit>()
        val gen: Long
        synchronized(sessionLock) {
            gen = sessionGeneration.incrementAndGet()
            currentTaskId = taskId
            taskStartedDeferred = started
        }

        val request = Request.Builder()
            .url(cleanUrl)
            .addHeader("Authorization", "Bearer $apiKey")
            .build()

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (sessionGeneration.get() != gen) {
                    closeQuietly(webSocket, "stale_session")
                    return
                }
                val runTask = DashScopeEnvelope(
                    header = DashScopeHeader(action = "run-task", task_id = taskId),
                    payload = DashScopePayload(
                        task_group = "audio",
                        task = "asr",
                        function = "recognition",
                        model = cleanModel,
                        parameters = DashScopeAsrParams(format = "pcm", sample_rate = 16000)
                    )
                )
                webSocket.send(json.encodeToString(runTask))
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (sessionGeneration.get() != gen) return
                handleServerMessage(text, started, expectedGeneration = gen)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (sessionGeneration.get() != gen) return
                val codePrefix = response?.code?.let { "HTTP $it " }.orEmpty()
                val detail = t.message ?: response?.message ?: "未知错误"
                val msg = "DashScope WebSocket 连接失败: $codePrefix$detail"
                if (!started.isCompleted) {
                    started.completeExceptionally(IllegalStateException(msg, t))
                }
                if (sessionGeneration.get() == gen) {
                    _events.tryEmit(AsrEvent.Error(msg, t))
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (sessionGeneration.get() != gen) return
                if (!started.isCompleted && code != 1000) {
                    started.completeExceptionally(
                        IllegalStateException("DashScope 连接异常关闭 ($code): $reason")
                    )
                }
            }
        }

        val ws = httpClient.newWebSocket(request, listener)
        synchronized(sessionLock) {
            if (sessionGeneration.get() != gen) {
                closeQuietly(ws, "cancelled_before_register")
                return
            }
            webSocket = ws
        }

        try {
            withTimeout(handshakeTimeoutMs) {
                started.await()
            }
        } catch (t: Throwable) {
            cancel()
            throw t
        }
    }

    internal fun handleServerMessage(
        text: String,
        started: CompletableDeferred<Unit>? = null,
        expectedGeneration: Long? = null
    ) {
        if (expectedGeneration != null && sessionGeneration.get() != expectedGeneration) {
            return
        }
        val root = try {
            json.parseToJsonElement(text).jsonObject
        } catch (e: SerializationException) {
            val msg = "DashScope 响应 JSON 解析失败: ${e.message}"
            if (started != null && !started.isCompleted) {
                started.completeExceptionally(IllegalStateException(msg, e))
            }
            if (expectedGeneration == null || sessionGeneration.get() == expectedGeneration) {
                _events.tryEmit(AsrEvent.Error(msg, e))
            }
            return
        } catch (e: IllegalArgumentException) {
            val msg = "DashScope 响应结构非 JSON 对象: ${e.message}"
            if (started != null && !started.isCompleted) {
                started.completeExceptionally(IllegalStateException(msg, e))
            }
            if (expectedGeneration == null || sessionGeneration.get() == expectedGeneration) {
                _events.tryEmit(AsrEvent.Error(msg, e))
            }
            return
        }

        if (expectedGeneration != null && sessionGeneration.get() != expectedGeneration) {
            return
        }

        val header = root["header"]?.jsonObject
        val eventName = header?.get("event")?.jsonPrimitive?.contentOrNull.orEmpty()
        when (eventName) {
            "task-started" -> {
                started?.complete(Unit)
            }
            "result-generated" -> {
                val sentence = root["payload"]?.jsonObject
                    ?.get("output")?.jsonObject
                    ?.get("sentence")?.jsonObject
                val recognizedText = sentence?.get("text")?.jsonPrimitive?.contentOrNull.orEmpty()
                val isEnd = sentence?.get("sentence_end")?.jsonPrimitive?.booleanOrNull == true
                if (recognizedText.isNotBlank()) {
                    _events.tryEmit(
                        if (isEnd) AsrEvent.FinalResult(recognizedText)
                        else AsrEvent.PartialResult(recognizedText)
                    )
                }
            }
            "task-failed" -> {
                val errMsg = header?.get("error_message")?.jsonPrimitive?.contentOrNull
                    ?: "DashScope ASR 任务失败"
                val err = IllegalStateException(errMsg)
                if (started != null && !started.isCompleted) {
                    started.completeExceptionally(err)
                }
                _events.tryEmit(AsrEvent.Error(errMsg, err))
            }
        }
    }

    override suspend fun feedAudio(pcm16: ShortArray) {
        val ws = synchronized(sessionLock) { webSocket } ?: return
        val byteBuf = ByteBuffer.allocate(pcm16.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (sample in pcm16) {
            byteBuf.putShort(sample)
        }
        ws.send(byteBuf.array().toByteString())
    }

    override suspend fun finishSession() {
        val ws: WebSocket?
        val taskId: String
        synchronized(sessionLock) {
            ws = webSocket
            taskId = currentTaskId
        }
        if (ws == null || taskId.isEmpty()) return
        val finishTask = DashScopeEnvelope(
            header = DashScopeHeader(action = "finish-task", task_id = taskId),
            payload = DashScopePayload()
        )
        ws.send(json.encodeToString(finishTask))
    }

    /**
     * Tests real WebSocket handshake + `run-task` authentication against DashScope FunASR,
     * then immediately closes the session cleanly.
     */
    suspend fun testConfiguration(): ConnectionTestResult = withContext(Dispatchers.IO) {
        val cleanUrl = wsUrl.trim()
        if (cleanUrl.isEmpty() ||
            (!cleanUrl.startsWith("ws://", ignoreCase = true) &&
                !cleanUrl.startsWith("wss://", ignoreCase = true))
        ) {
            return@withContext ConnectionTestResult(
                success = false,
                latencyMs = 0L,
                message = "DashScope 接口地址无效，必须以 ws:// 或 wss:// 开头"
            )
        }
        try {
            PrivateNetworkPolicy.validateUrlOrThrow(cleanUrl)
        } catch (e: PrivateNetworkPolicyException) {
            return@withContext ConnectionTestResult(
                success = false,
                latencyMs = 0L,
                message = e.message ?: "公网连接禁止明文 ws://，请改用 wss://"
            )
        }
        val apiKey = apiKeyProvider().trim()
        if (apiKey.isEmpty()) {
            return@withContext ConnectionTestResult(
                success = false,
                latencyMs = 0L,
                message = "请先填写阿里云百炼 API Key"
            )
        }
        val cleanModel = modelName.trim()
        if (cleanModel.isEmpty()) {
            return@withContext ConnectionTestResult(
                success = false,
                latencyMs = 0L,
                message = "请先填写阿里云语音模型名称"
            )
        }

        val startMs = System.currentTimeMillis()
        try {
            startSession()
            val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
            ConnectionTestResult(
                success = true,
                latencyMs = elapsed,
                message = "阿里云百炼实时语音连接成功 (${elapsed}ms，模型 $cleanModel)"
            )
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
            val raw = t.message.orEmpty()
            val httpCode = Regex("HTTP\\s+(\\d{3})").find(raw)?.groupValues?.getOrNull(1)?.toIntOrNull()
            val friendly = when {
                httpCode == 401 || raw.contains("401") ||
                    raw.contains("Unauthorized", ignoreCase = true) ||
                    raw.contains("InvalidApiKey", ignoreCase = true) ->
                    "401 鉴权失败：请检查阿里云百炼 API Key 是否正确或已过期"
                raw.contains("timeout", ignoreCase = true) || t is kotlinx.coroutines.TimeoutCancellationException ->
                    "WebSocket 握手超时：请检查网络或代理设置"
                else -> raw.ifBlank { "DashScope 语音连接测试失败" }
            }
            ConnectionTestResult(
                success = false,
                latencyMs = elapsed,
                message = friendly,
                httpCode = httpCode
            )
        } finally {
            cancel()
        }
    }

    override fun cancel() {
        val wsToClose: WebSocket?
        val deferredToCancel: CompletableDeferred<Unit>?
        synchronized(sessionLock) {
            sessionGeneration.incrementAndGet()
            wsToClose = webSocket
            webSocket = null
            currentTaskId = ""
            deferredToCancel = taskStartedDeferred
            taskStartedDeferred = null
        }
        deferredToCancel?.cancel()
        if (wsToClose != null) {
            closeQuietly(wsToClose, "cancelled")
        }
    }

    private fun closeQuietly(ws: WebSocket, reason: String) {
        try {
            ws.close(1000, reason)
        } catch (_: IllegalStateException) {
            // WebSocket already closed or failed.
        }
    }

    companion object {
        const val DEFAULT_WS_URL = "wss://dashscope.aliyuncs.com/api-ws/v1/inference/"
        const val DEFAULT_HANDSHAKE_TIMEOUT_MS = 8_000L

        private val sharedWsClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .followRedirects(false)
                .addInterceptor(PrivateNetworkCleartextInterceptor())
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .pingInterval(20, TimeUnit.SECONDS)
                .build()
        }

        fun defaultWsClient(): OkHttpClient = sharedWsClient
    }
}
