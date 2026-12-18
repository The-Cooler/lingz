package com.gameagent.assistant.core.memory

import com.gameagent.assistant.core.config.AppConfig
import com.gameagent.assistant.core.config.AppConfigValidator
import com.gameagent.assistant.core.config.AsrProvider
import com.gameagent.assistant.core.config.ModelEndpointConfig
import com.gameagent.assistant.core.network.OpenAiCompatibleClient
import com.gameagent.assistant.core.network.VlmActionDecision
import com.gameagent.assistant.core.network.VlmActionType
import com.gameagent.assistant.core.vision.CanonicalFrameTransform
import com.gameagent.assistant.core.vision.FrameFingerprint
import com.gameagent.assistant.core.vision.FrameUploadThrottleGate
import com.gameagent.assistant.service.accessibility.A11ySnapshot
import com.gameagent.assistant.service.accessibility.CompactUiElement
import com.gameagent.assistant.service.accessibility.GestureDispatchBackend
import com.gameagent.assistant.service.accessibility.HumanizedGestureExecutor
import com.gameagent.assistant.service.accessibility.JitterConfig
import com.gameagent.assistant.service.accessibility.PerceptionMode
import com.gameagent.assistant.service.accessibility.ViewportRect
import com.gameagent.assistant.service.agent.AgentOrchestrator
import com.gameagent.assistant.service.agent.DemonstrationRecorder
import com.gameagent.assistant.service.agent.SampledOrchestratorFrame
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class AppMemoryManagerAndOrchestratorTest {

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
    fun writeTriggerThreshold_gatesPureTextSummaryCallsCorrectly() = runBlocking {
        val cfg = testConfig()
        val store = AppMemoryStore(tempFolder.newFolder("memory_gate"))
        val manager = AppMemoryManager(store = store, openAiClient = client, configProvider = { cfg })
        val pkg = "com.example.gateapp"

        // Case 1: < 3 步、无纠偏、无显式指令 -> 不触发 LLM 总结 (0 HTTP requests)
        val s1 = manager.prepareTaskSession(pkg, "", "打开主页")!!
        s1.recordStep("tap", "点击图标", "tapped", succeeded = true)
        s1.recordStep("tap", "点击按钮", "tapped", succeeded = true)
        val r1 = manager.finishTask(s1, succeeded = true)!!
        assertTrue(r1.skipped)
        assertEquals(0, server.requestCount)

        // Case 2: >= 3 步成功 -> 触发 1 次纯文本总结（绝不传图）
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"choices":[{"message":{"content":"{\"overviewUpdate\":\"首页底部四个主标签\",\"tips\":[\"弹窗右上角有关闭按钮\"],\"playbooks\":[{\"op\":\"create\",\"docId\":\"open_mail\",\"title\":\"打开邮箱\",\"summary\":\"首页右上角点信封进邮箱\",\"keywords\":[\"邮箱\"],\"content\":\"1. 点右上角信封图标\"}]}"}}]}"""
            )
        )
        val s2 = manager.prepareTaskSession(pkg, "", "打开邮箱领奖励")!!
        repeat(3) { i ->
            s2.recordStep("tap", "步骤$i", "ok", succeeded = true)
        }
        val r2 = manager.finishTask(s2, succeeded = true)!!
        assertFalse(r2.skipped)
        assertEquals(listOf("open_mail"), r2.updatedDocIds)
        assertEquals(1, server.requestCount)

        val summaryReq = server.takeRequest().body.readUtf8()
        val reqMessages = json.parseToJsonElement(summaryReq).jsonObject["messages"]!!.jsonArray
        val imageParts = reqMessages.sumOf { msg ->
            msg.jsonObject["content"]!!.jsonArray.count { part ->
                part.jsonObject["type"]?.jsonPrimitive?.content == "image_url"
            }
        }
        assertEquals("Memory summary must be pure text with 0 images", 0, imageParts)

        // Case 3: 仅 1 步但用户显式指令“记住这个操作” -> 触发 1 次纯文本总结
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"choices":[{"message":{"content":"{\"overviewUpdate\":null,\"tips\":[\"显式记住的提示\"],\"playbooks\":[]}"}}]}"""
            )
        )
        val s3 = manager.prepareTaskSession(pkg, "", "点一下签到并记住这个操作")!!
        s3.recordStep("tap", "点签到", "ok", succeeded = true)
        val r3 = manager.finishTask(s3, succeeded = true)!!
        assertFalse(r3.skipped)
        assertEquals(2, server.requestCount)
        assertTrue(store.readTips(pkg).contains("显式记住的提示"))

        // Case 4: 仅 1 步但经过人工纠偏 -> 触发 1 次纯文本总结
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"choices":[{"message":{"content":"{\"overviewUpdate\":null,\"tips\":[\"纠偏后的避坑提示\"],\"playbooks\":[]}"}}]}"""
            )
        )
        val s4 = manager.prepareTaskSession(pkg, "", "点设置")!!
        s4.recordStep("manual_pin", "人工标点", "ok", succeeded = true, wasCorrected = true)
        val r4 = manager.finishTask(s4, succeeded = true)!!
        assertFalse(r4.skipped)
        assertEquals(3, server.requestCount)
        assertTrue(store.readTips(pkg).contains("纠偏后的避坑提示"))
    }

    @Test
    fun orchestrator_executesTwoStepReadPlaybookAndTriggersPureTextSummaryOn3Steps() = runBlocking {
        val cfg = testConfig()
        val store = AppMemoryStore(tempFolder.newFolder("memory_orch"))
        val pkg = "com.example.rpg"
        store.upsert(
            packageName = pkg,
            request = AppMemoryUpsertRequest(
                appDisplayName = "测试RPG",
                overviewUpdate = "主城右上角为信箱入口",
                addOrUpdateTips = listOf("进入信箱先等红点加载"),
                playbookUpserts = listOf(
                    PlaybookUpsertItem(
                        docId = "claim_mail",
                        title = "领取邮箱",
                        summary = "点信封再一键领取",
                        keywords = listOf("邮箱", "领奖"),
                        content = "步骤A：点击右上角信封；步骤B：点击左下角一键领取。"
                    ),
                    PlaybookUpsertItem(
                        docId = "other_unrelated",
                        title = "其他无关攻略",
                        summary = "无关摘要",
                        content = "绝不应该提前或按需注入的正文内容XYZ"
                    )
                ),
                timestampMs = 1000L
            )
        )

        // 1) read_playbook(claim_mail) -> 2) tap -> 3) tap -> 4) tap -> 5) done -> 6) pure-text summary
        val responses = listOf(
            """{"thought":"先翻看邮箱攻略","action":"read_playbook","docIds":["claim_mail"],"confidence":0.95}""",
            """{"thought":"点击信封","action":"tap","box":[800,100,900,180],"confidence":0.95}""",
            """{"thought":"点击一键领取","action":"tap","box":[200,800,400,880],"confidence":0.95}""",
            """{"thought":"点击确认弹窗","action":"tap","box":[450,600,550,680],"confidence":0.95}""",
            """{"thought":"邮箱奖励已领完","action":"done","confidence":0.99}""",
            """{"overviewUpdate":"主城右上角为信箱入口","tips":["领取后弹窗点空白关闭"],"playbooks":[{"op":"update","docId":"claim_mail","title":"领取邮箱","summary":"点信封一键领取并关闭弹窗","keywords":["邮箱","领奖"],"content":"1. 点信封 2. 点一键领取 3. 点确认关闭"}]}"""
        )
        responses.forEach { contentJson ->
            val escaped = contentJson.replace("\"", "\\\"")
            server.enqueue(
                MockResponse().setResponseCode(200)
                    .setBody("""{"choices":[{"message":{"content":"$escaped"}}]}""")
            )
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val doneLatch = CompletableDeferred<Unit>()
            val statuses = CopyOnWriteArrayList<String>()
            val executor = HumanizedGestureExecutor(
                backend = GestureDispatchBackend { _, _, _ -> true },
                jitter = JitterConfig(maxOffsetPx = 0f, minTapDurationMs = 2L, maxTapDurationMs = 2L)
            )
            val memoryManager = AppMemoryManager(
                store = store,
                openAiClient = client,
                configProvider = { cfg }
            )
            val frameIdx = AtomicInteger(0)
            val orchestrator = AgentOrchestrator(
                scope = scope,
                openAiClient = client,
                demonstrationRecorder = DemonstrationRecorder(tempFolder.newFolder("rec")),
                viewportProvider = { ViewportRect(0, 0, 1000, 2000) },
                gestureExecutorProvider = { executor },
                configProvider = { cfg },
                onStatusUpdate = { s ->
                    statuses += s
                    if (s.startsWith("已完成")) doneLatch.complete(Unit)
                },
                onShowBoxes = {},
                onNeedHumanAnnotation = {},
                onNeedTakeOver = {},
                onError = {},
                captureA11ySnapshot = { _: Int, _: Int ->
                    A11ySnapshot(
                        packageName = pkg,
                        activityName = "MainActivity",
                        elements = listOf(CompactUiElement(0, text = "信封", clickable = true, bounds = listOf(800, 100, 900, 180))),
                        perceptionMode = PerceptionMode.HYBRID_A11Y_AND_VISION,
                        degraded = false,
                        windowCount = 1
                    )
                },
                frameUploadThrottleGate = FrameUploadThrottleGate(),
                postActionDelayMs = 0L,
                appMemoryManager = memoryManager,
                foregroundPackageProvider = { pkg to "MainActivity" },
                frameSampler = {
                    val idx = frameIdx.incrementAndGet()
                    val argb = if (idx % 2 == 0) 0xFF102030.toInt() else 0xFF302010.toInt()
                    val pixels = IntArray(32 * 32) { argb }
                    SampledOrchestratorFrame(
                        width = 1000,
                        height = 2000,
                        transform = CanonicalFrameTransform(1000, 2000, 720, 1440),
                        fingerprint = FrameFingerprint.fromArgbPixels(pixels, 32, 32),
                        encodeBase64Jpeg = { "FAKE_JPEG_$idx" }
                    )
                }
            )

            orchestrator.submitIntent("去领邮箱奖励")
            withTimeout(5000L) { doneLatch.await() }
            // Wait for finishTask post-DONE summary HTTP request and store.upsert() disk flush
            val deadline = System.currentTimeMillis() + 5000L
            while ((server.requestCount < 6 ||
                    !store.readTips(pkg).contains("领取后弹窗点空白关闭") ||
                    store.readPlaybooks(pkg, listOf("claim_mail"))["claim_mail"]?.contains("3. 点确认关闭") != true) &&
                System.currentTimeMillis() < deadline
            ) {
                kotlinx.coroutines.delay(20L)
            }
            assertEquals(6, server.requestCount)

            val req1Body = server.takeRequest().body.readUtf8()
            assertTrue("Step 1 must inject compact index", req1Body.contains("[claim_mail]"))
            assertFalse("Step 1 must NOT inject playbook full text before read_playbook", req1Body.contains("步骤A：点击右上角信封"))
            assertFalse("Step 1 must NOT inject unrelated playbook text", req1Body.contains("绝不应该提前或按需注入的正文内容XYZ"))

            val req2Body = server.takeRequest().body.readUtf8()
            assertTrue("Step 2 must inject loaded playbook content after read_playbook", req2Body.contains("步骤A：点击右上角信封"))
            assertFalse(req2Body.contains("绝不应该提前或按需注入的正文内容XYZ"))

            // Drain requests 3, 4, 5 and verify request 6 (summary) is pure text with 0 image_url parts
            repeat(3) { server.takeRequest() }
            val summaryBody = server.takeRequest().body.readUtf8()
            val summaryMsgs = json.parseToJsonElement(summaryBody).jsonObject["messages"]!!.jsonArray
            val summaryImageCount = summaryMsgs.sumOf { msg ->
                msg.jsonObject["content"]!!.jsonArray.count { part ->
                    part.jsonObject["type"]?.jsonPrimitive?.content == "image_url"
                }
            }
            assertEquals("Summary request must be pure text", 0, summaryImageCount)
            assertFalse("Summary request must not carry screenshot base64", summaryBody.contains("FAKE_JPEG_"))
            assertTrue(store.readTips(pkg).contains("领取后弹窗点空白关闭"))
            assertTrue(store.readPlaybooks(pkg, listOf("claim_mail"))["claim_mail"]!!.contains("3. 点确认关闭"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun vlmContract_supportsReadPlaybookAndRejectsMissingDocIds() {
        assertEquals(VlmActionType.READ_PLAYBOOK, VlmActionType.fromWireOrThrow("read_playbook"))
        val valid = VlmActionDecision(
            thought = "查看攻略",
            action = "read_playbook",
            docIds = listOf("a", "b", "c")
        )
        assertEquals(listOf("a", "b"), valid.resolvedDocIds())

        var threw = false
        try {
            VlmActionDecision(action = "read_playbook", docIds = emptyList())
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue(threw)
    }

    @Test
    fun finishTask_honorsPlaybookDeleteOpAndSkipsInvalidDocIdsSafely() = runBlocking {
        val cfg = testConfig()
        val store = AppMemoryStore(tempFolder.newFolder("memory_op_delete"))
        val manager = AppMemoryManager(store = store, openAiClient = client, configProvider = { cfg })
        val pkg = "com.example.optest"

        store.upsert(
            packageName = pkg,
            request = AppMemoryUpsertRequest(
                playbookUpserts = listOf(
                    PlaybookUpsertItem("obsolete_doc", "旧攻略", "旧摘要", content = "旧正文"),
                    PlaybookUpsertItem("keep_doc", "保留攻略", "保留摘要", content = "保留正文")
                ),
                timestampMs = 1000L
            )
        )

        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"choices":[{"message":{"content":"{\"overviewUpdate\":null,\"tips\":[],\"playbooks\":[{\"op\":\"delete\",\"docId\":\"obsolete_doc\"},{\"op\":\"upsert\",\"docId\":\"../bad_id\",\"title\":\"恶意\",\"summary\":\"恶意\",\"content\":\"恶意\"},{\"op\":\"update\",\"docId\":\"keep_doc\",\"title\":\"新版保留攻略\",\"summary\":\"新版摘要\",\"content\":\"新版正文\"}]}"}}]}"""
            )
        )

        val session = manager.prepareTaskSession(pkg, "", "记住这个操作")!!
        session.recordStep("tap", "测试", "ok", succeeded = true)
        val result = manager.finishTask(session, succeeded = true)!!
        assertFalse(result.skipped)

        val entries = store.readFullIndexEntries(pkg)
        assertFalse(entries.any { it.docId == "obsolete_doc" })
        assertTrue(entries.any { it.docId == "keep_doc" && it.title == "新版保留攻略" })
        assertTrue(store.readPlaybooks(pkg, listOf("obsolete_doc")).isEmpty())
    }

    @Test
    fun orchestrator_handlesInvalidReadPlaybookDocIdsAndCrossAppSwitchAndSensitiveZone() = runBlocking {
        val cfg = testConfig()
        val store = AppMemoryStore(tempFolder.newFolder("memory_dynamic_switch"))
        val launcherPkg = "com.example.launcher"
        val gamePkg = "com.example.targetgame"
        val wechatPkg = "com.tencent.mm"

        store.upsert(
            packageName = launcherPkg,
            request = AppMemoryUpsertRequest(
                appDisplayName = "桌面",
                overviewUpdate = "LAUNCHER_OVERVIEW_SECRET",
                addOrUpdateTips = listOf("LAUNCHER_TIP_SECRET"),
                playbookUpserts = listOf(PlaybookUpsertItem("launch_icon", "启动图标", "桌面图标", content = "点图标"))
            )
        )
        store.upsert(
            packageName = gamePkg,
            request = AppMemoryUpsertRequest(
                appDisplayName = "目标游戏",
                overviewUpdate = "TARGET_GAME_OVERVIEW",
                addOrUpdateTips = listOf("TARGET_GAME_TIP"),
                playbookUpserts = listOf(PlaybookUpsertItem("game_guide", "游戏攻略", "游戏摘要", content = "游戏攻略正文"))
            )
        )
        store.upsert(
            packageName = wechatPkg,
            request = AppMemoryUpsertRequest(
                appDisplayName = "微信",
                overviewUpdate = "WECHAT_NORMAL_OVERVIEW",
                addOrUpdateTips = listOf("WECHAT_NORMAL_TIP")
            )
        )

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val executor = HumanizedGestureExecutor(
                backend = GestureDispatchBackend { _, _, _ -> true },
                jitter = JitterConfig(maxOffsetPx = 0f, minTapDurationMs = 2L, maxTapDurationMs = 2L)
            )
            val memoryManager = AppMemoryManager(store = store, openAiClient = client, configProvider = { cfg })

            // Part A: 跨应用切换 (launcher -> targetgame) + read_playbook 非法 docId 不崩溃 + 仅总结到 targetgame
            val stepPackagesPartA = listOf(
                launcherPkg to "Launcher",
                gamePkg to "GameActivity",
                gamePkg to "GameActivity",
                gamePkg to "GameActivity",
                gamePkg to "GameActivity",
                gamePkg to "GameActivity"
            )
            val idxA = AtomicInteger(0)
            val doneA = CompletableDeferred<Unit>()
            val errorsA = CopyOnWriteArrayList<Throwable>()

            listOf(
                """{"thought":"点游戏图标","action":"tap","box":[200,200,300,300],"confidence":0.95}""",
                """{"thought":"尝试读非法攻略ID","action":"read_playbook","docIds":["../../etc/passwd","non_existent"],"confidence":0.95}""",
                """{"thought":"第1步","action":"tap","box":[400,400,500,500],"confidence":0.95}""",
                """{"thought":"第2步","action":"tap","box":[500,500,600,600],"confidence":0.95}""",
                """{"thought":"第3步","action":"tap","box":[600,600,700,700],"confidence":0.95}""",
                """{"thought":"游戏任务完成","action":"done","confidence":0.99}""",
                """{"overviewUpdate":"TARGET_GAME_OVERVIEW","tips":["目标游戏新提示"],"playbooks":[{"op":"create","docId":"game_new","title":"新攻略","summary":"目标游戏新摘要","keywords":["游戏"],"content":"1. 游戏步骤"}]}"""
            ).forEach { body ->
                val esc = body.replace("\"", "\\\"")
                server.enqueue(MockResponse().setResponseCode(200).setBody("""{"choices":[{"message":{"content":"$esc"}}]}"""))
            }

            val orchA = createDynamicOrchestrator(
                scope = scope,
                cfg = cfg,
                executor = executor,
                memoryManager = memoryManager,
                foregroundAtStep = { stepPackagesPartA.getOrElse(idxA.getAndIncrement()) { gamePkg to "GameActivity" } },
                onDone = { doneA.complete(Unit) },
                onError = { errorsA += it }
            )
            orchA.submitIntent("打开游戏领日常")
            withTimeout(5000L) { doneA.await() }
            val deadlineA = System.currentTimeMillis() + 5000L
            while ((server.requestCount < 7 || !store.readTips(gamePkg).contains("目标游戏新提示")) &&
                System.currentTimeMillis() < deadlineA
            ) {
                kotlinx.coroutines.delay(20L)
            }
            assertTrue("Invalid docId must not throw orchestrator error: $errorsA", errorsA.isEmpty())
            assertEquals(7, server.requestCount)

            val reqStep1 = server.takeRequest().body.readUtf8()
            val reqStep2 = server.takeRequest().body.readUtf8()
            assertTrue(reqStep1.contains("LAUNCHER_OVERVIEW_SECRET"))
            assertFalse(reqStep1.contains("TARGET_GAME_OVERVIEW"))
            assertTrue("Step 2 after app switch must inject target game memory", reqStep2.contains("TARGET_GAME_OVERVIEW"))
            assertFalse("Step 2 after app switch must NOT leak launcher memory", reqStep2.contains("LAUNCHER_OVERVIEW_SECRET"))
            repeat(5) { server.takeRequest() }

            // 确认新攻略落到 targetgame，桌面记忆未受污染
            assertTrue(store.readTips(gamePkg).contains("目标游戏新提示"))
            assertFalse(store.readTips(launcherPkg).contains("目标游戏新提示"))

            // Part B: 任务中途切入敏感应用/支付页 (wechat LauncherUI -> wechat WalletUI -> Alipay -> LauncherUI done)
            // 必须在敏感页立即阻断记忆注入与记录，且任务结束禁止把敏感轨迹写入普通应用
            val stepPackagesPartB = listOf(
                wechatPkg to "com.tencent.mm.ui.LauncherUI",
                wechatPkg to "com.tencent.mm.plugin.wallet.balance.ui.WalletBalanceManagerUI",
                "com.eg.android.AlipayGphone" to "PayActivity",
                wechatPkg to "com.tencent.mm.ui.LauncherUI"
            )
            val idxB = AtomicInteger(0)
            val doneB = CompletableDeferred<Unit>()
            val baseReqCount = server.requestCount

            listOf(
                """{"thought":"进微信","action":"tap","box":[100,100,200,200],"confidence":0.95}""",
                """{"thought":"进入微信钱包页","action":"tap","box":[300,300,400,400],"confidence":0.95}""",
                """{"thought":"进入支付宝页","action":"tap","box":[500,500,600,600],"confidence":0.95}""",
                """{"thought":"完成","action":"done","confidence":0.99}"""
            ).forEach { body ->
                val esc = body.replace("\"", "\\\"")
                server.enqueue(MockResponse().setResponseCode(200).setBody("""{"choices":[{"message":{"content":"$esc"}}]}"""))
            }

            val orchB = createDynamicOrchestrator(
                scope = scope,
                cfg = cfg,
                executor = executor,
                memoryManager = memoryManager,
                foregroundAtStep = { stepPackagesPartB.getOrElse(idxB.getAndIncrement()) { wechatPkg to "com.tencent.mm.ui.LauncherUI" } },
                onDone = { doneB.complete(Unit) },
                onError = {}
            )
            orchB.submitIntent("去付款并记住这个操作")
            withTimeout(5000L) { doneB.await() }
            kotlinx.coroutines.delay(150L)

            // 仅发生 4 次动作请求，绝不能触发第 5 次总结写入请求！
            assertEquals(baseReqCount + 4, server.requestCount)
            val bReq1 = server.takeRequest().body.readUtf8()
            val bReq2 = server.takeRequest().body.readUtf8()
            val bReq3 = server.takeRequest().body.readUtf8()
            assertTrue(bReq1.contains("WECHAT_NORMAL_OVERVIEW"))
            assertFalse("Sensitive WeChat Pay activity must block memory injection", bReq2.contains("WECHAT_NORMAL_OVERVIEW"))
            assertFalse("Sensitive Alipay app must block memory injection", bReq3.contains("WECHAT_NORMAL_OVERVIEW"))
        } finally {
            scope.cancel()
        }
    }

    private fun createDynamicOrchestrator(
        scope: CoroutineScope,
        cfg: com.gameagent.assistant.core.config.ValidatedConfig,
        executor: HumanizedGestureExecutor,
        memoryManager: AppMemoryManager,
        foregroundAtStep: () -> Pair<String, String>,
        onDone: () -> Unit,
        onError: (Throwable) -> Unit
    ): AgentOrchestrator {
        val frameIdx = AtomicInteger(0)
        return AgentOrchestrator(
            scope = scope,
            openAiClient = client,
            demonstrationRecorder = DemonstrationRecorder(tempFolder.newFolder()),
            viewportProvider = { ViewportRect(0, 0, 1000, 2000) },
            gestureExecutorProvider = { executor },
            configProvider = { cfg },
            onStatusUpdate = { s ->
                if (s.startsWith("已完成")) onDone()
            },
            onShowBoxes = {},
            onNeedHumanAnnotation = {},
            onNeedTakeOver = {},
            onError = onError,
            captureA11ySnapshot = { _, _ ->
                val (pkg, act) = foregroundAtStep()
                A11ySnapshot(
                    packageName = pkg,
                    activityName = act,
                    elements = listOf(CompactUiElement(0, text = "按钮", clickable = true, bounds = listOf(100, 100, 200, 200))),
                    perceptionMode = PerceptionMode.HYBRID_A11Y_AND_VISION,
                    degraded = false,
                    windowCount = 1
                )
            },
            frameUploadThrottleGate = FrameUploadThrottleGate(),
            postActionDelayMs = 0L,
            appMemoryManager = memoryManager,
            foregroundPackageProvider = foregroundAtStep,
            frameSampler = {
                val idx = frameIdx.incrementAndGet()
                val argb = if (idx % 2 == 0) 0xFF102030.toInt() else 0xFF302010.toInt()
                val pixels = IntArray(32 * 32) { argb }
                SampledOrchestratorFrame(
                    width = 1000,
                    height = 2000,
                    transform = CanonicalFrameTransform(1000, 2000, 720, 1440),
                    fingerprint = FrameFingerprint.fromArgbPixels(pixels, 32, 32),
                    encodeBase64Jpeg = { "FAKE_JPEG_$idx" }
                )
            }
        )
    }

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
