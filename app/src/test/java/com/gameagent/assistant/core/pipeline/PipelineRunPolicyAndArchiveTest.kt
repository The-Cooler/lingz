package com.gameagent.assistant.core.pipeline

import com.gameagent.assistant.core.config.HumanizedTouchProfile
import com.gameagent.assistant.core.network.GroundingBox
import com.gameagent.assistant.core.network.OpenAiCompatibleClient
import com.gameagent.assistant.core.patch.HotPatchManager
import com.gameagent.assistant.core.patch.PipelinePatchOps
import com.gameagent.assistant.core.patch.ThresholdAdjustment
import com.gameagent.assistant.core.vision.ExtractedTemplateFeature
import com.gameagent.assistant.core.vision.RgbImage
import com.gameagent.assistant.core.vision.VisionMatchAlgorithms
import com.gameagent.assistant.core.vision.WaitFreezesEngine
import com.gameagent.assistant.service.accessibility.A11ySnapshot
import com.gameagent.assistant.service.accessibility.CompactUiElement
import com.gameagent.assistant.service.accessibility.GestureDispatchBackend
import com.gameagent.assistant.service.accessibility.GestureDispatchRequest
import com.gameagent.assistant.service.accessibility.HumanizedGestureExecutor
import com.gameagent.assistant.service.accessibility.JitterConfig
import com.gameagent.assistant.service.accessibility.NormalizedBox
import com.gameagent.assistant.service.accessibility.NormalizedPoint
import com.gameagent.assistant.service.accessibility.PerceptionMode
import com.gameagent.assistant.service.accessibility.ViewportRect
import com.gameagent.assistant.service.agent.DemonstrationRecorder
import com.gameagent.assistant.service.agent.TrajectoryStepRecord
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Random
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

