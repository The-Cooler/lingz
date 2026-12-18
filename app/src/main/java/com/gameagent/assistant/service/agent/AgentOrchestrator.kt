package com.gameagent.assistant.service.agent

import android.graphics.Bitmap
import android.util.Base64
import com.gameagent.assistant.core.agent.CircuitBreakerDecision
import com.gameagent.assistant.core.agent.LocalActionReflector
import com.gameagent.assistant.core.agent.LoopCircuitBreaker
import com.gameagent.assistant.core.agent.WorkingNotesBuffer
import com.gameagent.assistant.core.config.AppConfig
import com.gameagent.assistant.core.config.ValidatedConfig
import com.gameagent.assistant.core.diagnostics.DiagnosticsLogCollector
import com.gameagent.assistant.core.memory.AppMemoryManager
import com.gameagent.assistant.core.memory.SensitiveAppBlacklist
import com.gameagent.assistant.core.memory.TaskMemorySession
import com.gameagent.assistant.core.utg.GameCanvasDHash
import com.gameagent.assistant.core.utg.PixelBuffer
import com.gameagent.assistant.core.utg.UtgFingerprintEngine
import com.gameagent.assistant.core.utg.UtgPageFingerprint
import com.gameagent.assistant.core.utg.UtgRenderMode
import com.gameagent.assistant.core.utg.UtgSelector
import com.gameagent.assistant.core.utg.UtgStore
import com.gameagent.assistant.core.network.GroundingBox
import com.gameagent.assistant.core.network.OpenAiCompatibleClient
import com.gameagent.assistant.core.network.SlidingVisualContext
import com.gameagent.assistant.core.network.VlmActionType
import com.gameagent.assistant.core.shortcut.L2FallbackContext
import com.gameagent.assistant.core.shortcut.RecordedTrajectoryStep
import com.gameagent.assistant.core.shortcut.ScreenStateSnapshot
import com.gameagent.assistant.core.shortcut.ShortcutActionDriver
import com.gameagent.assistant.core.shortcut.ShortcutEvolver
import com.gameagent.assistant.core.shortcut.ShortcutSelector
import com.gameagent.assistant.core.shortcut.ShortcutStore
import com.gameagent.assistant.core.shortcut.TieredExecutionEngine
import com.gameagent.assistant.core.shortcut.TieredExecutionResult
import com.gameagent.assistant.core.utg.UtgEdge
import com.gameagent.assistant.core.utg.UtgNavigator
import com.gameagent.assistant.core.vision.CanonicalFrame
import com.gameagent.assistant.core.vision.CanonicalFrameScaler
import com.gameagent.assistant.core.vision.CanonicalFrameTransform
import com.gameagent.assistant.core.vision.FrameFingerprint
import com.gameagent.assistant.core.vision.FrameUploadThrottleGate
import com.gameagent.assistant.core.vision.UploadGateDecision
import com.gameagent.assistant.core.vision.ZoomCropGrounder
import com.gameagent.assistant.core.vision.ZoomCropOutcome
import com.gameagent.assistant.core.vision.ZoomCropWindow
import com.gameagent.assistant.service.accessibility.A11ySnapshot
import com.gameagent.assistant.service.accessibility.HumanizedGestureExecutor
import com.gameagent.assistant.service.accessibility.NormalizedBox
import com.gameagent.assistant.service.accessibility.NormalizedPoint
import com.gameagent.assistant.service.accessibility.PerceptionMode
import com.gameagent.assistant.service.accessibility.ViewportRect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicLong

internal data class SampledOrchestratorFrame(
    val width: Int,
    val height: Int,
    val transform: CanonicalFrameTransform,
    val fingerprint: FrameFingerprint,
    val encodeBase64Jpeg: () -> String,
    val recordAfterAction: suspend (
        source: String,
        userIntent: String,
        actionType: String,
        targetBox: GroundingBox?,
        point: NormalizedPoint?
    ) -> Unit = { _, _, _, _, _ -> },
    val recordStepWithContext: (suspend (
        source: String,
        userIntent: String,
        actionType: String,
        targetBox: GroundingBox?,
        point: NormalizedPoint?,
        a11ySnapshot: A11ySnapshot?,
        isHumanCorrection: Boolean,
        endBox: GroundingBox?
    ) -> Unit)? = null,
    val pixelBuffer: PixelBuffer? = null,
    val sampleAfterPixelBuffer: (suspend () -> PixelBuffer?)? = null,
    val encodeRawZoomCropJpeg: ((ZoomCropWindow) -> String)? = null,
    val recycleAll: () -> Unit = {}
)

/**
 * Coordinates the Slow Path VLM/Grounding loop, hybrid perception (720p canonical scaling,
 * freeze upload throttling, guarded multi-window A11y tree), single-image sliding context,
 * full-duplex Barge-in interruption, manual annotation fallback, and Take_over human-in-the-loop.
 */
