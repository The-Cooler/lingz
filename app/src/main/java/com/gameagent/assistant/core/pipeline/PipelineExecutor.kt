package com.gameagent.assistant.core.pipeline

import android.graphics.Bitmap
import android.util.Base64
import com.gameagent.assistant.core.config.HumanizedTouchProfile
import com.gameagent.assistant.core.network.GroundingBox
import com.gameagent.assistant.core.patch.SelfHealingContext
import java.io.ByteArrayOutputStream
import com.gameagent.assistant.core.vision.CanonicalFrameScaler
import com.gameagent.assistant.core.vision.FrameFingerprint
import com.gameagent.assistant.core.vision.OpenCvMatcher
import com.gameagent.assistant.core.vision.RelativeColorPoint
import com.gameagent.assistant.core.vision.RgbImage
import com.gameagent.assistant.core.vision.VisionMatchAlgorithms
import com.gameagent.assistant.core.vision.VisionMatchCandidate
import com.gameagent.assistant.core.vision.WaitFreezesEngine
import com.gameagent.assistant.core.vision.WaitFreezesResult
import com.gameagent.assistant.service.accessibility.A11ySnapshot
import com.gameagent.assistant.service.accessibility.CompactUiElement
import com.gameagent.assistant.service.accessibility.HumanizedGestureExecutor
import com.gameagent.assistant.service.accessibility.NormalizedBox
import com.gameagent.assistant.service.accessibility.NormalizedPoint
import com.gameagent.assistant.service.accessibility.PerceptionMode
import com.gameagent.assistant.service.accessibility.ViewportRect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Random

data class PipelineTimeoutSnapshot(
    val pipeline: PipelinePackage,
    val lastNodeId: String,
    val screenshot: Bitmap,
    val failureReason: String = "",
    val a11ySnapshot: A11ySnapshot? = null
) {
    fun toSelfHealingContext(jpegQuality: Int = 82): SelfHealingContext {
        if (screenshot.isRecycled) {
            throw IllegalStateException("on_error 现场截图已回收，无法构造自愈上下文。")
        }
        val baos = ByteArrayOutputStream()
        screenshot.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(40, 100), baos)
        val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
        return SelfHealingContext(
            pipeline = pipeline,
            failedNodeId = lastNodeId,
            failureReason = failureReason,
            screenshotBase64Jpeg = b64,
            a11ySnapshot = a11ySnapshot
        )
    }
}

data class PipelineExecutionFailure(
    val pipeline: PipelinePackage,
    val failedNodeId: String,
    val reason: String,
    val frame: PipelineFrame,
    val a11ySnapshot: A11ySnapshot?,
    val timestampMs: Long = System.currentTimeMillis()
)

interface PipelineFrame {
    val width: Int
    val height: Int
    fun toFrameFingerprint(): FrameFingerprint
    fun recycle()
}

class BitmapPipelineFrame(
    val bitmap: Bitmap,
    private val ownsBitmap: Boolean = true
) : PipelineFrame {
    override val width: Int get() = bitmap.width
    override val height: Int get() = bitmap.height

    override fun toFrameFingerprint(): FrameFingerprint {
        val canonical = CanonicalFrameScaler.scaleBitmapTo720p(bitmap)
        return try {
            FrameFingerprint.fromBitmap(canonical.bitmap)
        } finally {
            canonical.recycleIfOwned()
        }
    }

    fun to720pBitmapCopy(): Bitmap {
        val canonical = CanonicalFrameScaler.scaleBitmapTo720p(bitmap)
        return if (canonical.ownsBitmap) {
            canonical.bitmap
        } else {
            val cfg = canonical.bitmap.config ?: Bitmap.Config.ARGB_8888
            canonical.bitmap.copy(cfg, false)
        }
    }

    override fun recycle() {
        if (ownsBitmap && !bitmap.isRecycled) {
            bitmap.recycle()
        }
    }
}

open class RgbPipelineFrame(
    val image: RgbImage
) : PipelineFrame {
    override val width: Int get() = image.width
    override val height: Int get() = image.height

    override fun toFrameFingerprint(): FrameFingerprint {
        val (canon, _) = VisionMatchAlgorithms.scaleTo720p(image)
        return FrameFingerprint.fromArgbPixels(canon.pixels, canon.width, canon.height)
    }

    override fun recycle() {
        // Pure JVM pixel array requires no explicit native release
    }
}

interface PipelineVisionBackend {
    fun matchTemplate(
        frame: PipelineFrame,
        templatePath: String,
        roi: GroundingBox,
        threshold: Double,
        greenMask: Boolean
    ): VisionMatchCandidate?

    fun matchFeature(
        frame: PipelineFrame,
        templatePath: String,
        roi: GroundingBox,
        detector: String,
        ratio: Float,
        minMatches: Int,
        greenMask: Boolean
    ): VisionMatchCandidate?

    fun matchColor(
        frame: PipelineFrame,
        roi: GroundingBox,
        colorSpace: String,
        ranges: List<ColorRangeSpec>,
        connected: Boolean,
        minCount: Int
    ): VisionMatchCandidate?

    fun matchMultiColor(
        frame: PipelineFrame,
        roi: GroundingBox,
        points: List<RelativeColorPoint>
    ): Boolean
}

object AndroidPipelineVisionBackend : PipelineVisionBackend {
    override fun matchTemplate(
        frame: PipelineFrame,
        templatePath: String,
        roi: GroundingBox,
        threshold: Double,
        greenMask: Boolean
    ): VisionMatchCandidate? {
        val bmp = (frame as BitmapPipelineFrame).bitmap
        return OpenCvMatcher.matchTemplateAll(
            screenshot = bmp,
            templatePath = templatePath,
            roi = roi,
            threshold = threshold,
            greenMask = greenMask
        ).firstOrNull()
    }

    override fun matchFeature(
        frame: PipelineFrame,
        templatePath: String,
        roi: GroundingBox,
        detector: String,
        ratio: Float,
        minMatches: Int,
        greenMask: Boolean
    ): VisionMatchCandidate? {
        val bmp = (frame as BitmapPipelineFrame).bitmap
        return OpenCvMatcher.matchFeatureAll(
            screenshot = bmp,
            templatePath = templatePath,
            roi = roi,
            detector = detector,
            ratio = ratio,
            minMatches = minMatches,
            greenMask = greenMask
        ).firstOrNull()
    }

