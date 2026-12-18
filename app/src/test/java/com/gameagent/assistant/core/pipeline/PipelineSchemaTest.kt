package com.gameagent.assistant.core.pipeline

import com.gameagent.assistant.core.network.GroundingBox
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PipelineSchemaTest {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Test
    fun pipelinePackage_roundTripPreservesPolymorphicConditionsAndActions() {
        val pkg = PipelinePackage(
            id = "pipe_daily",
            name = "每日副本",
            version = 1,
            timeoutMs = 25_000L,
            entryNodeId = "node_home",
            nodes = listOf(
                StateNode(
                    id = "node_home",
                    name = "主界面",
                    matchConditions = listOf(
                        MatchCondition.TemplateMatch(
                            templatePath = "/tmp/node_home.png",
                            roi = GroundingBox(700, 800, 950, 950),
                            threshold = 0.85
                        ),
                        MatchCondition.OcrTextMatch(
                            roi = GroundingBox(100, 20, 250, 80),
                            regex = "\\d+/\\d+"
                        )
                    ),
                    actions = listOf(
                        PipelineAction.ClickAction(roi = GroundingBox(720, 820, 920, 920)),
                        PipelineAction.WaitAction(durationMs = 1200L)
                    ),
                    nextNodeIds = listOf("node_battle")
                )
            )
        )

        val encoded = json.encodeToString(pkg)
        val decoded = json.decodeFromString(PipelinePackage.serializer(), encoded)
        assertEquals(pkg, decoded)
        assertTrue(decoded.nodes.first().matchConditions[0] is MatchCondition.TemplateMatch)
        assertTrue(decoded.nodes.first().matchConditions[1] is MatchCondition.OcrTextMatch)
    }

    @Test
    fun pipelinePackage_roundTripPreservesAllFiveMatcherTypesJumpBackWaitFreezesAndOnError() {
        val fp = StructuralFingerprint(
            packageName = "com.example.app",
            activityName = "com.example.app.MainActivity",
            elementSignatures = listOf("id=btn_ok|t=确认|d=|c=1|s=0|e=0"),
            minJaccard = 0.85
        )
        val nodes = listOf(
            PipelineNode(
                id = "n_tmpl",
                name = "模板",
                matcherType = MatcherType.TEMPLATE,
                roi = listOf(100, 100, 300, 300),
                templatePath = "/t/n_tmpl.png",
                greenMask = true,
                threshold = 0.84,
                next = listOf("n_feat"),
                jumpBack = listOf("n_ad"),
                waitFreezesMs = 600L,
                waitFreezesThreshold = 0.96,
                onError = listOf("n_err"),
                action = "tap",
                actionBox = listOf(120, 120, 280, 280)
            ),
            PipelineNode(
                id = "n_feat",
                name = "特征",
                matcherType = MatcherType.FEATURE,
                roi = listOf(0, 0, 1000, 1000),
                templatePath = "/t/n_feat.png",
                featureDetector = "SIFT",
                featureRatio = 0.6f,
                minFeatureMatches = 10,
                next = listOf("n_color")
            ),
            PipelineNode(
                id = "n_color",
                name = "色彩",
                matcherType = MatcherType.COLOR,
                roi = listOf(200, 200, 500, 500),
                colorSpace = "HSV",
                colorRanges = listOf(ColorRangeSpec(listOf(0, 120, 120), listOf(12, 255, 255))),
                colorConnected = true,
                minColorCount = 90,
                next = listOf("n_a11y")
            ),
            PipelineNode(
                id = "n_a11y",
                name = "无障碍",
                matcherType = MatcherType.ACCESSIBILITY_NODE,
                accessibilitySelector = AccessibilityNodeSelector(text = "确认", viewId = "btn_ok", clickable = true),
                fingerprint = fp,
                next = listOf("n_ocr")
            ),
            PipelineNode(
                id = "n_ocr",
                name = "文字",
                matcherType = MatcherType.OCR_REGEX,
                roi = listOf(50, 50, 300, 120),
                ocrRegex = "\\d+/\\d+",
                ocrOnlyRec = true,
                ocrColorFilter = ColorFilterSpec(
                    colorSpace = "RGB",
                    ranges = listOf(ColorRangeSpec(listOf(200, 200, 200), listOf(255, 255, 255)))
                )
            ),
            PipelineNode(
                id = "n_ad",
                name = "关闭弹窗",
                matcherType = MatcherType.TEMPLATE,
                templatePath = "/t/ad.png"
            ),
            PipelineNode(
                id = "n_err",
                name = "异常兜底",
                matcherType = MatcherType.COLOR,
                colorRanges = listOf(ColorRangeSpec(listOf(10, 10, 10), listOf(40, 40, 40)))
            )
        )

        val pkg = PipelinePackage(
            id = "pipe_full_5",
            name = "五匹配器全量包",
            version = 2,
            timeoutMs = 30_000L,
            entryNodeId = "n_tmpl",
            pipelineNodes = nodes,
            globalJumpBackNodeIds = listOf("n_ad")
        )

        val encoded = json.encodeToString(pkg)
        val decoded = json.decodeFromString(PipelinePackage.serializer(), encoded)
        assertEquals(pkg, decoded)
        assertEquals(5, decoded.resolvePipelineNodes().take(5).map { it.matcherType }.toSet().size)
        assertEquals(listOf("n_ad"), decoded.globalJumpBackNodeIds)
        assertEquals(600L, decoded.resolvePipelineNodes().first().waitFreezesMs)
        assertEquals(listOf("n_err"), decoded.resolvePipelineNodes().first().onError)
    }
}
