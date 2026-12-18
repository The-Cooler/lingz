package com.gameagent.assistant.core.network

import android.content.SharedPreferences
import com.gameagent.assistant.core.config.AppConfig
import com.gameagent.assistant.core.config.AppConfigStore
import com.gameagent.assistant.core.config.AppConfigValidator
import com.gameagent.assistant.core.config.AsrProvider
import com.gameagent.assistant.core.config.ModelEndpointConfig
import com.gameagent.assistant.core.config.ValidatedConfig
import com.gameagent.assistant.ui.ConfigHelpHints
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class CompactActionProtocolTest {

    private lateinit var server: MockWebServer
    private lateinit var client: OpenAiCompatibleClient
    private val json = Json { ignoreUnknownKeys = true }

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
    fun encodeAndDecode_supportsAllTenFieldsAndAllNineActionsBijectively() {
        val decisions = listOf(
            VlmActionDecision(
                thought = "点开始",
                action = "tap",
                box = listOf(820, 860, 940, 930),
                confidence = 0.95f,
                appendNote = "体力剩85"
            ),
            VlmActionDecision(
                thought = "上滑列表",
                action = "swipe",
                box = listOf(500, 800, 520, 820),
                endBox = listOf(500, 200, 520, 220),
                confidence = 0.91f
            ),
            VlmActionDecision(
                thought = "返回",
                action = "back",
                confidence = 0.99f
            ),
            VlmActionDecision(
                thought = "等加载",
                action = "wait",
                waitMs = 1500L,
                confidence = 0.9f
            ),
            VlmActionDecision(
                thought = "已完成",
                action = "done",
                confidence = 1.0f
            ),
            VlmActionDecision(
                thought = "需标点",
                action = "need_manual_pin",
                confidence = 0.25f
            ),
            VlmActionDecision(
                thought = "验证码",
                action = "take_over",
                confidence = 0.98f
            ),
            VlmActionDecision(
                thought = "翻攻略",
                action = "read_playbook",
                docIds = listOf("daily_mail", "boss_tip"),
                confidence = 0.93f
            ),
            VlmActionDecision(
                thought = "跑快捷",
                action = "call_shortcut",
                shortcutId = "enter_daily_stage",
                shortcutArgs = mapOf("stage_name" to "3", "diff" to "普通"),
                confidence = 0.94f
            ),
            VlmActionDecision(
                thought = "标出奖励",
                action = "reply",
                reply = "每日奖励在右上角信封内",
                box = listOf(840, 45, 955, 145),
                confidence = 0.96f
            ),
            VlmActionDecision(
                thought = "纯文字回复",
                action = "reply",
                reply = "当前体力充足，可以直接挑战",
                box = null,
                confidence = 0.95f
            )
        )

        val expectedCompactActionKeys = listOf(
            "tap", "swipe", "back", "wait", "done", "pin", "takeover", "doc", "sc", "reply", "reply"
        )

        decisions.forEachIndexed { idx, original ->
            val encoded = CompactActionProtocol.encode(original)
            val encodedObj = json.parseToJsonElement(encoded).jsonObject
            assertEquals(expectedCompactActionKeys[idx], encodedObj["a"]?.jsonPrimitive?.content)

            // Ensure standard verbose keys are NOT emitted in compact mode
            assertFalse(encodedObj.containsKey("thought"))
            assertFalse(encodedObj.containsKey("action"))
            assertFalse(encodedObj.containsKey("reply"))
            assertFalse(encodedObj.containsKey("box"))
            assertFalse(encodedObj.containsKey("endBox"))
            assertFalse(encodedObj.containsKey("waitMs"))
            assertFalse(encodedObj.containsKey("confidence"))
            assertFalse(encodedObj.containsKey("docIds"))
            assertFalse(encodedObj.containsKey("shortcutId"))
            assertFalse(encodedObj.containsKey("shortcutArgs"))
            assertFalse(encodedObj.containsKey("appendNote"))

            val decoded = CompactActionProtocol.decodeAndValidate(encoded)
            assertEquals(original, decoded)
        }

        // Verify exact short keys t, a, b, eb, w, c, d, s, args, n are all exercised
        val tapObj = json.parseToJsonElement(CompactActionProtocol.encode(decisions[0])).jsonObject
        assertTrue(tapObj.containsKey("t") && tapObj.containsKey("a") && tapObj.containsKey("b") && tapObj.containsKey("c") && tapObj.containsKey("n"))
        val swipeObj = json.parseToJsonElement(CompactActionProtocol.encode(decisions[1])).jsonObject
        assertTrue(swipeObj.containsKey("eb"))
        val waitObj = json.parseToJsonElement(CompactActionProtocol.encode(decisions[3])).jsonObject
        assertTrue(waitObj.containsKey("w"))
        val docObj = json.parseToJsonElement(CompactActionProtocol.encode(decisions[7])).jsonObject
        assertTrue(docObj.containsKey("d"))
        val scObj = json.parseToJsonElement(CompactActionProtocol.encode(decisions[8])).jsonObject
        assertTrue(scObj.containsKey("s") && scObj.containsKey("args"))
        val replyObj = json.parseToJsonElement(CompactActionProtocol.encode(decisions[9])).jsonObject
        assertTrue(replyObj.containsKey("r") && replyObj.containsKey("b"))
        assertEquals("每日奖励在右上角信封内", replyObj["r"]?.jsonPrimitive?.content)
    }

    @Test
    fun compactTapOutput_staysWithin25TokenBudget() {
        val typicalTap = VlmActionDecision(
            thought = "",
            action = "tap",
            box = listOf(820, 860, 940, 930),
            confidence = 0.95f
        )
        val encoded = CompactActionProtocol.encode(typicalTap)
        assertEquals("""{"a":"tap","b":[820,860,940,930],"c":0.95}""", encoded)
        val tokens = CompactActionProtocol.estimateTokenCount(encoded)
        assertTrue(
            "Typical compact tap must stay <= 25 tokens, actual=$tokens ($encoded)",
            tokens <= CompactActionProtocol.MAX_COMPACT_STEP_TOKEN_BUDGET
        )

        val tapWithShortLabel = CompactActionProtocol.encode(
            typicalTap.copy(thought = "点击开始")
        )
        val tokensWithLabel = CompactActionProtocol.estimateTokenCount(tapWithShortLabel)
        assertTrue(
            "Compact tap with short label should also be <= 25 tokens, actual=$tokensWithLabel ($tapWithShortLabel)",
            tokensWithLabel <= CompactActionProtocol.MAX_COMPACT_STEP_TOKEN_BUDGET
        )
    }

    @Test
    fun decodeAndValidate_sharesStrongTypeValidationAndRejectsStandardLongKeys() {
        val invalidPayloads = listOf(
            // Standard long keys instead of compact short keys
            """{"thought":"点确定","action":"tap","box":[100,200,300,400],"confidence":0.9}""",
            // Standard long action name inside compact "a"
            """{"a":"need_manual_pin","c":0.2}""",
            """{"a":"take_over"}""",
            """{"a":"read_playbook","d":["doc1"]}""",
            """{"a":"call_shortcut","s":"sc1"}""",
            // Coordinate bounds / ordering violations
            """{"a":"tap","b":[100,200,1050,400],"c":0.9}""",
            """{"a":"tap","b":[500,200,400,300],"c":0.9}""",
            """{"a":"tap","b":[100.5,200,300,400]}""",
            // Missing required action fields
            """{"a":"tap"}""",
            """{"a":"swipe","b":[100,200,300,400]}""",
            """{"a":"doc","d":[]}""",
            """{"a":"doc","d":["a","b","c"]}""",
            """{"a":"sc","s":"  "}""",
            """{"a":"wait","w":-10}""",
            """{"a":"done","c":1.5}""",
            """{"a":"reply"}""",
            """{"a":"reply","r":""}""",
            """{"a":"reply","r":"看这里","b":[100,200,1200,400]}""",
            // Malformed JSON
            """{"a":"tap","b":[10,20,30,40]"""
        )

        invalidPayloads.forEach { payload ->
            val err = assertThrows(ActionSchemaValidationException::class.java) {
                CompactActionProtocol.decodeAndValidate(payload)
            }
            assertTrue("Expected non-empty errors for $payload", err.fieldErrors.isNotEmpty())
        }
    }

    @Test
    fun client_switchesCleanlyBetweenStandardAndCompactModesWithoutCrossBreakage() = runTest {
        // 1. Standard mode (compactActionProtocolEnabled = false)
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"choices":[{"message":{"content":"{\"thought\":\"标准格式\",\"action\":\"need_manual_pin\",\"confidence\":0.3}"}}]}"""
            )
        )
        val standardCfg = buildConfig(compactEnabled = false)
        val standardDecision = client.decideNextAction(standardCfg, "IMG", "点确定")
        assertEquals(VlmActionType.NEED_MANUAL_PIN, standardDecision.actionType())
        val standardReqBody = server.takeRequest().body.readUtf8()
        assertTrue(standardReqBody.contains("need_manual_pin"))
        assertFalse(standardReqBody.contains("紧凑输出协议"))

        // 2. Compact mode (compactActionProtocolEnabled = true): retry once and succeed
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"choices":[{"message":{"content":"{\"action\":\"tap\",\"box\":[10,20,30,40]}"}}]}"""
            )
        )
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"choices":[{"message":{"content":"{\"a\":\"pin\",\"c\":0.25,\"t\":\"看不清\"}"}}]}"""
            )
        )
        val compactCfg = buildConfig(compactEnabled = true)
        val compactDecision = client.decideNextAction(compactCfg, "IMG", "点确定")
        assertEquals(VlmActionType.NEED_MANUAL_PIN, compactDecision.actionType())
        assertEquals("看不清", compactDecision.thought)
        assertEquals(0.25f, compactDecision.confidence, 1e-4f)
        val compactReq1 = server.takeRequest().body.readUtf8()
        val compactReq2 = server.takeRequest().body.readUtf8()
        assertTrue(compactReq1.contains("紧凑输出协议"))
        assertTrue(compactReq2.contains("紧凑短键"))
    }

    @Test
    fun client_throwsCompactProtocolIncompatibleExceptionAfterRetriesWithPlainLanguagePrompt() = runTest {
        // Initial + 2 retries all violate compact protocol (e.g. model ignores short keys and outputs long keys)
        repeat(3) {
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"choices":[{"message":{"content":"{\"thought\":\"我不懂短键\",\"action\":\"tap\",\"box\":[100,200,300,400],\"confidence\":0.9}"}}]}"""
                )
            )
        }

        val compactCfg = buildConfig(compactEnabled = true)
        var thrown: CompactProtocolIncompatibleException? = null
        try {
            client.decideNextAction(compactCfg, "IMG", "点开始")
        } catch (e: CompactProtocolIncompatibleException) {
            thrown = e
        }

        assertNotNull(thrown)
        assertEquals(3, server.requestCount)
        val msg = thrown!!.message.orEmpty()
        assertTrue("Prompt should guide user to switch off 紧凑输出协议", msg.contains("紧凑输出协议"))
        assertTrue("Prompt should guide user to switch back to 标准协议", msg.contains("标准协议"))
        assertFalse("Must not expose JSON Schema jargon", msg.contains("JSON Schema", ignoreCase = true))
        assertFalse("Must not expose Token jargon", msg.contains("Token", ignoreCase = true))
        assertFalse("Must not expose OpenAI-Compatible jargon", msg.contains("OpenAI-Compatible", ignoreCase = true))
    }

    @Test
    fun appConfigStore_persistsCompactProtocolFlagWithDefaultFalse() {
        val store = AppConfigStore(InMemorySharedPreferences())
        assertFalse(store.load().compactActionProtocolEnabled)

        val enabledCfg = AppConfig(
            mainModel = ModelEndpointConfig("https://api.openai.com/v1", "sk-test", "gpt-4o", supportsVision = true),
            compactActionProtocolEnabled = true
        )
        store.save(enabledCfg)
        val loaded = store.load()
        assertTrue(loaded.compactActionProtocolEnabled)
        val validated = store.loadValidatedOrThrow()
        assertTrue(validated.compactActionProtocolEnabled)
    }

    @Test
    fun newHelpHints_avoidTechnicalJargon() {
        val f17AndVisionHints = listOf(
            ConfigHelpHints.COMPACT_ACTION_PROTOCOL,
            ConfigHelpHints.VISION_MODEL_SECTION,
            ConfigHelpHints.VISION_BASE_URL,
            ConfigHelpHints.VISION_SUPPORTS_VISION
        )
        val bannedTerms = listOf("JSON Schema", "Token", "OpenAI-Compatible", "RFC1918", "Zip Slip")
        f17AndVisionHints.forEach { hint ->
            assertTrue(hint.summary.length <= 65)
            bannedTerms.forEach { term ->
                assertFalse(
                    "Hint ${hint.key} must not contain jargon '$term'",
                    hint.title.contains(term, ignoreCase = true) || hint.summary.contains(term, ignoreCase = true)
                )
            }
        }
    }

    private fun buildConfig(compactEnabled: Boolean): ValidatedConfig {
        val base = server.url("/v1").toString().trimEnd('/')
        val ep = ModelEndpointConfig(base, "sk-test", "gpt-4o", supportsVision = true)
        return AppConfigValidator.validate(
            AppConfig(
                mainModel = ep,
                asrProvider = AsrProvider.SHERPA_ONNX,
                compactActionProtocolEnabled = compactEnabled
            )
        )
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
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clearAll) data.clear()
                for ((k, v) in pending) {
                    if (v == null) data.remove(k) else data[k] = v
                }
            }
        }
    }
}
