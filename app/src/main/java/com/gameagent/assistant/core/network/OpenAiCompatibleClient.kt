package com.gameagent.assistant.core.network

import com.gameagent.assistant.core.config.AppConfig
import com.gameagent.assistant.core.config.ModelEndpointConfig
import com.gameagent.assistant.core.config.ValidatedConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.CRC32
import java.util.zip.Deflater
import kotlin.coroutines.resume

data class ConnectionTestResult(
    val success: Boolean,
    val latencyMs: Long,
    val message: String,
    val httpCode: Int? = null,
    val supportsVision: Boolean? = null,
    val visionProbeDetail: String? = null
)

/**
 * Direct OpenAI-Compatible VLM & Visual Grounding client.
 * Supports single-switch exclusive vision routing, single-image sliding context pruning,
 * and immediate Call cancellation for full-duplex Barge-in.
 */
class OpenAiCompatibleClient(
    private val httpClient: OkHttpClient = defaultHttpClient()
) {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        isLenient = true
    }

    private val activeCall = AtomicReference<Call?>(null)

    private val routingExecutor = VisionRoutingExecutor(
        requestDecisionWithOptions = { endpoint, screenshot, intent, historySummary, uiTreeSummary, slidingContext, memoryPromptContext, options ->
            requestDecisionFromEndpoint(
                endpoint = endpoint,
                screenshotBase64Jpeg = screenshot,
                userIntent = intent,
                historySummary = historySummary,
                uiTreeSummary = uiTreeSummary,
                slidingContext = slidingContext,
                memoryPromptContext = memoryPromptContext,
                options = options
            )
        },
        requestGroundingWithOptions = { endpoint, screenshot, targetDescription, options ->
            locateTarget(
                groundingEndpoint = endpoint,
                screenshotBase64Jpeg = screenshot,
                targetDescription = targetDescription,
                options = options
            )
        }
    )

    fun cancelInFlight() {
        activeCall.getAndSet(null)?.cancel()
        httpClient.dispatcher.cancelAll()
    }

    /**
     * Two-step connectivity & multimodal probe against an OpenAI-Compatible `/chat/completions` endpoint:
     * 1. Minimal text request to verify reachability, auth, and model name;
     * 2. 16x16 pure-red RGB PNG probe to verify real multimodal image transmission & recognition
     *    (detecting both 4xx image rejection and silent gateway `image_url` stripping).
     */
    suspend fun testConnection(endpoint: ModelEndpointConfig): ConnectionTestResult {
        val trimmedBaseUrl = endpoint.baseUrl.trim().trimEnd('/')
        val trimmedApiKey = endpoint.apiKey.trim()
        val trimmedModel = endpoint.model.trim()

        if (trimmedBaseUrl.isEmpty()) {
            return ConnectionTestResult(success = false, latencyMs = 0L, message = "请先填写接口地址")
        }
        if (!trimmedBaseUrl.startsWith("http://", ignoreCase = true) &&
            !trimmedBaseUrl.startsWith("https://", ignoreCase = true)
        ) {
            return ConnectionTestResult(
                success = false,
                latencyMs = 0L,
                message = "接口地址必须以 http:// 或 https:// 开头"
            )
        }
        val targetUrl = "$trimmedBaseUrl/chat/completions".toHttpUrlOrNull()
            ?: return ConnectionTestResult(
                success = false,
                latencyMs = 0L,
                message = "接口地址格式不合法，请检查后重试"
            )
        val policyError = PrivateNetworkPolicy.validateUrlError(trimmedBaseUrl)
        if (policyError != null) {
            return ConnectionTestResult(
                success = false,
                latencyMs = 0L,
                message = policyError
            )
        }
        val isPrivateEndpoint = PrivateNetworkPolicy.isPrivateOrLoopbackEndpoint(trimmedBaseUrl)
        if (trimmedApiKey.isEmpty() && !PrivateNetworkPolicy.isEndpointKeyOptional(trimmedBaseUrl)) {
            return ConnectionTestResult(success = false, latencyMs = 0L, message = "请先填写 API Key")
        }
        if (trimmedModel.isEmpty()) {
            return ConnectionTestResult(success = false, latencyMs = 0L, message = "请先填写模型名称")
        }

        return withContext(Dispatchers.IO) {
            val totalStartNs = System.nanoTime()
            fun elapsedSince(startNs: Long): Long =
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs).coerceAtLeast(0L)

            // Step 1: Minimal text connectivity & auth check
            val textPayload = OpenAiChatRequest(
                model = trimmedModel,
                messages = listOf(
                    OpenAiMessage(
                        role = "user",
                        content = listOf(OpenAiContentPart(type = "text", text = "请只回复OK"))
                    )
                ),
                temperature = 0.0,
                maxTokens = 16
            )
            val textProbe = executeProbeCall(
                targetUrl = targetUrl,
                apiKey = trimmedApiKey,
                isPrivateEndpoint = isPrivateEndpoint,
                payload = textPayload
            )
            if (textProbe is ProbeCallOutcome.NetworkFailure) {
                return@withContext ConnectionTestResult(
                    success = false,
                    latencyMs = elapsedSince(totalStartNs),
                    message = textProbe.message
                )
            }
            if (textProbe is ProbeCallOutcome.HttpFailure) {
                val msg = when (textProbe.httpCode) {
                    401, 403 -> if (isPrivateEndpoint && trimmedApiKey.isEmpty()) {
                        "访问受限（HTTP ${textProbe.httpCode}），该本地/局域网服务可能设置了访问密钥，请补填 API Key"
                    } else {
                        "密钥无效或无访问权限（HTTP ${textProbe.httpCode}）"
                    }
                    404 -> "接口地址或模型名「$trimmedModel」不存在（HTTP 404）"
                    429 -> "账户余额不足或请求频率受限（HTTP 429）"
                    in 500..599 -> "模型服务商暂时不可用（HTTP ${textProbe.httpCode}）"
                    else -> "连接失败（HTTP ${textProbe.httpCode}）"
                }
                return@withContext ConnectionTestResult(
                    success = false,
                    latencyMs = textProbe.latencyMs,
                    message = msg,
                    httpCode = textProbe.httpCode
                )
            }
            if (textProbe is ProbeCallOutcome.ParseFailure) {
                return@withContext ConnectionTestResult(
                    success = false,
                    latencyMs = textProbe.latencyMs,
                    message = textProbe.message,
                    httpCode = textProbe.httpCode
                )
            }

            val step1Success = textProbe as ProbeCallOutcome.Success
            val step1Latency = step1Success.latencyMs

            // Step 2: 16x16 pure-red PNG multimodal probe
            val visionPayload = OpenAiChatRequest(
                model = trimmedModel,
                messages = listOf(
                    OpenAiMessage(
                        role = "user",
                        content = listOf(
                            OpenAiContentPart(
                                type = "text",
                                text = "请直接回答这张纯色图片的颜色名称，只需输出颜色词。"
                            ),
                            OpenAiContentPart(
                                type = "image_url",
                                imageUrl = OpenAiImageUrl(url = "data:image/png;base64,$RED_16X16_PNG_BASE64")
                            )
                        )
                    )
                ),
                temperature = 0.0,
                maxTokens = 16
            )
            val visionProbe = executeProbeCall(
                targetUrl = targetUrl,
                apiKey = trimmedApiKey,
                isPrivateEndpoint = isPrivateEndpoint,
                payload = visionPayload
            )
            val totalLatencyMs = elapsedSince(totalStartNs)

            when (visionProbe) {
                is ProbeCallOutcome.Success -> {
                    val reply = visionProbe.content.trim()
                    if (isRedColorRecognitionReply(reply)) {
                        ConnectionTestResult(
                            success = true,
                            latencyMs = totalLatencyMs,
                            message = "连接成功（${totalLatencyMs} ms），已确认支持图像输入",
                            httpCode = 200,
                            supportsVision = true,
                            visionProbeDetail = "16×16 纯红图像识别通过：$reply"
                        )
                    } else {
                        ConnectionTestResult(
                            success = true,
                            latencyMs = totalLatencyMs,
                            message = "文本连通正常（${step1Latency} ms），但疑似网关未透传图像或模型未识别图像（可手动覆盖开关）",
                            httpCode = 200,
                            supportsVision = false,
                            visionProbeDetail = "未识别为红色（回复：${reply.take(40)}）"
                        )
                    }
                }
                is ProbeCallOutcome.HttpFailure -> {
                    if (visionProbe.httpCode in 400..499) {
                        ConnectionTestResult(
                            success = true,
                            latencyMs = totalLatencyMs,
                            message = "文本连通正常（${step1Latency} ms），但当前模型不支持图像输入（HTTP ${visionProbe.httpCode}）",
                            httpCode = 200,
                            supportsVision = false,
                            visionProbeDetail = "HTTP ${visionProbe.httpCode} 拒收图像参数"
                        )
                    } else {
                        ConnectionTestResult(
                            success = true,
                            latencyMs = totalLatencyMs,
                            message = "文本连通正常（${step1Latency} ms），但图像能力探测返回服务端异常（HTTP ${visionProbe.httpCode}），可重试或手动确认",
                            httpCode = 200,
                            supportsVision = null,
                            visionProbeDetail = "图像探测 HTTP ${visionProbe.httpCode}"
                        )
                    }
                }
                is ProbeCallOutcome.ParseFailure -> {
                    ConnectionTestResult(
                        success = true,
                        latencyMs = totalLatencyMs,
                        message = "文本连通正常（${step1Latency} ms），但疑似网关未透传图像或模型未识别图像（可手动覆盖开关）",
                        httpCode = 200,
                        supportsVision = false,
                        visionProbeDetail = visionProbe.message
                    )
                }
                is ProbeCallOutcome.NetworkFailure -> {
                    ConnectionTestResult(
                        success = true,
                        latencyMs = totalLatencyMs,
                        message = "文本连通正常（${step1Latency} ms），但图像能力探测失败（${visionProbe.message}），可重试或手动确认",
                        httpCode = 200,
                        supportsVision = null,
                        visionProbeDetail = visionProbe.message
                    )
                }
            }
        }
    }

    private sealed class ProbeCallOutcome {
        data class Success(val latencyMs: Long, val content: String) : ProbeCallOutcome()
        data class HttpFailure(val latencyMs: Long, val httpCode: Int) : ProbeCallOutcome()
        data class ParseFailure(val latencyMs: Long, val httpCode: Int, val message: String) : ProbeCallOutcome()
        data class NetworkFailure(val latencyMs: Long, val message: String) : ProbeCallOutcome()
    }

    private suspend fun executeProbeCall(
        targetUrl: okhttp3.HttpUrl,
        apiKey: String,
        isPrivateEndpoint: Boolean,
        payload: OpenAiChatRequest
    ): ProbeCallOutcome {
        val bodyText = json.encodeToString(payload)
        val reqBuilder = Request.Builder()
            .url(targetUrl)
            .addHeader("Content-Type", "application/json")
        if (apiKey.isNotBlank()) {
            reqBuilder.addHeader("Authorization", "Bearer $apiKey")
        }
        val request = reqBuilder.post(bodyText.toRequestBody(JSON_MEDIA_TYPE)).build()

        val startNs = System.nanoTime()
        fun elapsedMs(): Long = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs).coerceAtLeast(0L)

        return suspendCancellableCoroutine { cont ->
            val call = httpClient.newCall(request)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (call.isCanceled() || cont.isCancelled || !cont.isActive) return
                    val message = when {
                        e is PrivateNetworkPolicyException -> e.message ?: "公网地址禁止明文传输"
                        isPrivateEndpoint && e is SocketTimeoutException ->
                            "本地/局域网连接超时：请确认同一 Wi-Fi、服务已监听 0.0.0.0（而非仅 127.0.0.1），并在电脑防火墙放行端口"
                        isPrivateEndpoint && (e is UnknownHostException || e is ConnectException) ->
                            "无法连接本地/局域网服务：请检查 IP 与端口是否正确，确认服务已监听 0.0.0.0 且电脑防火墙已放行该端口"
                        isPrivateEndpoint ->
                            "本地/局域网连接失败（${e.message ?: "网络不可达"}）：请确认服务已监听 0.0.0.0 并在防火墙放行对应端口"
                        e is SocketTimeoutException -> "连接超时，请检查网络或代理设置"
                        e is UnknownHostException || e is ConnectException -> "无法连接服务器，请检查接口地址与网络"
                        else -> "无法连接服务器：${e.message ?: "请检查网络状态"}"
                    }
                    cont.resume(ProbeCallOutcome.NetworkFailure(elapsedMs(), message))
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { resp ->
                        if (call.isCanceled() || cont.isCancelled || !cont.isActive) return
                        val latencyMs = elapsedMs()
                        val respBody = try {
                            resp.body?.string().orEmpty()
                        } catch (e: IOException) {
                            if (call.isCanceled() || cont.isCancelled || !cont.isActive) return
                            cont.resume(
                                ProbeCallOutcome.NetworkFailure(
                                    latencyMs,
                                    "读取响应失败：${e.message ?: "连接中断"}"
                                )
                            )
                            return
                        }
                        val code = resp.code
                        if (!resp.isSuccessful) {
                            cont.resume(ProbeCallOutcome.HttpFailure(latencyMs, code))
                            return
                        }
                        val parsed = try {
                            json.decodeFromString(OpenAiChatResponse.serializer(), respBody)
                        } catch (_: SerializationException) {
                            cont.resume(
                                ProbeCallOutcome.ParseFailure(
                                    latencyMs = latencyMs,
                                    httpCode = code,
                                    message = "响应格式异常，请确认接口地址正确且兼容标准对话格式"
                                )
                            )
                            return
                        }
                        val content = parsed.choices.firstOrNull()?.message?.content
                        if (content.isNullOrBlank()) {
                            cont.resume(
                                ProbeCallOutcome.ParseFailure(
                                    latencyMs = latencyMs,
                                    httpCode = code,
                                    message = "服务返回空回复，请检查模型名称是否正确"
                                )
                            )
                            return
                        }
                        cont.resume(ProbeCallOutcome.Success(latencyMs, content))
                    }
                }
            })
        }
    }

    suspend fun decideNextAction(
        config: ValidatedConfig,
        screenshotBase64Jpeg: String,
        userIntent: String,
        historySummary: String = "",
        uiTreeSummary: String = "",
        slidingContext: SlidingVisualContext? = null,
        memoryPromptContext: String = ""
    ): VlmActionDecision = routingExecutor.decideNextAction(
        config = config,
        screenshotBase64Jpeg = screenshotBase64Jpeg,
        userIntent = userIntent,
        historySummary = historySummary,
        uiTreeSummary = uiTreeSummary,
        slidingContext = slidingContext,
        memoryPromptContext = memoryPromptContext
    )

    private suspend fun requestDecisionFromEndpoint(
        endpoint: ModelEndpointConfig,
        screenshotBase64Jpeg: String,
        userIntent: String,
        historySummary: String,
        uiTreeSummary: String,
        slidingContext: SlidingVisualContext?,
        memoryPromptContext: String,
        options: DecisionRequestOptions = DecisionRequestOptions()
    ): VlmActionDecision {
        val systemPrompt = if (options.useCompactProtocol) {
            CompactActionProtocol.buildCompactSystemPrompt()
        } else {
            """
                你是手机 GUI 智能体。请根据当前屏幕截图（以及常规 App 附带的精简无障碍控件树）和用户指令，结合本轮历史文本对话记录，输出下一步动作的严格 JSON 对象（不要包含 Markdown 代码块之外的多余文字）。
                坐标严格使用 [0..1000] 归一化整数数组 [x1, y1, x2, y2]（满足 x1 <= x2, y1 <= y2），严禁输出绝对像素坐标。
                允许的 action 值: "tap", "swipe", "back", "wait", "done", "reply", "need_manual_pin", "take_over", "read_playbook", "call_shortcut"。
                当用户询问画面信息、寻找目标位置或仅需对话解答而不需要点击执行时，请返回 action="reply"，在必填字段 "reply" 中直接回答用户；若需要指出目标位置，可同时提供可选 "box": [x1, y1, x2, y2] 在屏幕上高亮框选标注（绝不执行点击），无需标出位置时 "box" 填 null。
                其他动作（如 tap/swipe/done 等）也可在可选 "reply" 中附带简短阶段反馈，无需时填 null。
                多轮问答时请结合历史轮次中的用户提问与助手文本回复，并仅依据当前最新一帧截图判断实时画面。
                需要返回上一页时可使用 action="back"。
                若上下文提供可用操作攻略目录且你需要详细步骤，请先返回 action="read_playbook" 并附带 "docIds": ["doc_id"]（单次最多 2 篇）。
                若上下文提供可用快捷动作列表且符合当前任务，请优先返回 action="call_shortcut" 并附带 "shortcutId" 与 "shortcutArgs" 一步执行。
                可选字段 "appendNote"（<= 80 字，仅记录后续跨页仍需记住的关键事实如体力/目标价格/已选状态，严禁写入密码、验证码、银行卡等隐私，不需要时填 null）。
                严格 JSON Schema:
                {
                  "thought": "当前处于副本结算页，需要点击继续按钮",
                  "action": "tap",
                  "reply": null,
                  "box": [720, 800, 920, 900],
                  "endBox": null,
                  "waitMs": 1000,
                  "confidence": 0.92,
                  "docIds": null,
                  "shortcutId": null,
                  "shortcutArgs": null,
                  "appendNote": null
                }
                重要安全约束：
                1. 当定位置信度过低（< 0.45）或找不到目标控件时，必须显式返回 action="need_manual_pin"，严禁盲猜坐标点击；
                2. 当遇到验证码、人脸验证、登录认证、支付确认或高风险弹窗需要人工操作时，必须显式返回 action="take_over" 并说明原因，严禁盲猜点击。
            """.trimIndent()
        }

        val userText = buildString {
            append("用户指令: ").append(userIntent)
            if (slidingContext == null && historySummary.isNotBlank()) {
                append("\n近期操作上下文: ").append(historySummary)
            }
            if (memoryPromptContext.isNotBlank()) {
                append("\n").append(memoryPromptContext)
            }
            if (uiTreeSummary.isNotBlank()) {
                append("\n当前界面精简无障碍控件树 (bounds 为 [0..1000]):\n").append(uiTreeSummary)
            }
        }

        val initialMessages = slidingContext?.buildMessages(
            systemPrompt = systemPrompt,
            currentUserText = userText,
            currentScreenshotBase64Jpeg = screenshotBase64Jpeg
        ) ?: buildSingleTurnMessages(
            systemPrompt = systemPrompt,
            userText = userText,
            screenshotBase64Jpeg = screenshotBase64Jpeg
        )

        var attemptMessages = initialMessages
        for (attempt in 0..MAX_SCHEMA_RETRIES) {
            val rawContent = executeChatCompletionWithMessages(
                endpoint = endpoint,
                messages = attemptMessages
            )
            try {
                return if (options.useCompactProtocol) {
                    CompactActionProtocol.decodeAndValidate(rawContent)
                } else {
                    ActionSchemaValidator.validateAndDecodeDecision(rawContent)
                }
            } catch (err: ActionSchemaValidationException) {
                if (attempt >= MAX_SCHEMA_RETRIES) {
                    if (options.useCompactProtocol) {
                        throw CompactProtocolIncompatibleException(
                            fieldErrors = err.fieldErrors,
                            lastRawResponse = rawContent,
                            cause = err
                        )
                    }
                    throw ActionSchemaValidationException(
                        fieldErrors = err.fieldErrors,
                        message = "VLM 连续 ${MAX_SCHEMA_RETRIES + 1} 次输出未通过动作格式校验：${err.message}\n最后原始响应: $rawContent",
                        cause = err
                    )
                }
                val repairInstruction = if (options.useCompactProtocol) {
                    CompactActionProtocol.buildCompactRepairInstruction(err.message.orEmpty())
                } else {
                    buildString {
                        append("你上一次输出的 JSON 未通过严格格式校验：").append(err.message)
                        append("\n请修复上述字段错误，仅输出一个符合 Schema 的合法 JSON 对象（坐标必须为 [0..1000] 整数且 x1<=x2, y1<=y2）。")
                    }
                }
                val repairParts = buildList {
                    add(OpenAiContentPart(type = "text", text = repairInstruction))
                    if (screenshotBase64Jpeg.isNotBlank()) {
                        add(
                            OpenAiContentPart(
                                type = "image_url",
                                imageUrl = OpenAiImageUrl(url = "data:image/jpeg;base64,$screenshotBase64Jpeg")
                            )
                        )
                    }
                }
                attemptMessages = attemptMessages +
                    OpenAiMessage(role = "assistant", content = listOf(OpenAiContentPart(type = "text", text = rawContent))) +
                    OpenAiMessage(role = "user", content = repairParts)
            }
        }
        throw IllegalStateException("VLM 决策格式校验重试异常终止")
    }

    suspend fun locateTarget(
        groundingEndpoint: ModelEndpointConfig,
        screenshotBase64Jpeg: String,
        targetDescription: String,
        options: GroundingRequestOptions = GroundingRequestOptions()
    ): GroundingOnlyResult {
        val systemPrompt = if (options.isZoomCrop) {
            """
                你是精细视觉定位模型。输入图像是从原始高分辨率屏幕以粗定位点为中心裁剪放大后的局部图（600x600），图上叠加了 10x10 淡色定位网格（每格代表 100 个归一化单位，刻度范围 0..1000）。
                请在该局部放大图坐标系 [0..1000] 内精确给出目标的中心包围盒 box，并如实评估置信度 confidence（[0.0, 1.0]）；若在局部图内仍无法看清或找不到目标，请输出低置信度（< 0.45）。
                严格遵守 0 <= x1 <= x2 <= 1000, 0 <= y1 <= y2 <= 1000，仅输出严格 JSON:
                {"box":[450,450,550,550],"confidence":0.94,"thought":"局部网格精定位"}
            """.trimIndent()
        } else {
            """
                你是 Visual Grounding 定位模型。请根据目标描述在截图中定位控件的归一化坐标框 [0..1000]。
                严格遵守 0 <= x1 <= x2 <= 1000, 0 <= y1 <= y2 <= 1000，严禁输出绝对像素坐标。
                仅输出严格 JSON:
                {"box":[100,200,300,280],"confidence":0.95,"thought":"目标位置"}
            """.trimIndent()
        }
        val userText = if (options.isZoomCrop) {
            "请在这张局部放大网格图中精确定位目标: $targetDescription"
        } else {
            "请定位目标: $targetDescription"
        }

        return executeGroundingWithRetry(
            endpoint = groundingEndpoint,
            systemPrompt = systemPrompt,
            userText = userText,
            screenshotBase64Jpeg = screenshotBase64Jpeg,
            options = options
        )
    }

    suspend fun locateZoomCropTarget(
        config: ValidatedConfig,
        zoomedCropBase64Jpeg: String,
        targetDescription: String
    ): GroundingOnlyResult = routingExecutor.locateZoomCropTarget(
        config = config,
        zoomedCropBase64Jpeg = zoomedCropBase64Jpeg,
        targetDescription = targetDescription
    )

    private suspend fun executeGroundingWithRetry(
        endpoint: ModelEndpointConfig,
        systemPrompt: String,
        userText: String,
        screenshotBase64Jpeg: String,
        options: GroundingRequestOptions = GroundingRequestOptions()
    ): GroundingOnlyResult {
        var attemptMessages = buildSingleTurnMessages(
            systemPrompt = systemPrompt,
            userText = userText,
            screenshotBase64Jpeg = screenshotBase64Jpeg
        )
        for (attempt in 0..MAX_SCHEMA_RETRIES) {
            val rawContent = executeChatCompletionWithMessages(
                endpoint = endpoint,
                messages = attemptMessages
            )
            try {
                return ActionSchemaValidator.validateAndDecodeGrounding(rawContent)
            } catch (err: ActionSchemaValidationException) {
                if (attempt >= MAX_SCHEMA_RETRIES) {
                    throw ActionSchemaValidationException(
                        fieldErrors = err.fieldErrors,
                        message = "局部精定位连续 ${MAX_SCHEMA_RETRIES + 1} 次输出格式非法：${err.message}\n最后原始响应: $rawContent",
                        cause = err
                    )
                }
                val repairInstruction = "精定位输出格式错误：${err.message}\n请仅输出严格 JSON：{\"box\":[x1,y1,x2,y2],\"confidence\":0.95,\"thought\":\"...\"}"
                val repairParts = buildList {
                    add(OpenAiContentPart(type = "text", text = repairInstruction))
                    if (screenshotBase64Jpeg.isNotBlank()) {
                        add(
                            OpenAiContentPart(
                                type = "image_url",
                                imageUrl = OpenAiImageUrl(url = "data:image/jpeg;base64,$screenshotBase64Jpeg")
                            )
                        )
                    }
                }
                attemptMessages = attemptMessages +
                    OpenAiMessage(role = "assistant", content = listOf(OpenAiContentPart(type = "text", text = rawContent))) +
                    OpenAiMessage(role = "user", content = repairParts)
            }
        }
        throw IllegalStateException("局部精定位格式校验重试异常终止")
    }

    suspend fun summarizeAppMemory(
        config: ValidatedConfig,
        summaryPromptText: String
    ): String {
        val systemPrompt = """
            你是手机应用操作记忆整理助手。请基于本次纯文本操作轨迹与目标应用已有目录，提炼可复用的操作攻略、避坑提示或界面布局常识。
            强制规范：
            1. 先合并再新建：优先复用已有目录中的 docId 原地更新（op="update"），禁止为单次琐碎点击新建碎片文档；
            2. 篇幅上限：summary 严格 <= 30 字，每篇 content 严格 <= 500 字，overviewUpdate 严格 <= 400 字；
            3. 隐私限制：严禁输出任何手机号、身份证号、邮箱、银行卡号、账户余额或交易金额、密码、验证码、API Key/Token、聊天原文、收货地址或联系人真实姓名；
            4. 仅输出严格 JSON 对象，格式如下：
            {
              "overviewUpdate": "可选：应用主界面与底部栏布局常识（无明显更新可填 null）",
              "tips": ["可选：简短实用的避坑提示"],
              "playbooks": [
                {
                  "op": "update",
                  "docId": "claim_mail",
                  "title": "领取邮箱奖励",
                  "summary": "从主界面右上角进邮箱一键领取",
                  "keywords": ["邮箱", "领奖"],
                  "content": "1. 在主界面点击右上角信封图标；\n2. 点击左下角一键领取按钮。"
                }
              ]
            }
        """.trimIndent()
        val rawContent = executeChatCompletion(
            endpoint = config.mainModel,
            systemPrompt = systemPrompt,
            userText = summaryPromptText,
            screenshotBase64Jpeg = null
        )
        return extractJsonObject(rawContent)
    }

    suspend fun distillParameterizedShortcut(
        config: ValidatedConfig,
        distillPromptText: String
    ): String {
        val systemPrompt = """
            你是参数化快捷动作蒸馏助手。请基于清洗后的纯文本操作轨迹，判断该流程是否可模板化为可复用快捷动作，并抽离动态参数（arguments）与每步参数映射（argumentsMap，支持动态参数名与固定字面常量混合）。
            强制规范：
            1. 严格不超过 12 步；若轨迹高度偶发、不可复用或依赖强随机内容，请返回 {"shouldCreate":false,"reason":"...","shortcut":null}；
            2. 动态参数（如关卡名、搜索关键词、数量）写入 "arguments": ["arg_name"]，并在对应步骤 "argumentsMap" 中将值填为 "arg_name" 或 "{{arg_name}}"；固定不变的值直接写字面常量；
            3. 隐私限制：严禁输出任何手机号、身份证号、邮箱、银行卡号、余额金额、密码、验证码、API Key/Token、聊天正文或真实姓名；
            4. 仅输出严格 JSON 对象，格式如下：
            {
              "shouldCreate": true,
              "reason": "固定导航与参数化选择流程",
              "shortcut": {
                "id": "enter_daily_stage",
                "name": "进入指定日常关卡",
                "intentKeywords": ["日常", "副本", "关卡"],
                "precondition": "处于游戏主界面",
                "entryNodeIds": ["n_home"],
                "arguments": ["stage_name"],
                "steps": [
                  {
                    "sourceStepOrder": 1,
                    "actionType": "tap",
                    "selector": { "text": null, "desc": null },
                    "argumentsMap": {},
                    "waitMs": 800
                  },
                  {
                    "sourceStepOrder": 2,
                    "actionType": "tap",
                    "selector": { "text": "{{stage_name}}", "desc": null },
                    "argumentsMap": { "target": "stage_name", "difficulty": "普通" },
                    "waitMs": 800
                  }
                ]
              }
            }
        """.trimIndent()
        val rawContent = executeChatCompletion(
            endpoint = config.mainModel,
            systemPrompt = systemPrompt,
            userText = distillPromptText,
            screenshotBase64Jpeg = null
        )
        return extractJsonObject(rawContent)
    }

    suspend fun induceTrajectoryGraph(
        config: ValidatedConfig,
        trajectorySummaryJson: String
    ): String {
        val systemPrompt = """
            你是轨迹蒸馏编译器助手。请将以下游戏操作轨迹去重并归纳为声明式状态转移图 JSON。
            严格输出 JSON，格式如下（每个节点必须通过 source_step_index 精确指向原始轨迹的 stepIndex）：
            {
              "name": "副本循环",
              "timeout_ms": 25000,
              "entry_node_id": "node_start",
              "nodes": [
                {
                  "id": "node_start",
                  "name": "开始挑战",
                  "source_step_index": 1,
                  "ocr_roi": null,
                  "ocr_regex": null,
                  "wait_ms_after": 600,
                  "next_node_ids": ["node_battle"]
                }
              ]
            }
        """.trimIndent()
        val rawContent = executeChatCompletion(
            endpoint = config.mainModel,
            systemPrompt = systemPrompt,
            userText = trajectorySummaryJson,
            screenshotBase64Jpeg = null
        )
        return extractJsonObject(rawContent)
    }

    suspend fun proposeHotPatch(
        config: ValidatedConfig,
        screenshotBase64Jpeg: String,
        pipelineJson: String,
        userInstruction: String,
        failedNodeId: String,
        failureReason: String = "",
        uiTreeSummary: String = "",
        recoveryActionSummary: String = "",
        currentFingerprintSummary: String = ""
    ): String {
        val systemPrompt = """
            你是手机 GUI 脚本异常自愈与增量热修专家。本地状态机在节点 "$failedNodeId" 触发 on_error 异常。
            约束规则：
            1. 严禁重写整份工程代码、严禁输出 Kotlin/JS/Python 代码、严禁修改非目标 pipelineId 的任何任务包；
            2. 严禁保留导致失效的旧规则在更新规则之前（对失效节点必须原地替换选择器、模板或指纹）；
            3. 新增 [JumpBack] 中断节点时应指明 attach_to_parent_node_id 或 global=true；
            4. 仅输出严格 JSON 对象，格式如下：
            {
              "patch_summary": "调低阈值、刷新指纹并添加关闭广告弹窗 JumpBack",
              "patch_ops": {
                "upsert_pipeline_nodes": [],
                "add_jump_back_nodes": [
                  {
                    "node": {
                      "id": "jb_close_ad",
                      "name": "关闭弹窗",
                      "matcherType": "TEMPLATE",
                      "roi": [800, 40, 980, 200],
                      "templatePath": null,
                      "greenMask": false,
                      "threshold": 0.78,
                      "next": [],
                      "jumpBack": [],
                      "waitFreezesMs": 0,
                      "action": "tap",
                      "actionBox": [840, 70, 940, 160],
                      "waitMs": 500
                    },
                    "attach_to_parent_node_id": "$failedNodeId",
                    "global": false
                  }
                ],
                "remove_node_ids": [],
                "threshold_adjustments": {"$failedNodeId": 0.72},
                "wait_adjustments": {"$failedNodeId": 1200},
                "wait_freezes_adjustments": {"$failedNodeId": 800},
                "recrop_templates": [{"node_id": "$failedNodeId", "new_box": {"x1":720,"y1":800,"x2":920,"y2":900}, "new_threshold": 0.78, "green_mask": false}],
                "refresh_fingerprints": [],
                "entry_node_id": null,
                "timeout_ms": null
              }
            }
        """.trimIndent()
        val effectiveScreenshot = if (config.mainModel.supportsVision && screenshotBase64Jpeg.isNotBlank()) {
            screenshotBase64Jpeg
        } else {
            null
        }
        val userText = buildString {
            append("失败节点 ID: ").append(failedNodeId)
            if (failureReason.isNotBlank()) {
                append("\n失败原因: ").append(failureReason)
            }
            if (recoveryActionSummary.isNotBlank()) {
                append("\n阶段1一次性现场接管动作上下文: ").append(recoveryActionSummary)
            }
            append("\n用户修复要求: ").append(userInstruction)
            if (uiTreeSummary.isNotBlank()) {
                append("\n当前精简无障碍控件树 (bounds 为 [0..1000]):\n").append(uiTreeSummary)
            }
            if (currentFingerprintSummary.isNotBlank()) {
                append("\n当前页面结构指纹摘要: ").append(currentFingerprintSummary)
            }
            if (!config.mainModel.supportsVision) {
                append("\n注意：当前主模型不支持视觉图像输入 (supportsVision=false)，请依据当前 Pipeline JSON、精简控件树与阶段1接管上下文生成增量补丁。")
            }
            append("\n当前目标 Pipeline JSON:\n").append(pipelineJson)
        }
        val rawContent = executeChatCompletion(
            endpoint = config.mainModel,
            systemPrompt = systemPrompt,
            userText = userText,
            screenshotBase64Jpeg = effectiveScreenshot
        )
        return extractJsonObject(rawContent)
    }

    private fun buildSingleTurnMessages(
        systemPrompt: String,
        userText: String,
        screenshotBase64Jpeg: String?
    ): List<OpenAiMessage> {
        val userParts = buildList {
            add(OpenAiContentPart(type = "text", text = userText))
            if (!screenshotBase64Jpeg.isNullOrBlank()) {
                add(
                    OpenAiContentPart(
                        type = "image_url",
                        imageUrl = OpenAiImageUrl(url = "data:image/jpeg;base64,$screenshotBase64Jpeg")
                    )
                )
            }
        }
        return listOf(
            OpenAiMessage(
                role = "system",
                content = listOf(OpenAiContentPart(type = "text", text = systemPrompt))
            ),
            OpenAiMessage(
                role = "user",
                content = userParts
            )
        )
    }

    private suspend fun executeChatCompletion(
        endpoint: ModelEndpointConfig,
        systemPrompt: String,
        userText: String,
        screenshotBase64Jpeg: String?
    ): String = executeChatCompletionWithMessages(
        endpoint = endpoint,
        messages = buildSingleTurnMessages(
            systemPrompt = systemPrompt,
            userText = userText,
            screenshotBase64Jpeg = screenshotBase64Jpeg
        )
    )

    private suspend fun executeChatCompletionWithMessages(
        endpoint: ModelEndpointConfig,
        messages: List<OpenAiMessage>
    ): String = withContext(Dispatchers.IO) {
        val sanitizedMessages = SlidingVisualContext.pruneHistoricalImages(messages)
        val requestPayload = OpenAiChatRequest(
            model = endpoint.model,
            messages = sanitizedMessages
        )

        val bodyText = json.encodeToString(requestPayload)
        val url = "${endpoint.baseUrl.trimEnd('/')}/chat/completions"
        PrivateNetworkPolicy.requireAllowedUrl(url)
        val isPrivateEndpoint = PrivateNetworkPolicy.isPrivateOrLoopbackEndpoint(url)
        val effectiveKey = endpoint.apiKey.trim()
        val requestBuilder = Request.Builder()
            .url(url)
            .addHeader("Content-Type", "application/json")
        if (effectiveKey.isNotEmpty()) {
            requestBuilder.addHeader("Authorization", "Bearer $effectiveKey")
        }
        val request = requestBuilder
            .post(bodyText.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        val call = httpClient.newCall(request)
        activeCall.set(call)
        try {
            call.execute().use { response ->
                val respBody = response.body?.string().orEmpty()
                if (call.isCanceled()) {
                    throw CancellationException("请求已被语音打断 (Barge-in) 取消")
                }
                if (!response.isSuccessful) {
                    throw OpenAiApiException(response.code, respBody)
                }
                val parsed = try {
                    json.decodeFromString(OpenAiChatResponse.serializer(), respBody)
                } catch (err: SerializationException) {
                    throw IllegalStateException("模型接口响应格式异常，请确认服务端返回格式正确", err)
                }
                val content = parsed.choices.firstOrNull()?.message?.content
                if (content.isNullOrBlank()) {
                    throw IllegalStateException("模型接口返回空内容: $respBody")
                }
                content
            }
        } catch (e: IOException) {
            if (call.isCanceled()) {
                throw CancellationException("请求已被语音打断 (Barge-in) 取消", e)
            }
            if (e is PrivateNetworkPolicyException) {
                throw e
            }
            if (isPrivateEndpoint) {
                throw IllegalStateException(
                    "本地/局域网模型请求失败（${endpoint.baseUrl}）：${e.message}。请确认服务已监听 0.0.0.0 并在防火墙放行对应端口。",
                    e
                )
            }
            throw IllegalStateException("网络请求失败 (${endpoint.baseUrl}): ${e.message}", e)
        } finally {
            activeCall.compareAndSet(call, null)
        }
    }

    internal fun extractJsonObject(raw: String): String =
        ActionSchemaValidator.extractJsonObject(raw)

    companion object {
        const val MAX_SCHEMA_RETRIES = 2
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        private val DENIAL_PHRASES = listOf(
            "看不到", "无法看到", "没有看到", "未看到", "没收到", "没有收到", "未收到",
            "未提供", "没有提供", "无图片", "没有图片", "没有图像", "看不到图片",
            "无法查看", "不能识别", "无法识别", "纯文本", "不支持图像", "不支持图片",
            "无法读取图片", "cannot see", "can't see", "no image", "don't see",
            "unable to view", "unable to see", "not provided", "without an image",
            "text-only", "cannot view"
        )
        private val RED_CHINESE_REGEX = Regex("[红赤朱]")
        private val RED_ENGLISH_REGEX = Regex("""\b(red|crimson|scarlet|vermilion|ruby)\b""", RegexOption.IGNORE_CASE)

        internal val RED_16X16_PNG_BYTES: ByteArray by lazy { buildSolidRed16x16PngBytes() }
        internal val RED_16X16_PNG_BASE64: String by lazy {
            Base64.getEncoder().encodeToString(RED_16X16_PNG_BYTES)
        }

        internal fun isRedColorRecognitionReply(rawReply: String): Boolean {
            val cleaned = rawReply.trim()
            if (cleaned.isEmpty()) return false
            val lower = cleaned.lowercase()
            if (DENIAL_PHRASES.any { lower.contains(it) }) {
                return false
            }
            return RED_CHINESE_REGEX.containsMatchIn(cleaned) || RED_ENGLISH_REGEX.containsMatchIn(lower)
        }

        internal fun buildSolidRed16x16PngBytes(): ByteArray {
            val width = 16
            val height = 16
            val rowSize = 1 + width * 3
            val raw = ByteArray(rowSize * height)
            for (y in 0 until height) {
                val rowStart = y * rowSize
                raw[rowStart] = 0 // filter type 0 (None)
                for (x in 0 until width) {
                    val px = rowStart + 1 + x * 3
                    raw[px] = 0xFF.toByte()
                    raw[px + 1] = 0x00
                    raw[px + 2] = 0x00
                }
            }

            val compressedOut = ByteArrayOutputStream()
            val deflater = Deflater(Deflater.DEFAULT_COMPRESSION)
            try {
                deflater.setInput(raw)
                deflater.finish()
                val buf = ByteArray(1024)
                while (!deflater.finished()) {
                    val count = deflater.deflate(buf)
                    if (count > 0) {
                        compressedOut.write(buf, 0, count)
                    }
                }
            } finally {
                deflater.end()
            }
            val idatData = compressedOut.toByteArray()

            val ihdrOut = ByteArrayOutputStream(13)
            DataOutputStream(ihdrOut).use { dos ->
                dos.writeInt(width)
                dos.writeInt(height)
                dos.writeByte(8) // bit depth
                dos.writeByte(2) // color type: RGB
                dos.writeByte(0) // compression method
                dos.writeByte(0) // filter method
                dos.writeByte(0) // interlace method
            }
            val ihdrData = ihdrOut.toByteArray()

            val pngOut = ByteArrayOutputStream()
            pngOut.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
            writePngChunk(pngOut, byteArrayOf('I'.code.toByte(), 'H'.code.toByte(), 'D'.code.toByte(), 'R'.code.toByte()), ihdrData)
            writePngChunk(pngOut, byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), 'A'.code.toByte(), 'T'.code.toByte()), idatData)
            writePngChunk(pngOut, byteArrayOf('I'.code.toByte(), 'E'.code.toByte(), 'N'.code.toByte(), 'D'.code.toByte()), ByteArray(0))
            return pngOut.toByteArray()
        }

        private fun writePngChunk(out: ByteArrayOutputStream, typeBytes: ByteArray, data: ByteArray) {
            val crc = CRC32().apply {
                update(typeBytes)
                update(data)
            }
            val dos = DataOutputStream(out)
            dos.writeInt(data.size)
            dos.write(typeBytes)
            dos.write(data)
            dos.writeInt(crc.value.toInt())
        }

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .followRedirects(false)
            .addInterceptor(PrivateNetworkCleartextInterceptor())
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }
}