@OptIn(ExperimentalCoroutinesApi::class)
class PipelineRunPolicyAndArchiveTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class TrackedRgbFrame(
        image: RgbImage
    ) : RgbPipelineFrame(image) {
        var recycled: Boolean = false
            private set

        override fun recycle() {
            recycled = true
        }
    }

    private fun makeCanvas(width: Int, height: Int, fill: (Int, Int) -> Int): RgbImage {
        val pixels = IntArray(width * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                pixels[y * width + x] = fill(x, y)
            }
        }
        return RgbImage(width, height, pixels)
    }

    private fun stamp(canvas: RgbImage, sprite: RgbImage, dstX: Int, dstY: Int) {
        for (sy in 0 until sprite.height) {
            val cy = dstY + sy
            if (cy !in 0 until canvas.height) continue
            for (sx in 0 until sprite.width) {
                val cx = dstX + sx
                if (cx !in 0 until canvas.width) continue
                canvas.pixels[cy * canvas.width + cx] = sprite.pixel(sx, sy)
            }
        }
    }

    private fun richPattern(size: Int): RgbImage = makeCanvas(size, size) { x, y ->
        val v = when {
            x in 6..(size / 3) && y in 6..(size / 3) -> 235
            x in (size / 2)..(size - 6) && y in 6..(size / 2) && ((x + y) % 5 < 3) -> 210
            x in 6..(size / 2) && y in (size / 2)..(size - 6) && (x % 6 < 3) -> 190
            else -> 35 + ((x * 5 + y * 3) % 45)
        }
        RgbImage.argb(v, (v * 0.7).toInt(), 255 - v)
    }

    @Test
    fun maxLoops_stopsExactlyAfterTwoRoundsWithoutRunningThirdRound() = runTest {
        val spriteA = richPattern(24)
        val spriteB = makeCanvas(24, 24) { x, y ->
            if ((x + y) % 2 == 0) RgbImage.argb(20, 220, 240) else RgbImage.argb(25, 45, 130)
        }
        val frameA = makeCanvas(120, 120) { _, _ -> RgbImage.argb(12, 12, 18) }.also { stamp(it, spriteA, 20, 20) }
        val frameB = makeCanvas(120, 120) { _, _ -> RgbImage.argb(12, 12, 18) }.also { stamp(it, spriteB, 60, 60) }

        val pipeline = PipelinePackage(
            id = "pipe_loops",
            name = "双轮日常",
            entryNodeId = "n_a",
            pipelineNodes = listOf(
                PipelineNode(id = "n_a", name = "步A", matcherType = MatcherType.TEMPLATE, templatePath = "A", threshold = 0.85, next = listOf("n_b")),
                PipelineNode(id = "n_b", name = "步B", matcherType = MatcherType.TEMPLATE, templatePath = "B", threshold = 0.85, next = listOf("n_a"))
            ),
            runPolicy = PipelineRunPolicy(maxLoops = 2)
        )

        var stepToggle = 0
        val trace = mutableListOf<String>()
        val loopProgressCalls = mutableListOf<Pair<Int, Int>>()
        val statusMessages = mutableListOf<String>()
        var clock = 0L
        val completed = CompletableDeferred<PipelinePackage>()

        val executor = PipelineExecutor(
            scope = this,
            captureFrame = {
                RgbPipelineFrame(if (stepToggle % 2 == 0) frameA else frameB)
            },
            viewportProvider = { ViewportRect(width = 120, height = 120) },
            actionRunner = object : PipelineActionRunner {
                override suspend fun tap(point: NormalizedPoint, viewport: ViewportRect, jitterPx: Float, dwellMsRange: LongRange, targetClampBox: NormalizedBox?): Boolean {
                    trace += targetClampBox?.label ?: ""
                    stepToggle++
                    return true
                }
                override suspend fun swipe(start: NormalizedPoint, end: NormalizedPoint, viewport: ViewportRect, durationMsRange: LongRange): Boolean = true
            },
            visionBackend = JvmPipelineVisionBackend { path -> if (path == "A") spriteA else spriteB },
            ocrBackend = UnavailablePipelineOcrBackend,
            a11yBackend = { _, _ -> A11ySnapshot.degraded("game") },
            onStatusUpdate = { statusMessages += it },
            onShowBoxes = {},
            onCompleted = { completed.complete(it) },
            onFailure = { f -> completed.completeExceptionally(AssertionError("Unexpected failure: ${f.reason}")) },
            onError = { t -> completed.completeExceptionally(t) },
            clockMs = { clock },
            delayFn = { clock += it },
            onLoopProgress = { done, max -> loopProgressCalls += done to max }
        )

        executor.start(pipeline)
        val finished = completed.await()
        assertEquals("pipe_loops", finished.id)
        assertEquals(listOf("步A", "步B", "步A", "步B"), trace)
        assertEquals(listOf(0 to 2, 1 to 2, 2 to 2), loopProgressCalls)
        assertTrue(statusMessages.any { it.contains("已完成设定循环（2/2 轮），自动停机") })
    }

    @Test
    fun maxDurationMinutes_stopsSafelyWhenVirtualClockReachesFiveMinutes() = runTest {
        val blank = makeCanvas(120, 120) { _, _ -> RgbImage.argb(10, 10, 10) }
        val pipeline = PipelinePackage(
            id = "pipe_duration",
            name = "限时挂机",
            timeoutMs = 10_000_000L,
            entryNodeId = "n1",
            pipelineNodes = listOf(
                PipelineNode(
                    id = "n1",
                    name = "长等待节点",
                    matcherType = MatcherType.COLOR,
                    colorRanges = listOf(ColorRangeSpec(listOf(0, 200, 200), listOf(10, 255, 255))),
                    minColorCount = 50,
                    timeoutMs = 10_000_000L
                )
            ),
            runPolicy = PipelineRunPolicy(maxLoops = 0, maxDurationMinutes = 5)
        )

        var clock = 1_000L
        val statusMessages = mutableListOf<String>()
        val completed = CompletableDeferred<PipelinePackage>()
        val framesCaptured = AtomicInteger(0)

        val executor = PipelineExecutor(
            scope = this,
            captureFrame = {
                framesCaptured.incrementAndGet()
                RgbPipelineFrame(blank)
            },
            viewportProvider = { ViewportRect(width = 120, height = 120) },
            actionRunner = object : PipelineActionRunner {
                override suspend fun tap(point: NormalizedPoint, viewport: ViewportRect, jitterPx: Float, dwellMsRange: LongRange, targetClampBox: NormalizedBox?): Boolean = true
                override suspend fun swipe(start: NormalizedPoint, end: NormalizedPoint, viewport: ViewportRect, durationMsRange: LongRange): Boolean = true
            },
            visionBackend = JvmPipelineVisionBackend { blank },
            ocrBackend = UnavailablePipelineOcrBackend,
            a11yBackend = { _, _ -> A11ySnapshot.degraded("game") },
            onStatusUpdate = { statusMessages += it },
            onShowBoxes = {},
            onCompleted = { completed.complete(it) },
            onFailure = { f -> completed.completeExceptionally(AssertionError("Should NOT hang or hand off failure: ${f.reason}")) },
            onError = { t -> completed.completeExceptionally(t) },
            clockMs = { clock },
            delayFn = { clock += 30_000L } // advance 30s per poll
        )

        executor.start(pipeline)
        val finished = completed.await()
        assertEquals("pipe_duration", finished.id)
        assertTrue(clock - 1_000L >= 5 * 60_000L)
        assertTrue(framesCaptured.get() <= 12)
        assertTrue(statusMessages.any { it.contains("已达最长运行时长（5 分钟），自动安全停机") })
    }

    @Test
    fun maxDurationMinutes_clampsLongWaitFreezesOnChangingFramesWithoutOvershoot() = runTest {
        val frameDark = makeCanvas(80, 80) { _, _ -> RgbImage.argb(15, 15, 20) }
        val frameBright = makeCanvas(80, 80) { _, _ -> RgbImage.argb(240, 240, 245) }
        val sprite = richPattern(24)

        val pipeline = PipelinePackage(
            id = "pipe_freeze_bound",
            name = "长静止等待限时封顶",
            timeoutMs = 120_000L,
            entryNodeId = "n_freeze",
            pipelineNodes = listOf(
                PipelineNode(
                    id = "n_freeze",
                    name = "长动画节点",
                    matcherType = MatcherType.TEMPLATE,
                    templatePath = "S",
                    threshold = 0.85,
                    waitFreezesMs = 30_000L,
                    waitFreezesThreshold = 0.95,
                    timeoutMs = 120_000L
                )
            ),
            runPolicy = PipelineRunPolicy(maxLoops = 0, maxDurationMinutes = 1)
        )

        val startedAt = 10_000L
        var clock = startedAt
        var toggle = 0
        val completed = CompletableDeferred<PipelinePackage>()
        val statusMessages = mutableListOf<String>()

        val executor = PipelineExecutor(
            scope = this,
            captureFrame = {
                toggle++
                RgbPipelineFrame(if (toggle % 2 == 0) frameDark else frameBright)
            },
            viewportProvider = { ViewportRect(width = 80, height = 80) },
            actionRunner = object : PipelineActionRunner {
                override suspend fun tap(point: NormalizedPoint, viewport: ViewportRect, jitterPx: Float, dwellMsRange: LongRange, targetClampBox: NormalizedBox?): Boolean = true
                override suspend fun swipe(start: NormalizedPoint, end: NormalizedPoint, viewport: ViewportRect, durationMsRange: LongRange): Boolean = true
            },
            visionBackend = JvmPipelineVisionBackend { sprite },
            ocrBackend = UnavailablePipelineOcrBackend,
            a11yBackend = { _, _ -> A11ySnapshot.degraded("game") },
            waitFreezesEngine = WaitFreezesEngine(),
            onStatusUpdate = { statusMessages += it },
            onShowBoxes = {},
            onCompleted = { completed.complete(it) },
            onFailure = { f -> completed.completeExceptionally(AssertionError("Unexpected failure: ${f.reason}")) },
            onError = { t -> completed.completeExceptionally(t) },
            clockMs = { clock },
            delayFn = { ms -> clock += ms }
        )

        executor.start(pipeline)
        val finished = completed.await()
        assertEquals("pipe_freeze_bound", finished.id)
        assertTrue("Expected clock <= ${startedAt + 60_000L}, got $clock", clock <= startedAt + 60_000L)
        assertEquals(startedAt + 60_000L, clock)
        assertTrue(statusMessages.any { it.contains("已达最长运行时长（1 分钟），自动安全停机") })
    }

    @Test
    fun maxDurationMinutes_truncatesLongNodeWaitMsToRemainingFiveSecondsAndStopsWithoutFailure() = runTest {
        val sprite = richPattern(24)
        val frameMatch = makeCanvas(120, 120) { _, _ -> RgbImage.argb(10, 10, 10) }.also { stamp(it, sprite, 20, 20) }

        val pipeline = PipelinePackage(
            id = "pipe_wait_bound",
            name = "长等待节点限时截断",
            entryNodeId = "n1",
            pipelineNodes = listOf(
                PipelineNode(
                    id = "n1",
                    name = "前置点击",
                    matcherType = MatcherType.TEMPLATE,
                    templatePath = "S",
                    threshold = 0.85,
                    waitMs = 54_800L,
                    next = listOf("n2")
                ),
                PipelineNode(
                    id = "n2",
                    name = "长等待动作",
                    matcherType = MatcherType.TEMPLATE,
                    templatePath = "S",
                    threshold = 0.85,
                    waitMs = 60_000L,
                    next = listOf("n1")
                )
            ),
            runPolicy = PipelineRunPolicy(maxLoops = 0, maxDurationMinutes = 1)
        )

        val startedAt = 0L
        var clock = startedAt
        val recordedDelays = mutableListOf<Long>()
        val statusMessages = mutableListOf<String>()
        val completed = CompletableDeferred<PipelinePackage>()

        val executor = PipelineExecutor(
            scope = this,
            captureFrame = { RgbPipelineFrame(frameMatch) },
            viewportProvider = { ViewportRect(width = 120, height = 120) },
            actionRunner = object : PipelineActionRunner {
                override suspend fun tap(point: NormalizedPoint, viewport: ViewportRect, jitterPx: Float, dwellMsRange: LongRange, targetClampBox: NormalizedBox?): Boolean = true
                override suspend fun swipe(start: NormalizedPoint, end: NormalizedPoint, viewport: ViewportRect, durationMsRange: LongRange): Boolean = true
            },
            visionBackend = JvmPipelineVisionBackend { sprite },
            ocrBackend = UnavailablePipelineOcrBackend,
            a11yBackend = { _, _ -> A11ySnapshot.degraded("game") },
            onStatusUpdate = { statusMessages += it },
            onShowBoxes = {},
            onCompleted = { completed.complete(it) },
            onFailure = { f -> completed.completeExceptionally(AssertionError("Unexpected failure: ${f.reason}")) },
            onError = { t -> completed.completeExceptionally(t) },
            clockMs = { clock },
            delayFn = { ms ->
                recordedDelays += ms
                clock += ms
            },
            interStepDelayRange = 200L..200L
        )

        executor.start(pipeline)
        val finished = completed.await()
        assertEquals("pipe_wait_bound", finished.id)
        // n1 waitMs(54_800) + inter-step(200) = 55_000 -> 5_000 remaining -> n2 waitMs(60_000) truncated to 5_000!
        assertEquals(listOf(54_800L, 200L, 5_000L), recordedDelays)
        assertEquals(startedAt + 60_000L, clock)
        assertTrue(statusMessages.any { it.contains("已达最长运行时长（1 分钟），自动安全停机") })
    }

    @Test
    fun onErrorPolicy_autoVisionRecoverResumesAndCapsAtLimitWhilePauseForHumanSuspendsImmediately() = runTest {
        val spriteOk = richPattern(24)
        val frameMissing = makeCanvas(120, 120) { _, _ -> RgbImage.argb(10, 10, 10) }
        val frameRecovered = makeCanvas(120, 120) { _, _ -> RgbImage.argb(10, 10, 10) }.also { stamp(it, spriteOk, 30, 30) }

        // 1) AUTO_VISION_RECOVER succeeds once and completes pipeline; all non-failure frames are recycled
        run {
            var recoveredScene = false
            val capturedFrames = mutableListOf<TrackedRgbFrame>()
            var clock = 0L
            val completed = CompletableDeferred<PipelinePackage>()
            val recoverCalls = AtomicInteger(0)

            val autoPipe = PipelinePackage(
                id = "pipe_auto_rec",
                name = "自动视觉恢复",
                timeoutMs = 500L,
                entryNodeId = "n1",
                pipelineNodes = listOf(
                    PipelineNode(id = "n1", name = "目标按钮", matcherType = MatcherType.TEMPLATE, templatePath = "OK", threshold = 0.85, timeoutMs = 400L)
                ),
                runPolicy = PipelineRunPolicy(onErrorPolicy = OnErrorPolicy.AUTO_VISION_RECOVER)
            )

            val executor = PipelineExecutor(
                scope = this,
                captureFrame = {
                    val f = TrackedRgbFrame(if (recoveredScene) frameRecovered else frameMissing)
                    capturedFrames += f
                    f
                },
                viewportProvider = { ViewportRect(width = 120, height = 120) },
                actionRunner = object : PipelineActionRunner {
                    override suspend fun tap(point: NormalizedPoint, viewport: ViewportRect, jitterPx: Float, dwellMsRange: LongRange, targetClampBox: NormalizedBox?): Boolean = true
                    override suspend fun swipe(start: NormalizedPoint, end: NormalizedPoint, viewport: ViewportRect, durationMsRange: LongRange): Boolean = true
                },
                visionBackend = JvmPipelineVisionBackend { spriteOk },
                ocrBackend = UnavailablePipelineOcrBackend,
                a11yBackend = { _, _ -> A11ySnapshot.degraded("game") },
                onStatusUpdate = {},
                onShowBoxes = {},
                onCompleted = { completed.complete(it) },
                onFailure = { f -> completed.completeExceptionally(AssertionError("Unexpected suspension: ${f.reason}")) },
                onError = { t -> completed.completeExceptionally(t) },
                clockMs = { clock },
                delayFn = { clock += it },
                onAutoVisionRecover = {
                    recoverCalls.incrementAndGet()
                    recoveredScene = true
                    true
                }
            )

            executor.start(autoPipe)
            completed.await()
            assertEquals(1, recoverCalls.get())
            assertTrue(capturedFrames.all { it.recycled })
        }

        // 2) AUTO_VISION_RECOVER caps at maxAutoVisionRecovers=3 then suspends; frames recycled safely
        run {
            val capturedFrames = mutableListOf<TrackedRgbFrame>()
            var clock = 0L
            val failed = CompletableDeferred<PipelineExecutionFailure>()
            val recoverCalls = AtomicInteger(0)

            val capPipe = PipelinePackage(
                id = "pipe_auto_cap",
                name = "恢复上限保护",
                timeoutMs = 300L,
                entryNodeId = "n1",
                pipelineNodes = listOf(
                    PipelineNode(id = "n1", name = "一直找不到", matcherType = MatcherType.TEMPLATE, templatePath = "OK", threshold = 0.85, timeoutMs = 300L)
                ),
                runPolicy = PipelineRunPolicy(onErrorPolicy = OnErrorPolicy.AUTO_VISION_RECOVER)
            )

            val executor = PipelineExecutor(
                scope = this,
                captureFrame = {
                    val f = TrackedRgbFrame(frameMissing)
                    capturedFrames += f
                    f
                },
                viewportProvider = { ViewportRect(width = 120, height = 120) },
                actionRunner = object : PipelineActionRunner {
                    override suspend fun tap(point: NormalizedPoint, viewport: ViewportRect, jitterPx: Float, dwellMsRange: LongRange, targetClampBox: NormalizedBox?): Boolean = true
                    override suspend fun swipe(start: NormalizedPoint, end: NormalizedPoint, viewport: ViewportRect, durationMsRange: LongRange): Boolean = true
                },
                visionBackend = JvmPipelineVisionBackend { spriteOk },
                ocrBackend = UnavailablePipelineOcrBackend,
                a11yBackend = { _, _ -> A11ySnapshot.degraded("game") },
                onStatusUpdate = {},
                onShowBoxes = {},
                onFailure = { failure ->
                    failure.frame.recycle()
                    failed.complete(failure)
                },
                onError = { t -> failed.completeExceptionally(t) },
                clockMs = { clock },
                delayFn = { clock += it },
                onAutoVisionRecover = {
                    recoverCalls.incrementAndGet()
                    true
                },
                maxAutoVisionRecovers = 3
            )

            executor.start(capPipe)
            failed.await()
            assertEquals(3, recoverCalls.get())
            assertTrue(capturedFrames.all { it.recycled })
        }

        // 3) PAUSE_FOR_HUMAN suspends immediately without calling onAutoVisionRecover
        run {
            var clock = 0L
            val failed = CompletableDeferred<PipelineExecutionFailure>()
            val recoverCalls = AtomicInteger(0)

            val humanPipe = PipelinePackage(
                id = "pipe_human",
                name = "默认交人工",
                timeoutMs = 300L,
                entryNodeId = "n1",
                pipelineNodes = listOf(
                    PipelineNode(id = "n1", name = "找不到", matcherType = MatcherType.TEMPLATE, templatePath = "OK", threshold = 0.85, timeoutMs = 300L)
                ),
                runPolicy = PipelineRunPolicy(onErrorPolicy = OnErrorPolicy.PAUSE_FOR_HUMAN)
            )

            val executor = PipelineExecutor(
                scope = this,
                captureFrame = { TrackedRgbFrame(frameMissing) },
                viewportProvider = { ViewportRect(width = 120, height = 120) },
                actionRunner = object : PipelineActionRunner {
                    override suspend fun tap(point: NormalizedPoint, viewport: ViewportRect, jitterPx: Float, dwellMsRange: LongRange, targetClampBox: NormalizedBox?): Boolean = true
                    override suspend fun swipe(start: NormalizedPoint, end: NormalizedPoint, viewport: ViewportRect, durationMsRange: LongRange): Boolean = true
                },
                visionBackend = JvmPipelineVisionBackend { spriteOk },
                ocrBackend = UnavailablePipelineOcrBackend,
                a11yBackend = { _, _ -> A11ySnapshot.degraded("game") },
                onStatusUpdate = {},
                onShowBoxes = {},
                onFailure = { failure ->
                    failure.frame.recycle()
                    failed.complete(failure)
                },
                onError = { t -> failed.completeExceptionally(t) },
                clockMs = { clock },
                delayFn = { clock += it },
                onAutoVisionRecover = {
                    recoverCalls.incrementAndGet()
                    true
                }
            )

            executor.start(humanPipe)
            failed.await()
            assertEquals(0, recoverCalls.get())
        }
    }

    @Test
    fun conservativeTouchProfile_increasesInterStepDelayAndGestureDurations() = runTest {
        val sprite = richPattern(24)
        val frame = makeCanvas(120, 120) { _, _ -> RgbImage.argb(10, 10, 10) }.also { stamp(it, sprite, 20, 20) }

        val pipeline = PipelinePackage(
            id = "pipe_touch",
            name = "保守触控",
            entryNodeId = "n1",
            pipelineNodes = listOf(
                PipelineNode(id = "n1", name = "步1", matcherType = MatcherType.TEMPLATE, templatePath = "S", threshold = 0.85, next = listOf("n2")),
                PipelineNode(id = "n2", name = "步2", matcherType = MatcherType.TEMPLATE, templatePath = "S", threshold = 0.85)
            )
        )

        var activeProfile = HumanizedTouchProfile.CONSERVATIVE
        val tapDurations = mutableListOf<Long>()
        val gestureExecutor = HumanizedGestureExecutor(
            backend = GestureDispatchBackend { req, _, _ ->
                if (req is GestureDispatchRequest.Tap) {
                    tapDurations += req.durationMs
                }
                true
            },
            jitter = JitterConfig.fromProfile(activeProfile)
        )

        val stepDelays = mutableListOf<Long>()
        var clock = 0L
        val done = CompletableDeferred<Unit>()

        val executor = PipelineExecutor(
            scope = this,
            captureFrame = { RgbPipelineFrame(frame) },
            viewportProvider = { ViewportRect(width = 1000, height = 1000) },
            actionRunner = GestureExecutorActionRunner { gestureExecutor },
            visionBackend = JvmPipelineVisionBackend { sprite },
            ocrBackend = UnavailablePipelineOcrBackend,
            a11yBackend = { _, _ -> A11ySnapshot.degraded("game") },
            onStatusUpdate = {},
            onShowBoxes = {},
            onCompleted = { done.complete(Unit) },
            onFailure = { f -> done.completeExceptionally(AssertionError(f.reason)) },
            onError = { t -> done.completeExceptionally(t) },
            clockMs = { clock },
            delayFn = { ms ->
                stepDelays += ms
                clock += ms
            },
            random = Random(99L),
            touchProfileProvider = { activeProfile }
        )

        executor.start(pipeline)
        done.await()

        assertTrue("Expected conservative inter-step delays in 380..680, got $stepDelays", stepDelays.all { it in 380L..680L })
        assertTrue("Expected conservative tap dwell >= 70ms, got $tapDurations", tapDurations.all { it >= 70L })
    }

    @Test
    fun pipelinePackageArchive_roundTripAndSecurityValidationNeverOverwriteExisting() {
        val repo = PipelineRepository(tempFolder.newFolder("pipes_archive"))
        val archive = PipelinePackageArchive(repo)

        val tmplBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3, 4, 5)
        val tmplDir = repo.templatesDir("pipe_game").apply { mkdirs() }
        val tmplFile = File(tmplDir, "n_start.png").apply { writeBytes(tmplBytes) }

        val origPkg = PipelinePackage(
            id = "pipe_game",
            name = "原名",
            displayName = "每日副本速刷",
            version = 3,
            entryNodeId = "n_start",
            pipelineNodes = listOf(
                PipelineNode(
                    id = "n_start",
                    name = "开始挑战",
                    matcherType = MatcherType.TEMPLATE,
                    templatePath = tmplFile.absolutePath,
                    threshold = 0.86
                )
            ),
            runPolicy = PipelineRunPolicy(maxLoops = 8, maxDurationMinutes = 20, onErrorPolicy = OnErrorPolicy.AUTO_VISION_RECOVER)
        )
        repo.save(origPkg)

        // Create a snapshot directory to verify export excludes snapshots/
        val hotPatch = HotPatchManager(repo, OpenAiCompatibleClient())
        hotPatch.createSnapshot(origPkg)

        val zipBytes = ByteArrayOutputStream().also { out ->
            archive.exportToZip("pipe_game", out)
        }.toByteArray()

        // Verify zip contents: pipeline.json + templates/n_start.png, NO snapshots/
        val entryNames = mutableListOf<String>()
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            while (true) {
                val e = zis.nextEntry ?: break
                entryNames += e.name
                zis.closeEntry()
            }
        }
        assertTrue("pipeline.json" in entryNames)
        assertTrue("templates/n_start.png" in entryNames)
        assertFalse(entryNames.any { it.contains("snapshots") })

        // Same-ID import must NOT overwrite existing `pipe_game`
        val origJsonBytesBefore = File(repo.pipelineDir("pipe_game"), "pipeline.json").readBytes()
        val importedPkg = archive.importFromZip(ByteArrayInputStream(zipBytes))
        assertTrue(importedPkg.id != "pipe_game")
        assertTrue(importedPkg.id.startsWith("pipe_game_imported_"))
        assertEquals("每日副本速刷", importedPkg.effectiveDisplayName())
        assertEquals(8, importedPkg.runPolicy.maxLoops)
        assertEquals(OnErrorPolicy.AUTO_VISION_RECOVER, importedPkg.runPolicy.onErrorPolicy)
        val importedTmpl = File(importedPkg.resolvePipelineNodes().single().templatePath.orEmpty())
        assertTrue(importedTmpl.exists())
        assertArrayEquals(tmplBytes, importedTmpl.readBytes())
        assertArrayEquals(origJsonBytesBefore, File(repo.pipelineDir("pipe_game"), "pipeline.json").readBytes())

        // Malformed pipeline.json -> throws PipelineArchiveException, leaves live intact
        val badJsonZip = buildRawZip(
            "pipeline.json" to "{not valid json".toByteArray(),
            "templates/n_start.png" to tmplBytes
        )
        assertThrows(PipelineArchiveException::class.java) {
            archive.importFromZip(ByteArrayInputStream(badJsonZip))
        }

        // Missing referenced template -> throws PipelineArchiveException
        val jsonFormatter = Json { encodeDefaults = true }
        val missingTemplateZip = buildRawZip(
            "pipeline.json" to jsonFormatter.encodeToString(
                origPkg.copy(
                    pipelineNodes = listOf(
                        origPkg.pipelineNodes.single().copy(templatePath = "templates/missing.png")
                    )
                )
            ).toByteArray()
        )
        assertThrows(PipelineArchiveException::class.java) {
            archive.importFromZip(ByteArrayInputStream(missingTemplateZip))
        }

        // Zip-Slip path traversal -> throws PipelineArchiveException, no escape file written
        val zipSlipBytes = buildRawZip(
            "../escape.json" to "evil".toByteArray(),
            "pipeline.json" to jsonFormatter.encodeToString(origPkg).toByteArray()
        )
        assertThrows(PipelineArchiveException::class.java) {
            archive.importFromZip(ByteArrayInputStream(zipSlipBytes))
        }
        assertFalse(File(repo.rootDir().parentFile, "escape.json").exists())
        assertArrayEquals(origJsonBytesBefore, File(repo.pipelineDir("pipe_game"), "pipeline.json").readBytes())
    }

    @Test
    fun demonstrationRecorder_deleteStepPrunesMistapAndAllowsDistillationWithCustomDisplayName() {
        val trajRoot = tempFolder.newFolder("traj_prune")
        val recorder = DemonstrationRecorder(trajRoot)
        val sid = "traj_demo_1"
        val sessionDir = File(trajRoot, sid).apply { mkdirs() }
        val framesDir = File(sessionDir, "frames").apply { mkdirs() }

        val s1Before = File(framesDir, "step_1_before.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val s1After = File(framesDir, "step_1_after.jpg").apply { writeBytes(byteArrayOf(4, 5, 6)) }
        val s2Before = File(framesDir, "step_2_before.jpg").apply { writeBytes(byteArrayOf(7, 8, 9)) }
        val s2After = File(framesDir, "step_2_after.jpg").apply { writeBytes(byteArrayOf(10, 11, 12)) }
        val s3Before = File(framesDir, "step_3_before.jpg").apply { writeBytes(byteArrayOf(13, 14, 15)) }
        val s3After = File(framesDir, "step_3_after.jpg").apply { writeBytes(byteArrayOf(16, 17, 18)) }

        val json = Json { encodeDefaults = true }
        val records = listOf(
            TrajectoryStepRecord(1, 100L, "VLM", "点击开始", "click", GroundingBox(100, 100, 200, 200), null, s1Before.absolutePath, s1After.absolutePath),
            TrajectoryStepRecord(2, 200L, "VLM", "误点返回", "click", GroundingBox(20, 20, 80, 80), null, s2Before.absolutePath, s2After.absolutePath),
            TrajectoryStepRecord(3, 300L, "HUMAN_ANNOTATION", "确认领取", "click", GroundingBox(700, 800, 900, 900), null, s3Before.absolutePath, s3After.absolutePath)
        )
        File(sessionDir, "events.jsonl").writeText(records.joinToString("\n") { json.encodeToString(it) } + "\n")

        // Path traversal guard
        assertThrows(IllegalArgumentException::class.java) {
            recorder.deleteStep("../evil", 1)
        }

        // Delete mistap step #2
        val remaining = recorder.deleteStep(sid, 2)
        assertEquals(listOf(1, 3), remaining.map { it.stepIndex })
        assertFalse(s2Before.exists())
        assertFalse(s2After.exists())
        assertTrue(s1Before.exists())
        assertTrue(s3Before.exists())

        // Distill remaining steps with custom Chinese displayName
        val compiler = TrajectoryCompiler(
            demonstrationRecorder = recorder,
            pipelineRepository = PipelineRepository(tempFolder.newFolder("pipes_distill")),
            openAiClient = OpenAiCompatibleClient()
        )
        val induced = InducedTrajectoryGraph(
            name = "默认名",
            entryNodeId = "n1",
            nodes = listOf(
                InducedStateNode(id = "n1", name = "开始", sourceStepIndex = 1, nextNodeIds = listOf("n3")),
                InducedStateNode(id = "n3", name = "领取", sourceStepIndex = 3)
            )
        )
        val compiled = compiler.compileInducedGraph(
            pipelineId = "pipe_distilled",
            overrideName = "原神每日体力本",
            induced = induced,
            steps = remaining,
            featureExtractor = { _, nodeId -> ExtractedTemplateFeature("/t/$nodeId.png", emptyList()) }
        )
        assertEquals("原神每日体力本", compiled.effectiveDisplayName())
        assertEquals(2, compiled.resolvePipelineNodes().size)
        assertEquals("纯视觉（游戏模式）", compiled.sceneTypeLabel())
    }

    @Test
    fun pipelineSchema_backwardCompatibleAndRepositoryMetadataAndSnapshotRecordsWork() {
        val repo = PipelineRepository(tempFolder.newFolder("pipes_schema_compat"))
        val legacyJson = """
            {
              "id": "pipe_legacy",
              "name": "旧版任务",
              "version": 1,
              "timeoutMs": 25000,
              "entryNodeId": "n_a11y",
              "pipelineNodes": [
                {
                  "id": "n_a11y",
                  "name": "点击确定",
                  "matcherType": "ACCESSIBILITY_NODE",
                  "accessibilitySelector": {"text": "确定", "clickable": true}
                }
              ]
            }
        """.trimIndent()
        File(repo.pipelineDir("pipe_legacy").apply { mkdirs() }, "pipeline.json").writeText(legacyJson)

        val loaded = repo.load("pipe_legacy")
        assertEquals("旧版任务", loaded.effectiveDisplayName())
        assertEquals(0, loaded.runPolicy.maxLoops)
        assertEquals(0, loaded.runPolicy.maxDurationMinutes)
        assertEquals(OnErrorPolicy.PAUSE_FOR_HUMAN, loaded.runPolicy.onErrorPolicy)
        assertEquals("无障碍+视觉（常规 App）", loaded.sceneTypeLabel())

        repo.updateRunPolicy(
            "pipe_legacy",
            PipelineRunPolicy(maxLoops = 10, maxDurationMinutes = 30, onErrorPolicy = OnErrorPolicy.AUTO_VISION_RECOVER)
        )
        repo.updateMetadata("pipe_legacy", "日常收菜助手", pinned = true)
        repo.touchLastUsed("pipe_legacy", 999_000L)

        val updated = repo.load("pipe_legacy")
        assertEquals("日常收菜助手", updated.effectiveDisplayName())
        assertTrue(updated.pinned)
        assertEquals(999_000L, updated.lastUsedAtMs)
        assertEquals(10, updated.runPolicy.maxLoops)
        assertEquals(30, updated.runPolicy.maxDurationMinutes)
        assertEquals(OnErrorPolicy.AUTO_VISION_RECOVER, updated.runPolicy.onErrorPolicy)

        // Create a snapshot via HotPatchManager and verify listSnapshotRecords
        val hotPatch = HotPatchManager(repo, OpenAiCompatibleClient())
        val snapId = hotPatch.applyPatchWithRecropHandler(
            pipelineId = "pipe_legacy",
            ops = PipelinePatchOps(
                summary = "调整阈值防误判",
                thresholdAdjustments = listOf(ThresholdAdjustment("n_a11y", 0.78))
            ),
            recropHandler = { ExtractedTemplateFeature("/unused", emptyList()) }
        )
        val records = repo.listSnapshotRecords("pipe_legacy")
        assertEquals(1, records.size)
        assertEquals(snapId, records.single().snapshotId)
        assertEquals("调整阈值防误判", records.single().summary)
        assertTrue(records.single().timestampMs > 0L)

        assertTrue(repo.deletePipeline("pipe_legacy"))
        assertFalse(repo.exists("pipe_legacy"))
    }

    private fun buildRawZip(vararg entries: Pair<String, ByteArray>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            for ((name, bytes) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }
}
