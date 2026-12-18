package com.gameagent.assistant.core.network

import android.content.SharedPreferences
import com.gameagent.assistant.core.config.AppConfig
import com.gameagent.assistant.core.config.AppConfigStore
import com.gameagent.assistant.core.config.AppConfigValidator
import com.gameagent.assistant.core.config.AsrProvider
import com.gameagent.assistant.core.config.ConfigValidationException
import com.gameagent.assistant.core.config.ModelEndpointConfig
import com.gameagent.assistant.core.config.VisionModelPresets
import com.gameagent.assistant.service.audio.DashScopeFunAsrRecognizer
import com.gameagent.assistant.service.audio.OpenAiWhisperRecognizer
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

class PrivateNetworkPolicyAndLanRoutingTest {

    private lateinit var lanServer: MockWebServer
    private lateinit var cloudServer: MockWebServer
    private lateinit var client: OpenAiCompatibleClient
    private val json = Json { ignoreUnknownKeys = true }

    @Before
    fun setUp() {
        lanServer = MockWebServer()
        lanServer.start()
        cloudServer = MockWebServer()
        cloudServer.start()
        client = OpenAiCompatibleClient()
    }

    @After
    fun tearDown() {
        lanServer.shutdown()
        cloudServer.shutdown()
    }

    @Test
    fun privateNetworkPolicy_allowsPrivateRfc1918CgnatLoopbackLocalAndHttpsAndBlocksPublicCleartext() {
        val allowedUrls = listOf(
            "https://api.openai.com/v1",
            "wss://dashscope.aliyuncs.com/api-ws/v1/inference/",
            "http://10.0.0.1:11434/v1",
            "http://10.255.255.254:8000/v1",
            "http://100.64.0.1:11434/v1",
            "http://100.127.255.254:8000/v1",
            "http://172.16.0.1:8080/v1",
            "http://172.31.255.254:8080/v1",
            "http://192.168.1.100:11434/v1",
            "http://192.168.0.50:8000/v1",
            "http://127.0.0.1:11434/v1",
            "http://[::1]:11434/v1",
            "http://localhost:11434/v1",
            "http://gaming-pc.local:11434/v1",
            "ws://192.168.1.20:9000/ws",
            "ws://localhost:9000/ws"
        )
        allowedUrls.forEach { url ->
            assertNull("Expected allowed URL: $url", PrivateNetworkPolicy.validateUrlError(url))
        }

        assertTrue(PrivateNetworkPolicy.isEndpointKeyOptional("http://127.0.0.1:11434/v1"))
        assertTrue(PrivateNetworkPolicy.isEndpointKeyOptional("http://100.64.10.20:8000/v1"))
        assertTrue(PrivateNetworkPolicy.isEndpointKeyOptional("http://gaming-pc.local:11434/v1"))
        assertFalse(PrivateNetworkPolicy.isEndpointKeyOptional("https://api.openai.com/v1"))

        val blockedPublicCleartextUrls = listOf(
            "http://api.openai.com/v1",
            "http://8.8.8.8:8000/v1",
            "http://100.63.255.254:8000/v1",
            "http://100.128.0.1:8000/v1",
            "http://172.32.0.1:8000/v1",
            "http://172.15.255.255:8000/v1",
            "http://192.169.1.1:11434/v1",
            "http://11.0.0.1:11434/v1",
            "http://localhost.evil.com/v1",
            "http://192.168.1.1.nip.io/v1",
            "ws://api.dashscope.example.com/ws"
        )
        blockedPublicCleartextUrls.forEach { url ->
            val err = PrivateNetworkPolicy.validateUrlError(url)
            assertNotNull("Expected blocked public cleartext URL: $url", err)
            assertFalse("Must not expose RFC1918 jargon", err!!.contains("RFC1918", ignoreCase = true))
        }
    }

