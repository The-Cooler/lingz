package com.gameagent.assistant.core.pipeline

import com.gameagent.assistant.core.network.GroundingBox
import com.gameagent.assistant.core.network.OpenAiCompatibleClient
import com.gameagent.assistant.core.patch.HotPatchManager
import com.gameagent.assistant.core.patch.PipelinePatchOps
import com.gameagent.assistant.core.patch.TemplateRecropOp
import com.gameagent.assistant.core.patch.ThresholdAdjustment
import com.gameagent.assistant.core.patch.WaitAdjustment
import com.gameagent.assistant.core.vision.ExtractedTemplateFeature
import com.gameagent.assistant.core.vision.OpenCvMatcher
import com.gameagent.assistant.core.vision.RelativeColorPoint
import com.gameagent.assistant.service.agent.DemonstrationRecorder
import com.gameagent.assistant.service.agent.TrajectoryStepRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CompilerAndHotPatchTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun compileInducedGraph_mapsExplicitSourceStepIndexNotArrayPosition() {
        val steps = listOf(
            TrajectoryStepRecord(1, 100L, "VLM", "开始", "click", GroundingBox(100, 100, 200, 200), null, "/s1.jpg", "/s1a.jpg"),
            TrajectoryStepRecord(2, 200L, "VLM", "误点忽略", "click", GroundingBox(300, 300, 350, 350), null, "/s2.jpg", "/s2a.jpg"),
            TrajectoryStepRecord(5, 500L, "HUMAN_ANNOTATION", "确认结算", "click", GroundingBox(700, 800, 900, 900), null, "/s5.jpg", "/s5a.jpg")
        )
        val induced = InducedTrajectoryGraph(
            name = "副本闭环",
            entryNodeId = "n_start",
            nodes = listOf(
                InducedStateNode(id = "n_start", name = "开始", sourceStepIndex = 1, nextNodeIds = listOf("n_settle")),
                InducedStateNode(
                    id = "n_settle",
                    name = "结算",
                    sourceStepIndex = 5,
                    ocrRoi = GroundingBox(10, 10, 200, 60),
                    ocrRegex = "\\d+/\\d+",
                    waitMsAfter = 800L,
                    nextNodeIds = listOf("n_start")
                )
            )
        )

        val compiler = TrajectoryCompiler(
            demonstrationRecorder = DemonstrationRecorder(tempFolder.newFolder("traj1")),
            pipelineRepository = PipelineRepository(tempFolder.newFolder("pipes1")),
            openAiClient = OpenAiCompatibleClient(),
            isPaddleOcrInstalled = { true }
        )
        val visitedSteps = mutableListOf<Int>()
        val pkg = compiler.compileInducedGraph(
            pipelineId = "pipe_test",
            overrideName = "每日副本",
            induced = induced,
            steps = steps,
            featureExtractor = { step, nodeId ->
                visitedSteps += step.stepIndex
                ExtractedTemplateFeature(
                    templatePath = "/templates/$nodeId.png",
                    colorPoints = listOf(RelativeColorPoint(0.5f, 0.5f, 250, 10, 10))
                )
            }
        )

        assertEquals(listOf(1, 5), visitedSteps)
        val settleNode = pkg.nodes.first { it.id == "n_settle" }
        val clickAction = settleNode.actions.filterIsInstance<PipelineAction.ClickAction>().first()
        assertEquals(GroundingBox(700, 800, 900, 900), clickAction.roi)
        assertTrue(settleNode.matchConditions.any { it is MatchCondition.OcrTextMatch })
        assertTrue(settleNode.actions.any { it is PipelineAction.WaitAction && it.durationMs == 800L })
    }

    @Test
    fun compileInducedGraph_failsLoudOnInvalidSourceStepIndex() {
        val steps = listOf(
            TrajectoryStepRecord(1, 100L, "VLM", "开始", "click", GroundingBox(100, 100, 200, 200), null, "/s1.jpg", "/s1a.jpg")
        )
        val induced = InducedTrajectoryGraph(
            entryNodeId = "n_bad",
            nodes = listOf(InducedStateNode(id = "n_bad", name = "坏节点", sourceStepIndex = 99))
        )
        val compiler = TrajectoryCompiler(
            DemonstrationRecorder(tempFolder.newFolder("traj2")),
            PipelineRepository(tempFolder.newFolder("pipes2")),
            OpenAiCompatibleClient()
        )
        assertThrows(IllegalStateException::class.java) {
            compiler.compileInducedGraph("p", "t", induced, steps) { _, _ ->
                ExtractedTemplateFeature("/x.png", emptyList())
            }
        }
    }

    @Test
    fun hotPatch_incrementalOpsAndDiskSnapshotRollbackRestoreJsonAndTemplates() {
        val repo = PipelineRepository(tempFolder.newFolder("pipes_patch"))
        val manager = HotPatchManager(repo, OpenAiCompatibleClient())

        val tmplDir = repo.templatesDir("pipe_1").apply { mkdirs() }
        val oldPng = File(tmplDir, "n_btn.png").apply { writeText("OLD_PNG_BYTES") }

        val untouched = StateNode(
            id = "n_home",
            name = "主界面",
            matchConditions = listOf(
                MatchCondition.TemplateMatch("/t/home.png", GroundingBox(10, 10, 100, 100), 0.85)
            ),
            actions = listOf(PipelineAction.ClickAction(GroundingBox(10, 10, 100, 100))),
            nextNodeIds = listOf("n_btn")
        )
        val target = StateNode(
            id = "n_btn",
            name = "暗态按钮",
            matchConditions = listOf(
                MatchCondition.TemplateMatch(oldPng.absolutePath, GroundingBox(400, 400, 500, 500), 0.85),
                MatchCondition.OcrTextMatch(GroundingBox(0, 0, 100, 50), "\\d+")
            ),
            actions = listOf(PipelineAction.ClickAction(GroundingBox(400, 400, 500, 500))),
            nextNodeIds = listOf("n_home")
        )
        val v1 = PipelinePackage("pipe_1", "刷本", version = 1, entryNodeId = "n_home", nodes = listOf(untouched, target))
        repo.save(v1)

        val snapId = manager.createSnapshot(v1)
        assertTrue(snapId.startsWith("v"))

        val popupNode = StateNode(
            id = "n_popup",
            name = "关闭广告弹窗",
            matchConditions = emptyList(),
            actions = listOf(PipelineAction.ClickAction(GroundingBox(880, 50, 960, 130))),
            nextNodeIds = listOf("n_home")
        )
        val ops = PipelinePatchOps(
            upsertNodes = listOf(popupNode),
            thresholdAdjustments = listOf(ThresholdAdjustment("n_btn", 0.72)),
            waitAdjustments = listOf(WaitAdjustment("n_btn", 1500L)),
            recropTemplates = listOf(TemplateRecropOp("n_btn", GroundingBox(600, 700, 800, 820), newThreshold = 0.75))
        )

        val patched = manager.applyIncrementalOps(v1, ops) { op ->
            oldPng.writeText("NEW_RECROPPED_PNG_BYTES")
            ExtractedTemplateFeature(
                templatePath = oldPng.absolutePath,
                colorPoints = listOf(RelativeColorPoint(0.2f, 0.3f, 255, 200, 0))
            )
        }
        repo.save(patched)
        val snapId2 = manager.createSnapshot(patched)
        assertEquals(listOf(snapId, snapId2), manager.listSnapshotIds("pipe_1"))

        assertEquals(2, patched.version)
        assertEquals(untouched, patched.nodes.first { it.id == "n_home" })
        assertEquals(popupNode, patched.nodes.first { it.id == "n_popup" })
        assertEquals("NEW_RECROPPED_PNG_BYTES", oldPng.readText())
        val updatedBtn = patched.nodes.first { it.id == "n_btn" }
        assertEquals(0.75, updatedBtn.matchConditions.filterIsInstance<MatchCondition.TemplateMatch>().first().threshold, 1e-6)
        assertTrue(updatedBtn.matchConditions.any { it is MatchCondition.OcrTextMatch })
        assertEquals(1500L, updatedBtn.actions.filterIsInstance<PipelineAction.WaitAction>().first().durationMs)

        // Rollback to ANY specific historical snapshot (snapId = v1) must restore v1 JSON AND OLD_PNG_BYTES
        val restored = manager.rollbackToSnapshot("pipe_1", snapId)
        assertEquals(1, restored.version)
        assertEquals(2, restored.nodes.size)
        assertEquals("OLD_PNG_BYTES", File(repo.templatesDir("pipe_1"), "n_btn.png").readText())
    }

    @Test
    fun selectDispersedHighContrastPoints_picksHighGradientContrastingPixelsOverFlatBackground() {
        val w = 40
        val h = 40
        val bgPixel = (0xFF shl 24) or (30 shl 16) or (30 shl 8) or 30
        val fgPixel = (0xFF shl 24) or (255 shl 16) or (230 shl 8) or 10
        val pixels = IntArray(w * h) { bgPixel }
        val grad = FloatArray(w * h) { 0f }

        pixels[10 * w + 10] = fgPixel
        grad[10 * w + 10] = 240f
        pixels[30 * w + 30] = fgPixel
        grad[30 * w + 30] = 220f

        val pts = OpenCvMatcher.selectDispersedHighContrastPoints(
            width = w,
            height = h,
            pixels = pixels,
            gradMag = grad,
            meanR = 30.5,
            meanG = 30.5,
            meanB = 30.0,
            maxPoints = 2
        )

        assertEquals(2, pts.size)
        assertTrue(pts.all { it.r == 255 && it.g == 230 })
    }
}
