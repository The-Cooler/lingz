package com.gameagent.assistant.core.pipeline

import com.gameagent.assistant.core.network.GroundingBox
import com.gameagent.assistant.core.vision.RgbImage
import com.gameagent.assistant.core.vision.VisionMatchAlgorithms
import com.gameagent.assistant.core.vision.WaitFreezesEngine
import com.gameagent.assistant.service.accessibility.A11ySnapshot
import com.gameagent.assistant.service.accessibility.CompactUiElement
import com.gameagent.assistant.service.accessibility.GestureDispatchBackend
import com.gameagent.assistant.service.accessibility.HumanizedGestureExecutor
import com.gameagent.assistant.service.accessibility.JitterConfig
import com.gameagent.assistant.service.accessibility.NormalizedBox
import com.gameagent.assistant.service.accessibility.NormalizedPoint
import com.gameagent.assistant.service.accessibility.PerceptionMode
import com.gameagent.assistant.service.accessibility.ViewportRect
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

@OptIn(ExperimentalCoroutinesApi::class)
class PipelineExecutorTest {

    private fun makeCanvas(width: Int, height: Int, fill: (Int, Int) -> Int): RgbImage {
        val pixels = IntArray(width * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                pixels[y * width + x] = fill(x, y)
            }
        }
        return RgbImage(width, height, pixels)
    }

    private fun stamp(canvas: RgbImage, sprite: RgbImage, dstX: Int, dstY: Int, skipGreen: Boolean = false) {
        for (sy in 0 until sprite.height) {
            val cy = dstY + sy
            if (cy !in 0 until canvas.height) continue
            for (sx in 0 until sprite.width) {
                val cx = dstX + sx
                if (cx !in 0 until canvas.width) continue
                val px = sprite.pixel(sx, sy)
                if (skipGreen && VisionMatchAlgorithms.isPureGreen(px)) continue
                canvas.pixels[cy * canvas.width + cx] = px
            }
        }
    }

    private fun richPattern(size: Int, greenBg: Boolean): RgbImage {
        val green = RgbImage.argb(0, 255, 0)
        return makeCanvas(size, size) { x, y ->
            if (greenBg && (x < 4 || y < 4 || x >= size - 4 || y >= size - 4)) {
                green
            } else {
                val v = when {
                    x in 8..(size / 3) && y in 8..(size / 3) -> 230
                    x in (size / 2)..(size - 8) && y in 8..(size / 2) && ((x + y) % 6 < 3) -> 200
                    x in 8..(size / 2) && y in (size / 2)..(size - 8) && (x % 7 < 3) -> 185
                    else -> 40 + ((x * 5 + y * 3) % 40)
                }
                RgbImage.argb(v, (v * 0.7).toInt(), 255 - v)
            }
        }
    }

    private fun createTestActionRunner(
        onAction: (String) -> Unit
    ): PipelineActionRunner {
        val executor = HumanizedGestureExecutor(
            backend = GestureDispatchBackend { req, _, _ ->
                when (req) {
                    is com.gameagent.assistant.service.accessibility.GestureDispatchRequest.Tap ->
                        onAction("tap(${req.x.toInt()},${req.y.toInt()})")
                    is com.gameagent.assistant.service.accessibility.GestureDispatchRequest.Swipe ->
                        onAction("swipe(${req.startX.toInt()},${req.startY.toInt()}->${req.endX.toInt()},${req.endY.toInt()})")
                    com.gameagent.assistant.service.accessibility.GestureDispatchRequest.Back ->
                        onAction("back")
                }
                true
            },
            jitter = JitterConfig(maxOffsetPx = 4f)
        )
        return GestureExecutorActionRunner { executor }
    }

    @Test
    fun fastPath_executesAllFiveMatcherTypesWithZeroVlmCallsAndNonConstantDelays() = runTest {
        val tmplSprite = richPattern(32, greenBg = true)
        val featSprite = richPattern(72, greenBg = false)

        val sceneTmpl = makeCanvas(200, 200) { x, y -> RgbImage.argb((x * 13) % 255, (y * 17) % 255, 100) }
        stamp(sceneTmpl, tmplSprite, 40, 40, skipGreen = true)

        val sceneFeat = makeCanvas(200, 200) { _, _ -> RgbImage.argb(30, 35, 45) }
        stamp(sceneFeat, featSprite, 60, 50, skipGreen = false)

        val sceneColor = makeCanvas(200, 200) { x, y ->
            if (x in 80 until 110 && y in 80 until 110) RgbImage.argb(240, 20, 20)
            else RgbImage.argb(20, 20, 30)
        }

        val blankScene = makeCanvas(200, 200) { _, _ -> RgbImage.argb(15, 15, 20) }

        val a11yMatchSnap = A11ySnapshot(
            packageName = "com.demo.app",
            activityName = "com.demo.app.MainActivity",
            elements = listOf(
                CompactUiElement(0, text = "首页", clickable = false, viewId = "com.demo.app:id/title", bounds = listOf(20, 20, 300, 80)),
                CompactUiElement(1, text = "立即领取", clickable = true, viewId = "com.demo.app:id/claim", bounds = listOf(300, 400, 700, 500)),
                CompactUiElement(2, text = "设置", clickable = true, viewId = "com.demo.app:id/settings", bounds = listOf(800, 20, 960, 80))
            ),
            perceptionMode = PerceptionMode.HYBRID_A11Y_AND_VISION
        )
        val fp = StructuralFingerprint.fromA11ySnapshot(a11yMatchSnap, minJaccard = 0.85)

        val pipeline = PipelinePackage(
            id = "pipe_5types",
            name = "全5类快路径",
            entryNodeId = "n_tmpl",
            pipelineNodes = listOf(
                PipelineNode(id = "n_tmpl", name = "模板", matcherType = MatcherType.TEMPLATE, templatePath = "tmpl", greenMask = true, threshold = 0.88, next = listOf("n_feat")),
                PipelineNode(id = "n_feat", name = "特征", matcherType = MatcherType.FEATURE, templatePath = "feat", minFeatureMatches = 6, next = listOf("n_color")),
                PipelineNode(id = "n_color", name = "颜色", matcherType = MatcherType.COLOR, colorSpace = "HSV", colorRanges = listOf(ColorRangeSpec(listOf(0, 150, 150), listOf(10, 255, 255))), minColorCount = 200, next = listOf("n_a11y")),
                PipelineNode(id = "n_a11y", name = "控件", matcherType = MatcherType.ACCESSIBILITY_NODE, accessibilitySelector = AccessibilityNodeSelector(text = "立即领取", clickable = true), fingerprint = fp, next = listOf("n_ocr")),
                PipelineNode(id = "n_ocr", name = "文字", matcherType = MatcherType.OCR_REGEX, roi = listOf(0, 0, 500, 200), ocrRegex = "体力:\\s*120/120")
            )
        )

        var stepStage = 0
        val vlmCalls = AtomicInteger(0)
        val executedActions = mutableListOf<String>()
        val interStepDelays = mutableListOf<Long>()
        var fakeClock = 1000L
        val completed = CompletableDeferred<PipelinePackage>()

        val executor = PipelineExecutor(
            scope = this,
            captureFrame = {
                val img = when (stepStage) {
                    0 -> sceneTmpl
                    1 -> sceneFeat
                    2 -> sceneColor
                    else -> blankScene
                }
                RgbPipelineFrame(img)
            },
            viewportProvider = { ViewportRect(width = 1000, height = 1000) },
            actionRunner = createTestActionRunner { act ->
                executedActions += act
                stepStage++
            },
            visionBackend = JvmPipelineVisionBackend { path ->
                if (path == "tmpl") tmplSprite else featSprite
            },
            ocrBackend = object : PipelineOcrBackend {
                override fun isInstalled(): Boolean = true
                override fun recognizeRoiText(frame: PipelineFrame, roi: GroundingBox, onlyRec: Boolean, colorFilter: ColorFilterSpec?): String {
                    return "体力: 120/120"
                }
            },
            a11yBackend = { _, _ -> a11yMatchSnap },
            onStatusUpdate = {},
            onShowBoxes = {},
            onCompleted = { completed.complete(it) },
            onFailure = { f ->
                vlmCalls.incrementAndGet()
                completed.completeExceptionally(AssertionError("Unexpected failure: ${f.reason}"))
            },
            onError = { t -> completed.completeExceptionally(t) },
            clockMs = { fakeClock },
            delayFn = { ms ->
                interStepDelays += ms
                fakeClock += ms
            },
            random = Random(77L)
        )

        executor.start(pipeline)
        val finished = completed.await()
        assertEquals("pipe_5types", finished.id)
        assertEquals(0, vlmCalls.get())
        assertEquals(5, executedActions.size)
        assertTrue(interStepDelays.all { it in 180L..340L || it == 280L })
        assertTrue("Expected non-constant step delays, got $interStepDelays", interStepDelays.distinct().size > 1)
    }

    @Test
    fun jumpBack_handlesPopupInterruptAndReturnsToParentNodeThenCompletes() = runTest {
        val spriteA = richPattern(24, greenBg = false)
        val spriteB = makeCanvas(24, 24) { x, y ->
            if ((x + y) % 2 == 0) RgbImage.argb(30, 220, 240) else RgbImage.argb(20, 40, 120)
        }
        val spriteAd = makeCanvas(24, 24) { x, y ->
            val onDiag = abs(x - y) <= 2 || abs(x + y - 23) <= 2
            if (onDiag) RgbImage.argb(245, 245, 245) else RgbImage.argb(210, 45, 45)
        }

        val frameA = makeCanvas(160, 160) { _, _ -> RgbImage.argb(10, 10, 15) }.also { stamp(it, spriteA, 20, 20) }
        val frameAd = makeCanvas(160, 160) { _, _ -> RgbImage.argb(10, 10, 15) }.also { stamp(it, spriteAd, 120, 20) }
        val frameB = makeCanvas(160, 160) { _, _ -> RgbImage.argb(10, 10, 15) }.also { stamp(it, spriteB, 80, 80) }

        val pipeline = PipelinePackage(
            id = "pipe_jb",
            name = "回跳测试",
            entryNodeId = "n_a",
            pipelineNodes = listOf(
                PipelineNode(id = "n_a", name = "节点A", matcherType = MatcherType.TEMPLATE, templatePath = "A", threshold = 0.85, next = listOf("n_b"), jumpBack = listOf("n_ad")),
                PipelineNode(id = "n_b", name = "节点B", matcherType = MatcherType.TEMPLATE, templatePath = "B", threshold = 0.85),
                PipelineNode(id = "n_ad", name = "广告弹窗", matcherType = MatcherType.TEMPLATE, templatePath = "AD", threshold = 0.85)
            )
        )

        // Frame sequence: A -> Ad popup -> back to A -> B
        val frames = listOf(frameA, frameAd, frameA, frameB)
        var frameIdx = 0
        val trace = mutableListOf<String>()
        var clock = 0L
        val done = CompletableDeferred<Unit>()

        val executor = PipelineExecutor(
            scope = this,
            captureFrame = {
                val idx = frameIdx.coerceAtMost(frames.lastIndex)
                RgbPipelineFrame(frames[idx])
            },
            viewportProvider = { ViewportRect(width = 160, height = 160) },
            actionRunner = object : PipelineActionRunner {
                override suspend fun tap(point: NormalizedPoint, viewport: ViewportRect, jitterPx: Float, dwellMsRange: LongRange, targetClampBox: NormalizedBox?): Boolean {
                    val label = targetClampBox?.label ?: ""
                    trace += label
                    frameIdx++
                    return true
                }
                override suspend fun swipe(start: NormalizedPoint, end: NormalizedPoint, viewport: ViewportRect, durationMsRange: LongRange): Boolean = true
            },
            visionBackend = JvmPipelineVisionBackend { path ->
                when (path) {
                    "A" -> spriteA
                    "B" -> spriteB
                    else -> spriteAd
                }
            },
            ocrBackend = object : PipelineOcrBackend {
                override fun isInstalled() = false
                override fun recognizeRoiText(frame: PipelineFrame, roi: GroundingBox, onlyRec: Boolean, colorFilter: ColorFilterSpec?) = ""
            },
            a11yBackend = { _, _ -> A11ySnapshot.degraded("game") },
            onStatusUpdate = {},
            onShowBoxes = {},
            onCompleted = { done.complete(Unit) },
            onFailure = { f -> done.completeExceptionally(AssertionError("Unexpected failure: ${f.reason}")) },
            onError = { t -> done.completeExceptionally(t) },
            clockMs = { clock },
            delayFn = { clock += it }
        )

        executor.start(pipeline)
        done.await()
        assertEquals(listOf("节点A", "广告弹窗", "节点A", "节点B"), trace)
    }

    @Test
    fun waitFreezes_waitsForScreenStabilizationBeforeMatchingAndActing() = runTest {
        val sprite = richPattern(24, greenBg = false)
        val unstable1 = makeCanvas(120, 120) { _, _ -> RgbImage.argb(10, 10, 10) }
        val unstable2 = makeCanvas(120, 120) { _, _ -> RgbImage.argb(240, 240, 240) }
        val stable = makeCanvas(120, 120) { _, _ -> RgbImage.argb(30, 30, 35) }.also { stamp(it, sprite, 40, 40) }

        val pipeline = PipelinePackage(
            id = "pipe_freeze",
            name = "静止等待",
            entryNodeId = "n_wait",
            pipelineNodes = listOf(
                PipelineNode(
                    id = "n_wait",
                    name = "动画后按钮",
                    matcherType = MatcherType.TEMPLATE,
                    templatePath = "S",
                    threshold = 0.85,
                    waitFreezesMs = 400L,
                    waitFreezesThreshold = 0.95
                )
            )
        )

        val stream = listOf(unstable1, unstable2, unstable1, stable, stable, stable, stable, stable)
        var idx = 0
        var clock = 0L
        var tapTimestamp = -1L
        val done = CompletableDeferred<Unit>()

        val executor = PipelineExecutor(
            scope = this,
            captureFrame = {
                val f = stream[idx.coerceAtMost(stream.lastIndex)]
                idx++
                RgbPipelineFrame(f)
            },
            viewportProvider = { ViewportRect(width = 120, height = 120) },
            actionRunner = object : PipelineActionRunner {
                override suspend fun tap(point: NormalizedPoint, viewport: ViewportRect, jitterPx: Float, dwellMsRange: LongRange, targetClampBox: NormalizedBox?): Boolean {
                    tapTimestamp = clock
                    return true
                }
                override suspend fun swipe(start: NormalizedPoint, end: NormalizedPoint, viewport: ViewportRect, durationMsRange: LongRange): Boolean = true
            },
            visionBackend = JvmPipelineVisionBackend { sprite },
            ocrBackend = object : PipelineOcrBackend {
                override fun isInstalled() = false
                override fun recognizeRoiText(frame: PipelineFrame, roi: GroundingBox, onlyRec: Boolean, colorFilter: ColorFilterSpec?) = ""
            },
            a11yBackend = { _, _ -> A11ySnapshot.degraded("game") },
            waitFreezesEngine = WaitFreezesEngine(),
            onStatusUpdate = {},
            onShowBoxes = {},
            onCompleted = { done.complete(Unit) },
            onFailure = { f -> done.completeExceptionally(AssertionError("Unexpected failure: ${f.reason}")) },
            onError = { t -> done.completeExceptionally(t) },
            clockMs = { clock },
            delayFn = { clock += it }
        )

        executor.start(pipeline)
        done.await()
        // At least 3 unstable polls + 400ms freeze duration must have elapsed before tap
        assertTrue("Expected tap after >= 700ms stabilization, got $tapTimestamp", tapTimestamp >= 700L)
    }

    @Test
    fun onError_triggersSlowPathHandoffOnTimeoutFingerprintMismatchAndUninstalledOcr() = runTest {
        val blank = makeCanvas(120, 120) { _, _ -> RgbImage.argb(10, 10, 10) }

        // 1. Recognition timeout
        run {
            var clock = 0L
            val failureDeferred = CompletableDeferred<PipelineExecutionFailure>()
            val timeoutPipe = PipelinePackage(
                id = "p_to",
                name = "超时包",
                timeoutMs = 1000L,
                entryNodeId = "n1",
                pipelineNodes = listOf(
                    PipelineNode(id = "n1", name = "找不到", matcherType = MatcherType.COLOR, colorRanges = listOf(ColorRangeSpec(listOf(0, 200, 200), listOf(10, 255, 255))), minColorCount = 50, timeoutMs = 600L)
                )
            )
            val exec = PipelineExecutor(
                scope = this,
                captureFrame = { RgbPipelineFrame(blank) },
                viewportProvider = { ViewportRect(width = 120, height = 120) },
                actionRunner = createTestActionRunner {},
                visionBackend = JvmPipelineVisionBackend { blank },
                ocrBackend = object : PipelineOcrBackend {
                    override fun isInstalled() = false
                    override fun recognizeRoiText(frame: PipelineFrame, roi: GroundingBox, onlyRec: Boolean, colorFilter: ColorFilterSpec?) = ""
                },
                a11yBackend = { _, _ -> A11ySnapshot.degraded("game") },
                onStatusUpdate = {},
                onShowBoxes = {},
                onFailure = { failureDeferred.complete(it) },
                onError = { failureDeferred.completeExceptionally(it) },
                clockMs = { clock },
                delayFn = { clock += it }
            )
            exec.start(timeoutPipe)
            val fail = failureDeferred.await()
            assertEquals("n1", fail.failedNodeId)
            assertTrue(fail.reason.contains("超时"))
        }

        // 2. StructuralFingerprint Jaccard mismatch
        run {
            var clock = 0L
            val failureDeferred = CompletableDeferred<PipelineExecutionFailure>()
            val expectedFp = StructuralFingerprint(
                packageName = "com.expected.app",
                activityName = "com.expected.app.DetailActivity",
                elementSignatures = listOf("id=a|t=A|d=|c=1|s=0|e=0", "id=b|t=B|d=|c=1|s=0|e=0"),
                minJaccard = 0.85
            )
            val wrongSnap = A11ySnapshot(
                packageName = "com.other.app",
                activityName = "com.other.app.LoginActivity",
                elements = listOf(CompactUiElement(0, text = "登录", clickable = true, bounds = listOf(100, 100, 400, 200))),
                perceptionMode = PerceptionMode.HYBRID_A11Y_AND_VISION
            )
            val fpPipe = PipelinePackage(
                id = "p_fp",
                name = "指纹包",
                entryNodeId = "n_fp",
                pipelineNodes = listOf(
                    PipelineNode(
                        id = "n_fp",
                        name = "详情页按钮",
                        matcherType = MatcherType.ACCESSIBILITY_NODE,
                        accessibilitySelector = AccessibilityNodeSelector(text = "A"),
                        fingerprint = expectedFp
                    )
                )
            )
            val exec = PipelineExecutor(
                scope = this,
                captureFrame = { RgbPipelineFrame(blank) },
                viewportProvider = { ViewportRect(width = 120, height = 120) },
                actionRunner = createTestActionRunner {},
                visionBackend = JvmPipelineVisionBackend { blank },
                ocrBackend = object : PipelineOcrBackend {
                    override fun isInstalled() = false
                    override fun recognizeRoiText(frame: PipelineFrame, roi: GroundingBox, onlyRec: Boolean, colorFilter: ColorFilterSpec?) = ""
                },
                a11yBackend = { _, _ -> wrongSnap },
                onStatusUpdate = {},
                onShowBoxes = {},
                onFailure = { failureDeferred.complete(it) },
                onError = { failureDeferred.completeExceptionally(it) },
                clockMs = { clock },
                delayFn = { clock += it }
            )
            exec.start(fpPipe)
            val fail = failureDeferred.await()
            assertEquals("n_fp", fail.failedNodeId)
            assertTrue(fail.reason.contains("StructuralFingerprint"))
            assertNotNull(fail.a11ySnapshot)
            assertEquals("com.other.app", fail.a11ySnapshot!!.packageName)
        }

        // 3. Uninstalled PaddleOCR encountering OCR_REGEX -> immediate Slow Path handoff
        run {
            var clock = 0L
            val failureDeferred = CompletableDeferred<PipelineExecutionFailure>()
            val ocrPipe = PipelinePackage(
                id = "p_ocr",
                name = "OCR缺失包",
                entryNodeId = "n_ocr",
                pipelineNodes = listOf(
                    PipelineNode(id = "n_ocr", name = "读取体力", matcherType = MatcherType.OCR_REGEX, ocrRegex = "\\d+")
                )
            )
            val exec = PipelineExecutor(
                scope = this,
                captureFrame = { RgbPipelineFrame(blank) },
                viewportProvider = { ViewportRect(width = 120, height = 120) },
                actionRunner = createTestActionRunner {},
                visionBackend = JvmPipelineVisionBackend { blank },
                ocrBackend = object : PipelineOcrBackend {
                    override fun isInstalled() = false
                    override fun recognizeRoiText(frame: PipelineFrame, roi: GroundingBox, onlyRec: Boolean, colorFilter: ColorFilterSpec?) = ""
                },
                a11yBackend = { _, _ -> A11ySnapshot.degraded("game") },
                onStatusUpdate = {},
                onShowBoxes = {},
                onFailure = { failureDeferred.complete(it) },
                onError = { failureDeferred.completeExceptionally(it) },
                clockMs = { clock },
                delayFn = { clock += it }
            )
            exec.start(ocrPipe)
            val fail = failureDeferred.await()
            assertEquals("n_ocr", fail.failedNodeId)
            assertTrue(fail.reason.contains("PaddleOCR"))
        }
    }

    @Test
    fun onError_actionFailureRecoveredByOnErrorRetriesTargetNodeBeforeAdvancing() = runTest {
        val spriteA = richPattern(24, greenBg = false)
        val spriteB = makeCanvas(24, 24) { x, y ->
            if ((x + y) % 2 == 0) RgbImage.argb(30, 220, 240) else RgbImage.argb(20, 40, 120)
        }
        val spriteRec = makeCanvas(24, 24) { x, y ->
            val onDiag = abs(x - y) <= 2 || abs(x + y - 23) <= 2
            if (onDiag) RgbImage.argb(245, 245, 245) else RgbImage.argb(210, 45, 45)
        }

        val frameAWithRec = makeCanvas(160, 160) { _, _ -> RgbImage.argb(10, 10, 15) }.also {
            stamp(it, spriteA, 20, 20)
            stamp(it, spriteRec, 120, 20)
        }
        val frameB = makeCanvas(160, 160) { _, _ -> RgbImage.argb(10, 10, 15) }.also {
            stamp(it, spriteB, 80, 80)
        }

        val pipeline = PipelinePackage(
            id = "pipe_recover_retry",
            name = "动作失败恢复重试",
            entryNodeId = "n_a",
            pipelineNodes = listOf(
                PipelineNode(
                    id = "n_a",
                    name = "节点A",
                    matcherType = MatcherType.TEMPLATE,
                    templatePath = "A",
                    threshold = 0.85,
                    next = listOf("n_b"),
                    onError = listOf("n_rec")
                ),
                PipelineNode(
                    id = "n_b",
                    name = "节点B",
                    matcherType = MatcherType.TEMPLATE,
                    templatePath = "B",
                    threshold = 0.85
                ),
                PipelineNode(
                    id = "n_rec",
                    name = "恢复节点",
                    matcherType = MatcherType.TEMPLATE,
                    templatePath = "REC",
                    threshold = 0.85
                )
            )
        )

        val trace = mutableListOf<String>()
        var stage = 0
        var clock = 0L
        val done = CompletableDeferred<Unit>()

        val executor = PipelineExecutor(
            scope = this,
            captureFrame = {
                // Stages: 0 = A(fail), 1 = Rec(ok), 2 = A(ok), 3 = B(ok)
                RgbPipelineFrame(if (stage < 3) frameAWithRec else frameB)
            },
            viewportProvider = { ViewportRect(width = 160, height = 160) },
            actionRunner = object : PipelineActionRunner {
                override suspend fun tap(
                    point: NormalizedPoint,
                    viewport: ViewportRect,
                    jitterPx: Float,
                    dwellMsRange: LongRange,
                    targetClampBox: NormalizedBox?
                ): Boolean {
                    val label = targetClampBox?.label ?: ""
                    return when {
                        label == "节点A" && stage == 0 -> {
                            trace += "节点A:fail"
                            stage = 1
                            false
                        }
                        label == "恢复节点" -> {
                            trace += "恢复节点:ok"
                            stage = 2
                            true
                        }
                        label == "节点A" && stage == 2 -> {
                            trace += "节点A:ok"
                            stage = 3
                            true
                        }
                        else -> {
                            trace += "$label:ok"
                            true
                        }
                    }
                }

                override suspend fun swipe(
                    start: NormalizedPoint,
                    end: NormalizedPoint,
                    viewport: ViewportRect,
                    durationMsRange: LongRange
                ): Boolean = true
            },
            visionBackend = JvmPipelineVisionBackend { path ->
                when (path) {
                    "A" -> spriteA
                    "B" -> spriteB
                    else -> spriteRec
                }
            },
            ocrBackend = object : PipelineOcrBackend {
                override fun isInstalled() = false
                override fun recognizeRoiText(frame: PipelineFrame, roi: GroundingBox, onlyRec: Boolean, colorFilter: ColorFilterSpec?) = ""
            },
            a11yBackend = { _, _ -> A11ySnapshot.degraded("game") },
            onStatusUpdate = {},
            onShowBoxes = {},
            onCompleted = { done.complete(Unit) },
            onFailure = { f -> done.completeExceptionally(AssertionError("Unexpected failure: ${f.reason}")) },
            onError = { t -> done.completeExceptionally(t) },
            clockMs = { clock },
            delayFn = { clock += it }
        )

        executor.start(pipeline)
        done.await()
        assertEquals(listOf("节点A:fail", "恢复节点:ok", "节点A:ok", "节点B:ok"), trace)
    }
}