    override fun matchColor(
        frame: PipelineFrame,
        roi: GroundingBox,
        colorSpace: String,
        ranges: List<ColorRangeSpec>,
        connected: Boolean,
        minCount: Int
    ): VisionMatchCandidate? {
        val bmp = (frame as BitmapPipelineFrame).bitmap
        return OpenCvMatcher.matchColorAll(
            screenshot = bmp,
            roi = roi,
            colorSpace = colorSpace,
            ranges = ranges,
            connected = connected,
            minCount = minCount
        ).firstOrNull()
    }

    override fun matchMultiColor(
        frame: PipelineFrame,
        roi: GroundingBox,
        points: List<RelativeColorPoint>
    ): Boolean {
        val bmp = (frame as BitmapPipelineFrame).bitmap
        return OpenCvMatcher.matchMultiColor(bmp, roi, points)
    }
}

class JvmPipelineVisionBackend(
    private val templateLoader: (String) -> RgbImage
) : PipelineVisionBackend {
    override fun matchTemplate(
        frame: PipelineFrame,
        templatePath: String,
        roi: GroundingBox,
        threshold: Double,
        greenMask: Boolean
    ): VisionMatchCandidate? {
        val img = (frame as RgbPipelineFrame).image
        return VisionMatchAlgorithms.matchTemplateAll(
            frame = img,
            template = templateLoader(templatePath),
            roi = roi,
            threshold = threshold,
            greenMask = greenMask
        ).firstOrNull()
    }

    override fun matchFeature(
        frame: PipelineFrame,
        templatePath: String,
        roi: GroundingBox,
        detector: String,
        ratio: Float,
        minMatches: Int,
        greenMask: Boolean
    ): VisionMatchCandidate? {
        val img = (frame as RgbPipelineFrame).image
        return VisionMatchAlgorithms.matchFeatureAll(
            frame = img,
            template = templateLoader(templatePath),
            roi = roi,
            ratio = ratio,
            minMatches = minMatches,
            greenMask = greenMask
        ).firstOrNull()
    }

    override fun matchColor(
        frame: PipelineFrame,
        roi: GroundingBox,
        colorSpace: String,
        ranges: List<ColorRangeSpec>,
        connected: Boolean,
        minCount: Int
    ): VisionMatchCandidate? {
        val img = (frame as RgbPipelineFrame).image
        return VisionMatchAlgorithms.matchColorAll(
            frame = img,
            roi = roi,
            colorSpace = colorSpace,
            ranges = ranges,
            connected = connected,
            minCount = minCount
        ).firstOrNull()
    }

    override fun matchMultiColor(
        frame: PipelineFrame,
        roi: GroundingBox,
        points: List<RelativeColorPoint>
    ): Boolean {
        if (points.isEmpty()) return false
        val img = (frame as RgbPipelineFrame).image
        val rx = (roi.x1 / 1000f * img.width).toInt().coerceIn(0, img.width - 1)
        val ry = (roi.y1 / 1000f * img.height).toInt().coerceIn(0, img.height - 1)
        val rw = ((roi.x2 - roi.x1) / 1000f * img.width).toInt().coerceAtLeast(1)
        val rh = ((roi.y2 - roi.y1) / 1000f * img.height).toInt().coerceAtLeast(1)
        return points.all { pt ->
            val px = (rx + pt.dxRatio * rw).toInt().coerceIn(0, img.width - 1)
            val py = (ry + pt.dyRatio * rh).toInt().coerceIn(0, img.height - 1)
            val pixel = img.pixel(px, py)
            kotlin.math.abs(RgbImage.red(pixel) - pt.r) <= pt.tolerance &&
                kotlin.math.abs(RgbImage.green(pixel) - pt.g) <= pt.tolerance &&
                kotlin.math.abs(RgbImage.blue(pixel) - pt.b) <= pt.tolerance
        }
    }
}

interface PipelineOcrBackend {
    fun isInstalled(): Boolean
    fun recognizeRoiText(
        frame: PipelineFrame,
        roi: GroundingBox,
        onlyRec: Boolean,
        colorFilter: ColorFilterSpec?
    ): String
}

object UnavailablePipelineOcrBackend : PipelineOcrBackend {
    override fun isInstalled(): Boolean = false

    override fun recognizeRoiText(
        frame: PipelineFrame,
        roi: GroundingBox,
        onlyRec: Boolean,
        colorFilter: ColorFilterSpec?
    ): String {
        throw IllegalStateException("当前版本不含本地 PaddleOCR 模型，遇到 OCR_REGEX 节点应由 on_error 交视觉模型兜底。")
    }
}

fun interface PipelineA11yBackend {
    suspend fun captureSnapshot(width: Int, height: Int): A11ySnapshot
}

interface PipelineActionRunner {
    suspend fun tap(
        point: NormalizedPoint,
        viewport: ViewportRect,
        jitterPx: Float,
        dwellMsRange: LongRange,
        targetClampBox: NormalizedBox?
    ): Boolean

    suspend fun swipe(
        start: NormalizedPoint,
        end: NormalizedPoint,
        viewport: ViewportRect,
        durationMsRange: LongRange
    ): Boolean
}

class GestureExecutorActionRunner(
    private val executorProvider: () -> HumanizedGestureExecutor?
) : PipelineActionRunner {
    override suspend fun tap(
        point: NormalizedPoint,
        viewport: ViewportRect,
        jitterPx: Float,
        dwellMsRange: LongRange,
        targetClampBox: NormalizedBox?
    ): Boolean {
        val exec = executorProvider()
            ?: throw IllegalStateException("无障碍服务未连接，无法执行 Fast Path 触控动作。")
        return exec.tap(
            point = point,
            viewport = viewport,
            applyJitter = jitterPx > 0f,
            jitterPxOverride = jitterPx,
            dwellMsRange = dwellMsRange,
            targetClampBox = targetClampBox
        )
    }

    override suspend fun swipe(
        start: NormalizedPoint,
        end: NormalizedPoint,
        viewport: ViewportRect,
        durationMsRange: LongRange
    ): Boolean {
        val exec = executorProvider()
            ?: throw IllegalStateException("无障碍服务未连接，无法执行 Fast Path 滑动动作。")
        return exec.swipe(
            start = start,
            end = end,
            viewport = viewport,
            durationMsRangeOverride = durationMsRange
        )
    }
}

