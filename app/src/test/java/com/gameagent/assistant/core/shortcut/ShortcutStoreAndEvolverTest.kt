package com.gameagent.assistant.core.shortcut

import com.gameagent.assistant.core.config.AppConfig
import com.gameagent.assistant.core.config.AppConfigValidator
import com.gameagent.assistant.core.config.AsrProvider
import com.gameagent.assistant.core.config.ModelEndpointConfig
import com.gameagent.assistant.core.memory.AppMemoryStore
import com.gameagent.assistant.core.network.OpenAiCompatibleClient
import kotlinx.coroutines.runBlocking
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ShortcutStoreAndEvolverTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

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
    fun `evolver gates on recurrence at least 2 or explicit trigger and fires 1 pure-text LLM call with 0 images`() = runBlocking {
        val root = tempFolder.newFolder("sc_evolver")
        val store = ShortcutStore(root)
        val evolver = ShortcutEvolver(
            shortcutStore = store,
            openAiClient = client,
            configProvider = { testConfig() }
        )
        val pkg = "com.example.rpg"
        val rawSteps = listOf(
            RecordedTrajectoryStep(1, "n_home", "n_home", "tap", noStateChange = true),
            RecordedTrajectoryStep(2, "n_home", "n_daily_hub", "tap", ShortcutSelector(text = "日常")),
            RecordedTrajectoryStep(3, "n_daily_hub", "n_stage_3", "tap", ShortcutSelector(text = "第3关"))
        )

        // 1st run (recurrence = 1, not explicit) -> must NOT call LLM
        val first = evolver.evolveFromTrajectory(pkg, "进入第3关日常副本", rawSteps)
        assertFalse(first.triggered)
        assertEquals(1, first.occurrenceCount)
        assertEquals(0, server.requestCount)
        assertTrue(store.listShortcuts(pkg).isEmpty())

        // 2nd run (recurrence = 2) -> fires exactly 1 pure-text LLM distillation request
        val distillJson = """
            {
              "shouldCreate": true,
              "reason": "可参数化进入指定日常副本关卡",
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
                    "selector": {"text": "日常"},
                    "argumentsMap": {"tab": "日常"},
                    "waitMs": 600
                  },
                  {
                    "sourceStepOrder": 2,
                    "actionType": "tap",
                    "selector": {"text": "{{stage_name}}"},
                    "argumentsMap": {"target": "stage_name", "difficulty": "普通"},
                    "waitMs": 800
                  }
                ]
              }
            }
        """.trimIndent().replace("\"", "\\\"")
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"choices":[{"message":{"content":"$distillJson"}}]}"""))

        val second = evolver.evolveFromTrajectory(pkg, "进入第5关日常副本", rawSteps)
        assertTrue(second.triggered)
        assertTrue(second.saved)
        assertEquals(2, second.occurrenceCount)
        assertEquals(1, server.requestCount)

        val reqBody = server.takeRequest().body.readUtf8()
        val msgs = json.parseToJsonElement(reqBody).jsonObject["messages"]!!.jsonArray
        val imageParts = msgs.sumOf { msg ->
            msg.jsonObject["content"]!!.jsonArray.count { it.jsonObject["type"]?.jsonPrimitive?.content == "image_url" }
        }
        assertEquals("Shortcut distillation must send 0 images", 0, imageParts)

        val saved = store.getShortcut(pkg, "enter_daily_stage")
        assertNotNull(saved)
        assertEquals(listOf("stage_name"), saved!!.arguments)
        assertEquals(2, saved.steps.size)
        assertEquals("n_home", saved.steps[0].expectedNodeId)
        assertEquals("n_daily_hub", saved.steps[0].expectedNextNodeId)
        assertEquals("n_stage_3", saved.steps[1].expectedNextNodeId)

        // Explicit trigger on a brand new route fires immediately on 1st occurrence
        val explicitJson = """
            {
              "shouldCreate": true,
              "reason": "用户显式沉淀",
              "shortcut": {
                "id": "claim_mail",
                "name": "一键领邮件",
                "intentKeywords": ["邮箱", "领奖"],
                "precondition": "处于主界面",
                "entryNodeIds": ["n_home"],
                "arguments": [],
                "steps": [
                  {"sourceStepOrder": 1, "actionType": "tap", "argumentsMap": {}, "waitMs": 500}
                ]
              }
            }
        """.trimIndent().replace("\"", "\\\"")
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"choices":[{"message":{"content":"$explicitJson"}}]}"""))

        val explicitRes = evolver.evolveFromTrajectory(
            packageName = pkg,
            userIntent = "帮我打开邮箱领奖，沉淀为快捷动作",
            rawSteps = listOf(RecordedTrajectoryStep(1, "n_home", "n_mail", "tap", ShortcutSelector(text = "邮箱")))
        )
        assertTrue(explicitRes.triggered)
        assertTrue(explicitRes.saved)
        assertEquals(2, server.requestCount)
        assertNotNull(store.getShortcut(pkg, "claim_mail"))
    }

    @Test
    fun `argument resolver mixes dynamic parameters and literal constants and fails loudly when required arg is missing`() {
        val shortcut = ShortcutDefinition(
            id = "search_item",
            name = "搜索商品",
            entryNodeIds = listOf("n_home"),
            arguments = listOf("keyword"),
            steps = listOf(
                ShortcutStep(
                    order = 1,
                    expectedNodeId = "n_home",
                    actionType = "tap",
                    selector = ShortcutSelector(text = "{{keyword}}"),
                    argumentsMap = mapOf(
                        "query" to "keyword",
                        "label_template" to "搜_{{keyword}}",
                        "channel" to "商城" // fixed literal constant!
                    ),
                    expectedNextNodeId = "n_result"
                )
            )
        )

        val okRes = ShortcutArgumentResolver.resolveStepArguments(
            shortcut = shortcut,
            step = shortcut.steps.first(),
            providedArgs = mapOf("keyword" to "体力药水")
        )
        assertTrue(okRes is ArgumentResolutionResult.Success)
        val resolved = (okRes as ArgumentResolutionResult.Success).resolvedMap
        assertEquals("体力药水", resolved["query"])
        assertEquals("搜_体力药水", resolved["label_template"])
        assertEquals("商城", resolved["channel"])

        val missingRes = ShortcutArgumentResolver.resolveStepArguments(
            shortcut = shortcut,
            step = shortcut.steps.first(),
            providedArgs = emptyMap()
        )
        assertTrue(missingRes is ArgumentResolutionResult.MissingArguments)
        assertTrue((missingRes as ArgumentResolutionResult.MissingArguments).missingArgs.contains("keyword"))
    }

    @Test
    fun `store enforces 30 shortcuts and 12 steps quotas, blacklist, privacy sanitizer, and clearAppMemory cascade`() {
        val root = tempFolder.newFolder("sc_quota")
        val scStore = ShortcutStore(root)
        val memStore = AppMemoryStore(root, onPackageCleared = { scStore.clearAppShortcuts(it) })
        val pkg = "com.example.quota"

        // 1. Sensitive app blacklist blocks reads & writes
        val sensRes = scStore.upsertShortcut(
            packageName = "com.eg.android.AlipayGphone",
            shortcut = sampleShortcut("pay_step", stepCount = 1)
        )
        assertFalse(sensRes.saved)
        assertFalse(File(root, "com.eg.android.AlipayGphone/shortcuts.json").exists())

        // 2. PrivacySanitizer rejects credentials
        val privRes = scStore.upsertShortcut(
            packageName = pkg,
            shortcut = sampleShortcut("bad_cred", stepCount = 1).copy(precondition = "password=mySecret123")
        )
        assertFalse(privRes.saved)
        assertTrue(privRes.rejectedByPrivacy)

        // 3. Rejects > 12 steps
        val tooLong = scStore.upsertShortcut(pkg, sampleShortcut("too_long", stepCount = 13))
        assertFalse(tooLong.saved)

        // 4. Hard quota <= 30 shortcuts, evicting highest failure rate / LRU
        for (i in 1..30) {
            val sc = sampleShortcut("sc_$i", stepCount = 1).copy(
                successCount = if (i == 1) 1 else 5,
                failCount = if (i == 1) 9 else 0,
                lastUsedAt = i.toLong()
            )
            assertTrue(scStore.upsertShortcut(pkg, sc, timestampMs = i.toLong()).saved)
        }
        val extra = scStore.upsertShortcut(pkg, sampleShortcut("sc_31", stepCount = 1), timestampMs = 100L)
        assertTrue(extra.saved)
        assertEquals(30, scStore.listShortcuts(pkg).size)
        assertNull("High-failure-rate sc_1 must be evicted first", scStore.getShortcut(pkg, "sc_1"))
        assertNotNull(scStore.getShortcut(pkg, "sc_31"))

        // 5. Path traversal rejected
        var traversalThrown = false
        try {
            scStore.upsertShortcut("../evil", sampleShortcut("x", 1))
        } catch (_: IllegalArgumentException) {
            traversalThrown = true
        }
        assertTrue(traversalThrown)

        // 6. clearAppMemory cascades to delete shortcuts.json
        assertTrue(File(root, "$pkg/shortcuts.json").isFile)
        memStore.clearAppMemory(pkg)
        assertFalse(File(root, "$pkg/shortcuts.json").exists())
        assertTrue(scStore.listShortcuts(pkg).isEmpty())
    }

    private fun sampleShortcut(id: String, stepCount: Int): ShortcutDefinition = ShortcutDefinition(
        id = id,
        name = "捷径_$id",
        intentKeywords = listOf(id),
        entryNodeIds = listOf("n0"),
        steps = (1..stepCount).map { idx ->
            ShortcutStep(
                order = idx,
                expectedNodeId = "n${idx - 1}",
                actionType = "tap",
                selector = ShortcutSelector(text = "按钮_${id}_$idx"),
                expectedNextNodeId = "n$idx"
            )
        }
    )

    private fun testConfig() = AppConfigValidator.validate(
        AppConfig(
            mainModel = ModelEndpointConfig(
                baseUrl = server.url("/v1").toString().trimEnd('/'),
                apiKey = "sk-test",
                model = "gpt-4o",
                supportsVision = true
            ),
            asrProvider = AsrProvider.SHERPA_ONNX
        )
    )
}
