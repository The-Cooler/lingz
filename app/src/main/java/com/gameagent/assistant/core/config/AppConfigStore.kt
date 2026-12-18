package com.gameagent.assistant.core.config

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.gameagent.assistant.core.memory.SensitiveAppBlacklist
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

class AppConfigStore private constructor(
    private val prefsProvider: () -> SharedPreferences
) {

    constructor(context: Context) : this(
        prefsProvider = createEncryptedPrefsProvider(context.applicationContext)
    )

    internal constructor(sharedPreferences: SharedPreferences) : this(
        prefsProvider = { sharedPreferences }
    )

    private val prefs: SharedPreferences by lazy { prefsProvider() }

    fun load(): AppConfig {
        val providerName = prefs.getString(KEY_ASR_PROVIDER, AsrProvider.DASHSCOPE_FUNASR.name)
            ?: AsrProvider.DASHSCOPE_FUNASR.name
        val asrProvider = AsrProvider.entries.firstOrNull { it.name == providerName }
            ?: AsrProvider.DASHSCOPE_FUNASR

        val voiceModeName = prefs.getString(
            KEY_VOICE_MODE,
            VoiceMode.TEXT_ONLY.name
        ) ?: VoiceMode.TEXT_ONLY.name
        val voiceMode = VoiceMode.entries.firstOrNull { it.name == voiceModeName }
            ?: VoiceMode.TEXT_ONLY

        val killSwitchModeName = prefs.getString(
            KEY_KILL_SWITCH_TRIGGER_MODE,
            KillSwitchTriggerMode.VOLUME_DOWN_LONG_PRESS.name
        ) ?: KillSwitchTriggerMode.VOLUME_DOWN_LONG_PRESS.name
        val killSwitchTriggerMode = KillSwitchTriggerMode.entries.firstOrNull { it.name == killSwitchModeName }
            ?: KillSwitchTriggerMode.VOLUME_DOWN_LONG_PRESS

        val touchProfileName = prefs.getString(
            KEY_HUMANIZED_TOUCH_PROFILE,
            HumanizedTouchProfile.STANDARD.name
        ) ?: HumanizedTouchProfile.STANDARD.name
        val humanizedTouchProfile = HumanizedTouchProfile.entries.firstOrNull { it.name == touchProfileName }
            ?: HumanizedTouchProfile.STANDARD

        val themeModeName = prefs.getString(
            KEY_THEME_MODE,
            ThemeMode.FOLLOW_SYSTEM.name
        ) ?: ThemeMode.FOLLOW_SYSTEM.name
        val themeMode = ThemeMode.entries.firstOrNull { it.name == themeModeName }
            ?: ThemeMode.FOLLOW_SYSTEM

        return AppConfig(
            mainModel = ModelEndpointConfig(
                baseUrl = prefs.getString(KEY_MAIN_BASE_URL, "").orEmpty(),
                apiKey = prefs.getString(KEY_MAIN_API_KEY, "").orEmpty(),
                model = prefs.getString(KEY_MAIN_MODEL, "").orEmpty(),
                supportsVision = prefs.getBoolean(KEY_MAIN_SUPPORTS_VISION, true)
            ),
            visionModelEnabled = prefs.getBoolean(KEY_VISION_MODEL_ENABLED, false),
            groundingModel = ModelEndpointConfig(
                baseUrl = prefs.getString(KEY_GROUNDING_BASE_URL, "").orEmpty(),
                apiKey = prefs.getString(KEY_GROUNDING_API_KEY, "").orEmpty(),
                model = prefs.getString(KEY_GROUNDING_MODEL, "").orEmpty(),
                supportsVision = prefs.getBoolean(KEY_GROUNDING_SUPPORTS_VISION, true)
            ),
            voiceMode = voiceMode,
            asrProvider = asrProvider,
            dashscopeWsEndpoint = prefs.getString(
                KEY_DASHSCOPE_WS_ENDPOINT,
                AppConfig.DEFAULT_DASHSCOPE_WS_ENDPOINT
            ).orEmpty().ifBlank { AppConfig.DEFAULT_DASHSCOPE_WS_ENDPOINT },
            dashscopeApiKey = prefs.getString(KEY_DASHSCOPE_API_KEY, "").orEmpty(),
            dashscopeModel = prefs.getString(
                KEY_DASHSCOPE_MODEL,
                AppConfig.DEFAULT_DASHSCOPE_MODEL
            ).orEmpty().ifBlank { AppConfig.DEFAULT_DASHSCOPE_MODEL },
            whisperEndpoint = prefs.getString(
                KEY_WHISPER_ENDPOINT,
                AppConfig.DEFAULT_WHISPER_ENDPOINT
            ).orEmpty().ifBlank { AppConfig.DEFAULT_WHISPER_ENDPOINT },
            whisperApiKey = prefs.getString(KEY_WHISPER_API_KEY, "").orEmpty(),
            whisperModel = prefs.getString(
                KEY_WHISPER_MODEL,
                AppConfig.DEFAULT_WHISPER_MODEL
            ).orEmpty().ifBlank { AppConfig.DEFAULT_WHISPER_MODEL },
            enableAec = prefs.getBoolean(KEY_ENABLE_AEC, true),
            vadSpeechThreshold = prefs.getFloat(
                KEY_VAD_SPEECH_THRESHOLD,
                AppConfig.DEFAULT_VAD_SPEECH_THRESHOLD
            ),
            vadSilenceDurationMs = prefs.getInt(
                KEY_VAD_SILENCE_DURATION_MS,
                AppConfig.DEFAULT_VAD_SILENCE_DURATION_MS
            ),
            killSwitchTriggerMode = killSwitchTriggerMode,
            allowBackgroundAfterSwipeKill = prefs.getBoolean(KEY_ALLOW_BACKGROUND_AFTER_SWIPE_KILL, false),
            humanizedTouchProfile = humanizedTouchProfile,
            onboardingCompleted = prefs.getBoolean(KEY_ONBOARDING_COMPLETED, false),
            sherpaDownloadUrl = prefs.getString(KEY_SHERPA_DOWNLOAD_URL, "").orEmpty(),
            sensitiveAppBlacklist = loadBlacklist(),
            maxStepsPerTask = prefs.getInt(
                KEY_MAX_STEPS_PER_TASK,
                AppConfig.DEFAULT_MAX_STEPS_PER_TASK
            ),
            compactActionProtocolEnabled = prefs.getBoolean(KEY_COMPACT_ACTION_PROTOCOL_ENABLED, false),
            themeMode = themeMode
        )
    }

    fun save(config: AppConfig) {
        prefs.edit()
            .putString(KEY_MAIN_BASE_URL, config.mainModel.baseUrl.trim())
            .putString(KEY_MAIN_API_KEY, config.mainModel.apiKey.trim())
            .putString(KEY_MAIN_MODEL, config.mainModel.model.trim())
            .putBoolean(KEY_MAIN_SUPPORTS_VISION, config.mainModel.supportsVision)
            .putBoolean(KEY_VISION_MODEL_ENABLED, config.visionModelEnabled)
            .putString(KEY_GROUNDING_BASE_URL, config.groundingModel.baseUrl.trim())
            .putString(KEY_GROUNDING_API_KEY, config.groundingModel.apiKey.trim())
            .putString(KEY_GROUNDING_MODEL, config.groundingModel.model.trim())
            .putBoolean(KEY_GROUNDING_SUPPORTS_VISION, config.groundingModel.supportsVision)
            .putString(KEY_VOICE_MODE, config.voiceMode.name)
            .putString(KEY_ASR_PROVIDER, config.asrProvider.name)
            .putString(KEY_DASHSCOPE_WS_ENDPOINT, config.dashscopeWsEndpoint.trim())
            .putString(KEY_DASHSCOPE_API_KEY, config.dashscopeApiKey.trim())
            .putString(KEY_DASHSCOPE_MODEL, config.dashscopeModel.trim())
            .putString(KEY_WHISPER_ENDPOINT, config.whisperEndpoint.trim())
            .putString(KEY_WHISPER_API_KEY, config.whisperApiKey.trim())
            .putString(KEY_WHISPER_MODEL, config.whisperModel.trim())
            .putBoolean(KEY_ENABLE_AEC, config.enableAec)
            .putFloat(KEY_VAD_SPEECH_THRESHOLD, config.vadSpeechThreshold)
            .putInt(KEY_VAD_SILENCE_DURATION_MS, config.vadSilenceDurationMs)
            .putString(KEY_KILL_SWITCH_TRIGGER_MODE, config.killSwitchTriggerMode.name)
            .putBoolean(KEY_ALLOW_BACKGROUND_AFTER_SWIPE_KILL, config.allowBackgroundAfterSwipeKill)
            .putString(KEY_HUMANIZED_TOUCH_PROFILE, config.humanizedTouchProfile.name)
            .putBoolean(KEY_ONBOARDING_COMPLETED, config.onboardingCompleted)
            .putString(KEY_SHERPA_DOWNLOAD_URL, config.sherpaDownloadUrl.trim())
            .putString(
                KEY_SENSITIVE_APP_BLACKLIST,
                BLACKLIST_JSON.encodeToString(
                    ListSerializer(String.serializer()),
                    SensitiveAppBlacklist.normalizeRules(config.sensitiveAppBlacklist)
                )
            )
            .putInt(KEY_MAX_STEPS_PER_TASK, config.maxStepsPerTask)
            .putBoolean(KEY_COMPACT_ACTION_PROTOCOL_ENABLED, config.compactActionProtocolEnabled)
            .putString(KEY_THEME_MODE, config.themeMode.name)
            .apply()
    }

    fun saveVoiceMode(mode: VoiceMode) {
        prefs.edit()
            .putString(KEY_VOICE_MODE, mode.name)
            .apply()
    }

    fun saveAllowBackgroundAfterSwipeKill(allow: Boolean) {
        prefs.edit()
            .putBoolean(KEY_ALLOW_BACKGROUND_AFTER_SWIPE_KILL, allow)
            .apply()
    }

    fun saveHumanizedTouchProfile(profile: HumanizedTouchProfile) {
        prefs.edit()
            .putString(KEY_HUMANIZED_TOUCH_PROFILE, profile.name)
            .apply()
    }

    fun saveOnboardingCompleted(completed: Boolean) {
        prefs.edit()
            .putBoolean(KEY_ONBOARDING_COMPLETED, completed)
            .apply()
    }

    fun saveEnableAec(enableAec: Boolean) {
        prefs.edit()
            .putBoolean(KEY_ENABLE_AEC, enableAec)
            .apply()
    }

    fun saveKillSwitchTriggerMode(mode: KillSwitchTriggerMode) {
        prefs.edit()
            .putString(KEY_KILL_SWITCH_TRIGGER_MODE, mode.name)
            .apply()
    }

    fun saveThemeMode(mode: ThemeMode) {
        prefs.edit()
            .putString(KEY_THEME_MODE, mode.name)
            .apply()
    }

    fun saveVadParams(vadSpeechThreshold: Float, vadSilenceDurationMs: Int) {
        AppConfigValidator.validateVadParamsOrThrow(vadSpeechThreshold, vadSilenceDurationMs)
        prefs.edit()
            .putFloat(KEY_VAD_SPEECH_THRESHOLD, vadSpeechThreshold)
            .putInt(KEY_VAD_SILENCE_DURATION_MS, vadSilenceDurationMs)
            .apply()
    }

    fun saveSensitiveAppBlacklist(rules: List<String>) {
        val normalized = SensitiveAppBlacklist.normalizeRules(rules)
        prefs.edit()
            .putString(
                KEY_SENSITIVE_APP_BLACKLIST,
                BLACKLIST_JSON.encodeToString(ListSerializer(String.serializer()), normalized)
            )
            .apply()
    }

    private fun loadBlacklist(): List<String> {
        if (!prefs.contains(KEY_SENSITIVE_APP_BLACKLIST)) {
            return SensitiveAppBlacklist.DEFAULT_RULES
        }
        val raw = prefs.getString(KEY_SENSITIVE_APP_BLACKLIST, null) ?: return SensitiveAppBlacklist.DEFAULT_RULES
        return try {
            SensitiveAppBlacklist.normalizeRules(
                BLACKLIST_JSON.decodeFromString(ListSerializer(String.serializer()), raw)
            )
        } catch (e: Exception) {
            throw IllegalStateException("敏感应用黑名单配置解析失败: ${e.message}", e)
        }
    }

    fun loadValidatedOrThrow(): ValidatedConfig = AppConfigValidator.validate(load())

    private companion object {
        const val PREFS_FILE_NAME = "game_agent_secure_config"
        const val KEY_MAIN_BASE_URL = "main_base_url"
        const val KEY_MAIN_API_KEY = "main_api_key"
        const val KEY_MAIN_MODEL = "main_model"
        const val KEY_MAIN_SUPPORTS_VISION = "main_supports_vision"
        const val KEY_VISION_MODEL_ENABLED = "vision_model_enabled"
        const val KEY_GROUNDING_BASE_URL = "grounding_base_url"
        const val KEY_GROUNDING_API_KEY = "grounding_api_key"
        const val KEY_GROUNDING_MODEL = "grounding_model"
        const val KEY_GROUNDING_SUPPORTS_VISION = "grounding_supports_vision"
        const val KEY_VOICE_MODE = "voice_mode"
        const val KEY_ASR_PROVIDER = "asr_provider"
        const val KEY_DASHSCOPE_WS_ENDPOINT = "dashscope_ws_endpoint"
        const val KEY_DASHSCOPE_API_KEY = "dashscope_api_key"
        const val KEY_DASHSCOPE_MODEL = "dashscope_model"
        const val KEY_WHISPER_ENDPOINT = "whisper_endpoint"
        const val KEY_WHISPER_API_KEY = "whisper_api_key"
        const val KEY_WHISPER_MODEL = "whisper_model"
        const val KEY_ENABLE_AEC = "enable_aec"
        const val KEY_VAD_SPEECH_THRESHOLD = "vad_speech_threshold"
        const val KEY_VAD_SILENCE_DURATION_MS = "vad_silence_duration_ms"
        const val KEY_KILL_SWITCH_TRIGGER_MODE = "kill_switch_trigger_mode"
        const val KEY_ALLOW_BACKGROUND_AFTER_SWIPE_KILL = "allow_background_after_swipe_kill"
        const val KEY_HUMANIZED_TOUCH_PROFILE = "humanized_touch_profile"
        const val KEY_ONBOARDING_COMPLETED = "onboarding_completed"
        const val KEY_SHERPA_DOWNLOAD_URL = "sherpa_download_url"
        const val KEY_SENSITIVE_APP_BLACKLIST = "sensitive_app_blacklist"
        const val KEY_MAX_STEPS_PER_TASK = "max_steps_per_task"
        const val KEY_COMPACT_ACTION_PROTOCOL_ENABLED = "compact_action_protocol_enabled"
        const val KEY_THEME_MODE = "theme_mode"
        val BLACKLIST_JSON = Json { ignoreUnknownKeys = true }

        fun createEncryptedPrefsProvider(appContext: Context): () -> SharedPreferences = {
            val masterKey = MasterKey.Builder(appContext)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()

            EncryptedSharedPreferences.create(
                appContext,
                PREFS_FILE_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        }
    }
}
