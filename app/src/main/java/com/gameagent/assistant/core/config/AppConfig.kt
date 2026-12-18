package com.gameagent.assistant.core.config

import android.content.res.Configuration
import com.gameagent.assistant.core.memory.SensitiveAppBlacklist
import com.gameagent.assistant.core.network.PrivateNetworkPolicy
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

enum class VoiceMode(
    val displayName: String,
    val description: String
) {
    TEXT_ONLY(
        displayName = "纯文字模式",
        description = "打字发指令，不启用麦克风且零语音模型内存占用"
    ),
    PUSH_TO_TALK(
        displayName = "悬浮胶囊按住说",
        description = "按住悬浮胶囊说话、松开自动识别发送"
    ),
    CONTINUOUS_VAD(
        displayName = "持续监听自动断句",
        description = "持续监听说话并自动断句，随时说话打断当前操作"
    )
}

enum class HumanizedTouchProfile(
    val displayName: String,
    val description: String
) {
    STANDARD(
        displayName = "标准拟人触控",
        description = "自然轻度坐标抖动与标准点击/滑动节奏"
    ),
    CONSERVATIVE(
        displayName = "保守慢速防风控",
        description = "更大随机偏移与更慢稳健节奏，降低风控风险"
    )
}

enum class AsrProvider(val displayName: String) {
    DASHSCOPE_FUNASR("阿里云百炼实时语音"),
    OPENAI_WHISPER_COMPATIBLE("Whisper 兼容语音接口"),
    SHERPA_ONNX("本地离线语音 (Sherpa-ONNX)")
}

enum class KillSwitchTriggerMode(
    val displayName: String,
    val description: String
) {
    VOLUME_DOWN_LONG_PRESS(
        displayName = "音量下键长按 (≥600ms)",
        description = "按住物理音量下键 ≥600ms 触发最高优先级全局急停"
    ),
    VOLUME_DOWN_DOUBLE_PRESS(
        displayName = "音量下键双击 (≤400ms)",
        description = "400ms 内连续按下两次物理音量下键触发最高优先级全局急停"
    )
}

enum class ThemeMode(
    val displayName: String,
    val description: String
) {
    FOLLOW_SYSTEM(
        displayName = "跟随系统",
        description = "自动跟随系统日间与夜间外观，实时同步主界面与悬浮窗配色"
    ),
    LIGHT(
        displayName = "浅色模式",
        description = "固定使用高对比度日间浅色外观"
    ),
    DARK(
        displayName = "深色模式",
        description = "固定使用低眩光夜间深色外观，适合暗光或游戏场景"
    )
}

fun resolveIsDarkTheme(themeMode: ThemeMode, systemNightModeActive: Boolean): Boolean =
    when (themeMode) {
        ThemeMode.FOLLOW_SYSTEM -> systemNightModeActive
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }

fun isSystemDarkMode(uiMode: Int): Boolean =
    (uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

fun isSystemDarkMode(configuration: Configuration?): Boolean =
    configuration != null && isSystemDarkMode(configuration.uiMode)

data class MainModelPreset(
    val id: String,
    val displayName: String,
    val baseUrl: String,
    val defaultModel: String,
    val supportsVision: Boolean = true,
    val defaultApiKeyHint: String = ""
)

object MainModelPresets {
    val ALL: List<MainModelPreset> = listOf(
        MainModelPreset(
            id = "zhipu",
            displayName = "智谱 GLM",
            baseUrl = "https://open.bigmodel.cn/api/paas/v4",
            defaultModel = "glm-4v-plus",
            supportsVision = true
        ),
        MainModelPreset(
            id = "bailian",
            displayName = "阿里百炼 Qwen",
            baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1",
            defaultModel = "qwen-vl-max",
            supportsVision = true
        ),
        MainModelPreset(
            id = "siliconflow",
            displayName = "硅基流动",
            baseUrl = "https://api.siliconflow.cn/v1",
            defaultModel = "Qwen/Qwen2.5-VL-72B-Instruct",
            supportsVision = true
        ),
        MainModelPreset(
            id = "deepseek",
            displayName = "DeepSeek",
            baseUrl = "https://api.deepseek.com/v1",
            defaultModel = "deepseek-chat",
            supportsVision = false
        ),
        MainModelPreset(
            id = "openai",
            displayName = "OpenAI",
            baseUrl = "https://api.openai.com/v1",
            defaultModel = "gpt-4o",
            supportsVision = true
        ),
        MainModelPreset(
            id = "gemini_compat",
            displayName = "Gemini 兼容",
            baseUrl = "https://generativelanguage.googleapis.com/v1beta/openai",
            defaultModel = "gemini-2.5-flash",
            supportsVision = true
        ),
        MainModelPreset(
            id = "ollama",
            displayName = "本地/局域网 Ollama",
            baseUrl = "http://127.0.0.1:11434/v1",
            defaultModel = "qwen2.5vl:7b",
            supportsVision = true,
            defaultApiKeyHint = "ollama"
        ),
        MainModelPreset(
            id = "custom",
            displayName = "自定义",
            baseUrl = "",
            defaultModel = "",
            supportsVision = true
        )
    )
}

data class VisionModelPreset(
    val id: String,
    val displayName: String,
    val baseUrl: String,
    val defaultModel: String
)

object VisionModelPresets {
    val ALL: List<VisionModelPreset> = listOf(
        VisionModelPreset(
            id = "qwen25_vl_bailian",
            displayName = "Qwen2.5-VL (阿里百炼)",
            baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1",
            defaultModel = "qwen2.5-vl-72b-instruct"
        ),
        VisionModelPreset(
            id = "qwen25_vl_siliconflow",
            displayName = "Qwen2.5-VL (硅基流动)",
            baseUrl = "https://api.siliconflow.cn/v1",
            defaultModel = "Qwen/Qwen2.5-VL-7B-Instruct"
        ),
        VisionModelPreset(
            id = "glm_4v",
            displayName = "GLM-4V (智谱)",
            baseUrl = "https://open.bigmodel.cn/api/paas/v4",
            defaultModel = "glm-4v-flash"
        ),
        VisionModelPreset(
            id = "ui_tars",
            displayName = "UI-TARS (硅基流动)",
            baseUrl = "https://api.siliconflow.cn/v1",
            defaultModel = "ByteDance-Seed/UI-TARS-1.5-7B"
        ),
        VisionModelPreset(
            id = "autoglm_phone",
            displayName = "AutoGLM-Phone (智谱)",
            baseUrl = "https://open.bigmodel.cn/api/paas/v4",
            defaultModel = "autoglm-phone"
        ),
        VisionModelPreset(
            id = "ollama_vision",
            displayName = "Ollama (本地/局域网)",
            baseUrl = "http://127.0.0.1:11434/v1",
            defaultModel = "qwen2.5vl:7b"
        ),
        VisionModelPreset(
            id = "vllm_lan",
            displayName = "vLLM (局域网)",
            baseUrl = "http://192.168.1.100:8000/v1",
            defaultModel = "UI-TARS-7B"
        ),
        VisionModelPreset(
            id = "llamacpp_lan",
            displayName = "llama.cpp (局域网)",
            baseUrl = "http://192.168.1.100:8080/v1",
            defaultModel = "AgentCPM-GUI-8B"
        )
    )
}

data class ModelEndpointConfig(
    val baseUrl: String = "",
    val apiKey: String = "",
    val model: String = "",
    val supportsVision: Boolean = true
) {
    fun isAllBlank(): Boolean = baseUrl.isBlank() && apiKey.isBlank() && model.isBlank()
    fun isComplete(): Boolean = baseUrl.isNotBlank() &&
        model.isNotBlank() &&
        (apiKey.isNotBlank() || PrivateNetworkPolicy.isEndpointKeyOptional(baseUrl))
}

data class AppConfig(
    val mainModel: ModelEndpointConfig = ModelEndpointConfig(),
    val visionModelEnabled: Boolean = false,
    val groundingModel: ModelEndpointConfig = ModelEndpointConfig(),
    val voiceMode: VoiceMode = VoiceMode.TEXT_ONLY,
    val asrProvider: AsrProvider = AsrProvider.DASHSCOPE_FUNASR,
    val dashscopeWsEndpoint: String = DEFAULT_DASHSCOPE_WS_ENDPOINT,
    val dashscopeApiKey: String = "",
    val dashscopeModel: String = DEFAULT_DASHSCOPE_MODEL,
    val whisperEndpoint: String = DEFAULT_WHISPER_ENDPOINT,
    val whisperApiKey: String = "",
    val whisperModel: String = DEFAULT_WHISPER_MODEL,
    val enableAec: Boolean = true,
    val vadSpeechThreshold: Float = DEFAULT_VAD_SPEECH_THRESHOLD,
    val vadSilenceDurationMs: Int = DEFAULT_VAD_SILENCE_DURATION_MS,
    val killSwitchTriggerMode: KillSwitchTriggerMode = KillSwitchTriggerMode.VOLUME_DOWN_LONG_PRESS,
    val allowBackgroundAfterSwipeKill: Boolean = false,
    val humanizedTouchProfile: HumanizedTouchProfile = HumanizedTouchProfile.STANDARD,
    val onboardingCompleted: Boolean = false,
    val sherpaDownloadUrl: String = "",
    val sensitiveAppBlacklist: List<String> = SensitiveAppBlacklist.DEFAULT_RULES,
    val maxStepsPerTask: Int = DEFAULT_MAX_STEPS_PER_TASK,
    val compactActionProtocolEnabled: Boolean = false,
    val themeMode: ThemeMode = ThemeMode.FOLLOW_SYSTEM
) {
    companion object {
        const val DEFAULT_DASHSCOPE_WS_ENDPOINT = "wss://dashscope.aliyuncs.com/api-ws/v1/inference/"
        const val DEFAULT_DASHSCOPE_MODEL = "paraformer-realtime-v2"
        const val DEFAULT_WHISPER_ENDPOINT = "https://api.openai.com/v1/audio/transcriptions"
        const val DEFAULT_WHISPER_MODEL = "whisper-1"
        const val DEFAULT_VAD_SPEECH_THRESHOLD = 0.5f
        const val MIN_VAD_SPEECH_THRESHOLD = 0.05f
        const val MAX_VAD_SPEECH_THRESHOLD = 0.95f
        const val DEFAULT_VAD_SILENCE_DURATION_MS = 480
        const val MIN_VAD_SILENCE_DURATION_MS = 160
        const val MAX_VAD_SILENCE_DURATION_MS = 3000
        const val DEFAULT_MAX_STEPS_PER_TASK = 30
        const val MIN_MAX_STEPS_PER_TASK = 1
        const val MAX_MAX_STEPS_PER_TASK = 100
        const val DEFAULT_PRIVATE_ENDPOINT_TIMEOUT_SECONDS = 15
    }
}

data class ValidatedConfig(
    val mainModel: ModelEndpointConfig,
    val effectiveGroundingModel: ModelEndpointConfig,
    val asrProvider: AsrProvider,
    val dashscopeWsEndpoint: String,
    val dashscopeApiKey: String,
    val dashscopeModel: String,
    val enableAec: Boolean,
    val sherpaDownloadUrl: String,
    val visionModelEnabled: Boolean = false,
    val visionModel: ModelEndpointConfig? = null,
    val voiceMode: VoiceMode = VoiceMode.TEXT_ONLY,
    val whisperEndpoint: String = AppConfig.DEFAULT_WHISPER_ENDPOINT,
    val whisperApiKey: String = "",
    val whisperModel: String = AppConfig.DEFAULT_WHISPER_MODEL,
    val vadSpeechThreshold: Float = AppConfig.DEFAULT_VAD_SPEECH_THRESHOLD,
    val vadSilenceDurationMs: Int = AppConfig.DEFAULT_VAD_SILENCE_DURATION_MS,
    val killSwitchTriggerMode: KillSwitchTriggerMode = KillSwitchTriggerMode.VOLUME_DOWN_LONG_PRESS,
    val allowBackgroundAfterSwipeKill: Boolean = false,
    val humanizedTouchProfile: HumanizedTouchProfile = HumanizedTouchProfile.STANDARD,
    val onboardingCompleted: Boolean = false,
    val sensitiveAppBlacklist: List<String> = SensitiveAppBlacklist.DEFAULT_RULES,
    val maxStepsPerTask: Int = AppConfig.DEFAULT_MAX_STEPS_PER_TASK,
    val compactActionProtocolEnabled: Boolean = false,
    val themeMode: ThemeMode = ThemeMode.FOLLOW_SYSTEM
) {
    fun primaryVisionEndpoint(): ModelEndpointConfig =
        if (visionModelEnabled) {
            visionModel ?: effectiveGroundingModel
        } else {
            mainModel
        }

    fun vadSilenceHangoverFrames(frameDurationMs: Int = 32): Int =
        (vadSilenceDurationMs / frameDurationMs.coerceAtLeast(1)).coerceAtLeast(1)
}

class ConfigValidationException(val errors: List<String>) :
    IllegalStateException(errors.joinToString(separator = "\n"))

object AppConfigValidator {

    fun validateOrThrow(config: AppConfig): ValidatedConfig = validate(config)

    fun validateMainModelEndpointOrThrow(endpoint: ModelEndpointConfig): ModelEndpointConfig {
        val errors = mutableListOf<String>()
        validateEndpoint(
            label = "主模型",
            endpoint = endpoint,
            errors = errors
        )
        if (errors.isNotEmpty()) {
            throw ConfigValidationException(errors)
        }
        return endpoint.trimmed()
    }

    fun validate(config: AppConfig): ValidatedConfig {
        val errors = mutableListOf<String>()

        validateEndpoint(
            label = "主模型",
            endpoint = config.mainModel,
            errors = errors
        )

        val configuredVisionModel: ModelEndpointConfig? = if (config.visionModelEnabled) {
            validateEndpoint(
                label = "独立视觉模型",
                endpoint = config.groundingModel,
                errors = errors
            )
            if (!config.groundingModel.supportsVision) {
                errors += "已启用独立视觉模型，但该模型当前未确认支持图像输入，请更换支持看屏的模型或测试连接后再启用。"
            }
            config.groundingModel.trimmed()
        } else {
            if (!config.mainModel.supportsVision) {
                errors += "当前主模型不支持图像输入，且未开启独立视觉模型。请开启「启用独立视觉模型」并完成配置，或更换支持图像输入的主模型。"
            }
            null
        }

        if (config.voiceMode != VoiceMode.TEXT_ONLY) {
            when (config.asrProvider) {
                AsrProvider.DASHSCOPE_FUNASR -> {
                    val wsUrl = config.dashscopeWsEndpoint.trim()
                    if (wsUrl.isEmpty() ||
                        (!wsUrl.startsWith("wss://", ignoreCase = true) && !wsUrl.startsWith("ws://", ignoreCase = true))
                    ) {
                        errors += "DashScope WebSocket Endpoint 必须以 ws:// 或 wss:// 开头。"
                    } else {
                        val wsErr = PrivateNetworkPolicy.validateUrlError(wsUrl)
                        if (wsErr != null) {
                            errors += "DashScope WebSocket Endpoint 安全校验失败：$wsErr"
                        }
                    }
                    if (config.dashscopeApiKey.isBlank()) {
                        errors += "已选择阿里云 DashScope FunASR，但未填写 DashScope API Key。"
                    }
                    if (config.dashscopeModel.isBlank()) {
                        errors += "DashScope ASR Model 名称不能为空。"
                    }
                }
                AsrProvider.OPENAI_WHISPER_COMPATIBLE -> {
                    val whisperUrl = config.whisperEndpoint.trim()
                    if (whisperUrl.isEmpty() ||
                        (!whisperUrl.startsWith("https://", ignoreCase = true) &&
                            !whisperUrl.startsWith("http://", ignoreCase = true))
                    ) {
                        errors += "Whisper 兼容 ASR Endpoint 必须以 http:// 或 https:// 开头。"
                    } else {
                        val whisperErr = PrivateNetworkPolicy.validateUrlError(whisperUrl)
                        if (whisperErr != null) {
                            errors += "Whisper 兼容 ASR Endpoint 安全校验失败：$whisperErr"
                        }
                    }
                    if (config.whisperApiKey.isBlank()) {
                        errors += "已选择 OpenAI Whisper 兼容云端 ASR，但未填写 Whisper API Key。"
                    }
                    if (config.whisperModel.isBlank()) {
                        errors += "Whisper 兼容 ASR Model 名称不能为空。"
                    }
                }
                AsrProvider.SHERPA_ONNX -> Unit
            }
        }

        errors += validateVadParamsErrors(config.vadSpeechThreshold, config.vadSilenceDurationMs)
        if (config.maxStepsPerTask !in AppConfig.MIN_MAX_STEPS_PER_TASK..AppConfig.MAX_MAX_STEPS_PER_TASK) {
            errors += "单任务最大步数必须在 ${AppConfig.MIN_MAX_STEPS_PER_TASK} ~ ${AppConfig.MAX_MAX_STEPS_PER_TASK} 之间。"
        }

        if (errors.isNotEmpty()) {
            throw ConfigValidationException(errors)
        }

        val trimmedMain = config.mainModel.trimmed()
        val effectiveGrounding = configuredVisionModel ?: trimmedMain

        return ValidatedConfig(
            mainModel = trimmedMain,
            effectiveGroundingModel = effectiveGrounding,
            visionModelEnabled = config.visionModelEnabled,
            visionModel = configuredVisionModel,
            voiceMode = config.voiceMode,
            asrProvider = config.asrProvider,
            dashscopeWsEndpoint = config.dashscopeWsEndpoint.trim(),
            dashscopeApiKey = config.dashscopeApiKey.trim(),
            dashscopeModel = config.dashscopeModel.trim(),
            whisperEndpoint = config.whisperEndpoint.trim().trimEnd('/'),
            whisperApiKey = config.whisperApiKey.trim(),
            whisperModel = config.whisperModel.trim(),
            enableAec = config.enableAec,
            vadSpeechThreshold = config.vadSpeechThreshold,
            vadSilenceDurationMs = config.vadSilenceDurationMs,
            killSwitchTriggerMode = config.killSwitchTriggerMode,
            allowBackgroundAfterSwipeKill = config.allowBackgroundAfterSwipeKill,
            humanizedTouchProfile = config.humanizedTouchProfile,
            onboardingCompleted = config.onboardingCompleted,
            sherpaDownloadUrl = config.sherpaDownloadUrl.trim(),
            sensitiveAppBlacklist = SensitiveAppBlacklist.normalizeRules(config.sensitiveAppBlacklist),
            maxStepsPerTask = config.maxStepsPerTask,
            compactActionProtocolEnabled = config.compactActionProtocolEnabled,
            themeMode = config.themeMode
        )
    }

    fun validateVadParamsOrThrow(vadSpeechThreshold: Float, vadSilenceDurationMs: Int) {
        val errors = validateVadParamsErrors(vadSpeechThreshold, vadSilenceDurationMs)
        if (errors.isNotEmpty()) {
            throw ConfigValidationException(errors)
        }
    }

    private fun validateVadParamsErrors(
        vadSpeechThreshold: Float,
        vadSilenceDurationMs: Int
    ): List<String> {
        val errors = mutableListOf<String>()
        if (vadSpeechThreshold.isNaN() ||
            vadSpeechThreshold < AppConfig.MIN_VAD_SPEECH_THRESHOLD ||
            vadSpeechThreshold > AppConfig.MAX_VAD_SPEECH_THRESHOLD
        ) {
            errors += "Silero VAD 灵敏度阈值必须在 ${AppConfig.MIN_VAD_SPEECH_THRESHOLD} ~ ${AppConfig.MAX_VAD_SPEECH_THRESHOLD} 之间。"
        }
        if (vadSilenceDurationMs < AppConfig.MIN_VAD_SILENCE_DURATION_MS ||
            vadSilenceDurationMs > AppConfig.MAX_VAD_SILENCE_DURATION_MS
        ) {
            errors += "Silero VAD 静音断句时长必须在 ${AppConfig.MIN_VAD_SILENCE_DURATION_MS}ms ~ ${AppConfig.MAX_VAD_SILENCE_DURATION_MS}ms 之间。"
        }
        return errors
    }

    private fun validateEndpoint(
        label: String,
        endpoint: ModelEndpointConfig,
        errors: MutableList<String>
    ) {
        val url = endpoint.baseUrl.trim()
        if (url.isEmpty()) {
            errors += "$label BaseURL 不能为空。"
        } else if ((!url.startsWith("https://", ignoreCase = true) &&
                !url.startsWith("http://", ignoreCase = true)) ||
            url.toHttpUrlOrNull() == null
        ) {
            errors += "$label BaseURL 格式无效，必须以 http:// 或 https:// 开头。"
        } else {
            val policyErr = PrivateNetworkPolicy.validateUrlError(url)
            if (policyErr != null) {
                errors += "$label BaseURL 安全校验失败：$policyErr"
            }
        }

        if (endpoint.apiKey.isBlank() && !PrivateNetworkPolicy.isEndpointKeyOptional(url)) {
            errors += "$label API Key 不能为空。"
        }

        if (endpoint.model.isBlank()) {
            errors += "$label Model 名称不能为空。"
        }
    }

    private fun ModelEndpointConfig.trimmed() = copy(
        baseUrl = baseUrl.trim().trimEnd('/'),
        apiKey = apiKey.trim(),
        model = model.trim()
    )
}