class AgentOrchestrator internal constructor(
    private val scope: CoroutineScope,
    private val openAiClient: OpenAiCompatibleClient,
    private val demonstrationRecorder: DemonstrationRecorder,
    private val viewportProvider: () -> ViewportRect,
    private val gestureExecutorProvider: () -> HumanizedGestureExecutor?,
    private val configProvider: () -> ValidatedConfig,
    private val onStatusUpdate: (String) -> Unit,
    private val onShowBoxes: (List<NormalizedBox>) -> Unit,
    private val onNeedHumanAnnotation: (String) -> Unit,
    private val onNeedTakeOver: (String) -> Unit,
    private val onCancelHumanAnnotation: () -> Unit = {},
    private val onCancelTakeOver: () -> Unit = {},
    private val onError: (Throwable) -> Unit,
    private val captureA11ySnapshot: (suspend (Int, Int) -> A11ySnapshot)? = null,
    private val frameUploadThrottleGate: FrameUploadThrottleGate = FrameUploadThrottleGate(),
    private val slidingVisualContext: SlidingVisualContext = SlidingVisualContext(),
    private val frameSampler: suspend () -> SampledOrchestratorFrame,
    private val postActionDelayMs: Long = DEFAULT_POST_ACTION_DELAY_MS,
    private val manualAnnotationTap: (suspend (NormalizedPoint, String, Bitmap) -> Unit)? = null,
    private val appMemoryManager: AppMemoryManager? = null,
    private val foregroundPackageProvider: (() -> Pair<String, String>)? = null,
    private val utgStore: UtgStore? = null,
    private val shortcutStore: ShortcutStore? = null,
    private val shortcutEvolver: ShortcutEvolver? = null,
    private val tieredExecutionEngine: TieredExecutionEngine? = null,
    private val onAssistantReply: (String) -> Unit = {},
    private val onShowAnnotationHighlight: (NormalizedBox, String) -> Unit = { _, _ -> },
    private val onClearAnnotationHighlight: () -> Unit = {},
    private val onStepFeedback: (String) -> Unit = {}
) {
    constructor(
        scope: CoroutineScope,
        openAiClient: OpenAiCompatibleClient,
        demonstrationRecorder: DemonstrationRecorder,
        captureFrame: suspend () -> Bitmap,
        viewportProvider: () -> ViewportRect,
        gestureExecutorProvider: () -> HumanizedGestureExecutor?,
        configProvider: () -> ValidatedConfig,
        onStatusUpdate: (String) -> Unit,
        onShowBoxes: (List<NormalizedBox>) -> Unit,
        onNeedHumanAnnotation: (String) -> Unit,
        onError: (Throwable) -> Unit,
        captureA11ySnapshot: (suspend (Int, Int) -> A11ySnapshot)? = null,
        frameUploadThrottleGate: FrameUploadThrottleGate = FrameUploadThrottleGate(),
        onNeedTakeOver: (String) -> Unit = {},
        onCancelHumanAnnotation: () -> Unit = {},
        onCancelTakeOver: () -> Unit = {},
        appMemoryManager: AppMemoryManager? = null,
        foregroundPackageProvider: (() -> Pair<String, String>)? = null,
        utgStore: UtgStore? = null,
        shortcutStore: ShortcutStore? = null,
        shortcutEvolver: ShortcutEvolver? = null,
        tieredExecutionEngine: TieredExecutionEngine? = null,
        onAssistantReply: (String) -> Unit = {},
        onShowAnnotationHighlight: (NormalizedBox, String) -> Unit = { _, _ -> },
        onClearAnnotationHighlight: () -> Unit = {},
        onStepFeedback: (String) -> Unit = {}
    ) : this(
        scope = scope,
        openAiClient = openAiClient,
        demonstrationRecorder = demonstrationRecorder,
        viewportProvider = viewportProvider,
        gestureExecutorProvider = gestureExecutorProvider,
        configProvider = configProvider,
        onStatusUpdate = onStatusUpdate,
        onShowBoxes = onShowBoxes,
        onNeedHumanAnnotation = onNeedHumanAnnotation,
        onNeedTakeOver = onNeedTakeOver,
        onCancelHumanAnnotation = onCancelHumanAnnotation,
        onCancelTakeOver = onCancelTakeOver,
        onError = onError,
        captureA11ySnapshot = captureA11ySnapshot,
        frameUploadThrottleGate = frameUploadThrottleGate,
        slidingVisualContext = SlidingVisualContext(),
        frameSampler = {
            sampleBitmapFrame(
                captureFrame = captureFrame,
                demonstrationRecorder = demonstrationRecorder
            )
        },
        appMemoryManager = appMemoryManager,
        foregroundPackageProvider = foregroundPackageProvider,
        utgStore = utgStore,
        shortcutStore = shortcutStore,
        shortcutEvolver = shortcutEvolver,
        tieredExecutionEngine = tieredExecutionEngine,
        onAssistantReply = onAssistantReply,
        onShowAnnotationHighlight = onShowAnnotationHighlight,
        onClearAnnotationHighlight = onClearAnnotationHighlight,
        onStepFeedback = onStepFeedback
    )

    private val effectiveTieredEngine: TieredExecutionEngine? = tieredExecutionEngine
        ?: if (shortcutStore != null && utgStore != null) {
            TieredExecutionEngine(
                shortcutStore = shortcutStore,
                utgStore = utgStore,
                utgNavigator = UtgNavigator(utgStore),
                appMemoryStore = appMemoryManager?.store
            )
        } else {
            null
        }

    private var activeLoopJob: Job? = null
    private val turnCounter = AtomicLong(0L)
    private val workingNotesBuffer = WorkingNotesBuffer()

    private data class PendingReflectionBaseline(
        val actionType: VlmActionType,
        val actionDescription: String,
        val beforePackage: String,
        val beforeActivity: String,
        val beforeUtgFp: UtgPageFingerprint?,
        val beforeFrameFingerprint: FrameFingerprint,
        val beforePatchDhash: String?,
        val tapCenterPoint: NormalizedPoint?,
        val renderMode: UtgRenderMode
    )

    @Volatile
    private var pendingManualPinDeferred: CompletableDeferred<NormalizedPoint>? = null

    @Volatile
    private var pendingTakeOverDeferred: CompletableDeferred<Unit>? = null

    @Volatile
    private var hasActiveAnnotationHighlight: Boolean = false

    @Volatile
    private var activeAnnotationPackage: String = ""

    var isRecordingDemonstration: Boolean = false
        private set

    val isWaitingForManualPin: Boolean
        get() = pendingManualPinDeferred?.isActive == true

    val isWaitingForTakeOver: Boolean
        get() = pendingTakeOverDeferred?.isActive == true

    val isRunning: Boolean
        get() = activeLoopJob?.isActive == true

    fun setDemonstrationRecording(enabled: Boolean) {
        isRecordingDemonstration = enabled
        if (enabled) {
            demonstrationRecorder.startNewSession()
            onStatusUpdate("示教录制已开启")
        } else {
            demonstrationRecorder.stopSession()
            onStatusUpdate("示教录制已停止")
        }
    }

    /**
     * Unified Barge-in entry point: immediately clears pending gestures,
     * cancels in-flight OkHttp Calls, releases any suspended human-in-the-loop waits,
     * and cancels the active VLM loop coroutine while preserving continuous text dialogue history.
     */
    fun onBargeIn() {
        interruptActiveTurnInternal()
        onStatusUpdate("语音打断，正在聆听新指令...")
    }

    fun onBargeInSpeechStart() {
        onBargeIn()
    }

    /**
     * Clears the multi-turn Skydive conversation text history and any active screen annotation
     * (used for explicit "New Conversation" or service shutdown).
     */
    fun clearConversation() {
        interruptActiveTurnInternal()
        slidingVisualContext.clear()
        frameUploadThrottleGate.invalidate()
        onStatusUpdate("已新建对话")
    }

    /**
     * Clears any persistent screen annotation highlight when the foreground package switches
     * or the user explicitly dismisses the highlight.
     */
    fun onForegroundPackageChanged(newPackageName: String) {
        val cleanPkg = newPackageName.trim()
        if (!hasActiveAnnotationHighlight) return
        if (cleanPkg.isNotBlank() && (activeAnnotationPackage.isBlank() || activeAnnotationPackage != cleanPkg)) {
            clearActiveAnnotationHighlight()
        }
    }

    fun clearAnnotationHighlightState() {
        clearActiveAnnotationHighlight()
    }

    private fun clearActiveAnnotationHighlight() {
        if (hasActiveAnnotationHighlight || activeAnnotationPackage.isNotEmpty()) {
            hasActiveAnnotationHighlight = false
            activeAnnotationPackage = ""
            onClearAnnotationHighlight()
        }
    }

    private fun interruptActiveTurnInternal() {
        openAiClient.cancelInFlight()
        gestureExecutorProvider()?.cancelPendingGestures()
        releaseHumanWaitsOnCancel()
        activeLoopJob?.cancel()
        activeLoopJob = null
        workingNotesBuffer.clear()
        onCancelHumanAnnotation()
        onCancelTakeOver()
        onShowBoxes(emptyList())
        clearActiveAnnotationHighlight()
    }

    /**
     * Highest-priority hardware Kill Switch abort: immediately cancels in-flight HTTP calls,
     * clears pending gestures, releases pending manual waits, and terminates any active VLM loop.
     */
    fun emergencyStop(reason: String) {
        interruptActiveTurnInternal()
        onStatusUpdate(reason)
    }

    fun submitManualPinPoint(point: NormalizedPoint): Boolean {
        val deferred = pendingManualPinDeferred ?: return false
        return deferred.complete(point)
    }

    fun resumeAfterTakeOver(): Boolean {
        val deferred = pendingTakeOverDeferred ?: return false
        return deferred.complete(Unit)
    }

    private fun releaseHumanWaitsOnCancel() {
        pendingManualPinDeferred?.cancel()
        pendingManualPinDeferred = null
        pendingTakeOverDeferred?.cancel()
        pendingTakeOverDeferred = null
    }

    fun submitIntent(intentText: String) {
        val cleanIntent = intentText.trim()
        if (cleanIntent.isEmpty()) return

        interruptActiveTurnInternal()
        activeLoopJob = scope.launch {
            try {
                runVlmLoop(cleanIntent)
            } catch (_: CancellationException) {
                // Interrupted by Barge-in or user stop; expected.
            } catch (t: Throwable) {
                onError(t)
            }
        }
    }

    suspend fun handleManualAnnotationFallback(
        point: NormalizedPoint,
        intentText: String,
        beforeBitmap: Bitmap
    ) {
        val overrideHandler = manualAnnotationTap
        if (overrideHandler != null) {
            overrideHandler(point, intentText, beforeBitmap)
            return
        }
        try {
            val executor = gestureExecutorProvider()
                ?: throw IllegalStateException("无障碍服务未连接，无法执行手动标点穿透点击。")
            val viewport = viewportProvider()

            val box = GroundingBox(
                x1 = (point.x - 35).coerceIn(0, 1000),
                y1 = (point.y - 35).coerceIn(0, 1000),
                x2 = (point.x + 35).coerceIn(0, 1000),
                y2 = (point.y + 35).coerceIn(0, 1000)
            )
            onShowBoxes(listOf(box.toNormalizedBox(label = "人工标点")))
            executor.tap(point, viewport)
            delay(postActionDelayMs.coerceAtLeast(0L))
            val sampled = frameSampler()
            val snap = captureA11ySnapshot?.invoke(sampled.width, sampled.height)
            try {
                val withCtx = sampled.recordStepWithContext
                if (withCtx != null) {
                    withCtx("HUMAN_ANNOTATION", intentText.ifBlank { "人工标点兜底" }, "click", box, point, snap, true, null)
                } else {
                    sampled.recordAfterAction("HUMAN_ANNOTATION", intentText.ifBlank { "人工标点兜底" }, "click", box, point)
                }
            } finally {
                sampled.recycleAll()
            }
            onShowBoxes(emptyList())
            onStatusUpdate("已记录人工标点并穿透补点")
        } finally {
            if (!beforeBitmap.isRecycled) beforeBitmap.recycle()
        }
    }

    private suspend fun runVlmLoop(intentText: String) {
        val config = configProvider()
        val executor = gestureExecutorProvider()
            ?: throw IllegalStateException("无障碍服务未开启，无法执行 AI 触控动作。")
        val turnId = turnCounter.incrementAndGet()
        var consecutiveStaticSkips = 0
        var forceRefreshNextFrame = false
        val sessionsByPackage = linkedMapOf<String, TaskMemorySession>()
        val trajectoryByPackage = linkedMapOf<String, MutableList<RecordedTrajectoryStep>>()
        var currentActiveSession: TaskMemorySession? = null
        var currentStepIsSensitive = false
        var pendingL2Context: L2FallbackContext? = null
        var readPlaybookCalls = 0
        var lastRenderMode: String? = null
        var lastForegroundPackage = ""
        var lastForegroundActivity = ""
        var finishedCleanly = false

        val localReflector = LocalActionReflector(
            blacklistProvider = { configProvider().sensitiveAppBlacklist }
        )
        val circuitBreaker = LoopCircuitBreaker(
            maxSteps = config.maxStepsPerTask.coerceAtLeast(1)
        )
        workingNotesBuffer.clear()
        var pendingReflection: PendingReflectionBaseline? = null
        var step = 1

        try {
            while (true) {
                val stepBudgetDecision = circuitBreaker.checkStepBudget(step)
                if (stepBudgetDecision is CircuitBreakerDecision.Tripped.MaxStepsReached) {
                    onShowBoxes(emptyList())
                    onStepFeedback(stepBudgetDecision.userMessage)
                    onStatusUpdate(stepBudgetDecision.userMessage)
                    return
                }

                onStatusUpdate("混合感知采样中 ($step): $intentText")
                val frame = frameSampler()
                try {
                    val gateDecision = frameUploadThrottleGate.evaluate(
                        fingerprint = frame.fingerprint,
                        intent = intentText,
                        turnId = turnId,
                        forceRefreshAfterAction = forceRefreshNextFrame
                    )
                    forceRefreshNextFrame = false

                    if (gateDecision is UploadGateDecision.SkipDuplicateFrame) {
                        val pending = pendingReflection
                        if (pending != null) {
                            pendingReflection = null
                            val assessment = localReflector.evaluateAfterAction(
                                actionType = pending.actionType,
                                actionDispatched = true,
                                beforePackage = pending.beforePackage,
                                afterPackage = pending.beforePackage,
                                beforeActivity = pending.beforeActivity,
                                afterActivity = pending.beforeActivity,
                                beforeFingerprint = pending.beforeUtgFp,
                                afterFingerprint = pending.beforeUtgFp,
                                beforeFrameFingerprint = pending.beforeFrameFingerprint,
                                afterFrameFingerprint = frame.fingerprint,
                                renderMode = pending.renderMode,
                                actionDescription = pending.actionDescription
                            )
                            val breakerOutcome = circuitBreaker.recordReflectionOutcome(
                                outcome = assessment.outcome,
                                reason = assessment.reason
                            )
                            if (breakerOutcome is CircuitBreakerDecision.Tripped.ConsecutiveFailuresHandover) {
                                onStatusUpdate(breakerOutcome.userMessage)
                                val resumed = awaitHumanTakeOver(
                                    reason = breakerOutcome.userMessage,
                                    intentText = intentText
                                )
                                if (!resumed) return
                                localReflector.resetFailureCountersAfterTakeOver()
                                circuitBreaker.resetAfterHumanTakeOver()
                                forceRefreshNextFrame = true
                                frameUploadThrottleGate.invalidate()
                                continue
                            }
                        }
                        consecutiveStaticSkips++
                        val simPct = (gateDecision.similarity * 100).toInt()
                        onStatusUpdate("画面静止 (相似度 ${simPct}%)，跳过重复上传以节省 Token")
                        if (consecutiveStaticSkips >= MAX_CONSECUTIVE_STATIC_SKIPS) {
                            onStatusUpdate("画面持续静止，已暂停自动请求；画面变化或新指令时恢复")
                            return
                        }
                        frame.recycleAll()
                        delay(STATIC_FRAME_BACKOFF_MS)
                        continue
                    }
                    consecutiveStaticSkips = 0

                    val a11ySnapshot = captureA11ySnapshot?.invoke(frame.width, frame.height)
                    val uiTreeSummary = if (a11ySnapshot != null &&
                        a11ySnapshot.perceptionMode == PerceptionMode.HYBRID_A11Y_AND_VISION &&
                        !a11ySnapshot.degraded
                    ) {
                        lastRenderMode = "HYBRID_A11Y"
                        a11ySnapshot.toCompactPromptSummary()
                    } else {
                        lastRenderMode = "PURE_VISION"
                        ""
                    }

                    // 每步实时检测当前前台 (packageName, activityName)，处理跨应用切换与敏感应用黑名单
                    val (stepFgPkg, stepFgAct) = resolveForegroundPackage(a11ySnapshot)
                    val stepRenderMode = UtgFingerprintEngine.resolveRenderMode(a11ySnapshot)
                    if (hasActiveAnnotationHighlight &&
                        activeAnnotationPackage.isNotBlank() &&
                        stepFgPkg.isNotBlank() &&
                        stepFgPkg != activeAnnotationPackage
                    ) {
                        clearActiveAnnotationHighlight()
                    }

                    // 零 Token 本地 A/B/C 动作反思与连续失败熔断检查
                    val pending = pendingReflection
                    if (pending != null) {
                        pendingReflection = null
                        val currUtgFp = UtgFingerprintEngine.fromSnapshotAndPixels(
                            snapshot = a11ySnapshot,
                            pixelBuffer = frame.pixelBuffer,
                            fallbackPackageName = stepFgPkg,
                            fallbackActivityName = stepFgAct
                        )
                        val currPatchDhash = if (pending.beforePatchDhash != null &&
                            pending.tapCenterPoint != null &&
                            frame.pixelBuffer != null
                        ) {
                            GameCanvasDHash.patchDhash(frame.pixelBuffer, pending.tapCenterPoint)
                        } else {
                            null
                        }
                        val assessment = localReflector.evaluateAfterAction(
                            actionType = pending.actionType,
                            actionDispatched = true,
                            beforePackage = pending.beforePackage,
                            afterPackage = stepFgPkg,
                            beforeActivity = pending.beforeActivity,
                            afterActivity = stepFgAct,
                            beforeFingerprint = pending.beforeUtgFp,
                            afterFingerprint = currUtgFp,
                            beforeFrameFingerprint = pending.beforeFrameFingerprint,
                            afterFrameFingerprint = frame.fingerprint,
                            beforePatchDhash = pending.beforePatchDhash,
                            afterPatchDhash = currPatchDhash,
                            renderMode = pending.renderMode,
                            actionDescription = pending.actionDescription
                        )
                        val breakerOutcome = circuitBreaker.recordReflectionOutcome(
                            outcome = assessment.outcome,
                            reason = assessment.reason
                        )
                        if (breakerOutcome is CircuitBreakerDecision.Tripped.ConsecutiveFailuresHandover) {
                            onStatusUpdate(breakerOutcome.userMessage)
                            val resumed = awaitHumanTakeOver(
                                reason = breakerOutcome.userMessage,
                                intentText = intentText
                            )
                            if (!resumed) return
                            localReflector.resetFailureCountersAfterTakeOver()
                            circuitBreaker.resetAfterHumanTakeOver()
                            forceRefreshNextFrame = true
                            frameUploadThrottleGate.invalidate()
                            continue
                        }
                    }

                    val memoryMgr = appMemoryManager
                    var stepMemorySession: TaskMemorySession? = null
                    currentStepIsSensitive = if (stepFgPkg.isNotBlank()) {
                        memoryMgr?.isSensitiveForeground(stepFgPkg, stepFgAct)
                            ?: SensitiveAppBlacklist.isSensitive(stepFgPkg, stepFgAct)
                    } else {
                        false
                    }
                    if (memoryMgr != null) {
                        if (stepFgPkg.isNotBlank()) {
                            if (currentStepIsSensitive) {
                                currentActiveSession?.markSensitiveZoneEntered()
                                sessionsByPackage[stepFgPkg]?.markSensitiveZoneEntered()
                                currentActiveSession = null
                                stepMemorySession = null
                                pendingL2Context = null
                            } else {
                                lastForegroundPackage = stepFgPkg
                                lastForegroundActivity = stepFgAct
                                val resolvedSession = if (currentActiveSession?.packageName == stepFgPkg) {
                                    currentActiveSession
                                } else {
                                    sessionsByPackage.getOrPut(stepFgPkg) {
                                        memoryMgr.prepareTaskSession(
                                            packageName = stepFgPkg,
                                            activityName = stepFgAct,
                                            userIntent = intentText
                                        ) ?: return@getOrPut nullSessionPlaceholder(stepFgPkg, stepFgAct, intentText)
                                    }.takeUnless { it.memoryView.packageName.isBlank() }
                                }
                                currentActiveSession = resolvedSession
                                stepMemorySession = resolvedSession
                            }
                        } else {
                            currentActiveSession = null
                            stepMemorySession = null
                        }
                    } else if (!currentStepIsSensitive && stepFgPkg.isNotBlank()) {
                        lastForegroundPackage = stepFgPkg
                        lastForegroundActivity = stepFgAct
                    } else if (currentStepIsSensitive) {
                        pendingL2Context = null
                    }

                    val baseMemoryPrompt = if (currentStepIsSensitive) {
                        ""
                    } else {
                        val sessionPrompt = stepMemorySession?.currentPromptContext().orEmpty()
                        if (sessionPrompt.isNotBlank()) {
                            sessionPrompt
                        } else if (stepFgPkg.isNotBlank() && shortcutStore != null) {
                            formatStandaloneShortcutPrompt(stepFgPkg, stepFgAct, intentText)
                        } else {
                            ""
                        }
                    }
                    val activeL2Block = if (!currentStepIsSensitive) {
                        pendingL2Context?.toPromptBlock().orEmpty()
                    } else {
                        ""
                    }
                    pendingL2Context = null
                    val workingNotesBlock = if (!currentStepIsSensitive) {
                        workingNotesBuffer.formatPromptBlock()
                    } else {
                        ""
                    }
                    val reflectionHintBlock = localReflector.consumePendingHint()
                    val combinedMemoryPrompt = listOf(
                        baseMemoryPrompt,
                        activeL2Block,
                        workingNotesBlock,
                        reflectionHintBlock
                    ).filter { it.isNotBlank() }.joinToString("\n")

                    val thinkingPrefix = if (config.visionModelEnabled) {
                        "AI 思考中 ($step · 独立视觉协同)"
                    } else {
                        "AI 思考中 ($step)"
                    }
                    onStatusUpdate("$thinkingPrefix: $intentText")
                    val jpegB64 = frame.encodeBase64Jpeg()

                    val decision = try {
                        openAiClient.decideNextAction(
                            config = config,
                            screenshotBase64Jpeg = jpegB64,
                            userIntent = intentText,
                            uiTreeSummary = uiTreeSummary,
                            slidingContext = slidingVisualContext,
                            memoryPromptContext = combinedMemoryPrompt
                        )
                    } catch (e: Throwable) {
                        frameUploadThrottleGate.invalidate()
                        throw e
                    }

                    if (!currentStepIsSensitive && !decision.appendNote.isNullOrBlank()) {
                        workingNotesBuffer.append(decision.appendNote)
                    }

                    val repeatBreaker = circuitBreaker.checkAndRecordAction(decision)
                    if (repeatBreaker is CircuitBreakerDecision.Tripped.RepeatedIdenticalAction) {
                        onShowBoxes(emptyList())
                        onStepFeedback(repeatBreaker.userMessage)
                        onStatusUpdate(repeatBreaker.userMessage)
                        return
                    }

                    val actionType = decision.actionType()
                    val optionalReply = decision.reply?.trim().orEmpty()
                    if (actionType != VlmActionType.REPLY && optionalReply.isNotEmpty()) {
                        onAssistantReply(optionalReply)
                    }
                    var refinedTapBox: GroundingBox? = null
                    var refinedTapViewportPoint: NormalizedPoint? = null
                    var effectiveConfidence = decision.confidence

                    if (actionType == VlmActionType.TAP &&
                        frame.encodeRawZoomCropJpeg != null &&
                        ZoomCropGrounder.shouldTrigger(
                            decision = decision,
                            alreadyZoomedThisStep = false,
                            previousPureVisionTapNoChange = localReflector.shouldZoomCropForPreviousTapNoChange()
                        )
                    ) {
                        onStatusUpdate("正在放大局部画面精细确认点击位置...")
                        val zoomOutcome = ZoomCropGrounder.refineTap(
                            config = config,
                            rawWidth = frame.width,
                            rawHeight = frame.height,
                            coarseDecision = decision,
                            alreadyZoomedThisStep = false,
                            previousPureVisionTapNoChange = localReflector.shouldZoomCropForPreviousTapNoChange(),
                            encodeZoomCropJpeg = frame.encodeRawZoomCropJpeg,
                            locateZoomCropTarget = { cfg, zoomedB64, desc ->
                                openAiClient.locateZoomCropTarget(cfg, zoomedB64, desc)
                            }
                        )
                        when (zoomOutcome) {
                            ZoomCropOutcome.NotTriggered -> Unit
                            is ZoomCropOutcome.Refined -> {
                                refinedTapBox = zoomOutcome.mapped.fullScreenNormalizedBox
                                refinedTapViewportPoint = zoomOutcome.mapped.toViewportNormalizedPoint(viewportProvider())
                                effectiveConfidence = zoomOutcome.localResult.confidence
                            }
                            is ZoomCropOutcome.FallbackToManualPin -> {
                                onStatusUpdate("局部放大后仍无法确认目标，请点击屏幕手动标点")
                                val resumed = awaitManualPinAndExecute(
                                    reason = zoomOutcome.reason,
                                    intentText = intentText,
                                    executor = executor,
                                    frame = frame
                                )
                                if (!resumed) return
                                if (!currentStepIsSensitive) {
                                    stepMemorySession?.recordStep(
                                        action = "manual_pin",
                                        thought = decision.thought,
                                        executionResult = "zoom_crop_fallback_manual_pin",
                                        succeeded = true,
                                        wasCorrected = true
                                    )
                                }
                                localReflector.resetFailureCountersAfterTakeOver()
                                circuitBreaker.resetAfterHumanTakeOver()
                                forceRefreshNextFrame = true
                                frameUploadThrottleGate.invalidate()
                                step++
                                continue
                            }
                        }
                    }

                    if ((actionType == VlmActionType.TAP || actionType == VlmActionType.SWIPE) &&
                        effectiveConfidence < MIN_CONFIDENCE_FOR_AUTO_ACTION
                    ) {
                        val reason = "定位置信度过低 (${effectiveConfidence})，请手动标点兜底：${decision.thought}"
                        val resumed = awaitManualPinAndExecute(
                            reason = reason,
                            intentText = intentText,
                            executor = executor,
                            frame = frame
                        )
                        if (!resumed) return
                        if (!currentStepIsSensitive) {
                            stepMemorySession?.recordStep(
                                action = "manual_pin",
                                thought = decision.thought,
                                executionResult = "low_confidence_manual_pin",
                                succeeded = true,
                                wasCorrected = true
                            )
                        }
                        localReflector.resetFailureCountersAfterTakeOver()
                        circuitBreaker.resetAfterHumanTakeOver()
                        forceRefreshNextFrame = true
                        frameUploadThrottleGate.invalidate()
                        step++
                        continue
                    }

                    when (actionType) {
                        VlmActionType.REPLY -> {
                            onShowBoxes(emptyList())
                            val replyText = decision.reply?.trim().orEmpty()
                            val highlightBox = decision.targetBoxOrNull()
                            if (highlightBox != null) {
                                val label = decision.thought.ifBlank { "目标位置" }
                                hasActiveAnnotationHighlight = true
                                activeAnnotationPackage = stepFgPkg
                                onShowAnnotationHighlight(highlightBox.toNormalizedBox(label), label)
                            } else {
                                clearActiveAnnotationHighlight()
                            }
                            if (replyText.isNotEmpty()) {
                                onAssistantReply(replyText)
                            }
                            slidingVisualContext.updateLastExecutionResult(
                                if (highlightBox != null) {
                                    "replied_with_annotation(box=${highlightBox.toList()})"
                                } else {
                                    "replied_text_only"
                                }
                            )
                            onStatusUpdate(
                                if (highlightBox != null) "已回答并标出屏幕目标" else "已回复"
                            )
                            finishedCleanly = true
                            return
                        }
                        VlmActionType.DONE -> {
                            onShowBoxes(emptyList())
                            val doneMsg = "已完成: ${decision.thought.ifBlank { intentText }}"
                            onStepFeedback(doneMsg)
                            onStatusUpdate(doneMsg)
                            finishedCleanly = true
                            if (memoryMgr != null && !currentStepIsSensitive) {
                                val targetSession = stepMemorySession ?: currentActiveSession
                                if (targetSession != null) {
                                    try {
                                        memoryMgr.finishTask(
                                            session = targetSession,
                                            succeeded = true,
                                            renderMode = lastRenderMode
                                        )
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (err: Exception) {
                                        DiagnosticsLogCollector.shared.warn(
                                            "AppMemory",
                                            "任务后记忆总结失败（不影响任务完成状态）: ${err.message}"
                                        )
                                    }
                                }
                            }
                            if (!currentStepIsSensitive && shortcutEvolver != null) {
                                val evolvePkg = stepFgPkg.ifBlank { lastForegroundPackage }
                                val evolveAct = stepFgAct.ifBlank { lastForegroundActivity }
                                val rawTrace = trajectoryByPackage[evolvePkg].orEmpty()
                                if (evolvePkg.isNotBlank() && rawTrace.isNotEmpty()) {
                                    try {
                                        shortcutEvolver.evolveFromTrajectory(
                                            packageName = evolvePkg,
                                            userIntent = intentText,
                                            rawSteps = rawTrace,
                                            activityName = evolveAct
                                        )
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (err: Exception) {
                                        DiagnosticsLogCollector.shared.warn(
                                            "ShortcutEvolver",
                                            "任务后快捷动作进化失败（不影响任务完成状态）: ${err.message}"
                                        )
                                    }
                                }
                            }
                            return
                        }
                        VlmActionType.CALL_SHORTCUT -> {
                            val requestedShortcutId = decision.shortcutId?.trim().orEmpty()
                            val engine = effectiveTieredEngine
                            val scStore = shortcutStore
                            if (currentStepIsSensitive || stepFgPkg.isBlank() || engine == null || scStore == null) {
                                slidingVisualContext.updateLastExecutionResult("call_shortcut_blocked_or_unavailable")
                                onStatusUpdate("当前界面暂不支持快捷动作，将继续为您单步处理")
                            } else {
                                val shortcut = scStore.getShortcut(stepFgPkg, requestedShortcutId, stepFgAct)
                                if (shortcut == null) {
                                    slidingVisualContext.updateLastExecutionResult("shortcut_not_found($requestedShortcutId)")
                                    onStatusUpdate("未找到对应的快捷动作，将继续为您单步处理")
                                } else {
                                    val initialState = ScreenStateSnapshot(
                                        packageName = stepFgPkg,
                                        activityName = stepFgAct,
                                        a11ySnapshot = a11ySnapshot,
                                        pixelBuffer = frame.pixelBuffer
                                    )
                                    val driver = createShortcutActionDriver(
                                        executor = executor,
                                        fallbackPackage = stepFgPkg,
                                        fallbackActivity = stepFgAct
                                    )
                                    val execResult = engine.executeShortcut(
                                        packageName = stepFgPkg,
                                        shortcut = shortcut,
                                        providedArgs = decision.resolvedShortcutArgs(),
                                        driver = driver,
                                        initialState = initialState,
                                        taskMemoryView = stepMemorySession?.memoryView,
                                        activityName = stepFgAct
                                    )
                                    when (execResult) {
                                        is TieredExecutionResult.L1Success -> {
                                            trajectoryByPackage.getOrPut(stepFgPkg) { mutableListOf() }
                                                .addAll(execResult.executedTraces)
                                            stepMemorySession?.recordStep(
                                                action = "call_shortcut",
                                                thought = decision.thought,
                                                executionResult = "shortcut=${execResult.shortcutId}(${execResult.executedSteps}steps)",
                                                succeeded = true
                                            )
                                            slidingVisualContext.updateLastExecutionResult(
                                                "call_shortcut_success(${execResult.shortcutId}, steps=${execResult.executedSteps}, node=${execResult.finalNodeId})"
                                            )
                                            val displayLabel = shortcut.name.ifBlank { "快捷动作" }
                                            val scMsg = "已通过「$displayLabel」完成 ${execResult.executedSteps} 步操作"
                                            onStepFeedback(scMsg)
                                            onStatusUpdate(scMsg)
                                        }
                                        is TieredExecutionResult.MissingArguments -> {
                                            slidingVisualContext.updateLastExecutionResult(
                                                "call_shortcut_missing_args(${execResult.shortcutId}): ${execResult.missingArgs.joinToString(",")}"
                                            )
                                            val displayLabel = shortcut.name.ifBlank { "快捷动作" }
                                            onStatusUpdate(
                                                "快捷动作「$displayLabel」缺少必要信息（${execResult.missingArgs.joinToString("、")}），将继续为您单步处理"
                                            )
                                        }
                                        is TieredExecutionResult.FallbackToL2 -> {
                                            pendingL2Context = execResult.context
                                            stepMemorySession?.recordStep(
                                                action = "call_shortcut",
                                                thought = decision.thought,
                                                executionResult = "fallback_l2:${execResult.context.failureReason}",
                                                succeeded = false
                                            )
                                            slidingVisualContext.updateLastExecutionResult(
                                                "call_shortcut_fallback_l2(${execResult.context.failureReason})"
                                            )
                                            onStatusUpdate("快捷动作未匹配当前界面，已自动改用单步智能操作")
                                        }
                                        is TieredExecutionResult.FallbackToL3 -> {
                                            slidingVisualContext.updateLastExecutionResult(
                                                "call_shortcut_fallback_l3(${execResult.reason})"
                                            )
                                            onStatusUpdate("当前界面尚未学习，改用单步识别操作")
                                        }
                                    }
                                }
                            }
                            forceRefreshNextFrame = true
                            frameUploadThrottleGate.invalidate()
                        }
                        VlmActionType.READ_PLAYBOOK -> {
                            readPlaybookCalls += 1
                            if (currentStepIsSensitive || stepMemorySession == null) {
                                slidingVisualContext.updateLastExecutionResult("read_playbook_blocked_or_unavailable")
                                onStatusUpdate("当前界面不可读取攻略，继续基于画面推理")
                            } else if (readPlaybookCalls > MAX_READ_PLAYBOOK_CALLS_PER_TURN) {
                                slidingVisualContext.updateLastExecutionResult("read_playbook_limit_reached")
                                onStatusUpdate("已达单轮翻看攻略上限，继续基于当前画面决策")
                            } else {
                                val docIds = decision.resolvedDocIds(maxCount = 2)
                                val loaded = memoryMgr?.loadPlaybooksForTask(stepMemorySession, docIds).orEmpty()
                                if (loaded.isEmpty()) {
                                    slidingVisualContext.updateLastExecutionResult(
                                        "playbook_not_found_or_invalid(${docIds.joinToString(",")})"
                                    )
                                    onStatusUpdate("未找到对应攻略文档，继续基于当前画面推理")
                                } else {
                                    val loadedTag = loaded.keys.joinToString(",")
                                    slidingVisualContext.updateLastExecutionResult("loaded_playbooks=$loadedTag")
                                    onStatusUpdate("已按需读取应用攻略: $loadedTag")
                                }
                            }
                            forceRefreshNextFrame = true
                            frameUploadThrottleGate.invalidate()
                        }
                        VlmActionType.NEED_MANUAL_PIN -> {
                            val reason = decision.thought.ifBlank { "AI 无法定位目标，请点击屏幕手动标点" }
                            val resumed = awaitManualPinAndExecute(
                                reason = reason,
                                intentText = intentText,
                                executor = executor,
                                frame = frame
                            )
                            if (!resumed) return
                            if (!currentStepIsSensitive) {
                                stepMemorySession?.recordStep(
                                    action = "manual_pin",
                                    thought = decision.thought,
                                    executionResult = "manual_pin_completed",
                                    succeeded = true,
                                    wasCorrected = true
                                )
                            }
                            localReflector.resetFailureCountersAfterTakeOver()
                            circuitBreaker.resetAfterHumanTakeOver()
                            forceRefreshNextFrame = true
                            frameUploadThrottleGate.invalidate()
                        }
                        VlmActionType.TAKE_OVER -> {
                            val reason = decision.thought.ifBlank { "遇到需要人工介入的操作（如验证码/登录/支付），请完成后点击继续" }
                            val resumed = awaitHumanTakeOver(reason = reason, intentText = intentText)
                            if (!resumed) return
                            localReflector.resetFailureCountersAfterTakeOver()
                            circuitBreaker.resetAfterHumanTakeOver()
                            forceRefreshNextFrame = true
                            frameUploadThrottleGate.invalidate()
                        }
                        VlmActionType.BACK -> {
                            onShowBoxes(emptyList())
                            onStepFeedback("返回上一页")
                            onStatusUpdate("正在返回上一页")
                            val backed = executor.back()
                            if (!backed) {
                                slidingVisualContext.updateLastExecutionResult("back_cancelled_or_failed")
                                if (!currentStepIsSensitive) {
                                    stepMemorySession?.recordStep(
                                        action = "back",
                                        thought = decision.thought,
                                        executionResult = "back_cancelled_or_failed",
                                        succeeded = false
                                    )
                                }
                                val assessment = localReflector.evaluateAfterAction(
                                    actionType = VlmActionType.BACK,
                                    actionDispatched = false,
                                    beforePackage = stepFgPkg,
                                    afterPackage = stepFgPkg,
                                    renderMode = stepRenderMode,
                                    actionDescription = "back"
                                )
                                val breakerOutcome = circuitBreaker.recordReflectionOutcome(
                                    outcome = assessment.outcome,
                                    reason = assessment.reason
                                )
                                if (breakerOutcome is CircuitBreakerDecision.Tripped.ConsecutiveFailuresHandover) {
                                    onStatusUpdate(breakerOutcome.userMessage)
                                    val resumed = awaitHumanTakeOver(
                                        reason = breakerOutcome.userMessage,
                                        intentText = intentText
                                    )
                                    if (!resumed) return
                                    localReflector.resetFailureCountersAfterTakeOver()
                                    circuitBreaker.resetAfterHumanTakeOver()
                                }
                                forceRefreshNextFrame = true
                                step++
                                continue
                            }
                            slidingVisualContext.updateLastExecutionResult("back_ok")
                            if (!currentStepIsSensitive) {
                                stepMemorySession?.recordStep(
                                    action = "back",
                                    thought = decision.thought,
                                    executionResult = "back_ok",
                                    succeeded = true
                                )
                            }
                            val beforeUtgFp = UtgFingerprintEngine.fromSnapshotAndPixels(
                                snapshot = a11ySnapshot,
                                pixelBuffer = frame.pixelBuffer,
                                fallbackPackageName = stepFgPkg,
                                fallbackActivityName = stepFgAct
                            )
                            pendingReflection = PendingReflectionBaseline(
                                actionType = VlmActionType.BACK,
                                actionDescription = "back",
                                beforePackage = stepFgPkg,
                                beforeActivity = stepFgAct,
                                beforeUtgFp = beforeUtgFp,
                                beforeFrameFingerprint = frame.fingerprint,
                                beforePatchDhash = null,
                                tapCenterPoint = null,
                                renderMode = stepRenderMode
                            )
                            forceRefreshNextFrame = true
                            delay(postActionDelayMs.coerceAtLeast(0L))
                        }
                        VlmActionType.WAIT -> {
                            onStatusUpdate("等待中: ${decision.thought}")
                            delay(decision.waitMs.coerceIn(200L, 10_000L))
                            slidingVisualContext.updateLastExecutionResult("waited_${decision.waitMs}ms")
                            if (!currentStepIsSensitive) {
                                stepMemorySession?.recordStep(
                                    action = "wait",
                                    thought = decision.thought,
                                    executionResult = "waited_${decision.waitMs}ms",
                                    succeeded = true
                                )
                            }
                            val beforeUtgFp = UtgFingerprintEngine.fromSnapshotAndPixels(
                                snapshot = a11ySnapshot,
                                pixelBuffer = frame.pixelBuffer,
                                fallbackPackageName = stepFgPkg,
                                fallbackActivityName = stepFgAct
                            )
                            pendingReflection = PendingReflectionBaseline(
                                actionType = VlmActionType.WAIT,
                                actionDescription = "wait(${decision.waitMs}ms)",
                                beforePackage = stepFgPkg,
                                beforeActivity = stepFgAct,
                                beforeUtgFp = beforeUtgFp,
                                beforeFrameFingerprint = frame.fingerprint,
                                beforePatchDhash = null,
                                tapCenterPoint = null,
                                renderMode = stepRenderMode
                            )
                            forceRefreshNextFrame = true
                        }
                        VlmActionType.TAP -> {
                            val box = refinedTapBox ?: decision.targetBoxOrNull()
                                ?: throw IllegalStateException("VLM 返回 tap 动作但缺少有效 box [x1,y1,x2,y2]")
                            val targetViewport = viewportProvider()
                            val center = refinedTapViewportPoint ?: projectBoxCenterThroughCanonical(
                                box = box,
                                transform = frame.transform,
                                targetViewport = targetViewport
                            )
                            onShowBoxes(listOf(box.toNormalizedBox(decision.thought)))
                            val tapMsg = "点击: ${decision.thought.ifBlank { "(${center.x}, ${center.y})" }}"
                            onStepFeedback(tapMsg)
                            onStatusUpdate(tapMsg)
                            val tapped = executor.tap(center, targetViewport)
                            if (!tapped) {
                                slidingVisualContext.updateLastExecutionResult("tap_cancelled_or_failed")
                                if (!currentStepIsSensitive) {
                                    stepMemorySession?.recordStep(
                                        action = "tap",
                                        thought = decision.thought,
                                        executionResult = "tap_cancelled_or_failed",
                                        succeeded = false
                                    )
                                }
                                onShowBoxes(emptyList())
                                val assessment = localReflector.evaluateAfterAction(
                                    actionType = VlmActionType.TAP,
                                    actionDispatched = false,
                                    beforePackage = stepFgPkg,
                                    afterPackage = stepFgPkg,
                                    renderMode = stepRenderMode,
                                    actionDescription = "tap(${center.x},${center.y})"
                                )
                                val breakerOutcome = circuitBreaker.recordReflectionOutcome(
                                    outcome = assessment.outcome,
                                    reason = assessment.reason
                                )
                                if (breakerOutcome is CircuitBreakerDecision.Tripped.ConsecutiveFailuresHandover) {
                                    onStatusUpdate(breakerOutcome.userMessage)
                                    val resumed = awaitHumanTakeOver(
                                        reason = breakerOutcome.userMessage,
                                        intentText = intentText
                                    )
                                    if (!resumed) return
                                    localReflector.resetFailureCountersAfterTakeOver()
                                    circuitBreaker.resetAfterHumanTakeOver()
                                }
                                forceRefreshNextFrame = true
                                step++
                                continue
                            }
                            slidingVisualContext.updateLastExecutionResult("tapped(${center.x},${center.y})")
                            if (!currentStepIsSensitive) {
                                stepMemorySession?.recordStep(
                                    action = "tap",
                                    thought = decision.thought,
                                    executionResult = "tapped(${center.x},${center.y})",
                                    succeeded = true
                                )
                            }
                            val beforeUtgFp = UtgFingerprintEngine.fromSnapshotAndPixels(
                                snapshot = a11ySnapshot,
                                pixelBuffer = frame.pixelBuffer,
                                fallbackPackageName = stepFgPkg,
                                fallbackActivityName = stepFgAct
                            )
                            val beforeTapPatchDhash = frame.pixelBuffer?.let {
                                GameCanvasDHash.patchDhash(it, center)
                            }
                            pendingReflection = PendingReflectionBaseline(
                                actionType = VlmActionType.TAP,
                                actionDescription = "tap(${center.x},${center.y})",
                                beforePackage = stepFgPkg,
                                beforeActivity = stepFgAct,
                                beforeUtgFp = beforeUtgFp,
                                beforeFrameFingerprint = frame.fingerprint,
                                beforePatchDhash = beforeTapPatchDhash,
                                tapCenterPoint = center,
                                renderMode = stepRenderMode
                            )
                            forceRefreshNextFrame = true
                            delay(postActionDelayMs.coerceAtLeast(0L))
                            val recordedNav = recordNavigationStepSafely(
                                utgStore = utgStore,
                                currentStepIsSensitive = currentStepIsSensitive,
                                foregroundPackage = stepFgPkg,
                                foregroundActivity = stepFgAct,
                                beforeA11y = a11ySnapshot,
                                frame = frame,
                                actionType = "tap",
                                box = box,
                                point = center,
                                thought = decision.thought
                            )
                            if (recordedNav != null && stepFgPkg.isNotBlank() && !currentStepIsSensitive) {
                                trajectoryByPackage.getOrPut(stepFgPkg) { mutableListOf() }.add(recordedNav)
                            }
                            if (isRecordingDemonstration) {
                                val withCtx = frame.recordStepWithContext
                                if (withCtx != null) {
                                    withCtx("VLM", intentText, "tap", box, center, a11ySnapshot, false, null)
                                } else {
                                    frame.recordAfterAction("VLM", intentText, "tap", box, center)
                                }
                            }
                            onShowBoxes(emptyList())
                        }
                        VlmActionType.SWIPE -> {
                            val startBox = decision.targetBoxOrNull()
                                ?: throw IllegalStateException("VLM 返回 swipe 动作但缺少有效 box")
                            val endBox = decision.endBoxOrNull()
                                ?: throw IllegalStateException("VLM 返回 swipe 动作但缺少有效 endBox")
                            val targetViewport = viewportProvider()
                            val startPt = projectBoxCenterThroughCanonical(
                                box = startBox,
                                transform = frame.transform,
                                targetViewport = targetViewport
                            )
                            val endPt = projectBoxCenterThroughCanonical(
                                box = endBox,
                                transform = frame.transform,
                                targetViewport = targetViewport
                            )
                            onShowBoxes(listOf(startBox.toNormalizedBox("起点"), endBox.toNormalizedBox("终点")))
                            val swipeMsg = "滑动: ${decision.thought.ifBlank { "滑动手势" }}"
                            onStepFeedback(swipeMsg)
                            onStatusUpdate(swipeMsg)
                            val swiped = executor.swipe(startPt, endPt, targetViewport)
                            if (!swiped) {
                                slidingVisualContext.updateLastExecutionResult("swipe_cancelled_or_failed")
                                if (!currentStepIsSensitive) {
                                    stepMemorySession?.recordStep(
                                        action = "swipe",
                                        thought = decision.thought,
                                        executionResult = "swipe_cancelled_or_failed",
                                        succeeded = false
                                    )
                                }
                                onShowBoxes(emptyList())
                                val assessment = localReflector.evaluateAfterAction(
                                    actionType = VlmActionType.SWIPE,
                                    actionDispatched = false,
                                    beforePackage = stepFgPkg,
                                    afterPackage = stepFgPkg,
                                    renderMode = stepRenderMode,
                                    actionDescription = "swipe(${startPt.x},${startPt.y}->${endPt.x},${endPt.y})"
                                )
                                val breakerOutcome = circuitBreaker.recordReflectionOutcome(
                                    outcome = assessment.outcome,
                                    reason = assessment.reason
                                )
                                if (breakerOutcome is CircuitBreakerDecision.Tripped.ConsecutiveFailuresHandover) {
                                    onStatusUpdate(breakerOutcome.userMessage)
                                    val resumed = awaitHumanTakeOver(
                                        reason = breakerOutcome.userMessage,
                                        intentText = intentText
                                    )
                                    if (!resumed) return
                                    localReflector.resetFailureCountersAfterTakeOver()
                                    circuitBreaker.resetAfterHumanTakeOver()
                                }
                                forceRefreshNextFrame = true
                                step++
                                continue
                            }
                            slidingVisualContext.updateLastExecutionResult("swiped(${startPt.x},${startPt.y}->${endPt.x},${endPt.y})")
                            if (!currentStepIsSensitive) {
                                stepMemorySession?.recordStep(
                                    action = "swipe",
                                    thought = decision.thought,
                                    executionResult = "swiped(${startPt.x},${startPt.y}->${endPt.x},${endPt.y})",
                                    succeeded = true
                                )
                            }
                            val beforeUtgFp = UtgFingerprintEngine.fromSnapshotAndPixels(
                                snapshot = a11ySnapshot,
                                pixelBuffer = frame.pixelBuffer,
                                fallbackPackageName = stepFgPkg,
                                fallbackActivityName = stepFgAct
                            )
                            pendingReflection = PendingReflectionBaseline(
                                actionType = VlmActionType.SWIPE,
                                actionDescription = "swipe(${startPt.x},${startPt.y}->${endPt.x},${endPt.y})",
                                beforePackage = stepFgPkg,
                                beforeActivity = stepFgAct,
                                beforeUtgFp = beforeUtgFp,
                                beforeFrameFingerprint = frame.fingerprint,
                                beforePatchDhash = null,
                                tapCenterPoint = null,
                                renderMode = stepRenderMode
                            )
                            forceRefreshNextFrame = true
                            delay(postActionDelayMs.coerceAtLeast(0L))
                            val recordedNav = recordNavigationStepSafely(
                                utgStore = utgStore,
                                currentStepIsSensitive = currentStepIsSensitive,
                                foregroundPackage = stepFgPkg,
                                foregroundActivity = stepFgAct,
                                beforeA11y = a11ySnapshot,
                                frame = frame,
                                actionType = "swipe",
                                box = startBox,
                                point = startPt,
                                endPoint = endPt,
                                thought = decision.thought
                            )
                            if (recordedNav != null && stepFgPkg.isNotBlank() && !currentStepIsSensitive) {
                                trajectoryByPackage.getOrPut(stepFgPkg) { mutableListOf() }.add(recordedNav)
                            }
                            if (isRecordingDemonstration) {
                                val withCtx = frame.recordStepWithContext
                                if (withCtx != null) {
                                    withCtx("VLM", intentText, "swipe", startBox, startPt, a11ySnapshot, false, endBox)
                                } else {
                                    frame.recordAfterAction("VLM", intentText, "swipe", startBox, startPt)
                                }
                            }
                            onShowBoxes(emptyList())
                        }
                    }
                    step++
                } finally {
                    frame.recycleAll()
                }
            }
        } catch (e: CancellationException) {
            finishedCleanly = true
            throw e
        } finally {
            workingNotesBuffer.clear()
            val memoryMgr = appMemoryManager
            if (!finishedCleanly && memoryMgr != null) {
                sessionsByPackage.values
                    .filter { it.memoryView.packageName.isNotBlank() && it.loadedDocIds.isNotEmpty() }
                    .forEach { session ->
                        runCatching {
                            memoryMgr.finishTask(
                                session = session,
                                succeeded = false,
                                renderMode = lastRenderMode
                            )
                        }.onFailure { err ->
                            DiagnosticsLogCollector.shared.warn("AppMemory", "结束记录失败反馈异常: ${err.message}")
                        }
                    }
            }
        }
    }

    private suspend fun recordNavigationStepSafely(
        utgStore: UtgStore?,
        currentStepIsSensitive: Boolean,
        foregroundPackage: String,
        foregroundActivity: String,
        beforeA11y: A11ySnapshot?,
        frame: SampledOrchestratorFrame,
        actionType: String,
        box: GroundingBox,
        point: NormalizedPoint,
        endPoint: NormalizedPoint? = null,
        thought: String = ""
    ): RecordedTrajectoryStep? {
        if (utgStore == null || currentStepIsSensitive || foregroundPackage.isBlank()) return null
        try {
            val isBeforeSensitive = appMemoryManager?.isSensitiveForeground(foregroundPackage, foregroundActivity)
                ?: SensitiveAppBlacklist.isSensitive(foregroundPackage, foregroundActivity)
            if (isBeforeSensitive) return null

            val beforeFp = UtgFingerprintEngine.fromSnapshotAndPixels(
                snapshot = beforeA11y,
                pixelBuffer = frame.pixelBuffer,
                fallbackPackageName = foregroundPackage,
                fallbackActivityName = foregroundActivity
            ) ?: return null

            val afterA11y = captureA11ySnapshot?.invoke(frame.width, frame.height)
            val (afterPkg, afterAct) = resolveForegroundPackage(afterA11y)
            if (afterPkg.isNotBlank()) {
                val isAfterSensitive = appMemoryManager?.isSensitiveForeground(afterPkg, afterAct)
                    ?: SensitiveAppBlacklist.isSensitive(afterPkg, afterAct)
                if (isAfterSensitive || afterPkg != foregroundPackage) {
                    return null
                }
            } else if (SensitiveAppBlacklist.isSensitive(foregroundPackage, afterAct)) {
                return null
            }

            val afterMode = UtgFingerprintEngine.resolveRenderMode(afterA11y)
            val afterPixels = if (afterMode == UtgRenderMode.GAME_CANVAS) {
                frame.sampleAfterPixelBuffer?.invoke()
            } else {
                null
            }
            val afterFp = UtgFingerprintEngine.fromSnapshotAndPixels(
                snapshot = afterA11y,
                pixelBuffer = afterPixels,
                fallbackPackageName = foregroundPackage,
                fallbackActivityName = afterAct.ifBlank { foregroundActivity }
            ) ?: return null

            val normCenterX = (point.x / 1000f).coerceIn(0f, 1f)
            val normCenterY = (point.y / 1000f).coerceIn(0f, 1f)
            val endNorm = endPoint?.let {
                listOf((it.x / 1000f).coerceIn(0f, 1f), (it.y / 1000f).coerceIn(0f, 1f))
            }
            val patchDhash = frame.pixelBuffer?.let {
                GameCanvasDHash.patchDhash(it, normCenterX, normCenterY)
            }.orEmpty()

            val boxCenterX = ((box.x1 + box.x2) / 2).coerceIn(0, 1000)
            val boxCenterY = ((box.y1 + box.y2) / 2).coerceIn(0, 1000)
            val matchedElement = beforeA11y?.elements?.firstOrNull { el ->
                el.bounds.size == 4 &&
                    boxCenterX in el.bounds[0]..el.bounds[2] &&
                    boxCenterY in el.bounds[1]..el.bounds[3]
            }

            val selector = UtgSelector(
                normCenter = listOf(normCenterX, normCenterY),
                endNormCenter = endNorm,
                patchDhash = patchDhash,
                viewId = matchedElement?.viewId.orEmpty(),
                text = matchedElement?.text.orEmpty(),
                className = matchedElement?.className.orEmpty()
            )

            val transRes = utgStore.recordTransition(
                packageName = foregroundPackage,
                beforeFp = beforeFp,
                actionType = actionType,
                selector = selector,
                afterFp = afterFp,
                activityName = foregroundActivity
            )
            if (!transRes.recorded || transRes.fromNodeId.isNullOrBlank() || transRes.toNodeId.isNullOrBlank()) {
                return null
            }
            val scSelector = ShortcutSelector(
                resId = matchedElement?.viewId?.takeIf { it.isNotBlank() },
                text = matchedElement?.text?.takeIf { it.isNotBlank() },
                desc = matchedElement?.contentDesc?.takeIf { it.isNotBlank() },
                normBounds = matchedElement?.bounds?.map { (it / 1000f).coerceIn(0f, 1f) },
                normCenter = listOf(normCenterX, normCenterY),
                endNormCenter = endNorm,
                patchDhash = patchDhash.takeIf { it.isNotBlank() },
                className = matchedElement?.className?.takeIf { it.isNotBlank() }
            )
            return RecordedTrajectoryStep(
                stepIndex = 0,
                beforeNodeId = transRes.fromNodeId,
                afterNodeId = transRes.toNodeId,
                actionType = actionType,
                selector = scSelector,
                noStateChange = transRes.noStateChange,
                beforeSummary = beforeFp.summary,
                afterSummary = afterFp.summary,
                thought = thought
            )
        } catch (e: CancellationException) {
            throw e
        } catch (err: Exception) {
            DiagnosticsLogCollector.shared.warn("NavigationGraph", "被动增量更新失败: ${err.message}")
            return null
        }
    }

    private fun formatStandaloneShortcutPrompt(
        packageName: String,
        activityName: String,
        userIntent: String
    ): String {
        val summaries = shortcutStore?.listTaskShortcutSummaries(packageName, userIntent, activityName).orEmpty()
        if (summaries.isEmpty()) return ""
        return buildString {
            append("[可用快捷动作（若符合当前任务，请返回 action=\"call_shortcut\" + shortcutId + shortcutArgs 一步执行）]")
            summaries.forEach { sc ->
                append("\n- [").append(sc.id).append("] ").append(sc.name)
                if (sc.precondition.isNotBlank()) append(" | 前置: ").append(sc.precondition)
                if (sc.arguments.isNotEmpty()) append(" | 参数: ").append(sc.arguments.joinToString(", "))
            }
        }
    }

    private fun createShortcutActionDriver(
        executor: HumanizedGestureExecutor,
        fallbackPackage: String,
        fallbackActivity: String
    ): ShortcutActionDriver = object : ShortcutActionDriver {
        override suspend fun captureScreenState(): ScreenStateSnapshot? {
            val sampled = frameSampler()
            return try {
                val snap = captureA11ySnapshot?.invoke(sampled.width, sampled.height)
                val (pkg, act) = resolveForegroundPackage(snap)
                ScreenStateSnapshot(
                    packageName = pkg.ifBlank { fallbackPackage },
                    activityName = act.ifBlank { fallbackActivity },
                    a11ySnapshot = snap,
                    pixelBuffer = sampled.pixelBuffer
                )
            } finally {
                sampled.recycleAll()
            }
        }

        override suspend fun executeStepAction(
            actionType: String,
            targetPoint: NormalizedPoint?,
            targetBox: GroundingBox?,
            endPoint: NormalizedPoint?,
            resolvedArgs: Map<String, String>,
            waitMs: Long
        ): Boolean {
            val viewport = viewportProvider()
            val ok = when (actionType.trim().lowercase()) {
                "tap", "click" -> {
                    val pt = targetPoint ?: return false
                    targetBox?.let { onShowBoxes(listOf(it.toNormalizedBox("快捷动作"))) }
                    val res = executor.tap(pt, viewport, targetClampBox = targetBox?.toNormalizedBox("快捷动作"))
                    onShowBoxes(emptyList())
                    res
                }
                "swipe" -> {
                    val start = targetPoint ?: return false
                    val end = endPoint ?: return false
                    executor.swipe(start, end, viewport)
                }
                "back" -> executor.back()
                "wait" -> {
                    delay(waitMs.coerceIn(100L, 10_000L))
                    true
                }
                else -> false
            }
            if (ok && actionType.trim().lowercase() != "wait") {
                val delayDuration = if (postActionDelayMs <= 0L) {
                    0L
                } else if (waitMs > 0L) {
                    minOf(waitMs, postActionDelayMs)
                } else {
                    postActionDelayMs
                }
                if (delayDuration > 0L) {
                    delay(delayDuration)
                }
            }
            return ok
        }

        override suspend fun executeUtgEdge(edge: UtgEdge): Boolean {
            val viewport = viewportProvider()
            val startPt = NormalizedPoint(
                x = (edge.selector.normCenter[0].coerceIn(0f, 1f) * 1000f).toInt().coerceIn(0, 1000),
                y = (edge.selector.normCenter[1].coerceIn(0f, 1f) * 1000f).toInt().coerceIn(0, 1000)
            )
            val ok = when (edge.actionType.trim().lowercase()) {
                "swipe" -> {
                    val endNorm = edge.selector.endNormCenter ?: return false
                    val endPt = NormalizedPoint(
                        x = (endNorm[0].coerceIn(0f, 1f) * 1000f).toInt().coerceIn(0, 1000),
                        y = (endNorm[1].coerceIn(0f, 1f) * 1000f).toInt().coerceIn(0, 1000)
                    )
                    executor.swipe(startPt, endPt, viewport)
                }
                "back" -> executor.back()
                else -> executor.tap(startPt, viewport)
            }
            if (ok && postActionDelayMs > 0L) {
                delay(postActionDelayMs)
            }
            return ok
        }
    }

    private fun nullSessionPlaceholder(pkg: String, act: String, intentText: String): TaskMemorySession =
        TaskMemorySession(
            packageName = pkg,
            activityName = act,
            appDisplayName = pkg,
            userIntent = intentText,
            memoryView = com.gameagent.assistant.core.memory.TaskMemoryView(
                packageName = "",
                appDisplayName = "",
                overview = "",
                tips = emptyList(),
                topEntries = emptyList()
            ),
            explicitRememberRequested = false
        )

    private fun resolveForegroundPackage(a11ySnapshot: A11ySnapshot?): Pair<String, String> {
        val snapPkg = a11ySnapshot?.packageName?.trim().orEmpty()
        val snapAct = a11ySnapshot?.activityName?.trim().orEmpty()
        if (snapPkg.isNotEmpty()) {
            return snapPkg to snapAct
        }
        val fallback = foregroundPackageProvider?.invoke() ?: ("" to "")
        return fallback.first.trim() to fallback.second.trim()
    }

    private suspend fun awaitManualPinAndExecute(
        reason: String,
        intentText: String,
        executor: HumanizedGestureExecutor,
        frame: SampledOrchestratorFrame
    ): Boolean {
        onShowBoxes(emptyList())
        onStatusUpdate("等待手动标点：$reason")
        val deferred = CompletableDeferred<NormalizedPoint>()
        pendingManualPinDeferred = deferred
        onNeedHumanAnnotation(reason)

        val pickedPoint = try {
            deferred.await()
        } catch (e: CancellationException) {
            throw e
        } finally {
            if (pendingManualPinDeferred === deferred) {
                pendingManualPinDeferred = null
            }
        }

        val viewport = viewportProvider()
        val box = GroundingBox(
            x1 = (pickedPoint.x - 35).coerceIn(0, 1000),
            y1 = (pickedPoint.y - 35).coerceIn(0, 1000),
            x2 = (pickedPoint.x + 35).coerceIn(0, 1000),
            y2 = (pickedPoint.y + 35).coerceIn(0, 1000)
        )
        onShowBoxes(listOf(box.toNormalizedBox(label = "人工标点")))
        val tapped = executor.tap(pickedPoint, viewport)
        if (!tapped) {
            onShowBoxes(emptyList())
            return false
        }
        delay(postActionDelayMs.coerceAtLeast(0L))
        val pinA11y = captureA11ySnapshot?.invoke(frame.width, frame.height)
        val withCtx = frame.recordStepWithContext
        if (withCtx != null) {
            withCtx("HUMAN_ANNOTATION", intentText.ifBlank { "人工标点兜底" }, "click", box, pickedPoint, pinA11y, true, null)
        } else {
            frame.recordAfterAction("HUMAN_ANNOTATION", intentText.ifBlank { "人工标点兜底" }, "click", box, pickedPoint)
        }
        slidingVisualContext.updateLastExecutionResult("manual_pin_tap(${pickedPoint.x},${pickedPoint.y})")
        onShowBoxes(emptyList())
        onStatusUpdate("已记录人工标点并补点，继续执行...")
        return true
    }

    private suspend fun awaitHumanTakeOver(reason: String, intentText: String): Boolean {
        onShowBoxes(emptyList())
        onStatusUpdate("人工接管挂起：$reason")
        val deferred = CompletableDeferred<Unit>()
        pendingTakeOverDeferred = deferred
        onNeedTakeOver(reason)

        try {
            deferred.await()
        } catch (e: CancellationException) {
            throw e
        } finally {
            if (pendingTakeOverDeferred === deferred) {
                pendingTakeOverDeferred = null
            }
        }

        slidingVisualContext.updateLastExecutionResult("human_takeover_completed($intentText)")
        onStatusUpdate("人工接管已完成，继续执行...")
        return true
    }

    private fun projectBoxCenterThroughCanonical(
        box: GroundingBox,
        transform: CanonicalFrameTransform,
        targetViewport: ViewportRect
    ): NormalizedPoint {
        val normCenterX = ((box.x1 + box.x2) / 2).coerceIn(0, 1000)
        val normCenterY = ((box.y1 + box.y2) / 2).coerceIn(0, 1000)
        val (canonicalX, canonicalY) = transform.normalizedPointToCanonical(normCenterX, normCenterY)
        return transform.canonicalToViewportNormalized(canonicalX, canonicalY, targetViewport)
    }

    companion object {
        private const val MAX_STEPS_PER_TURN = AppConfig.DEFAULT_MAX_STEPS_PER_TASK
        private const val MAX_READ_PLAYBOOK_CALLS_PER_TURN = 3
        private const val MAX_CONSECUTIVE_STATIC_SKIPS = 8
        private const val STATIC_FRAME_BACKOFF_MS = 500L
        private const val DEFAULT_POST_ACTION_DELAY_MS = 700L
        private const val MAX_VLM_IMAGE_SIDE = 1280
        private const val MIN_CONFIDENCE_FOR_AUTO_ACTION = 0.45f

        private suspend fun sampleBitmapFrame(
            captureFrame: suspend () -> Bitmap,
            demonstrationRecorder: DemonstrationRecorder
        ): SampledOrchestratorFrame {
            val beforeBitmap = captureFrame()
            var canonicalFrame: CanonicalFrame? = null
            try {
                val scaledFrame = CanonicalFrameScaler.scaleBitmapTo720p(beforeBitmap)
                canonicalFrame = scaledFrame
                val fingerprint = FrameFingerprint.fromBitmap(scaledFrame.bitmap)
                val beforePixelBuffer = PixelBuffer.fromBitmap(scaledFrame.bitmap)
                return SampledOrchestratorFrame(
                    width = beforeBitmap.width,
                    height = beforeBitmap.height,
                    transform = scaledFrame.transform,
                    fingerprint = fingerprint,
                    encodeBase64Jpeg = { bitmapToBase64Jpeg(scaledFrame.bitmap) },
                    encodeRawZoomCropJpeg = { window ->
                        ZoomCropGrounder.cropAndEncodeBitmapBase64Jpeg(beforeBitmap, window)
                    },
                    recordStepWithContext = { source, userIntent, actionType, targetBox, point, a11ySnapshot, isHumanCorrection, endBox ->
                        val afterBitmap = captureFrame()
                        try {
                            demonstrationRecorder.recordStep(
                                source = source,
                                userIntent = userIntent,
                                actionType = actionType,
                                targetBox = targetBox,
                                point = point,
                                beforeBitmap = beforeBitmap,
                                afterBitmap = afterBitmap,
                                a11ySnapshot = a11ySnapshot,
                                isHumanCorrection = isHumanCorrection,
                                endBox = endBox
                            )
                        } finally {
                            if (!afterBitmap.isRecycled) afterBitmap.recycle()
                        }
                    },
                    pixelBuffer = beforePixelBuffer,
                    sampleAfterPixelBuffer = {
                        val afterBitmap = captureFrame()
                        var afterScaled: CanonicalFrame? = null
                        try {
                            val scaledAfter = CanonicalFrameScaler.scaleBitmapTo720p(afterBitmap)
                            afterScaled = scaledAfter
                            PixelBuffer.fromBitmap(scaledAfter.bitmap)
                        } finally {
                            afterScaled?.recycleIfOwned()
                            if (!afterBitmap.isRecycled) afterBitmap.recycle()
                        }
                    },
                    recycleAll = {
                        canonicalFrame.recycleIfOwned()
                        if (!beforeBitmap.isRecycled) beforeBitmap.recycle()
                    }
                )
            } catch (t: Throwable) {
                canonicalFrame?.recycleIfOwned()
                if (!beforeBitmap.isRecycled) beforeBitmap.recycle()
                throw t
            }
        }

        private fun bitmapToBase64Jpeg(bitmap: Bitmap): String {
            val maxSide = MAX_VLM_IMAGE_SIDE
            val w = bitmap.width
            val h = bitmap.height
            val needScale = maxOf(w, h) > maxSide
            val toEncode = if (needScale) {
                val scale = maxSide.toFloat() / maxOf(w, h).toFloat()
                Bitmap.createScaledBitmap(
                    bitmap,
                    (w * scale).toInt().coerceAtLeast(1),
                    (h * scale).toInt().coerceAtLeast(1),
                    true
                )
            } else {
                bitmap
            }
            return try {
                val baos = ByteArrayOutputStream()
                toEncode.compress(Bitmap.CompressFormat.JPEG, 82, baos)
                Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
            } finally {
                if (needScale && !toEncode.isRecycled) {
                    toEncode.recycle()
                }
            }
        }
    }
}