    @Test
    fun okHttpCleartextInterceptor_blocksDirectPublicHttpAndCleartextRedirect() {
        val okHttp = OpenAiCompatibleClient.defaultHttpClient()

        // 1. Direct public HTTP blocked before leaving device
        val publicReq = Request.Builder().url("http://api.openai.com/v1/chat/completions").build()
        assertThrows(PrivateNetworkPolicyException::class.java) {
            okHttp.newCall(publicReq).execute()
        }
        val publicIpReq = Request.Builder().url("http://8.8.8.8:8000/v1/chat/completions").build()
        assertThrows(PrivateNetworkPolicyException::class.java) {
            okHttp.newCall(publicIpReq).execute()
        }

        // 2. Redirect from local server to public cleartext HTTP is blocked
        lanServer.enqueue(
            MockResponse()
                .setResponseCode(302)
                .addHeader("Location", "http://api.openai.com/v1/chat/completions")
        )
        val localReq = Request.Builder().url(lanServer.url("/v1/chat/completions")).build()
        assertThrows(PrivateNetworkPolicyException::class.java) {
            okHttp.newCall(localReq).execute()
        }
    }

    @Test
    fun testConnection_andConfigValidator_failLoudOnPublicCleartextHttp() = runTest {
        val publicHttpRes = client.testConnection(
            ModelEndpointConfig("http://api.openai.com/v1", "sk-test", "gpt-4o")
        )
        assertFalse(publicHttpRes.success)
        assertTrue(publicHttpRes.message.contains("https://"))

        val ex = assertThrows(ConfigValidationException::class.java) {
            AppConfigValidator.validate(
                AppConfig(
                    mainModel = ModelEndpointConfig("http://8.8.8.8:8000/v1", "sk-test", "gpt-4o")
                )
            )
        }
        assertTrue(ex.errors.any { it.contains("https://") })
    }

    @Test
    fun androidManifestAndNetworkSecurityConfig_preserveSecureContract() {
        val manifestFile = resolveProjectFile("app/src/main/AndroidManifest.xml")
        val manifestText = manifestFile.readText(Charsets.UTF_8)
        assertFalse(
            "AndroidManifest.xml must NEVER enable global usesCleartextTraffic=\"true\"",
            manifestText.contains("usesCleartextTraffic=\"true\"")
        )
        assertTrue(
            "AndroidManifest.xml must configure networkSecurityConfig",
            manifestText.contains("android:networkSecurityConfig=\"@xml/network_security_config\"")
        )

        val nscFile = resolveProjectFile("app/src/main/res/xml/network_security_config.xml")
        val nscText = nscFile.readText(Charsets.UTF_8)
        assertTrue(nscText.contains("localhost"))
        assertTrue(nscText.contains("127.0.0.1"))
        assertTrue(nscText.contains("10.0.2.2"))
        assertTrue(nscText.contains("local"))
        assertTrue(nscText.contains("PrivateNetworkCleartextInterceptor"))
    }

