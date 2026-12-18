package com.gameagent.assistant.core.config

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AppConfigValidatorTest {

    @Test
    fun `valid main model with visionModelEnabled false reuses main model`() {
        val config = AppConfig(
            mainModel = ModelEndpointConfig(
                baseUrl = "https://api.openai.com/v1/",
                apiKey = "sk-test",
                model = "gpt-4o",
                supportsVision = true
            ),
            visionModelEnabled = false,
            groundingModel = ModelEndpointConfig(
                baseUrl = "https://unused.example.com/v1",
                apiKey = "sk-unused",
                model = "unused-vision"
            ),
            asrProvider = AsrProvider.DASHSCOPE_FUNASR,
            dashscopeApiKey = "sk-dashscope"
        )

        val validated = AppConfigValidator.validate(config)
        assertFalse(validated.visionModelEnabled)
        assertEquals("https://api.openai.com/v1", validated.mainModel.baseUrl)
        assertEquals(validated.mainModel, validated.effectiveGroundingModel)
        assertEquals(validated.mainModel, validated.primaryVisionEndpoint())
    }

    @Test
    fun `missing required main fields fails loudly`() {
        val config = AppConfig(
            mainModel = ModelEndpointConfig(baseUrl = "", apiKey = "", model = ""),
            asrProvider = AsrProvider.SHERPA_ONNX
        )

        val ex = assertThrows(ConfigValidationException::class.java) {
            AppConfigValidator.validate(config)
        }
        assertTrue(ex.errors.size >= 3)
    }

    @Test
    fun `main model without vision support and visionModelEnabled false fails loudly`() {
        val config = AppConfig(
            mainModel = ModelEndpointConfig(
                baseUrl = "https://api.openai.com/v1",
                apiKey = "sk-main",
                model = "deepseek-r1",
                supportsVision = false
            ),
            visionModelEnabled = false,
            groundingModel = ModelEndpointConfig(),
            asrProvider = AsrProvider.SHERPA_ONNX
        )

        val ex = assertThrows(ConfigValidationException::class.java) {
            AppConfigValidator.validate(config)
        }
        assertTrue(ex.errors.any { it.contains("独立视觉模型") })
    }

    @Test
    fun `validateMainModelEndpointOrThrow rejects invalid url and allows valid text only main model`() {
        val badUrlEx = assertThrows(ConfigValidationException::class.java) {
            AppConfigValidator.validateMainModelEndpointOrThrow(
                ModelEndpointConfig(
                    baseUrl = "api.deepseek.com/v1",
                    apiKey = "sk-ds",
                    model = "deepseek-chat",
                    supportsVision = false
                )
            )
        }
        assertTrue(badUrlEx.errors.any { it.contains("http://") })

        val blankFieldsEx = assertThrows(ConfigValidationException::class.java) {
            AppConfigValidator.validateMainModelEndpointOrThrow(
                ModelEndpointConfig(
                    baseUrl = "https://",
                    apiKey = "",
                    model = ""
                )
            )
        }
        assertEquals(3, blankFieldsEx.errors.size)

        val valid = AppConfigValidator.validateMainModelEndpointOrThrow(
            ModelEndpointConfig(
                baseUrl = "https://api.deepseek.com/v1/",
                apiKey = " sk-ds ",
                model = " deepseek-chat ",
                supportsVision = false
            )
        )
        assertEquals("https://api.deepseek.com/v1", valid.baseUrl)
        assertEquals("sk-ds", valid.apiKey)
        assertEquals("deepseek-chat", valid.model)
        assertFalse(valid.supportsVision)
    }

    @Test
    fun `main model without vision support passes when visionModelEnabled is true and vision model is complete`() {
        val config = AppConfig(
            mainModel = ModelEndpointConfig(
                baseUrl = "https://api.openai.com/v1",
                apiKey = "sk-main",
                model = "deepseek-r1",
                supportsVision = false
            ),
            visionModelEnabled = true,
            groundingModel = ModelEndpointConfig(
                baseUrl = "https://vision.example.com/v1/",
                apiKey = "sk-vision",
                model = "ui-tars-7b",
                supportsVision = true
            ),
            asrProvider = AsrProvider.SHERPA_ONNX
        )

        val validated = AppConfigValidator.validate(config)
        assertFalse(validated.mainModel.supportsVision)
        assertTrue(validated.visionModelEnabled)
        assertNotNull(validated.visionModel)
        assertEquals("https://vision.example.com/v1", validated.primaryVisionEndpoint().baseUrl)
        assertEquals("ui-tars-7b", validated.primaryVisionEndpoint().model)
    }

    @Test
    fun `visionModelEnabled true with blank or non-vision model fails loudly`() {
        val blankEx = assertThrows(ConfigValidationException::class.java) {
            AppConfigValidator.validate(
                AppConfig(
                    mainModel = ModelEndpointConfig(
                        baseUrl = "https://api.openai.com/v1",
                        apiKey = "sk-main",
                        model = "gpt-4o",
                        supportsVision = true
                    ),
                    visionModelEnabled = true,
                    groundingModel = ModelEndpointConfig(),
                    asrProvider = AsrProvider.SHERPA_ONNX
                )
            )
        }
        assertTrue(blankEx.errors.any { it.contains("独立视觉模型") })

        val noVisionEx = assertThrows(ConfigValidationException::class.java) {
            AppConfigValidator.validate(
                AppConfig(
                    mainModel = ModelEndpointConfig(
                        baseUrl = "https://api.openai.com/v1",
                        apiKey = "sk-main",
                        model = "gpt-4o",
                        supportsVision = true
                    ),
                    visionModelEnabled = true,
                    groundingModel = ModelEndpointConfig(
                        baseUrl = "https://api.deepseek.com/v1",
                        apiKey = "sk-ds",
                        model = "deepseek-chat",
                        supportsVision = false
                    ),
                    asrProvider = AsrProvider.SHERPA_ONNX
                )
            )
        }
        assertTrue(noVisionEx.errors.any { it.contains("图像输入") })
    }

    @Test
    fun `visionModelEnabled true routes primary vision exclusively to dedicated vision model`() {
        val config = AppConfig(
            mainModel = ModelEndpointConfig(
                baseUrl = "https://api.openai.com/v1",
                apiKey = "sk-main",
                model = "gpt-4o",
                supportsVision = true
            ),
            visionModelEnabled = true,
            groundingModel = ModelEndpointConfig(
                baseUrl = "https://vision.example.com/v1",
                apiKey = "sk-v",
                model = "qwen2.5-vl-7b",
                supportsVision = true
            ),
            asrProvider = AsrProvider.SHERPA_ONNX
        )

        val validated = AppConfigValidator.validate(config)
        assertTrue(validated.visionModelEnabled)
        assertEquals("qwen2.5-vl-7b", validated.primaryVisionEndpoint().model)
    }

    @Test
    fun `private and loopback http endpoints allow blank apiKey while public https still requires apiKey`() {
        val privateUrls = listOf(
            "http://127.0.0.1:11434/v1",
            "http://localhost:11434/v1",
            "http://192.168.1.100:8000/v1",
            "http://10.0.0.8:8080/v1",
            "http://172.16.5.20:8000/v1",
            "http://100.64.12.34:11434/v1",
            "http://workstation.local:11434/v1"
        )
        privateUrls.forEach { url ->
            val validated = AppConfigValidator.validate(
                AppConfig(
                    mainModel = ModelEndpointConfig(baseUrl = url, apiKey = "", model = "qwen2.5vl:7b", supportsVision = true),
                    asrProvider = AsrProvider.SHERPA_ONNX
                )
            )
            assertEquals("", validated.mainModel.apiKey)
            assertTrue(validated.mainModel.isComplete())
        }

        val publicEx = assertThrows(ConfigValidationException::class.java) {
            AppConfigValidator.validate(
                AppConfig(
                    mainModel = ModelEndpointConfig(baseUrl = "https://api.openai.com/v1", apiKey = "", model = "gpt-4o", supportsVision = true),
                    asrProvider = AsrProvider.SHERPA_ONNX
                )
            )
        }
        assertTrue(publicEx.errors.any { it.contains("API Key") })
    }

    @Test
    fun `partial grounding model config fails loudly when visionModelEnabled is true`() {
        val config = AppConfig(
            mainModel = ModelEndpointConfig(
                baseUrl = "https://api.openai.com/v1",
                apiKey = "sk-test",
                model = "gpt-4o"
            ),
            visionModelEnabled = true,
            groundingModel = ModelEndpointConfig(
                baseUrl = "https://grounding.example.com/v1",
                apiKey = "",
                model = ""
            ),
            asrProvider = AsrProvider.SHERPA_ONNX
        )

        val ex = assertThrows(ConfigValidationException::class.java) {
            AppConfigValidator.validate(config)
        }
        assertTrue(ex.errors.any { it.contains("独立视觉模型") })
    }

    @Test
    fun `default config uses text only voice mode and passes with blank asr keys`() {
        val defaults = AppConfig()
        assertEquals(VoiceMode.TEXT_ONLY, defaults.voiceMode)
        assertFalse(defaults.allowBackgroundAfterSwipeKill)
        assertEquals(HumanizedTouchProfile.STANDARD, defaults.humanizedTouchProfile)
        assertFalse(defaults.onboardingCompleted)

        val textOnlyConfig = AppConfig(
            mainModel = ModelEndpointConfig(
                baseUrl = "https://open.bigmodel.cn/api/paas/v4",
                apiKey = "sk-main",
                model = "glm-4v-plus",
                supportsVision = true
            ),
            asrProvider = AsrProvider.DASHSCOPE_FUNASR,
            dashscopeApiKey = "",
            whisperApiKey = ""
        )

        val validated = AppConfigValidator.validateOrThrow(textOnlyConfig)
        assertEquals(VoiceMode.TEXT_ONLY, validated.voiceMode)
    }

    @Test
    fun `dashscope asr without key fails loudly when voice mode is enabled`() {
        val pttConfig = AppConfig(
            mainModel = ModelEndpointConfig(
                baseUrl = "https://api.openai.com/v1",
                apiKey = "sk-test",
                model = "gpt-4o"
            ),
            voiceMode = VoiceMode.PUSH_TO_TALK,
            asrProvider = AsrProvider.DASHSCOPE_FUNASR,
            dashscopeApiKey = ""
        )

        val ex = assertThrows(ConfigValidationException::class.java) {
            AppConfigValidator.validateOrThrow(pttConfig)
        }
        assertTrue(ex.errors.any { it.contains("DashScope") })
    }

    @Test
    fun `dashscope asr with invalid ws endpoint or blank model fails loudly in continuous vad`() {
        val config = AppConfig(
            mainModel = ModelEndpointConfig(
                baseUrl = "https://api.openai.com/v1",
                apiKey = "sk-test",
                model = "gpt-4o"
            ),
            voiceMode = VoiceMode.CONTINUOUS_VAD,
            asrProvider = AsrProvider.DASHSCOPE_FUNASR,
            dashscopeWsEndpoint = "http://invalid-scheme",
            dashscopeApiKey = "sk-ds",
            dashscopeModel = ""
        )

        val ex = assertThrows(ConfigValidationException::class.java) {
            AppConfigValidator.validateOrThrow(config)
        }
        assertTrue(ex.errors.any { it.contains("WebSocket Endpoint") })
        assertTrue(ex.errors.any { it.contains("ASR Model") })
    }

    @Test
    fun `whisper compatible cloud asr missing required fields fails loudly in voice mode`() {
        val config = AppConfig(
            mainModel = ModelEndpointConfig(
                baseUrl = "https://api.openai.com/v1",
                apiKey = "sk-test",
                model = "gpt-4o"
            ),
            voiceMode = VoiceMode.PUSH_TO_TALK,
            asrProvider = AsrProvider.OPENAI_WHISPER_COMPATIBLE,
            whisperEndpoint = "ftp://bad.endpoint/transcriptions",
            whisperApiKey = "",
            whisperModel = ""
        )

        val ex = assertThrows(ConfigValidationException::class.java) {
            AppConfigValidator.validateOrThrow(config)
        }
        assertTrue(ex.errors.any { it.contains("Whisper 兼容 ASR Endpoint") })
        assertTrue(ex.errors.any { it.contains("Whisper API Key") })
        assertTrue(ex.errors.any { it.contains("Whisper 兼容 ASR Model") })
    }

    @Test
    fun `valid whisper compatible cloud asr passes validation`() {
        val config = AppConfig(
            mainModel = ModelEndpointConfig(
                baseUrl = "https://api.siliconflow.cn/v1",
                apiKey = "sk-main",
                model = "Qwen/Qwen2.5-VL-72B-Instruct"
            ),
            asrProvider = AsrProvider.OPENAI_WHISPER_COMPATIBLE,
            whisperEndpoint = "https://api.siliconflow.cn/v1/audio/transcriptions/",
            whisperApiKey = "sk-whisper",
            whisperModel = "FunAudioLLM/SenseVoiceSmall",
            enableAec = false,
            vadSpeechThreshold = 0.65f,
            vadSilenceDurationMs = 640
        )

        val validated = AppConfigValidator.validate(config)
        assertEquals(AsrProvider.OPENAI_WHISPER_COMPATIBLE, validated.asrProvider)
        assertEquals("https://api.siliconflow.cn/v1/audio/transcriptions", validated.whisperEndpoint)
        assertEquals("sk-whisper", validated.whisperApiKey)
        assertEquals("FunAudioLLM/SenseVoiceSmall", validated.whisperModel)
        assertFalse(validated.enableAec)
        assertEquals(0.65f, validated.vadSpeechThreshold, 1e-5f)
        assertEquals(640, validated.vadSilenceDurationMs)
        assertEquals(20, validated.vadSilenceHangoverFrames())
    }

    @Test
    fun `out of range vad threshold or silence duration fails loudly`() {
        val config = AppConfig(
            mainModel = ModelEndpointConfig(
                baseUrl = "https://api.openai.com/v1",
                apiKey = "sk-test",
                model = "gpt-4o"
            ),
            asrProvider = AsrProvider.SHERPA_ONNX,
            vadSpeechThreshold = 1.2f,
            vadSilenceDurationMs = 50
        )

        val ex = assertThrows(ConfigValidationException::class.java) {
            AppConfigValidator.validate(config)
        }
        assertTrue(ex.errors.any { it.contains("灵敏度阈值") })
        assertTrue(ex.errors.any { it.contains("静音断句时长") })
    }

    @Test
    fun `main model presets cover all eight providers and vision presets are valid`() {
        val ids = MainModelPresets.ALL.map { it.id }.toSet()
        assertEquals(
            setOf("zhipu", "bailian", "siliconflow", "deepseek", "openai", "gemini_compat", "ollama", "custom"),
            ids
        )
        MainModelPresets.ALL.filter { it.id != "custom" }.forEach { preset ->
            assertTrue(
                preset.baseUrl.startsWith("http://") || preset.baseUrl.startsWith("https://")
            )
            assertTrue(preset.defaultModel.isNotBlank())
        }
        val deepseek = MainModelPresets.ALL.first { it.id == "deepseek" }
        assertFalse(deepseek.supportsVision)

        assertTrue(VisionModelPresets.ALL.size >= 4)
        VisionModelPresets.ALL.forEach { vp ->
            assertTrue(vp.baseUrl.startsWith("https://") || vp.baseUrl.startsWith("http://"))
            assertTrue(vp.defaultModel.isNotBlank())
        }
    }

    @Test
    fun `config store round trip persists all fields cleanly`() {
        val prefs = InMemorySharedPreferences()
        val store = AppConfigStore(prefs)

        val original = AppConfig(
            mainModel = ModelEndpointConfig(
                baseUrl = "https://open.bigmodel.cn/api/paas/v4",
                apiKey = "sk-zhipu",
                model = "glm-4-plus",
                supportsVision = false
            ),
            visionModelEnabled = true,
            groundingModel = ModelEndpointConfig(
                baseUrl = "https://api.siliconflow.cn/v1",
                apiKey = "sk-sf",
                model = "Qwen/Qwen2.5-VL-7B-Instruct",
                supportsVision = true
            ),
            voiceMode = VoiceMode.CONTINUOUS_VAD,
            asrProvider = AsrProvider.OPENAI_WHISPER_COMPATIBLE,
            dashscopeWsEndpoint = "wss://custom.dashscope.local/ws",
            dashscopeApiKey = "sk-ds",
            dashscopeModel = "paraformer-realtime-v2",
            whisperEndpoint = "https://api.siliconflow.cn/v1/audio/transcriptions",
            whisperApiKey = "sk-wh",
            whisperModel = "FunAudioLLM/SenseVoiceSmall",
            enableAec = false,
            vadSpeechThreshold = 0.4f,
            vadSilenceDurationMs = 768,
            killSwitchTriggerMode = KillSwitchTriggerMode.VOLUME_DOWN_DOUBLE_PRESS,
            allowBackgroundAfterSwipeKill = true,
            humanizedTouchProfile = HumanizedTouchProfile.CONSERVATIVE,
            onboardingCompleted = true,
            themeMode = ThemeMode.DARK
        )

        store.save(original)
        val loaded = store.load()
        assertEquals(original, loaded)
        val validated = store.loadValidatedOrThrow()
        assertTrue(validated.visionModelEnabled)
        assertEquals(VoiceMode.CONTINUOUS_VAD, validated.voiceMode)
        assertEquals("Qwen/Qwen2.5-VL-7B-Instruct", validated.primaryVisionEndpoint().model)
        assertEquals(0.4f, validated.vadSpeechThreshold, 1e-5f)
        assertEquals(768, validated.vadSilenceDurationMs)
        assertEquals(KillSwitchTriggerMode.VOLUME_DOWN_DOUBLE_PRESS, validated.killSwitchTriggerMode)
        assertTrue(validated.allowBackgroundAfterSwipeKill)
        assertEquals(HumanizedTouchProfile.CONSERVATIVE, validated.humanizedTouchProfile)
        assertTrue(validated.onboardingCompleted)
        assertEquals(ThemeMode.DARK, validated.themeMode)
    }

    @Test
    fun `saveKillSwitchTriggerMode persists mode changes cleanly`() {
        val store = AppConfigStore(InMemorySharedPreferences())
        assertEquals(KillSwitchTriggerMode.VOLUME_DOWN_LONG_PRESS, store.load().killSwitchTriggerMode)

        store.saveKillSwitchTriggerMode(KillSwitchTriggerMode.VOLUME_DOWN_DOUBLE_PRESS)
        assertEquals(KillSwitchTriggerMode.VOLUME_DOWN_DOUBLE_PRESS, store.load().killSwitchTriggerMode)

        store.saveKillSwitchTriggerMode(KillSwitchTriggerMode.VOLUME_DOWN_LONG_PRESS)
        assertEquals(KillSwitchTriggerMode.VOLUME_DOWN_LONG_PRESS, store.load().killSwitchTriggerMode)
    }

    @Test
    fun `blank config store loadValidatedOrThrow fails loudly on main model even in text only mode`() {
        val emptyStore = AppConfigStore(InMemorySharedPreferences())
        val ex = assertThrows(ConfigValidationException::class.java) {
            emptyStore.loadValidatedOrThrow()
        }
        assertTrue(ex.errors.any { it.contains("主模型 BaseURL") })
        assertTrue(ex.errors.any { it.contains("主模型 API Key") })
        assertTrue(ex.errors.any { it.contains("主模型 Model") })
        assertFalse(ex.errors.any { it.contains("DashScope") })
    }

    @Test
    fun `saveVadParams persists valid vad settings without requiring api keys and rejects invalid range`() {
        val store = AppConfigStore(InMemorySharedPreferences())

        store.saveVadParams(vadSpeechThreshold = 0.35f, vadSilenceDurationMs = 640)
        val loaded = store.load()
        assertEquals(0.35f, loaded.vadSpeechThreshold, 1e-5f)
        assertEquals(640, loaded.vadSilenceDurationMs)

        // Startup validation must still Fail-Loud when API keys are unconfigured
        assertThrows(ConfigValidationException::class.java) {
            store.loadValidatedOrThrow()
        }

        // Out-of-range VAD params must Fail-Loud on saveVadParams
        assertThrows(ConfigValidationException::class.java) {
            store.saveVadParams(vadSpeechThreshold = 0.01f, vadSilenceDurationMs = 50)
        }
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = linkedMapOf<String, Any?>()

        override fun getAll(): MutableMap<String, *> = data.toMutableMap()
        override fun getString(key: String, defValue: String?): String? = data[key] as? String ?: defValue
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String): Boolean = data.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = linkedMapOf<String, Any?>()
            private var clearAll = false

            override fun putString(key: String, value: String?) = apply { pending[key] = value }
            override fun putStringSet(key: String, values: MutableSet<String>?) = apply { pending[key] = values }
            override fun putInt(key: String, value: Int) = apply { pending[key] = value }
            override fun putLong(key: String, value: Long) = apply { pending[key] = value }
            override fun putFloat(key: String, value: Float) = apply { pending[key] = value }
            override fun putBoolean(key: String, value: Boolean) = apply { pending[key] = value }
            override fun remove(key: String) = apply { pending[key] = null }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun apply() {
                if (clearAll) data.clear()
                for ((k, v) in pending) {
                    if (v == null) data.remove(k) else data[k] = v
                }
            }
        }
    }
}
