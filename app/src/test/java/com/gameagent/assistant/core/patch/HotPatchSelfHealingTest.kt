package com.gameagent.assistant.core.patch

import com.gameagent.assistant.core.config.AppConfig
import com.gameagent.assistant.core.config.AppConfigValidator
import com.gameagent.assistant.core.config.AsrProvider
import com.gameagent.assistant.core.config.ModelEndpointConfig
import com.gameagent.assistant.core.network.GroundingBox
import com.gameagent.assistant.core.network.OpenAiCompatibleClient
import com.gameagent.assistant.core.network.VlmActionType
import com.gameagent.assistant.core.pipeline.AccessibilityNodeSelector
import com.gameagent.assistant.core.pipeline.MatcherType
import com.gameagent.assistant.core.pipeline.PipelineNode
import com.gameagent.assistant.core.pipeline.PipelinePackage
import com.gameagent.assistant.core.pipeline.PipelineRepository
import com.gameagent.assistant.core.pipeline.StructuralFingerprint
import com.gameagent.assistant.core.vision.ExtractedTemplateFeature
import com.gameagent.assistant.core.vision.RelativeColorPoint
import com.gameagent.assistant.service.accessibility.A11ySnapshot
import com.gameagent.assistant.service.accessibility.CompactUiElement
import com.gameagent.assistant.service.accessibility.GestureDispatchBackend
import com.gameagent.assistant.service.accessibility.GestureDispatchRequest
import com.gameagent.assistant.service.accessibility.HumanizedGestureExecutor
import com.gameagent.assistant.service.accessibility.JitterConfig
import com.gameagent.assistant.service.accessibility.PerceptionMode
import com.gameagent.assistant.service.accessibility.ViewportRect
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class HotPatchSelfHealingTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var client: OpenAiCompatibleClient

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

    private fun buildA11ySnapshot(
        pkg: String,
        act: String,
        elements: List<CompactUiElement>
    ): A11ySnapshot = A11ySnapshot(
        packageName = pkg,
        activityName = act,
        elements = elements,
        perceptionMode = PerceptionMode.HYBRID_A11Y_AND_VISION,
        windowCount = 2,
        capturedAtMs = 123456L
    )

    private fun sampleBasePipeline(repo: PipelineRepository): PipelinePackage {
        val tmplDir = repo.templatesDir("pipe_target").apply { mkdirs() }
        val tmplFile = File(tmplDir, "node_claim.png").apply {
            writeBytes(byteArrayOf(1, 2, 3, 4, 5))
        }
        val oldSnap = buildA11ySnapshot(
            pkg = "com.game.demo",
            act = "MainActivity",
            elements = listOf(
                CompactUiElement(0, text = "旧领取", clickable = true, viewId = "btn_old", bounds = listOf(200, 600, 400, 700))
            )
        )
        val pkg = PipelinePackage(
            id = "pipe_target",
            name = "日常签到",
            version = 1,
            timeoutMs = 20_000L,
            entryNodeId = "node_claim",
            pipelineNodes = listOf(
                PipelineNode(
                    id = "node_claim",
                    name = "领取奖励",
                    matcherType = MatcherType.TEMPLATE,
                    roi = listOf(180, 580, 420, 720),
                    templatePath = tmplFile.absolutePath,
                    threshold = 0.90,
                    fingerprint = StructuralFingerprint.fromA11ySnapshot(oldSnap),
                    next = emptyList(),
                    jumpBack = emptyList(),
                    waitFreezesMs = 0L,
                    action = "tap",
                    actionBox = listOf(200, 600, 400, 700),
                    waitMs = 300L
                )
            )
        )
        repo.save(pkg)
        return pkg
    }

    @Test
    fun twoStageSelfHealing_routesVisionFirstExecutesRecoveryTapThenGeneratesFullDeclarativePatch() = runTest {
        val repo = PipelineRepository(tempFolder.newFolder("pipes_2stage"))
        val pkg = sampleBasePipeline(repo)
        val hotPatchManager = HotPatchManager(repo, client)

        val eventLog = mutableListOf<String>()
        val capturedRequests = mutableListOf<Pair<String, String>>()

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                val body = request.body.readUtf8()
                capturedRequests += path to body
                return when {
                    path.startsWith("/vision") -> {
                        eventLog += "stage1_vision_called"
                        val content = """{"thought":"检测到广告弹窗右上角关闭按钮","action":"tap","box":[840,60,940,160],"endBox":null,"waitMs":400,"confidence":0.95}"""
                        val escaped = content.replace("\"", "\\\"")
                        MockResponse().setResponseCode(200)
                            .setBody("""{"choices":[{"message":{"role":"assistant","content":"$escaped"}}]}""")
                    }
                    path.startsWith("/main") -> {
                        eventLog += "stage2_main_called"
                        val patchJson = """
                            {
                              "patch_summary": "关闭广告弹窗并添加JumpBack、下调阈值与静止等待、刷新指纹",
                              "patch_ops": {
                                "upsert_pipeline_nodes": [
                                  {
                                    "id": "node_claim",
                                    "name": "领取奖励（修复后）",
                                    "matcherType": "ACCESSIBILITY_NODE",
                                    "roi": [200, 600, 420, 720],
                                    "accessibilitySelector": {"text": "立即领取", "viewId": "btn_claim_new", "clickable": true},
                                    "threshold": 0.85,
                                    "next": [],
                                    "jumpBack": [],
                                    "waitFreezesMs": 300,
                                    "action": "tap",
                                    "actionBox": [210, 610, 410, 710],
                                    "waitMs": 500
                                  }
                                ],
                                "add_jump_back_nodes": [
                                  {
                                    "node": {
                                      "id": "jb_close_ad",
                                      "name": "关闭广告弹窗",
                                      "matcherType": "TEMPLATE",
                                      "roi": [800, 40, 980, 200],
                                      "templatePath": null,
                                      "greenMask": false,
                                      "threshold": 0.78,
                                      "next": [],
                                      "jumpBack": [],
                                      "waitFreezesMs": 0,
                                      "action": "tap",
                                      "actionBox": [840, 60, 940, 160],
                                      "waitMs": 500
                                    },
                                    "attach_to_parent_node_id": "node_claim",
                                    "global": false
                                  }
                                ],
                                "threshold_adjustments": {"node_claim": 0.72},
                                "wait_adjustments": {"node_claim": 1200},
                                "wait_freezes_adjustments": {"node_claim": 900},
                                "refresh_fingerprints": ["node_claim"]
                              }
                            }
                        """.trimIndent().replace("\"", "\\\"").replace("\n", "")
                        MockResponse().setResponseCode(200)
                            .setBody("""{"choices":[{"message":{"role":"assistant","content":"$patchJson"}}]}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val recordedTaps = mutableListOf<Pair<Float, Float>>()
        val gestureExecutor = HumanizedGestureExecutor(
            backend = GestureDispatchBackend { req, _, _ ->
                if (req is GestureDispatchRequest.Tap) {
                    eventLog += "stage1_gesture_executed"
                    recordedTaps += req.x to req.y
                }
                true
            },
            jitter = JitterConfig(maxOffsetPx = 3f)
        )

        val orchestrator = SelfHealingOrchestrator(
            openAiClient = client,
            hotPatchManager = hotPatchManager,
            gestureExecutorProvider = { gestureExecutor },
            viewportProvider = { ViewportRect(left = 0, top = 0, width = 1280, height = 720) }
        )

        val cfg = AppConfigValidator.validate(
            AppConfig(
                mainModel = ModelEndpointConfig(
                    baseUrl = server.url("/main/v1").toString().trimEnd('/'),
                    apiKey = "k-main",
                    model = "deepseek-chat",
                    supportsVision = false
                ),
                visionModelEnabled = true,
                groundingModel = ModelEndpointConfig(
                    baseUrl = server.url("/vision/v1").toString().trimEnd('/'),
                    apiKey = "k-vision",
                    model = "ui-tars-7b",
                    supportsVision = true
                ),
                asrProvider = AsrProvider.SHERPA_ONNX
            )
        )

        val liveA11y = buildA11ySnapshot(
            pkg = "com.game.demo",
            act = "PopupActivity",
            elements = listOf(
                CompactUiElement(0, text = "立即领取", clickable = true, viewId = "btn_claim_new", bounds = listOf(210, 610, 410, 710)),
                CompactUiElement(1, contentDesc = "关闭弹窗", clickable = true, viewId = "btn_ad_close", bounds = listOf(840, 60, 940, 160))
            )
        )
        val context = SelfHealingContext(
            pipeline = pkg,
            failedNodeId = "node_claim",
            failureReason = "Fast Path 节点识别超时 (20000ms >= 20000ms)",
            screenshotBase64Jpeg = "FAKE_720P_JPEG_BASE64",
            a11ySnapshot = liveA11y
        )

        val result = orchestrator.runSelfHealing(
            config = cfg,
            context = context,
            userInstruction = "关掉这个广告弹窗并加为 JumpBack，同时把阈值调低、刷新指纹并增加静止等待"
        )

        // Verify strict execution order: Stage 1 vision -> Stage 1 tap -> Stage 2 main model
        assertEquals(
            listOf("stage1_vision_called", "stage1_gesture_executed", "stage2_main_called"),
            eventLog
        )
        assertTrue(result.recoveryExecuted)
        assertFalse(result.requiresManualAttention)
        assertEquals(VlmActionType.TAP, result.recoveryDecision.actionType())
        assertEquals(1, recordedTaps.size)
        val (tapX, tapY) = recordedTaps.single()
        assertTrue("Tap X=$tapX should be near [840..940]/1000 * 1280", tapX in (0.84f * 1280f)..(0.94f * 1280f))
        assertTrue("Tap Y=$tapY should be near [60..160]/1000 * 720", tapY in (0.06f * 720f)..(0.16f * 720f))

        // Verify Stage 1 received 720p image + compact UI tree, and Stage 2 received recovery context + UI tree (and no image since supportsVision=false)
        assertEquals(2, capturedRequests.size)
        val (stage1Path, stage1Body) = capturedRequests[0]
        val (stage2Path, stage2Body) = capturedRequests[1]
        assertTrue(stage1Path.startsWith("/vision"))
        assertTrue(stage1Body.contains("FAKE_720P_JPEG_BASE64"))
        assertTrue(stage1Body.contains("btn_ad_close"))

        assertTrue(stage2Path.startsWith("/main"))
        assertFalse("supportsVision=false must NOT send image to main model", stage2Body.contains("FAKE_720P_JPEG_BASE64"))
        assertTrue(stage2Body.contains("node_claim"))
        assertTrue(stage2Body.contains("[840, 60, 940, 160]"))
        assertTrue(stage2Body.contains("btn_claim_new"))

        // Apply proposal and verify resulting pipeline
        val snapId = hotPatchManager.applyPatchWithRecropHandler(
            pipelineId = "pipe_target",
            ops = result.proposal.patchOps,
            currentA11ySnapshot = liveA11y,
            recropHandler = { ExtractedTemplateFeature("/unused", emptyList()) }
        )
        assertTrue(snapId.startsWith("v"))

        val updated = repo.load("pipe_target")
        assertEquals(2, updated.version)
        val updatedNodes = updated.resolvePipelineNodes()
        val updatedClaim = updatedNodes.first { it.id == "node_claim" }
        val addedJb = updatedNodes.first { it.id == "jb_close_ad" }
        assertEquals("领取奖励（修复后）", updatedClaim.name)
        assertEquals(0.72, updatedClaim.threshold, 1e-6)
        assertEquals(1200L, updatedClaim.waitMs)
        assertEquals(900L, updatedClaim.waitFreezesMs)
        assertEquals("jb_close_ad", updatedClaim.jumpBack.firstOrNull())
        assertEquals("关闭广告弹窗", addedJb.name)
        assertNotNull(updatedClaim.fingerprint)
        assertEquals("PopupActivity", updatedClaim.fingerprint!!.activityName)
        assertEquals(2, updatedClaim.fingerprint!!.elementSignatures.size)
    }

    @Test
    fun twoStageSelfHealing_handlesNeedManualPinWithoutCrashAndAttaches720pImageWhenMainSupportsVision() = runTest {
        val repo = PipelineRepository(tempFolder.newFolder("pipes_manual_pin"))
        val pkg = sampleBasePipeline(repo)
        val hotPatchManager = HotPatchManager(repo, client)

        val capturedStage2Body = mutableListOf<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                return if (body.contains("GUI 智能体")) {
                    val content = """{"thought":"界面存在滑动验证码需要人工标点","action":"need_manual_pin","box":null,"endBox":null,"waitMs":0,"confidence":0.25}"""
                    val esc = content.replace("\"", "\\\"")
                    MockResponse().setResponseCode(200)
                        .setBody("""{"choices":[{"message":{"role":"assistant","content":"$esc"}}]}""")
                } else {
                    capturedStage2Body += body
                    val patchJson = """
                        {
                          "patch_summary": "放宽模板匹配阈值",
                          "patch_ops": {
                            "threshold_adjustments": {"node_claim": 0.68}
                          }
                        }
                    """.trimIndent().replace("\"", "\\\"").replace("\n", "")
                    MockResponse().setResponseCode(200)
                        .setBody("""{"choices":[{"message":{"role":"assistant","content":"$patchJson"}}]}""")
                }
            }
        }

        var gesturesInvoked = 0
        val gestureExecutor = HumanizedGestureExecutor(
            backend = GestureDispatchBackend { _, _, _ ->
                gesturesInvoked++
                true
            }
        )
        val orchestrator = SelfHealingOrchestrator(
            openAiClient = client,
            hotPatchManager = hotPatchManager,
            gestureExecutorProvider = { gestureExecutor },
            viewportProvider = { ViewportRect(0, 0, 1280, 720) }
        )

        val cfg = AppConfigValidator.validate(
            AppConfig(
                mainModel = ModelEndpointConfig(
                    baseUrl = server.url("/main/v1").toString().trimEnd('/'),
                    apiKey = "k-main",
                    model = "gpt-4o",
                    supportsVision = true
                ),
                visionModelEnabled = false,
                asrProvider = AsrProvider.SHERPA_ONNX
            )
        )

        val context = SelfHealingContext(
            pipeline = pkg,
            failedNodeId = "node_claim",
            failureReason = "无法识别",
            screenshotBase64Jpeg = "720P_MAIN_VISION_IMG",
            a11ySnapshot = null
        )

        val result = orchestrator.runSelfHealing(cfg, context, "把识别阈值调低到 0.68")
        assertFalse(result.recoveryExecuted)
        assertTrue(result.requiresManualAttention)
        assertEquals(VlmActionType.NEED_MANUAL_PIN, result.recoveryDecision.actionType())
        assertEquals(0, gesturesInvoked)
        assertEquals(1, capturedStage2Body.size)
        assertTrue(
            "Main model with supportsVision=true must receive 720p screenshot",
            capturedStage2Body.single().contains("720P_MAIN_VISION_IMG")
        )
        assertEquals(0.68, result.proposal.patchOps.thresholdAdjustments.single().newThreshold, 1e-6)
    }

    @Test
    fun staleRulesReplacedInPlace_noOldSelectorTemplateOrFingerprintPoisoning() {
        val repo = PipelineRepository(tempFolder.newFolder("pipes_stale"))
        val manager = HotPatchManager(repo, client)

        val tmplDir = repo.templatesDir("pipe_stale").apply { mkdirs() }
        val oldTemplate = File(tmplDir, "node_app.png").apply { writeBytes(byteArrayOf(9, 9, 9)) }

        val staleFp = StructuralFingerprint(
            packageName = "com.stale.oldpkg",
            activityName = "OldStaleActivity",
            elementSignatures = listOf("id=old_stale_btn|t=旧失效按钮|d=|c=1|s=0|e=0")
        )
        val initial = PipelinePackage(
            id = "pipe_stale",
            name = "防毒化测试",
            version = 1,
            entryNodeId = "node_app",
            globalJumpBackNodeIds = listOf("jb_legacy", "jb_ad"),
            pipelineNodes = listOf(
                PipelineNode(
                    id = "node_app",
                    name = "旧应用节点",
                    matcherType = MatcherType.ACCESSIBILITY_NODE,
                    roi = listOf(10, 10, 200, 200),
                    templatePath = oldTemplate.absolutePath,
                    threshold = 0.91,
                    accessibilitySelector = AccessibilityNodeSelector(text = "旧失效按钮", viewId = "old_stale_btn", clickable = true),
                    fingerprint = staleFp,
                    jumpBack = listOf("jb_legacy", "jb_ad")
                ),
                PipelineNode(
                    id = "jb_legacy",
                    name = "旧弹窗",
                    matcherType = MatcherType.TEMPLATE,
                    templatePath = oldTemplate.absolutePath
                ),
                PipelineNode(
                    id = "jb_ad",
                    name = "广告关闭",
                    matcherType = MatcherType.TEMPLATE,
                    templatePath = oldTemplate.absolutePath
                )
            )
        )
        repo.save(initial)

        val freshA11y = buildA11ySnapshot(
            pkg = "com.fresh.app",
            act = "FreshActivity",
            elements = listOf(
                CompactUiElement(0, text = "新确认按钮", clickable = true, viewId = "new_confirm_btn", bounds = listOf(300, 500, 600, 620))
            )
        )

        val ops = PipelinePatchOps(
            upsertPipelineNodes = listOf(
                PipelineNode(
                    id = "node_app",
                    name = "新应用节点",
                    matcherType = MatcherType.ACCESSIBILITY_NODE,
                    roi = listOf(300, 500, 600, 620),
                    accessibilitySelector = AccessibilityNodeSelector(text = "新确认按钮", viewId = "new_confirm_btn", clickable = true),
                    jumpBack = listOf("jb_legacy", "jb_ad")
                )
            ),
            addJumpBackNodes = listOf(
                JumpBackPatchSpec(
                    node = PipelineNode(
                        id = "jb_ad",
                        name = "新版广告关闭",
                        matcherType = MatcherType.ACCESSIBILITY_NODE,
                        accessibilitySelector = AccessibilityNodeSelector(text = "跳过广告", clickable = true)
                    ),
                    attachToParentNodeId = "node_app",
                    global = true
                )
            ),
            refreshFingerprints = listOf("node_app")
        )

        manager.applyPatchWithRecropHandler("pipe_stale", ops, freshA11y) {
            ExtractedTemplateFeature("/unused", emptyList())
        }

        val savedJson = File(repo.pipelineDir("pipe_stale"), "pipeline.json").readText()
        val reloaded = repo.load("pipe_stale")
        val updatedApp = reloaded.resolvePipelineNodes().first { it.id == "node_app" }

        // Old stale rules MUST NOT remain anywhere on the patched node
        assertEquals("新确认按钮", updatedApp.accessibilitySelector?.text)
        assertEquals("new_confirm_btn", updatedApp.accessibilitySelector?.viewId)
        assertFalse(savedJson.contains("旧失效按钮"))
        assertFalse(savedJson.contains("old_stale_btn"))
        assertFalse(savedJson.contains("com.stale.oldpkg"))
        assertEquals("com.fresh.app", updatedApp.fingerprint?.packageName)
        assertEquals("FreshActivity", updatedApp.fingerprint?.activityName)

        // New [JumpBack] node must be placed at HEAD (index 0) and deduplicated
        assertEquals(listOf("jb_ad", "jb_legacy"), updatedApp.jumpBack)
        assertEquals(listOf("jb_ad", "jb_legacy"), reloaded.globalJumpBackNodeIds)
        assertEquals("新版广告关闭", reloaded.resolvePipelineNodes().first { it.id == "jb_ad" }.name)

        // Recrop template also purges stale template path & stale accessibility selector in-place
        val newTmpl = File(tmplDir, "node_app.png")
        val recropOps = PipelinePatchOps(
            recropTemplates = listOf(
                TemplateRecropOp(
                    nodeId = "node_app",
                    newBox = GroundingBox(100, 200, 300, 400),
                    newThreshold = 0.76,
                    greenMask = true
                )
            )
        )
        manager.applyPatchWithRecropHandler("pipe_stale", recropOps, freshA11y) {
            newTmpl.writeBytes(byteArrayOf(7, 7, 7, 7))
            ExtractedTemplateFeature(
                templatePath = newTmpl.absolutePath,
                colorPoints = listOf(RelativeColorPoint(0.5f, 0.5f, 200, 100, 50))
            )
        }
        val afterRecrop = repo.load("pipe_stale").resolvePipelineNodes().first { it.id == "node_app" }
        assertEquals(MatcherType.TEMPLATE, afterRecrop.matcherType)
        assertEquals(newTmpl.absolutePath, afterRecrop.templatePath)
        assertEquals(0.76, afterRecrop.threshold, 1e-6)
        assertTrue(afterRecrop.greenMask)
        assertEquals(null, afterRecrop.accessibilitySelector)
        assertEquals(null, afterRecrop.fingerprint)
    }

    @Test
    fun backupFailure_leavesPipelineJsonAndTemplatesCompletelyUntouched() {
        val repo = PipelineRepository(tempFolder.newFolder("pipes_backup_fail"))
        val manager = HotPatchManager(repo, client)
        sampleBasePipeline(repo)

        val liveJson = File(repo.pipelineDir("pipe_target"), "pipeline.json")
        val liveTmpl = File(repo.templatesDir("pipe_target"), "node_claim.png")
        val origJsonBytes = liveJson.readBytes()
        val origTmplBytes = liveTmpl.readBytes()

        // Corrupt snapshots root by placing a regular file where snapshots/ directory must be created
        File(repo.pipelineDir("pipe_target"), "snapshots").writeText("CORRUPT_LOCK_FILE")

        val ops = PipelinePatchOps(
            thresholdAdjustments = listOf(ThresholdAdjustment("node_claim", 0.65)),
            recropTemplates = listOf(TemplateRecropOp("node_claim", GroundingBox(10, 10, 100, 100), 0.65))
        )

        assertThrows(IllegalStateException::class.java) {
            manager.applyPatchWithRecropHandler("pipe_target", ops) {
                liveTmpl.writeBytes(byteArrayOf(99, 99, 99))
                ExtractedTemplateFeature(liveTmpl.absolutePath, emptyList())
            }
        }

        // Neither pipeline.json nor templates/ was touched!
        assertTrue(liveJson.readBytes().contentEquals(origJsonBytes))
        assertTrue(liveTmpl.readBytes().contentEquals(origTmplBytes))
    }

    @Test
    fun multiVersionImmutableSnapshots_byteForByteRollbackAndTargetIsolation() {
        val repo = PipelineRepository(tempFolder.newFolder("pipes_multiversion"))
        val manager = HotPatchManager(repo, client)

        // Create unrelated sibling package `pipeline_other` to verify strict target isolation
        val otherTemplatesDir = repo.templatesDir("pipeline_other").apply { mkdirs() }
        val otherPng = File(otherTemplatesDir, "other.png").apply {
            writeBytes(byteArrayOf(42, 43, 44, 45))
        }
        repo.save(
            PipelinePackage(
                id = "pipeline_other",
                name = "非目标任务包",
                version = 7,
                entryNodeId = "other_1",
                pipelineNodes = listOf(
                    PipelineNode(
                        id = "other_1",
                        name = "其他节点",
                        matcherType = MatcherType.TEMPLATE,
                        templatePath = otherPng.absolutePath
                    )
                )
            )
        )
        val otherJsonOrig = File(repo.pipelineDir("pipeline_other"), "pipeline.json").readBytes()
        val otherPngOrig = otherPng.readBytes()

        // Create target package v1 with templates/node_a.png
        val tmplDir = repo.templatesDir("pipe_target").apply { mkdirs() }
        val nodeAPng = File(tmplDir, "node_a.png").apply {
            writeBytes(byteArrayOf(10, 20, 30, 40))
        }
        val v1 = PipelinePackage(
            id = "pipe_target",
            name = "多版本回滚测试",
            version = 1,
            entryNodeId = "node_a",
            pipelineNodes = listOf(
                PipelineNode(
                    id = "node_a",
                    name = "节点A",
                    matcherType = MatcherType.TEMPLATE,
                    templatePath = nodeAPng.absolutePath,
                    threshold = 0.85
                )
            )
        )
        repo.save(v1)
        val v1JsonBytes = File(repo.pipelineDir("pipe_target"), "pipeline.json").readBytes()
        val v1PngBytes = nodeAPng.readBytes()

        // Hot-Patch 1 -> snapshot v1, updates pipeline.json + overwrites node_a.png + adds node_jump.png
        val patch1 = PipelinePatchOps(
            addJumpBackNodes = listOf(
                JumpBackPatchSpec(
                    node = PipelineNode(
                        id = "node_jump",
                        name = "弹窗关闭",
                        matcherType = MatcherType.TEMPLATE,
                        templatePath = File(tmplDir, "node_jump.png").absolutePath,
                        threshold = 0.78
                    ),
                    attachToParentNodeId = "node_a"
                )
            ),
            recropTemplates = listOf(
                TemplateRecropOp("node_a", GroundingBox(100, 100, 300, 300), newThreshold = 0.77)
            )
        )
        val snapV1 = manager.applyPatchWithRecropHandler("pipe_target", patch1) { op ->
            val out = File(tmplDir, "${op.nodeId}.png")
            out.writeBytes(byteArrayOf(50, 51, 52, 53, 54))
            File(tmplDir, "node_jump.png").writeBytes(byteArrayOf(70, 71, 72))
            ExtractedTemplateFeature(out.absolutePath, emptyList())
        }
        val v2JsonBytes = File(repo.pipelineDir("pipe_target"), "pipeline.json").readBytes()
        val v2NodeABytes = nodeAPng.readBytes()
        val v2JumpBytes = File(tmplDir, "node_jump.png").readBytes()

        // Hot-Patch 2 -> snapshot v2, updates pipeline.json + modifies node_a.png + node_jump.png + adds node_extra.png
        val patch2 = PipelinePatchOps(
            thresholdAdjustments = listOf(ThresholdAdjustment("node_a", 0.66)),
            recropTemplates = listOf(
                TemplateRecropOp("node_a", GroundingBox(120, 120, 320, 320), newThreshold = 0.66)
            )
        )
        val snapV2 = manager.applyPatchWithRecropHandler("pipe_target", patch2) { op ->
            val out = File(tmplDir, "${op.nodeId}.png")
            out.writeBytes(byteArrayOf(80, 81, 82))
            File(tmplDir, "node_jump.png").writeBytes(byteArrayOf(90, 91, 92, 93))
            File(tmplDir, "node_extra.png").writeBytes(byteArrayOf(100, 101))
            ExtractedTemplateFeature(out.absolutePath, emptyList())
        }

        assertEquals(listOf(snapV1, snapV2), manager.listSnapshotIds("pipe_target"))

        val snapV1Dir = File(File(repo.pipelineDir("pipe_target"), "snapshots"), snapV1)
        val snapV2Dir = File(File(repo.pipelineDir("pipe_target"), "snapshots"), snapV2)
        assertTrue(File(snapV1Dir, "pipeline.json").readBytes().contentEquals(v1JsonBytes))
        assertTrue(File(snapV1Dir, "templates/node_a.png").readBytes().contentEquals(v1PngBytes))
        assertTrue(File(snapV2Dir, "pipeline.json").readBytes().contentEquals(v2JsonBytes))
        assertTrue(File(snapV2Dir, "templates/node_a.png").readBytes().contentEquals(v2NodeABytes))
        assertTrue(File(snapV2Dir, "templates/node_jump.png").readBytes().contentEquals(v2JumpBytes))

        // Rollback to v1 -> 100% byte-for-byte match with v1 snapshot, AND node_jump.png / node_extra.png removed
        val restoredV1 = manager.rollbackToSnapshot("pipe_target", snapV1)
        assertEquals(1, restoredV1.version)
        val liveJsonAfterV1 = File(repo.pipelineDir("pipe_target"), "pipeline.json").readBytes()
        assertTrue(liveJsonAfterV1.contentEquals(File(snapV1Dir, "pipeline.json").readBytes()))
        assertEquals(setOf("node_a.png"), tmplDir.listFiles()?.map { it.name }?.toSet())
        assertTrue(nodeAPng.readBytes().contentEquals(v1PngBytes))
        assertFalse(File(tmplDir, "node_jump.png").exists())
        assertFalse(File(tmplDir, "node_extra.png").exists())

        // Rollback to v2 -> proves snapshots are immutable & arbitrary historical version rollback works byte-for-byte
        val restoredV2 = manager.rollbackToSnapshot("pipe_target", snapV2)
        assertEquals(2, restoredV2.version)
        val liveJsonAfterV2 = File(repo.pipelineDir("pipe_target"), "pipeline.json").readBytes()
        assertTrue(liveJsonAfterV2.contentEquals(File(snapV2Dir, "pipeline.json").readBytes()))
        assertEquals(setOf("node_a.png", "node_jump.png"), tmplDir.listFiles()?.map { it.name }?.toSet())
        assertTrue(nodeAPng.readBytes().contentEquals(v2NodeABytes))
        assertTrue(File(tmplDir, "node_jump.png").readBytes().contentEquals(v2JumpBytes))
        assertFalse(File(tmplDir, "node_extra.png").exists())

        // Verify immutable snapshots themselves were never altered
        assertTrue(File(snapV1Dir, "pipeline.json").readBytes().contentEquals(v1JsonBytes))
        assertTrue(File(snapV2Dir, "pipeline.json").readBytes().contentEquals(v2JsonBytes))

        // Verify non-target sibling package `pipeline_other` has ZERO modifications
        assertTrue(File(repo.pipelineDir("pipeline_other"), "pipeline.json").readBytes().contentEquals(otherJsonOrig))
        assertTrue(otherPng.readBytes().contentEquals(otherPngOrig))
    }

    @Test
    fun pathTraversalAndCrossPackagePatch_failsLoud() {
        val repo = PipelineRepository(tempFolder.newFolder("pipes_security"))
        val manager = HotPatchManager(repo, client)

        for (badId in listOf("", " ", ".", "..", "../other", "sub/dir", "sub\\dir", "bad..id")) {
            assertThrows(IllegalArgumentException::class.java) {
                repo.pipelineDir(badId)
            }
            assertThrows(IllegalArgumentException::class.java) {
                manager.listSnapshotIds(badId)
            }
        }

        val crossPackageJson = """
            {
              "target_pipeline_id": "pipeline_other",
              "patch_summary": "越权修改其他包",
              "patch_ops": {
                "threshold_adjustments": {"node_a": 0.5}
              }
            }
        """.trimIndent()

        val err = assertThrows(IllegalStateException::class.java) {
            manager.parseHotPatchProposal(crossPackageJson, expectedPipelineId = "pipe_target")
        }
        assertTrue(err.message.orEmpty().contains("非目标任务包"))
    }

    @Test
    fun midPatchRecropFailure_automaticallyRollsBackLiveJsonAndTemplatesByteForByte() {
        val repo = PipelineRepository(tempFolder.newFolder("pipes_mid_fail"))
        val manager = HotPatchManager(repo, client)

        val tmplDir = repo.templatesDir("pipe_target").apply { mkdirs() }
        val node1Png = File(tmplDir, "node_1.png").apply { writeBytes(byteArrayOf(11, 22, 33, 44)) }
        val node2Png = File(tmplDir, "node_2.png").apply { writeBytes(byteArrayOf(55, 66, 77, 88)) }

        val pkg = PipelinePackage(
            id = "pipe_target",
            name = "中途失败原子回滚",
            version = 1,
            entryNodeId = "node_1",
            pipelineNodes = listOf(
                PipelineNode(
                    id = "node_1",
                    name = "节点1",
                    matcherType = MatcherType.TEMPLATE,
                    templatePath = node1Png.absolutePath,
                    threshold = 0.85,
                    next = listOf("node_2")
                ),
                PipelineNode(
                    id = "node_2",
                    name = "节点2",
                    matcherType = MatcherType.TEMPLATE,
                    templatePath = node2Png.absolutePath,
                    threshold = 0.85
                )
            )
        )
        repo.save(pkg)
        val liveJson = File(repo.pipelineDir("pipe_target"), "pipeline.json")
        val origJsonBytes = liveJson.readBytes()
        val orig1Bytes = node1Png.readBytes()
        val orig2Bytes = node2Png.readBytes()

        val ops = PipelinePatchOps(
            recropTemplates = listOf(
                TemplateRecropOp("node_1", GroundingBox(100, 100, 200, 200), newThreshold = 0.72),
                TemplateRecropOp("node_2", GroundingBox(300, 300, 400, 400), newThreshold = 0.73)
            )
        )

        val thrown = assertThrows(IllegalStateException::class.java) {
            manager.applyPatchWithRecropHandler("pipe_target", ops) { op ->
                if (op.nodeId == "node_1") {
                    // First recrop mutates templates/node_1.png on disk
                    node1Png.writeBytes(byteArrayOf(99, 98, 97, 96, 95))
                    ExtractedTemplateFeature(node1Png.absolutePath, emptyList())
                } else {
                    // Second recrop fails mid-way!
                    throw IllegalStateException("模拟第 2 条重切模板失败")
                }
            }
        }
        assertTrue(thrown.message.orEmpty().contains("第 2 条重切模板失败"))

        // Live pipeline.json & templates/ MUST be automatically rolled back byte-for-byte
        assertTrue(liveJson.readBytes().contentEquals(origJsonBytes))
        assertTrue(node1Png.readBytes().contentEquals(orig1Bytes))
        assertTrue(node2Png.readBytes().contentEquals(orig2Bytes))
        assertEquals(setOf("node_1.png", "node_2.png"), tmplDir.listFiles()?.map { it.name }?.toSet())
    }

    @Test
    fun maliciousNodeIdPathTraversal_failsLoudAndLeavesOtherPackageUntouched() {
        val repo = PipelineRepository(tempFolder.newFolder("pipes_node_traversal"))
        val manager = HotPatchManager(repo, client)
        sampleBasePipeline(repo)

        val otherTmplDir = repo.templatesDir("pipeline_other").apply { mkdirs() }
        val hijackPng = File(otherTmplDir, "hijack.png").apply {
            writeBytes(byteArrayOf(7, 8, 9, 10))
        }
        repo.save(
            PipelinePackage(
                id = "pipeline_other",
                name = "隔离目标包",
                version = 3,
                entryNodeId = "other_entry",
                pipelineNodes = listOf(
                    PipelineNode(
                        id = "other_entry",
                        name = "隔离节点",
                        matcherType = MatcherType.TEMPLATE,
                        templatePath = hijackPng.absolutePath
                    )
                )
            )
        )
        val otherJsonOrig = File(repo.pipelineDir("pipeline_other"), "pipeline.json").readBytes()
        val otherPngOrig = hijackPng.readBytes()

        val evilNodeId = "../../pipeline_other/templates/hijack"

        // 1) Upsert + recrop with malicious nodeId
        val evilOpsUpsertAndRecrop = PipelinePatchOps(
            upsertPipelineNodes = listOf(
                PipelineNode(
                    id = evilNodeId,
                    name = "恶意节点",
                    matcherType = MatcherType.TEMPLATE
                )
            ),
            recropTemplates = listOf(
                TemplateRecropOp(evilNodeId, GroundingBox(10, 10, 100, 100), newThreshold = 0.7)
            )
        )
        assertThrows(IllegalArgumentException::class.java) {
            manager.applyPatchWithRecropHandler("pipe_target", evilOpsUpsertAndRecrop) { op ->
                val out = File(repo.templatesDir("pipe_target"), "${op.nodeId}.png")
                out.parentFile?.mkdirs()
                out.writeBytes(byteArrayOf(66, 66, 66))
                ExtractedTemplateFeature(out.absolutePath, emptyList())
            }
        }

        // 2) JumpBack / threshold / waitFreezes / refreshFingerprints with malicious nodeId
        val evilJumpBackOps = PipelinePatchOps(
            addJumpBackNodes = listOf(
                JumpBackPatchSpec(
                    node = PipelineNode(id = evilNodeId, name = "恶意弹窗", matcherType = MatcherType.TEMPLATE),
                    attachToParentNodeId = "node_claim"
                )
            )
        )
        assertThrows(IllegalArgumentException::class.java) {
            manager.applyPatchWithRecropHandler("pipe_target", evilJumpBackOps) {
                ExtractedTemplateFeature("/unused", emptyList())
            }
        }

        val evilThresholdOps = PipelinePatchOps(
            thresholdAdjustments = listOf(ThresholdAdjustment(evilNodeId, 0.6))
        )
        assertThrows(IllegalArgumentException::class.java) {
            manager.applyPatchWithRecropHandler("pipe_target", evilThresholdOps) {
                ExtractedTemplateFeature("/unused", emptyList())
            }
        }

        // Verify sibling package `pipeline_other` has ZERO modifications
        assertTrue(File(repo.pipelineDir("pipeline_other"), "pipeline.json").readBytes().contentEquals(otherJsonOrig))
        assertTrue(hijackPng.readBytes().contentEquals(otherPngOrig))
    }
}
