package com.gameagent.assistant.core.pipeline

import com.gameagent.assistant.core.network.GroundingBox
import com.gameagent.assistant.core.network.OpenAiCompatibleClient
import com.gameagent.assistant.core.vision.ExtractedTemplateFeature
import com.gameagent.assistant.core.vision.RelativeColorPoint
import com.gameagent.assistant.service.accessibility.A11ySnapshot
import com.gameagent.assistant.service.accessibility.CompactUiElement
import com.gameagent.assistant.service.accessibility.PerceptionMode
import com.gameagent.assistant.service.agent.DemonstrationRecorder
import com.gameagent.assistant.service.agent.TrajectoryStepRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StructuralFingerprintAndCompilerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun sampleSnapshot(
        pkg: String = "com.example.shop",
        act: String = "com.example.shop.HomeActivity",
        labels: List<String>
    ): A11ySnapshot {
        val elements = labels.mapIndexed { idx, label ->
            CompactUiElement(
                index = idx,
                text = label,
                clickable = true,
                viewId = "$pkg:id/item_$idx",
                bounds = listOf(50, 100 + idx * 80, 950, 160 + idx * 80)
            )
        }
        return A11ySnapshot(
            packageName = pkg,
            activityName = act,
            elements = elements,
            perceptionMode = PerceptionMode.HYBRID_A11Y_AND_VISION,
            degraded = false,
            windowCount = 1
        )
    }

    @Test
    fun structuralFingerprint_jaccardGuardEnforcesPackageNameAnd085Threshold() {
        val baseLabels = (1..10).map { "菜单项_$it" }
        val baseFp = StructuralFingerprint.fromA11ySnapshot(sampleSnapshot(labels = baseLabels))

        // 9 out of 10 identical + 0 extra -> Jaccard = 0.90 >= 0.85 -> matches
        val minorChangeFp = StructuralFingerprint.fromA11ySnapshot(
            sampleSnapshot(labels = baseLabels.take(9) + listOf("动态角标_99"))
        )
        // Intersection = 9, Union = 11 -> 9/11 = 0.818 < 0.85; let's test 10/11 = 0.909
        val minorChange11 = StructuralFingerprint.fromA11ySnapshot(
            sampleSnapshot(labels = baseLabels + listOf("动态角标_99"))
        )
        val jaccardPass = baseFp.computeJaccard(minorChange11)
        assertTrue("Expected Jaccard >= 0.85, got $jaccardPass", jaccardPass >= 0.85)
        assertTrue(baseFp.matches(minorChange11))
        assertFalse(baseFp.matches(minorChangeFp))

        // Page switch: completely different elements -> Jaccard < 0.85
        val otherPageFp = StructuralFingerprint.fromA11ySnapshot(
            sampleSnapshot(
                act = "com.example.shop.HomeActivity",
                labels = listOf("结算页", "立即付款", "收货地址", "优惠券")
            )
        )
        assertTrue(baseFp.computeJaccard(otherPageFp) < 0.85)
        assertFalse(baseFp.matches(otherPageFp))

        // Package name mismatch -> immediately 0.0 and false
        val diffPkgFp = StructuralFingerprint.fromA11ySnapshot(
            sampleSnapshot(pkg = "com.other.app", labels = baseLabels)
        )
        assertEquals(0.0, baseFp.computeJaccard(diffPkgFp), 1e-9)
        assertFalse(baseFp.matches(diffPkgFp))

        // Empty signature boundary -> 0.0 and false
        val emptyFp = StructuralFingerprint(packageName = "com.example.shop", elementSignatures = emptyList())
        assertEquals(0.0, baseFp.computeJaccard(emptyFp), 1e-9)
        assertFalse(baseFp.matches(emptyFp))
    }

    @Test
    fun trajectoryCompiler_distillsRegularAppWithFingerprintAndA11yNodeWithoutOcr() {
        val snap = sampleSnapshot(
            pkg = "com.example.settings",
            act = "com.example.settings.MainActivity",
            labels = listOf("网络和互联网", "蓝牙", "显示", "电池", "存储", "隐私", "安全")
        )
        val steps = listOf(
            TrajectoryStepRecord(
                stepIndex = 1,
                timestampMs = 100L,
                source = "HUMAN_ANNOTATION",
                userIntent = "点击蓝牙设置",
                actionType = "click",
                targetBox = GroundingBox(50, 180, 950, 240),
                point = null,
                beforeImagePath = "/nonexistent_not_needed_for_a11y.jpg",
                afterImagePath = "/nonexistent_after.jpg",
                packageName = snap.packageName,
                activityName = snap.activityName,
                compactElements = snap.elements,
                perceptionMode = PerceptionMode.HYBRID_A11Y_AND_VISION,
                isHumanCorrection = true
            )
        )
        val induced = InducedTrajectoryGraph(
            name = "打开蓝牙",
            entryNodeId = "n_bt",
            nodes = listOf(
                InducedStateNode(
                    id = "n_bt",
                    name = "点击蓝牙",
                    sourceStepIndex = 1,
                    waitFreezesMs = 300L,
                    nextNodeIds = emptyList()
                )
            )
        )
        val compiler = TrajectoryCompiler(
            demonstrationRecorder = DemonstrationRecorder(tempFolder.newFolder("traj_app")),
            pipelineRepository = PipelineRepository(tempFolder.newFolder("pipe_app")),
            openAiClient = OpenAiCompatibleClient(),
            isPaddleOcrInstalled = { false } // PaddleOCR explicitly NOT installed
        )
        val pkg = compiler.compileInducedGraph("pipe_app_1", "打开蓝牙", induced, steps) { _, _ ->
            throw AssertionError("Pure A11y step should not require template cropping")
        }

        val node = pkg.resolvePipelineNodes().single()
        assertEquals(MatcherType.ACCESSIBILITY_NODE, node.matcherType)
        val fp = node.fingerprint
        assertNotNull(fp)
        assertEquals(0.85, fp!!.minJaccard, 1e-6)
        assertEquals("com.example.settings", fp.packageName)
        assertEquals("蓝牙", node.accessibilitySelector?.text)
        assertEquals(300L, node.waitFreezesMs)
    }

    @Test
    fun trajectoryCompiler_distillsGameVisionNodesWithoutOcrAndOcrNodesWhenOcrInstalled() {
        val steps = listOf(
            TrajectoryStepRecord(1, 100L, "VLM", "开始战斗", "click", GroundingBox(700, 800, 900, 920), null, "/s1.jpg", "/s1a.jpg"),
            TrajectoryStepRecord(2, 200L, "VLM", "识别徽章", "click", GroundingBox(100, 100, 220, 220), null, "/s2.jpg", "/s2a.jpg"),
            TrajectoryStepRecord(3, 300L, "VLM", "点击红点", "click", GroundingBox(400, 400, 480, 480), null, "/s3.jpg", "/s3a.jpg"),
            TrajectoryStepRecord(4, 400L, "VLM", "关闭弹窗", "click", GroundingBox(880, 40, 960, 120), null, "/s4.jpg", "/s4a.jpg"),
            TrajectoryStepRecord(5, 500L, "VLM", "检查体力", "click", GroundingBox(20, 20, 180, 70), null, "/s5.jpg", "/s5a.jpg")
        )
        val induced = InducedTrajectoryGraph(
            name = "手游刷本",
            entryNodeId = "n_start",
            globalJumpBackNodeIds = listOf("n_ad"),
            nodes = listOf(
                InducedStateNode(
                    id = "n_start",
                    name = "开始",
                    sourceStepIndex = 1,
                    matcherType = "TEMPLATE",
                    greenMask = true,
                    waitFreezesMs = 500L,
                    jumpBackNodeIds = listOf("n_ad"),
                    onErrorNodeIds = listOf("n_ad"),
                    nextNodeIds = listOf("n_badge")
                ),
                InducedStateNode(
                    id = "n_badge",
                    name = "特征徽章",
                    sourceStepIndex = 2,
                    matcherType = "FEATURE",
                    featureDetector = "ORB",
                    nextNodeIds = listOf("n_color")
                ),
                InducedStateNode(
                    id = "n_color",
                    name = "红点",
                    sourceStepIndex = 3,
                    matcherType = "COLOR",
                    nextNodeIds = listOf("n_stamina")
                ),
                InducedStateNode(
                    id = "n_ad",
                    name = "关闭广告",
                    sourceStepIndex = 4,
                    matcherType = "TEMPLATE"
                ),
                InducedStateNode(
                    id = "n_stamina",
                    name = "体力校验",
                    sourceStepIndex = 5,
                    matcherType = "OCR_REGEX",
                    ocrRoi = GroundingBox(20, 20, 180, 70),
                    ocrRegex = "\\d+/\\d+",
                    ocrOnlyRec = true,
                    ocrColorFilter = ColorFilterSpec(
                        colorSpace = "HSV",
                        ranges = listOf(ColorRangeSpec(listOf(0, 0, 200), listOf(179, 40, 255)))
                    )
                )
            )
        )

        val fakeExtractor: (TrajectoryStepRecord, String) -> ExtractedTemplateFeature = { _, nodeId ->
            ExtractedTemplateFeature(
                templatePath = "/templates/$nodeId.png",
                colorPoints = listOf(RelativeColorPoint(0.5f, 0.5f, 255, 0, 0)),
                colorRanges = listOf(ColorRangeSpec(listOf(0, 150, 150), listOf(10, 255, 255))),
                minColorCount = 80
            )
        }

        // 1. Without PaddleOCR installed: must NOT fail or throw; ordinary nodes compile cleanly
        val noOcrCompiler = TrajectoryCompiler(
            demonstrationRecorder = DemonstrationRecorder(tempFolder.newFolder("traj_no_ocr")),
            pipelineRepository = PipelineRepository(tempFolder.newFolder("pipe_no_ocr")),
            openAiClient = OpenAiCompatibleClient(),
            isPaddleOcrInstalled = { false }
        )
        val noOcrPkg = noOcrCompiler.compileInducedGraph("p_no_ocr", "手游无OCR", induced, steps, fakeExtractor)
        val noOcrNodes = noOcrPkg.resolvePipelineNodes().associateBy { it.id }
        assertEquals(MatcherType.TEMPLATE, noOcrNodes.getValue("n_start").matcherType)
        assertTrue(noOcrNodes.getValue("n_start").greenMask)
        assertEquals(listOf("n_ad"), noOcrNodes.getValue("n_start").jumpBack)
        assertEquals(500L, noOcrNodes.getValue("n_start").waitFreezesMs)
        assertEquals(listOf("n_ad"), noOcrNodes.getValue("n_start").onError)
        assertEquals(MatcherType.FEATURE, noOcrNodes.getValue("n_badge").matcherType)
        assertEquals("ORB", noOcrNodes.getValue("n_badge").featureDetector)
        assertEquals(MatcherType.COLOR, noOcrNodes.getValue("n_color").matcherType)
        assertEquals(80, noOcrNodes.getValue("n_color").minColorCount)
        assertEquals(listOf("n_ad"), noOcrPkg.globalJumpBackNodeIds)
        // Verify consistency between compiledPipelineNodes and compiledStateNodes when OCR is NOT installed
        assertEquals(MatcherType.TEMPLATE, noOcrNodes.getValue("n_stamina").matcherType)
        val noOcrStaminaState = noOcrPkg.nodes.first { it.id == "n_stamina" }
        assertTrue(noOcrStaminaState.matchConditions.none { it is MatchCondition.OcrTextMatch })

        // 2. With PaddleOCR installed: OCR_REGEX node includes ocrColorFilter & ocrOnlyRec
        val withOcrCompiler = TrajectoryCompiler(
            demonstrationRecorder = DemonstrationRecorder(tempFolder.newFolder("traj_with_ocr")),
            pipelineRepository = PipelineRepository(tempFolder.newFolder("pipe_with_ocr")),
            openAiClient = OpenAiCompatibleClient(),
            isPaddleOcrInstalled = { true }
        )
        val withOcrPkg = withOcrCompiler.compileInducedGraph("p_with_ocr", "手游含OCR", induced, steps, fakeExtractor)
        val ocrNode = withOcrPkg.resolvePipelineNodes().first { it.id == "n_stamina" }
        assertEquals(MatcherType.OCR_REGEX, ocrNode.matcherType)
        assertTrue(ocrNode.ocrOnlyRec)
        assertNotNull(ocrNode.ocrColorFilter)
        assertEquals("\\d+/\\d+", ocrNode.ocrRegex)
        val withOcrStaminaState = withOcrPkg.nodes.first { it.id == "n_stamina" }
        assertTrue(withOcrStaminaState.matchConditions.any { it is MatchCondition.OcrTextMatch })
    }
}