    @Test
    fun unifiedPrivateVisionModel_routesVisionAndZoomCropExclusivelyWithoutAuthHeaderAndPlanningToMain() = runTest {
        val lanRequests = mutableListOf<RecordedRequest>()
        val cloudPaths = mutableListOf<String>()

        lanServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                lanRequests += request
                val body = request.body.readUtf8()
                val content = if (body.contains("局部放大网格图")) {
                    """{"box":[460,460,540,540],"confidence":0.97,"thought":"局部精细命中"}"""
                } else {
                    """{"thought":"独立视觉点击","action":"tap","box":[700,800,900,900],"confidence":0.94}"""
                }
                val esc = content.replace("\"", "\\\"")
                return MockResponse().setResponseCode(200)
                    .setBody("""{"choices":[{"message":{"content":"$esc"}}]}""")
            }
        }
        cloudServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                val model = json.parseToJsonElement(body).jsonObject["model"]!!.jsonPrimitive.content
                cloudPaths += "${request.path.orEmpty()}:$model"
                val content = when {
                    body.contains("记忆整理助手") -> """{"overviewUpdate":"主界面布局","tips":[],"playbooks":[]}"""
                    body.contains("参数化快捷动作蒸馏助手") -> """{"shouldCreate":false,"reason":"测试","shortcut":null}"""
                    body.contains("轨迹蒸馏编译器助手") -> """{"name":"流程","timeout_ms":20000,"entry_node_id":"n1","nodes":[{"id":"n1","name":"点","source_step_index":1,"next_node_ids":[]}]}"""
                    else -> """{"patch_summary":"热修完成","patch_ops":{}}"""
                }
                val esc = content.replace("\"", "\\\"")
                return MockResponse().setResponseCode(200)
                    .setBody("""{"choices":[{"message":{"content":"$esc"}}]}""")
            }
        }

        val cfg = AppConfigValidator.validate(
            AppConfig(
                mainModel = ModelEndpointConfig(
                    baseUrl = cloudServer.url("/cloud/v1").toString().trimEnd('/'),
                    apiKey = "sk-cloud",
                    model = "gpt-4o-planner",
                    supportsVision = false
                ),
                visionModelEnabled = true,
                groundingModel = ModelEndpointConfig(
                    baseUrl = lanServer.url("/lan/v1").toString().trimEnd('/'),
                    apiKey = "",
                    model = "UI-TARS-7B",
                    supportsVision = true
                ),
                asrProvider = AsrProvider.SHERPA_ONNX
            )
        )

        // 1. Single-step vision & zoom-crop go exclusively to private groundingModel with no Authorization header
        val decision = client.decideNextAction(cfg, "IMG", "点开始")
        assertEquals(GroundingBox(700, 800, 900, 900), decision.targetBoxOrNull())
        val zoom = client.locateZoomCropTarget(cfg, "ZOOM_IMG", "开始按钮")
        assertEquals(GroundingBox(460, 460, 540, 540), zoom.toGroundingBox())
        assertEquals(2, lanRequests.size)
        assertTrue(lanRequests.all { it.getHeader("Authorization") == null })
        assertEquals(0, cloudPaths.size)

        // 2. Complex tasks go to mainModel (0 extra vision calls)
        assertTrue(client.summarizeAppMemory(cfg, "trace").contains("overviewUpdate"))
        assertTrue(client.distillParameterizedShortcut(cfg, "trace").contains("shouldCreate"))
        assertTrue(client.induceTrajectoryGraph(cfg, "[]").contains("entry_node_id"))
        assertTrue(client.proposeHotPatch(cfg, "IMG", "{}", "修一下", "n1").contains("patch_summary"))
        assertEquals(2, lanRequests.size)
        assertEquals(4, cloudPaths.size)
        assertTrue(cloudPaths.all { it.endsWith(":gpt-4o-planner") })
    }

    @Test
    fun offlinePrivateVisionEndpoint_failsLoudWithTroubleshootingAndNeverSilentlyFallsBackToMainModel() = runTest {
        val offlineUrl = lanServer.url("/lan/v1").toString().trimEnd('/')
        lanServer.shutdown()
        cloudServer.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"choices":[{"message":{"content":"{\"action\":\"done\"}"}}]}"""
            )
        )

        val cfg = AppConfigValidator.validate(
            AppConfig(
                mainModel = ModelEndpointConfig(
                    baseUrl = cloudServer.url("/cloud/v1").toString().trimEnd('/'),
                    apiKey = "sk-cloud",
                    model = "gpt-4o",
                    supportsVision = true
                ),
                visionModelEnabled = true,
                groundingModel = ModelEndpointConfig(
                    baseUrl = offlineUrl,
                    apiKey = "",
                    model = "UI-TARS-7B",
                    supportsVision = true
                ),
                asrProvider = AsrProvider.SHERPA_ONNX
            )
        )

        var thrown: Throwable? = null
        try {
            client.decideNextAction(cfg, "IMG", "领奖励")
        } catch (t: Throwable) {
            thrown = t
        }
        assertNotNull(thrown)
        assertTrue(thrown!!.message.orEmpty().contains("0.0.0.0"))
        assertTrue(thrown.message.orEmpty().contains("防火墙"))
        assertEquals("Must NOT silently fall back to mainModel!", 0, cloudServer.requestCount)
    }

    @Test
    fun visionPresetsIncludeBothCloudAndPrivateTemplatesAndStorePersistsCleanly() {
        assertTrue(VisionModelPresets.ALL.any { it.baseUrl.startsWith("https://") })
        assertTrue(VisionModelPresets.ALL.any { PrivateNetworkPolicy.isPrivateOrLoopbackEndpoint(it.baseUrl) })

        val store = AppConfigStore(InMemorySharedPreferences())
        val original = AppConfig(
            mainModel = ModelEndpointConfig("https://api.deepseek.com/v1", "sk-ds", "deepseek-chat", supportsVision = false),
            visionModelEnabled = true,
            groundingModel = ModelEndpointConfig("http://192.168.1.88:8000/v1", "", "AgentCPM-GUI-8B", supportsVision = true),
            asrProvider = AsrProvider.SHERPA_ONNX
        )
        store.save(original)
        val loaded = store.load()
        assertEquals(original, loaded)
        val validated = store.loadValidatedOrThrow()
        assertTrue(validated.visionModelEnabled)
        assertEquals("http://192.168.1.88:8000/v1", validated.primaryVisionEndpoint().baseUrl)
        assertEquals("AgentCPM-GUI-8B", validated.primaryVisionEndpoint().model)
    }

    @Test
    fun okHttpCleartextInterceptor_handlesCrossOrigin307And308And302RedirectsSafely() {
        val okHttp = OpenAiCompatibleClient.defaultHttpClient()
        val jsonMedia = "application/json; charset=utf-8".toMediaType()
        val targetUrl = cloudServer.url("/v1/chat/completions").toString()

        // 1. Cross-origin 307 preserves POST + body and strips Authorization & Cookie
        lanServer.enqueue(
            MockResponse()
                .setResponseCode(307)
                .addHeader("Location", targetUrl)
        )
        cloudServer.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":307}"""))
        val req307 = Request.Builder()
            .url(lanServer.url("/v1/chat/completions"))
            .addHeader("Authorization", "Bearer sk-secret-key")
            .addHeader("Cookie", "session=secret-cookie")
            .post("""{"hello":"307"}""".toRequestBody(jsonMedia))
            .build()
        okHttp.newCall(req307).execute().use { resp ->
            assertEquals(200, resp.code)
            assertEquals("""{"ok":307}""", resp.body?.string())
        }
        val received307 = cloudServer.takeRequest()
        assertEquals("POST", received307.method)
        assertEquals("""{"hello":"307"}""", received307.body.readUtf8())
        assertNull("Cross-origin redirect must strip Authorization", received307.getHeader("Authorization"))
        assertNull("Cross-origin redirect must strip Cookie", received307.getHeader("Cookie"))

        // 2. Cross-origin 308 preserves POST + body and strips Authorization
        lanServer.enqueue(
            MockResponse()
                .setResponseCode(308)
                .addHeader("Location", targetUrl)
        )
        cloudServer.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":308}"""))
        val req308 = Request.Builder()
            .url(lanServer.url("/v1/chat/completions"))
            .addHeader("Authorization", "Bearer sk-secret-key")
            .post("""{"hello":"308"}""".toRequestBody(jsonMedia))
            .build()
        okHttp.newCall(req308).execute().use { resp ->
            assertEquals(200, resp.code)
        }
        val received308 = cloudServer.takeRequest()
        assertEquals("POST", received308.method)
        assertEquals("""{"hello":"308"}""", received308.body.readUtf8())
        assertNull("Cross-origin 308 must strip Authorization", received308.getHeader("Authorization"))

        // 3. Cross-origin 302 converts POST to GET with empty body and strips Authorization
        lanServer.enqueue(
            MockResponse()
                .setResponseCode(302)
                .addHeader("Location", targetUrl)
        )
        cloudServer.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":302}"""))
        val req302 = Request.Builder()
            .url(lanServer.url("/v1/chat/completions"))
            .addHeader("Authorization", "Bearer sk-secret-key")
            .post("""{"hello":"302"}""".toRequestBody(jsonMedia))
            .build()
        okHttp.newCall(req302).execute().use { resp ->
            assertEquals(200, resp.code)
        }
        val received302 = cloudServer.takeRequest()
        assertEquals("GET", received302.method)
        assertEquals("", received302.body.readUtf8())
        assertNull("Cross-origin 302 must strip Authorization", received302.getHeader("Authorization"))
        assertNull(received302.getHeader("Content-Type"))

        // 4. 307 redirect to public cleartext http:// is still blocked Fail-Loud
        lanServer.enqueue(
            MockResponse()
                .setResponseCode(307)
                .addHeader("Location", "http://api.openai.com/v1/chat/completions")
        )
        val reqPublic307 = Request.Builder()
            .url(lanServer.url("/v1/chat/completions"))
            .post("""{"hello":"blocked"}""".toRequestBody(jsonMedia))
            .build()
        assertThrows(PrivateNetworkPolicyException::class.java) {
            okHttp.newCall(reqPublic307).execute()
        }
    }

    @Test
    fun asrRecognizers_enforcePrivateNetworkPolicyOnTestConfigurationAndStartSession() = runTest {
        val publicWhisper = OpenAiWhisperRecognizer(
            endpoint = "http://api.openai.com/v1/audio/transcriptions",
            apiKey = "sk-whisper",
            model = "whisper-1"
        )
        val whisperTestRes = publicWhisper.testConfiguration()
        assertFalse(whisperTestRes.success)
        assertTrue(whisperTestRes.message.contains("https://"))
        var whisperSessionErr: Throwable? = null
        try {
            publicWhisper.startSession()
        } catch (t: Throwable) {
            whisperSessionErr = t
        }
        assertTrue(whisperSessionErr is PrivateNetworkPolicyException)

        val publicDashScope = DashScopeFunAsrRecognizer(
            apiKeyProvider = { "sk-dash" },
            wsUrl = "ws://dashscope.aliyuncs.com/api-ws/v1/inference/"
        )
        val dsTestRes = publicDashScope.testConfiguration()
        assertFalse(dsTestRes.success)
        assertTrue(dsTestRes.message.contains("wss://"))
        var dsSessionErr: Throwable? = null
        try {
            publicDashScope.startSession()
        } catch (t: Throwable) {
            dsSessionErr = t
        }
        assertTrue(dsSessionErr is PrivateNetworkPolicyException)
    }

    @Test
    fun runtimeExceptions_doNotExposeDeveloperJargon() {
        val apiErr = OpenAiApiException(500, "internal error")
        assertFalse(apiErr.message.orEmpty().contains("OpenAI-Compatible", ignoreCase = true))

        val banned = listOf("OpenAI-Compatible", "JSON Schema", "Token", "RFC1918")
        lanServer.enqueue(MockResponse().setResponseCode(200).setBody("not-json"))
        val cfg = AppConfigValidator.validate(
            AppConfig(
                mainModel = ModelEndpointConfig(lanServer.url("/v1").toString().trimEnd('/'), "sk-k", "gpt-4o"),
                asrProvider = AsrProvider.SHERPA_ONNX
            )
        )
        val errMsg = try {
            kotlinx.coroutines.runBlocking {
                client.decideNextAction(cfg, "IMG", "测试")
            }
            ""
        } catch (t: Throwable) {
            t.message.orEmpty()
        }
        assertTrue(errMsg.isNotBlank())
        banned.forEach { term ->
            assertFalse("Runtime error must not expose '$term': $errMsg", errMsg.contains(term, ignoreCase = true))
        }
    }

    private fun resolveProjectFile(relativePath: String): File {
        val candidates = listOf(
            File(relativePath),
            File("..", relativePath)
        )
        return candidates.firstOrNull { it.exists() }
            ?: error("Could not locate project file: $relativePath (cwd=${File(".").absolutePath})")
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