/**
 * Fast/Slow hybrid deterministic state-machine executor (zero VLM network calls on Fast Path).
 * Supports:
 * - 5 matchers: TEMPLATE (green_mask), FEATURE (AKAZE/ORB/SIFT + RANSAC), COLOR (HSV/RGB connected),
 *   ACCESSIBILITY_NODE (with StructuralFingerprint Jaccard >= 0.85 guard), optional OCR_REGEX
 * - [JumpBack] interrupt handling with automatic return to parent node (bounded by [maxJumpBacksPerNode])
 * - `wait_freezes` screen stabilization before node recognition/action
 * - Non-constant randomized inter-step delays (default 180..340ms)
 * - `on_error` recovery branching and Slow Path [PipelineExecutionFailure] handoff
 */
class PipelineExecutor internal constructor(
    private val scope: CoroutineScope,
    private val captureFrame: suspend () -> PipelineFrame,
    private val viewportProvider: () -> ViewportRect,
    private val actionRunner: PipelineActionRunner,
    private val visionBackend: PipelineVisionBackend,
    private val ocrBackend: PipelineOcrBackend,
    private val a11yBackend: PipelineA11yBackend,
    private val waitFreezesEngine: WaitFreezesEngine = WaitFreezesEngine(),
    private val onStatusUpdate: (String) -> Unit,
    private val onShowBoxes: (List<NormalizedBox>) -> Unit,
    private val onCompleted: (PipelinePackage) -> Unit = {},
    private val onFailure: (PipelineExecutionFailure) -> Unit,
    private val onError: (Throwable) -> Unit,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val delayFn: suspend (Long) -> Unit = { delay(it) },
    private val interStepDelayRange: LongRange = DEFAULT_INTER_STEP_DELAY_RANGE,
    private val pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
    private val maxJumpBacksPerNode: Int = DEFAULT_MAX_JUMP_BACKS,
    private val maxConsecutiveFingerprintMismatches: Int = DEFAULT_MAX_FINGERPRINT_MISMATCHES,
    private val random: Random = Random(),
    private val onLoopProgress: (completedLoops: Int, maxLoops: Int) -> Unit = { _, _ -> },
    private val onAutoVisionRecover: (suspend (PipelineExecutionFailure) -> Boolean)? = null,
    private val touchProfileProvider: () -> HumanizedTouchProfile = { HumanizedTouchProfile.STANDARD },
    private val maxAutoVisionRecovers: Int = DEFAULT_MAX_AUTO_VISION_RECOVERS
) {
    constructor(
        scope: CoroutineScope,
        captureFrame: suspend () -> Bitmap,
        viewportProvider: () -> ViewportRect,
        gestureExecutorProvider: () -> HumanizedGestureExecutor?,
        ocrBackend: PipelineOcrBackend = UnavailablePipelineOcrBackend,
        a11ySnapshotProvider: suspend (Int, Int) -> A11ySnapshot = { _, _ ->
            A11ySnapshot.degraded("未配置无障碍快照提供器")
        },
        waitFreezesEngine: WaitFreezesEngine = WaitFreezesEngine(),
        onStatusUpdate: (String) -> Unit,
        onShowBoxes: (List<NormalizedBox>) -> Unit,
        onCompleted: (PipelinePackage) -> Unit = {},
        onTimeout: (PipelineTimeoutSnapshot) -> Unit,
        onError: (Throwable) -> Unit,
        onLoopProgress: (completedLoops: Int, maxLoops: Int) -> Unit = { _, _ -> },
        onAutoVisionRecover: (suspend (PipelineExecutionFailure) -> Boolean)? = null,
        touchProfileProvider: () -> HumanizedTouchProfile = { HumanizedTouchProfile.STANDARD },
        maxAutoVisionRecovers: Int = DEFAULT_MAX_AUTO_VISION_RECOVERS
    ) : this(
        scope = scope,
        captureFrame = { BitmapPipelineFrame(captureFrame()) },
        viewportProvider = viewportProvider,
        actionRunner = GestureExecutorActionRunner(gestureExecutorProvider),
        visionBackend = AndroidPipelineVisionBackend,
        ocrBackend = ocrBackend,
        a11yBackend = PipelineA11yBackend(a11ySnapshotProvider),
        waitFreezesEngine = waitFreezesEngine,
        onStatusUpdate = onStatusUpdate,
        onShowBoxes = onShowBoxes,
        onCompleted = onCompleted,
        onFailure = { failure ->
            val bmp = (failure.frame as? BitmapPipelineFrame)?.to720pBitmapCopy()
                ?: throw IllegalStateException("Fast Path 失败快照转换失败: 非 Bitmap 帧")
            failure.frame.recycle()
            onTimeout(
                PipelineTimeoutSnapshot(
                    pipeline = failure.pipeline,
                    lastNodeId = failure.failedNodeId,
                    screenshot = bmp,
                    failureReason = failure.reason,
                    a11ySnapshot = failure.a11ySnapshot
                )
            )
        },
        onError = onError,
        onLoopProgress = onLoopProgress,
        onAutoVisionRecover = onAutoVisionRecover,
        touchProfileProvider = touchProfileProvider,
        maxAutoVisionRecovers = maxAutoVisionRecovers
    )

    private var runJob: Job? = null

    val isRunning: Boolean
        get() = runJob?.isActive == true

    fun start(pipeline: PipelinePackage) {
        stop()
        runJob = scope.launch {
            try {
                executeLoop(pipeline)
            } catch (_: CancellationException) {
                // Expected on user stop, Kill Switch, or Barge-in
            } catch (t: Throwable) {
                onError(t)
            }
        }
    }

    fun stop() {
        runJob?.cancel()
        runJob = null
        onShowBoxes(emptyList())
    }

    private sealed class NodeEvalResult {
        data class Matched(
            val node: PipelineNode,
            val targetBox: GroundingBox?
        ) : NodeEvalResult()

        data class FingerprintMismatch(
            val reason: String
        ) : NodeEvalResult()

        data class OcrUnavailable(
            val reason: String
        ) : NodeEvalResult()

        data object NoMatch : NodeEvalResult()
    }

    private suspend fun executeLoop(pipeline: PipelinePackage) {
        val pipelineNodes = pipeline.resolvePipelineNodes()
        val nodeMap = pipelineNodes.associateBy { it.id }
        val legacyMap = pipeline.nodes.associateBy { it.id }
        if (pipeline.entryNodeId !in nodeMap) {
            throw IllegalStateException("Pipeline (${pipeline.id}) 入口节点 '${pipeline.entryNodeId}' 不存在。")
        }

        var parentNode: PipelineNode? = null
        var candidateIds: List<String> = listOf(pipeline.entryNodeId)
        var lastAnchorNodeId = pipeline.entryNodeId
        val startedAtMs = clockMs()
        var lastMatchAtMs = startedAtMs
        var consecutiveJumpBacks = 0
        var consecutiveFpMismatches = 0
        var consecutiveAutoVisionRecovers = 0
        var completedLoops = 0
        var pendingWaitFreezesCheck = true

        val maxLoops = pipeline.runPolicy.maxLoops
        val maxDurationMinutes = pipeline.runPolicy.maxDurationMinutes
        val maxDurationMs = maxDurationMinutes.toLong() * 60_000L

        fun remainingDurationMsOrNull(): Long? {
            if (maxDurationMinutes <= 0) return null
            return (maxDurationMs - (clockMs() - startedAtMs)).coerceAtLeast(0L)
        }

        fun checkMaxDurationExceeded(): Boolean {
            if (maxDurationMinutes > 0 && (clockMs() - startedAtMs) >= maxDurationMs) {
                onShowBoxes(emptyList())
                onStatusUpdate("已达最长运行时长（$maxDurationMinutes 分钟），自动安全停机")
                onCompleted(pipeline)
                return true
            }
            return false
        }

        suspend fun delayBoundedByMaxDuration(requestedMs: Long): Boolean {
            if (requestedMs <= 0L) {
                return remainingDurationMsOrNull() != 0L
            }
            val remaining = remainingDurationMsOrNull()
            if (remaining == null) {
                delayFn(requestedMs)
                return true
            }
            if (remaining <= 0L) {
                return false
            }
            val actualDelay = minOf(requestedMs, remaining)
            delayFn(actualDelay)
            return (remainingDurationMsOrNull() ?: 1L) > 0L
        }

        suspend fun delayStepOrStop(requestedMs: Long): Boolean {
            if (!delayBoundedByMaxDuration(requestedMs)) {
                checkMaxDurationExceeded()
                return false
            }
            return true
        }

        if (maxLoops > 0) {
            onLoopProgress(0, maxLoops)
        }
        onStatusUpdate("Fast Path 运行中: ${pipeline.effectiveDisplayName()}")

        while (scope.isActive) {
            if (checkMaxDurationExceeded()) {
                return
            }

            if (candidateIds.isEmpty()) {
                onShowBoxes(emptyList())
                onStatusUpdate("Fast Path 已完成: ${pipeline.effectiveDisplayName()}")
                onCompleted(pipeline)
                return
            }

            // Wait for screen stabilization if any active primary candidate declares waitFreezesMs > 0
            if (pendingWaitFreezesCheck) {
                val freezeNode = candidateIds.mapNotNull { nodeMap[it] }.firstOrNull { it.waitFreezesMs > 0L }
                if (freezeNode != null) {
                    val remainingBeforeFreeze = remainingDurationMsOrNull()
                    if (remainingBeforeFreeze == 0L && checkMaxDurationExceeded()) {
                        return
                    }
                    val baseTimeoutMs = maxOf(freezeNode.timeoutMs, freezeNode.waitFreezesMs * 3L)
                    val boundedTimeoutMs = remainingBeforeFreeze?.let { minOf(baseTimeoutMs, it) } ?: baseTimeoutMs
                    val boundedPollMs = remainingBeforeFreeze?.let { minOf(150L, it.coerceAtLeast(1L)) } ?: 150L
                    onStatusUpdate("等待画面静止 (${freezeNode.waitFreezesMs}ms): ${freezeNode.name}")
                    val freezeRes = waitFreezesEngine.waitUntilFrozen(
                        freezeTimeMs = freezeNode.waitFreezesMs,
                        threshold = freezeNode.waitFreezesThreshold,
                        timeoutMs = boundedTimeoutMs,
                        pollIntervalMs = boundedPollMs,
                        sampleFrame = {
                            val sample = captureFrame()
                            try {
                                sample.toFrameFingerprint()
                            } finally {
                                sample.recycle()
                            }
                        },
                        clock = clockMs,
                        delayFn = delayFn
                    )
                    if (freezeRes is WaitFreezesResult.TimedOut) {
                        onStatusUpdate("wait_freezes 超时 (${freezeRes.elapsedMs}ms)，继续识别校验")
                    }
                    if (checkMaxDurationExceeded()) {
                        return
                    }
                }
                pendingWaitFreezesCheck = false
            }

            val frame = captureFrame()
            var handedOffToFailure = false
            var latestA11y: A11ySnapshot? = null

            suspend fun getA11y(): A11ySnapshot {
                val existing = latestA11y
                if (existing != null) return existing
                val snap = a11yBackend.captureSnapshot(frame.width, frame.height)
                latestA11y = snap
                return snap
            }

            suspend fun tryAutoRecoverOrEmitFailure(failedNodeId: String, reason: String): Boolean {
                val snap = latestA11y ?: getA11y()
                if (pipeline.runPolicy.onErrorPolicy == OnErrorPolicy.AUTO_VISION_RECOVER &&
                    onAutoVisionRecover != null &&
                    consecutiveAutoVisionRecovers < maxAutoVisionRecovers
                ) {
                    val attemptNo = consecutiveAutoVisionRecovers + 1
                    onStatusUpdate("异常触发 AI 自动视觉恢复（$attemptNo/$maxAutoVisionRecovers）：$reason")
                    val recovered = onAutoVisionRecover.invoke(
                        PipelineExecutionFailure(
                            pipeline = pipeline,
                            failedNodeId = failedNodeId,
                            reason = reason,
                            frame = frame,
                            a11ySnapshot = snap,
                            timestampMs = clockMs()
                        )
                    )
                    if (recovered) {
                        consecutiveAutoVisionRecovers++
                        lastMatchAtMs = clockMs()
                        consecutiveJumpBacks = 0
                        consecutiveFpMismatches = 0
                        pendingWaitFreezesCheck = true
                        return true
                    }
                }
                handedOffToFailure = true
                emitFailure(
                    pipeline = pipeline,
                    failedNodeId = failedNodeId,
                    reason = reason,
                    frame = frame,
                    a11y = snap
                )
                return false
            }

            try {
                // 1. Check [JumpBack] interrupt nodes first (node-level + pipeline-global)
                val jumpBackIds = buildList {
                    parentNode?.jumpBack?.forEach { add(it) }
                    candidateIds.forEach { cid -> nodeMap[cid]?.jumpBack?.forEach { add(it) } }
                    pipeline.globalJumpBackNodeIds.forEach { add(it) }
                }.distinct().filter { it !in candidateIds }

                var matchedJumpBack: Pair<PipelineNode, GroundingBox?>? = null
                for (jbId in jumpBackIds) {
                    val jbNode = nodeMap[jbId] ?: continue
                    val res = evaluateNode(
                        node = jbNode,
                        legacyNode = legacyMap[jbId],
                        frame = frame,
                        a11yProvider = ::getA11y
                    )
                    if (res is NodeEvalResult.Matched) {
                        matchedJumpBack = res.node to res.targetBox
                        break
                    }
                }

                if (matchedJumpBack != null) {
                    val (jbNode, jbBox) = matchedJumpBack
                    consecutiveJumpBacks++
                    if (consecutiveJumpBacks > maxJumpBacksPerNode) {
                        val reason = "节点 [$lastAnchorNodeId] 连续触发 JumpBack 超过上限 ($maxJumpBacksPerNode)，疑似死循环"
                        val recovered = tryHandleOnError(
                            failingNode = parentNode ?: nodeMap[lastAnchorNodeId],
                            nodeMap = nodeMap,
                            legacyMap = legacyMap,
                            frame = frame,
                            a11yProvider = ::getA11y,
                            delayBounded = ::delayBoundedByMaxDuration
                        )
                        if (checkMaxDurationExceeded()) {
                            return
                        }
                        if (!recovered) {
                            if (tryAutoRecoverOrEmitFailure(lastAnchorNodeId, reason)) {
                                if (!delayStepOrStop(sampleInterStepDelayMs())) return
                                continue
                            }
                            return
                        }
                        lastMatchAtMs = clockMs()
                        consecutiveJumpBacks = 0
                        pendingWaitFreezesCheck = true
                        continue
                    }

                    onStatusUpdate("触发 [JumpBack] 中断处理: ${jbNode.name}")
                    val ok = executeNodeAction(jbNode, jbBox, ::delayBoundedByMaxDuration)
                    if (checkMaxDurationExceeded()) {
                        return
                    }
                    if (!ok) {
                        val reason = "JumpBack 节点动作执行失败: ${jbNode.name}"
                        if (tryAutoRecoverOrEmitFailure(jbNode.id, reason)) {
                            if (!delayStepOrStop(sampleInterStepDelayMs())) return
                            continue
                        }
                        return
                    }
                    // Return to parent node & re-evaluate (allow re-matching parent if ad blocked it)
                    lastMatchAtMs = clockMs()
                    consecutiveFpMismatches = 0
                    val parent = parentNode
                    if (parent != null) {
                        candidateIds = (parent.next + parent.id).distinct()
                    }
                    pendingWaitFreezesCheck = true
                    if (!delayStepOrStop(sampleInterStepDelayMs())) return
                    continue
                }

                // 2. Evaluate active candidate nodes
                var matched: NodeEvalResult.Matched? = null
                var fpMismatchReason: String? = null
                var ocrMissingReason: String? = null

                for (cid in candidateIds) {
                    val node = nodeMap[cid] ?: continue
                    when (val eval = evaluateNode(node, legacyMap[cid], frame, ::getA11y)) {
                        is NodeEvalResult.Matched -> {
                            matched = eval
                            break
                        }
                        is NodeEvalResult.FingerprintMismatch -> {
                            fpMismatchReason = eval.reason
                        }
                        is NodeEvalResult.OcrUnavailable -> {
                            ocrMissingReason = eval.reason
                        }
                        NodeEvalResult.NoMatch -> Unit
                    }
                }

                if (matched != null) {
                    val targetNode = matched.node
                    lastMatchAtMs = clockMs()
                    consecutiveJumpBacks = 0
                    consecutiveFpMismatches = 0
                    lastAnchorNodeId = targetNode.id

                    onStatusUpdate("命中节点: ${targetNode.name}")
                    val actionOk = executeNodeAction(targetNode, matched.targetBox, ::delayBoundedByMaxDuration)
                    if (checkMaxDurationExceeded()) {
                        return
                    }
                    if (!actionOk) {
                        val recovered = tryHandleOnError(
                            failingNode = targetNode,
                            nodeMap = nodeMap,
                            legacyMap = legacyMap,
                            frame = frame,
                            a11yProvider = ::getA11y,
                            delayBounded = ::delayBoundedByMaxDuration
                        )
                        if (checkMaxDurationExceeded()) {
                            return
                        }
                        if (!recovered) {
                            val reason = "节点 [${targetNode.name}] 动作执行失败"
                            if (tryAutoRecoverOrEmitFailure(targetNode.id, reason)) {
                                if (!delayStepOrStop(sampleInterStepDelayMs())) return
                                continue
                            }
                            return
                        }
                        lastMatchAtMs = clockMs()
                        pendingWaitFreezesCheck = true
                        if (!delayStepOrStop(sampleInterStepDelayMs())) return
                        continue
                    }

                    consecutiveAutoVisionRecovers = 0
                    val nextIds = targetNode.next
                    val finishedRound = (pipeline.entryNodeId in nextIds) || (maxLoops > 0 && nextIds.isEmpty())
                    if (finishedRound) {
                        completedLoops++
                        if (maxLoops > 0) {
                            onLoopProgress(completedLoops, maxLoops)
                            if (completedLoops >= maxLoops) {
                                onShowBoxes(emptyList())
                                onStatusUpdate("已完成设定循环（$completedLoops/$maxLoops 轮），自动停机")
                                onCompleted(pipeline)
                                return
                            }
                        }
                    }

                    if (nextIds.isEmpty() && maxLoops > 0) {
                        parentNode = null
                        candidateIds = listOf(pipeline.entryNodeId)
                    } else {
                        parentNode = targetNode
                        candidateIds = nextIds
                    }
                    pendingWaitFreezesCheck = true
                    if (!delayStepOrStop(sampleInterStepDelayMs())) return
                    continue
                }

                // 3. Handle immediate OCR unavailability
                if (ocrMissingReason != null) {
                    val anchorNode = nodeMap[candidateIds.firstOrNull() ?: lastAnchorNodeId]
                    val recovered = tryHandleOnError(
                        failingNode = anchorNode,
                        nodeMap = nodeMap,
                        legacyMap = legacyMap,
                        frame = frame,
                        a11yProvider = ::getA11y,
                        delayBounded = ::delayBoundedByMaxDuration
                    )
                    if (checkMaxDurationExceeded()) {
                        return
                    }
                    if (!recovered) {
                        if (tryAutoRecoverOrEmitFailure(anchorNode?.id ?: lastAnchorNodeId, ocrMissingReason)) {
                            if (!delayStepOrStop(sampleInterStepDelayMs())) return
                            continue
                        }
                        return
                    }
                    lastMatchAtMs = clockMs()
                    pendingWaitFreezesCheck = true
                    if (!delayStepOrStop(sampleInterStepDelayMs())) return
                    continue
                }

                // 4. Handle StructuralFingerprint mismatch (after transition tolerance)
                if (fpMismatchReason != null) {
                    consecutiveFpMismatches++
                    if (consecutiveFpMismatches >= maxConsecutiveFingerprintMismatches) {
                        val anchorNode = nodeMap[candidateIds.firstOrNull() ?: lastAnchorNodeId]
                        val recovered = tryHandleOnError(
                            failingNode = anchorNode,
                            nodeMap = nodeMap,
                            legacyMap = legacyMap,
                            frame = frame,
                            a11yProvider = ::getA11y,
                            delayBounded = ::delayBoundedByMaxDuration
                        )
                        if (checkMaxDurationExceeded()) {
                            return
                        }
                        if (!recovered) {
                            if (tryAutoRecoverOrEmitFailure(anchorNode?.id ?: lastAnchorNodeId, fpMismatchReason)) {
                                if (!delayStepOrStop(sampleInterStepDelayMs())) return
                                continue
                            }
                            return
                        }
                        lastMatchAtMs = clockMs()
                        consecutiveFpMismatches = 0
                        pendingWaitFreezesCheck = true
                        if (!delayStepOrStop(sampleInterStepDelayMs())) return
                        continue
                    }
                } else {
                    consecutiveFpMismatches = 0
                }

                // 5. Check max duration & node/pipeline recognition timeout
                if (checkMaxDurationExceeded()) {
                    return
                }
                val activeTimeoutMs = candidateIds.mapNotNull { nodeMap[it]?.timeoutMs }
                    .maxOrNull()?.takeIf { it > 0L } ?: pipeline.timeoutMs
                val elapsed = clockMs() - lastMatchAtMs
                if (elapsed >= activeTimeoutMs) {
                    val anchorNode = nodeMap[candidateIds.firstOrNull() ?: lastAnchorNodeId]
                    val recovered = tryHandleOnError(
                        failingNode = anchorNode,
                        nodeMap = nodeMap,
                        legacyMap = legacyMap,
                        frame = frame,
                        a11yProvider = ::getA11y,
                        delayBounded = ::delayBoundedByMaxDuration
                    )
                    if (checkMaxDurationExceeded()) {
                        return
                    }
                    if (!recovered) {
                        val reason = "Fast Path 节点识别超时 (${elapsed}ms >= ${activeTimeoutMs}ms)"
                        if (tryAutoRecoverOrEmitFailure(anchorNode?.id ?: lastAnchorNodeId, reason)) {
                            if (!delayStepOrStop(sampleInterStepDelayMs())) return
                            continue
                        }
                        return
                    }
                    lastMatchAtMs = clockMs()
                    pendingWaitFreezesCheck = true
                    if (!delayStepOrStop(sampleInterStepDelayMs())) return
                    continue
                }

                if (!delayStepOrStop(pollIntervalMs)) return
            } finally {
                if (!handedOffToFailure) {
                    frame.recycle()
                }
            }
        }
    }

    private suspend fun evaluateNode(
        node: PipelineNode,
        legacyNode: StateNode?,
        frame: PipelineFrame,
        a11yProvider: suspend () -> A11ySnapshot
    ): NodeEvalResult {
        val roi = node.roiBox()
        val primaryResult: NodeEvalResult = when (node.matcherType) {
            MatcherType.TEMPLATE -> {
                val path = node.templatePath
                if (path.isNullOrBlank()) {
                    NodeEvalResult.Matched(node, node.actionGroundingBoxOrNull() ?: roi)
                } else {
                    val cand = visionBackend.matchTemplate(
                        frame = frame,
                        templatePath = path,
                        roi = roi,
                        threshold = node.threshold,
                        greenMask = node.greenMask
                    )
                    if (cand != null) {
                        NodeEvalResult.Matched(node, cand.normalizedBox)
                    } else {
                        NodeEvalResult.NoMatch
                    }
                }
            }
            MatcherType.FEATURE -> {
                val path = node.templatePath
                if (path.isNullOrBlank()) {
                    NodeEvalResult.NoMatch
                } else {
                    val cand = visionBackend.matchFeature(
                        frame = frame,
                        templatePath = path,
                        roi = roi,
                        detector = node.featureDetector,
                        ratio = node.featureRatio,
                        minMatches = node.minFeatureMatches,
                        greenMask = node.greenMask
                    )
                    if (cand != null) {
                        NodeEvalResult.Matched(node, cand.normalizedBox)
                    } else {
                        NodeEvalResult.NoMatch
                    }
                }
            }
            MatcherType.COLOR -> {
                if (node.colorRanges.isNotEmpty()) {
                    val cand = visionBackend.matchColor(
                        frame = frame,
                        roi = roi,
                        colorSpace = node.colorSpace,
                        ranges = node.colorRanges,
                        connected = node.colorConnected,
                        minCount = node.minColorCount
                    )
                    if (cand != null) {
                        NodeEvalResult.Matched(node, cand.normalizedBox)
                    } else {
                        NodeEvalResult.NoMatch
                    }
                } else {
                    val legacyMulti = legacyNode?.matchConditions
                        ?.filterIsInstance<MatchCondition.MultiColorMatch>()
                        .orEmpty()
                    if (legacyMulti.isNotEmpty() &&
                        legacyMulti.all { visionBackend.matchMultiColor(frame, it.roi, it.points) }
                    ) {
                        NodeEvalResult.Matched(node, node.actionGroundingBoxOrNull() ?: roi)
                    } else {
                        NodeEvalResult.NoMatch
                    }
                }
            }
            MatcherType.ACCESSIBILITY_NODE -> {
                val snap = a11yProvider()
                if (snap.degraded || snap.perceptionMode != PerceptionMode.HYBRID_A11Y_AND_VISION) {
                    NodeEvalResult.FingerprintMismatch(
                        "无障碍控件树不可用或已降级: ${snap.degradedReason ?: snap.perceptionMode}"
                    )
                } else {
                    val fp = node.fingerprint
                    if (fp != null) {
                        val currentFp = StructuralFingerprint.fromA11ySnapshot(snap, fp.minJaccard)
                        val jaccard = fp.computeJaccard(currentFp)
                        if (!fp.matches(currentFp)) {
                            NodeEvalResult.FingerprintMismatch(
                                "常规 App StructuralFingerprint 失配 (expect=${fp.packageName}, actual=${snap.packageName}, jaccard=${"%.3f".format(jaccard)} < ${fp.minJaccard})"
                            )
                        } else {
                            matchA11yElement(node, snap)
                        }
                    } else {
                        matchA11yElement(node, snap)
                    }
                }
            }
            MatcherType.OCR_REGEX -> {
                if (!ocrBackend.isInstalled()) {
                    NodeEvalResult.OcrUnavailable(
                        "未安装本地 PaddleOCR 模型，无法执行 OCR_REGEX 节点 [${node.name}]，转交 Slow Path 视觉模型"
                    )
                } else {
                    val regexStr = node.ocrRegex.orEmpty()
                    val text = ocrBackend.recognizeRoiText(
                        frame = frame,
                        roi = roi,
                        onlyRec = node.ocrOnlyRec,
                        colorFilter = node.ocrColorFilter
                    )
                    if (regexStr.isNotBlank() && Regex(regexStr).containsMatchIn(text)) {
                        NodeEvalResult.Matched(node, node.actionGroundingBoxOrNull() ?: roi)
                    } else {
                        NodeEvalResult.NoMatch
                    }
                }
            }
        }

        if (primaryResult !is NodeEvalResult.Matched) {
            return primaryResult
        }

        // Verify any auxiliary legacy conditions (e.g., extra MultiColor or OCR_REGEX on Template node)
        if (legacyNode != null && legacyNode.matchConditions.size > 1) {
            for (extra in legacyNode.matchConditions.drop(1)) {
                when (extra) {
                    is MatchCondition.MultiColorMatch -> {
                        if (!visionBackend.matchMultiColor(frame, extra.roi, extra.points)) {
                            return NodeEvalResult.NoMatch
                        }
                    }
                    is MatchCondition.OcrTextMatch -> {
                        if (!ocrBackend.isInstalled()) {
                            return NodeEvalResult.OcrUnavailable(
                                "未安装本地 PaddleOCR 模型，无法校验附加 OCR 条件 [${node.name}]"
                            )
                        }
                        val text = ocrBackend.recognizeRoiText(frame, extra.roi, extra.onlyRec, extra.colorFilter)
                        if (!Regex(extra.regex).containsMatchIn(text)) {
                            return NodeEvalResult.NoMatch
                        }
                    }
                    else -> Unit
                }
            }
        }

        return primaryResult
    }

    private fun matchA11yElement(node: PipelineNode, snapshot: A11ySnapshot): NodeEvalResult {
        val selector = node.accessibilitySelector
        if (selector == null || !selector.hasAnyCriteria()) {
            return NodeEvalResult.Matched(node, node.actionGroundingBoxOrNull() ?: node.roiBox())
        }
        val element = snapshot.elements.firstOrNull { el -> elementMatchesSelector(el, selector) }
            ?: return NodeEvalResult.NoMatch
        val elBox = GroundingBox.fromList(element.bounds)
        return NodeEvalResult.Matched(node, elBox)
    }

    private fun elementMatchesSelector(el: CompactUiElement, sel: AccessibilityNodeSelector): Boolean {
        if (!sel.viewId.isNullOrBlank()) {
            val idMatch = el.viewId == sel.viewId || el.viewId.endsWith("/${sel.viewId}")
            if (!idMatch) return false
        }
        if (!sel.text.isNullOrBlank()) {
            val txtMatch = el.text.equals(sel.text, ignoreCase = true) ||
                el.text.contains(sel.text, ignoreCase = true)
            if (!txtMatch) return false
        }
        if (!sel.contentDesc.isNullOrBlank()) {
            val descMatch = el.contentDesc.equals(sel.contentDesc, ignoreCase = true) ||
                el.contentDesc.contains(sel.contentDesc, ignoreCase = true)
            if (!descMatch) return false
        }
        if (sel.clickable != null && el.clickable != sel.clickable) {
            return false
        }
        return true
    }

    private suspend fun tryHandleOnError(
        failingNode: PipelineNode?,
        nodeMap: Map<String, PipelineNode>,
        legacyMap: Map<String, StateNode>,
        frame: PipelineFrame,
        a11yProvider: suspend () -> A11ySnapshot,
        delayBounded: suspend (Long) -> Boolean
    ): Boolean {
        val onErrorIds = failingNode?.onError.orEmpty()
        if (onErrorIds.isEmpty()) return false
        for (errId in onErrorIds) {
            val errNode = nodeMap[errId] ?: continue
            val eval = evaluateNode(errNode, legacyMap[errId], frame, a11yProvider)
            if (eval is NodeEvalResult.Matched) {
                onStatusUpdate("执行 on_error 恢复分支: ${errNode.name}")
                return executeNodeAction(errNode, eval.targetBox, delayBounded)
            }
        }
        return false
    }

    private suspend fun executeNodeAction(
        node: PipelineNode,
        matchedBox: GroundingBox?,
        delayBounded: suspend (Long) -> Boolean
    ): Boolean {
        val viewport = viewportProvider()
        val isConservative = touchProfileProvider() == HumanizedTouchProfile.CONSERVATIVE
        val baseDwellRange = minOf(node.dwellMsMin, node.dwellMsMax)..maxOf(node.dwellMsMin, node.dwellMsMax)
        val dwellRange = if (isConservative) {
            (baseDwellRange.first + 25L)..(baseDwellRange.last + 40L)
        } else {
            baseDwellRange
        }
        val effectiveJitter = if (isConservative) maxOf(node.jitterPx, 9f) else node.jitterPx
        val effectiveBox = node.actionGroundingBoxOrNull() ?: matchedBox ?: node.roiBox()

        return when (node.action.trim().lowercase()) {
            "wait" -> {
                val ok = delayBounded(node.waitMs.coerceAtLeast(100L))
                onShowBoxes(emptyList())
                ok
            }
            "swipe" -> {
                val endBox = node.actionEndGroundingBoxOrNull() ?: effectiveBox
                val startPt = NormalizedPoint(
                    x = ((effectiveBox.x1 + effectiveBox.x2) / 2).coerceIn(0, 1000),
                    y = ((effectiveBox.y1 + effectiveBox.y2) / 2).coerceIn(0, 1000)
                )
                val endPt = NormalizedPoint(
                    x = ((endBox.x1 + endBox.x2) / 2).coerceIn(0, 1000),
                    y = ((endBox.y1 + endBox.y2) / 2).coerceIn(0, 1000)
                )
                onShowBoxes(listOf(effectiveBox.toNormalizedBox("${node.name} 起点"), endBox.toNormalizedBox("终点")))
                val swipeRange = if (isConservative) CONSERVATIVE_SWIPE_DURATION_RANGE else 220L..380L
                val ok = actionRunner.swipe(
                    start = startPt,
                    end = endPt,
                    viewport = viewport,
                    durationMsRange = swipeRange
                )
                val waitCompleted = if (ok && node.waitMs > 0L) delayBounded(node.waitMs) else ok
                onShowBoxes(emptyList())
                ok && waitCompleted
            }
            else -> {
                val center = NormalizedPoint(
                    x = ((effectiveBox.x1 + effectiveBox.x2) / 2).coerceIn(0, 1000),
                    y = ((effectiveBox.y1 + effectiveBox.y2) / 2).coerceIn(0, 1000)
                )
                val normalizedBox = effectiveBox.toNormalizedBox(node.name)
                onShowBoxes(listOf(normalizedBox))
                val ok = actionRunner.tap(
                    point = center,
                    viewport = viewport,
                    jitterPx = effectiveJitter,
                    dwellMsRange = dwellRange,
                    targetClampBox = normalizedBox
                )
                val waitCompleted = if (ok && node.waitMs > 0L) delayBounded(node.waitMs) else ok
                onShowBoxes(emptyList())
                ok && waitCompleted
            }
        }
    }

    private fun emitFailure(
        pipeline: PipelinePackage,
        failedNodeId: String,
        reason: String,
        frame: PipelineFrame,
        a11y: A11ySnapshot?
    ) {
        onShowBoxes(emptyList())
        onStatusUpdate("Fast Path 挂起 ($failedNodeId): $reason")
        onFailure(
            PipelineExecutionFailure(
                pipeline = pipeline,
                failedNodeId = failedNodeId,
                reason = reason,
                frame = frame,
                a11ySnapshot = a11y,
                timestampMs = clockMs()
            )
        )
    }

    private fun sampleInterStepDelayMs(): Long {
        val effectiveRange = when {
            interStepDelayRange != DEFAULT_INTER_STEP_DELAY_RANGE -> interStepDelayRange
            touchProfileProvider() == HumanizedTouchProfile.CONSERVATIVE -> CONSERVATIVE_INTER_STEP_DELAY_RANGE
            else -> interStepDelayRange
        }
        val minMs = effectiveRange.first
        val maxMs = effectiveRange.last
        if (maxMs <= minMs) return minMs
        val span = (maxMs - minMs + 1L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        return minMs + random.nextInt(span)
    }

    companion object {
        val DEFAULT_INTER_STEP_DELAY_RANGE = 180L..340L
        val CONSERVATIVE_INTER_STEP_DELAY_RANGE = 380L..680L
        val CONSERVATIVE_SWIPE_DURATION_RANGE = 320L..540L
        const val DEFAULT_POLL_INTERVAL_MS = 280L
        const val DEFAULT_MAX_JUMP_BACKS = 5
        const val DEFAULT_MAX_FINGERPRINT_MISMATCHES = 2
        const val DEFAULT_MAX_AUTO_VISION_RECOVERS = 3
    }
}
