package com.gameagent.assistant.service.capture

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.Build
import android.os.IBinder
import android.util.Base64
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowInsets
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.gameagent.assistant.BuildConfig
import com.gameagent.assistant.core.assets.ModelAssetDownloader
import com.gameagent.assistant.core.config.AppConfigStore
import com.gameagent.assistant.core.config.AsrProvider
import com.gameagent.assistant.core.config.HumanizedTouchProfile
import com.gameagent.assistant.core.config.KillSwitchTriggerMode
import com.gameagent.assistant.core.config.ThemeMode
import com.gameagent.assistant.core.config.VoiceMode
import com.gameagent.assistant.core.diagnostics.DiagnosticsLogCollector
import com.gameagent.assistant.core.memory.AppMemoryManager
import com.gameagent.assistant.core.memory.AppMemoryStore
import com.gameagent.assistant.core.memory.SensitiveAppBlacklist
import com.gameagent.assistant.core.shortcut.ShortcutEvolver
import com.gameagent.assistant.core.shortcut.ShortcutStore
import com.gameagent.assistant.core.shortcut.TieredExecutionEngine
import com.gameagent.assistant.core.utg.UtgNavigator
import com.gameagent.assistant.core.utg.UtgStore
import com.gameagent.assistant.core.network.OpenAiCompatibleClient
import java.io.File
import com.gameagent.assistant.core.network.VlmActionType
import com.gameagent.assistant.core.patch.HotPatchManager
import com.gameagent.assistant.core.patch.HotPatchProposal
import com.gameagent.assistant.core.patch.SelfHealingOrchestrator
import com.gameagent.assistant.core.pipeline.BitmapPipelineFrame
import com.gameagent.assistant.core.pipeline.MatcherType
import com.gameagent.assistant.core.pipeline.PipelineExecutionFailure
import com.gameagent.assistant.core.pipeline.PipelineExecutor
import com.gameagent.assistant.core.pipeline.PipelinePackage
import com.gameagent.assistant.core.pipeline.PipelineRepository
import com.gameagent.assistant.core.pipeline.PipelineTimeoutSnapshot
import java.io.ByteArrayOutputStream
import com.gameagent.assistant.core.vision.WaitFreezesEngine
import com.gameagent.assistant.overlay.CapsuleLampState
import com.gameagent.assistant.overlay.OverlayController
import com.gameagent.assistant.overlay.OverlayPipelineItem
import com.gameagent.assistant.overlay.ScreenInsets
import com.gameagent.assistant.service.accessibility.A11ySnapshot
import com.gameagent.assistant.service.accessibility.GameAccessibilityService
import com.gameagent.assistant.service.accessibility.NormalizedBox
import com.gameagent.assistant.service.accessibility.NormalizedPoint
import com.gameagent.assistant.service.accessibility.ViewportMapper
import com.gameagent.assistant.service.accessibility.ViewportRect
import com.gameagent.assistant.service.agent.AgentOrchestrator
import com.gameagent.assistant.service.agent.DemonstrationRecorder
import com.gameagent.assistant.service.audio.AsrEvent
import com.gameagent.assistant.service.audio.AudioCapturePipeline
import com.gameagent.assistant.service.audio.ContinuousVadAsrDispatcher
import com.gameagent.assistant.service.audio.DashScopeFunAsrRecognizer
import com.gameagent.assistant.service.audio.ModelLifecycleManager
import com.gameagent.assistant.service.audio.OpenAiWhisperRecognizer
import com.gameagent.assistant.service.audio.PushToTalkCoordinator
import com.gameagent.assistant.service.audio.SherpaOnnxRecognizer
import com.gameagent.assistant.service.audio.SileroVadEngine
import com.gameagent.assistant.service.audio.SpeechRecognizer
import com.gameagent.assistant.service.audio.VadEvent
import com.gameagent.assistant.ui.MainActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Pure-Kotlin FGS type resolver ensuring Android 14+ (API 34+) only declares
 * FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION when a MediaProjection session is actually active.
 */
object ForegroundServiceTypeResolver {
    const val TYPE_MICROPHONE = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
    const val TYPE_MEDIA_PROJECTION = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
    const val TYPE_SPECIAL_USE = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE

    fun resolve(
        sdkInt: Int,
        hasMediaProjectionSession: Boolean,
        micGranted: Boolean
    ): Int {
        if (sdkInt < Build.VERSION_CODES.Q) return 0
        var fgsType = 0
        if (hasMediaProjectionSession) {
            fgsType = fgsType or TYPE_MEDIA_PROJECTION
        }
        if (micGranted) {
            fgsType = fgsType or TYPE_MICROPHONE
        }
        if (fgsType == 0 && sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            fgsType = TYPE_SPECIAL_USE
        }
        return fgsType
    }
}

data class AgentRuntimeState(
    val isServiceRunning: Boolean = false,
    val isCaptureReady: Boolean = false,
    val isProjectionReady: Boolean = false,
    val isAnnotationMode: Boolean = false,
    val isWaitingTakeOver: Boolean = false,
    val isVoiceListening: Boolean = false,
    val isRecording: Boolean = false,
    val isFastPathRunning: Boolean = false,
    val activePipelineId: String? = null,
    val activeSnapshots: List<String> = emptyList(),
    val snapshotRevision: Long = 0L,
    val transcriptText: String = "",
    val pendingPatchSummary: String? = null,
    val statusText: String = "未启动",
    val lastError: String? = null,
    val lastCaptureSize: String? = null
)

class AgentForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var configStore: AppConfigStore
    private lateinit var assetDownloader: ModelAssetDownloader
    private lateinit var captureManager: ScreenCaptureManager
    private lateinit var overlayController: OverlayController
    private lateinit var openAiClient: OpenAiCompatibleClient
    private lateinit var demonstrationRecorder: DemonstrationRecorder
    private lateinit var orchestrator: AgentOrchestrator
    private lateinit var vadEngine: SileroVadEngine
    private lateinit var audioPipeline: AudioCapturePipeline
    private lateinit var pipelineRepository: PipelineRepository
    private lateinit var pipelineExecutor: PipelineExecutor
    private lateinit var hotPatchManager: HotPatchManager
    private lateinit var selfHealingOrchestrator: SelfHealingOrchestrator
    private lateinit var appMemoryStore: AppMemoryStore
    private lateinit var appMemoryManager: AppMemoryManager
    private lateinit var utgStore: UtgStore
    private lateinit var utgNavigator: UtgNavigator
    private lateinit var shortcutStore: ShortcutStore
    private lateinit var shortcutEvolver: ShortcutEvolver
    private lateinit var tieredExecutionEngine: TieredExecutionEngine
    private lateinit var killSwitchController: GlobalKillSwitchController
    private lateinit var pttCoordinator: PushToTalkCoordinator
    private lateinit var modelLifecycleManager: ModelLifecycleManager
    private lateinit var continuousVadDispatcher: ContinuousVadAsrDispatcher

    private var activeRecognizer: SpeechRecognizer? = null
    private var asrCollectJob: Job? = null
    private var vadEventChannel: Channel<VadEvent>? = null
    private var vadDispatchJob: Job? = null
    private var idleEvictionJob: Job? = null
    private var selfHealingJob: Job? = null
    private var pendingTimeoutSnapshot: PipelineTimeoutSnapshot? = null
    private var pendingPatchProposal: HotPatchProposal? = null
    @Volatile
    private var currentTouchProfile: HumanizedTouchProfile = HumanizedTouchProfile.STANDARD
    @Volatile
    private var activeLoopProgressLabel: String? = null

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        DiagnosticsLogCollector.shared.info("Service", "灵指前台服务已创建")
        createNotificationChannel()
        configStore = AppConfigStore(this)
        assetDownloader = ModelAssetDownloader(this)
        captureManager = ScreenCaptureManager(this)
        openAiClient = OpenAiCompatibleClient()
        demonstrationRecorder = DemonstrationRecorder(this).apply {
            setOnStepRecordedListener { count ->
                overlayController.updateRecordingStepCount(count)
                syncOverlayRuntimeVisuals()
            }
        }
        vadEngine = SileroVadEngine(assetDownloader)
        audioPipeline = AudioCapturePipeline(vadEngine, serviceScope)
        pipelineRepository = PipelineRepository(this)
        hotPatchManager = HotPatchManager(pipelineRepository, openAiClient)
        val appMemoryRoot = File(filesDir, "app_memory")
        val blacklistProvider: () -> List<String> = {
            loadConfigSafely("敏感应用黑名单")?.sensitiveAppBlacklist
                ?: SensitiveAppBlacklist.DEFAULT_RULES
        }
        utgStore = UtgStore(
            rootDir = appMemoryRoot,
            blacklistProvider = blacklistProvider
        )
        utgNavigator = UtgNavigator(
            utgStore = utgStore,
            blacklistProvider = blacklistProvider
        )
        shortcutStore = ShortcutStore(
            rootDir = appMemoryRoot,
            blacklistProvider = blacklistProvider
        )
        appMemoryStore = AppMemoryStore(
            rootDir = appMemoryRoot,
            onPackageCleared = { pkg ->
                utgStore.clearAppUtg(pkg)
                shortcutStore.clearAppShortcuts(pkg)
            }
        )
        appMemoryManager = AppMemoryManager(
            store = appMemoryStore,
            openAiClient = openAiClient,
            configProvider = { configStore.loadValidatedOrThrow() },
            blacklistProvider = blacklistProvider,
            appDisplayNameResolver = { pkg -> resolveAppDisplayName(pkg) },
            shortcutStore = shortcutStore
        )
        shortcutEvolver = ShortcutEvolver(
            shortcutStore = shortcutStore,
            openAiClient = openAiClient,
            configProvider = { configStore.loadValidatedOrThrow() },
            blacklistProvider = blacklistProvider
        )
        tieredExecutionEngine = TieredExecutionEngine(
            shortcutStore = shortcutStore,
            utgStore = utgStore,
            utgNavigator = utgNavigator,
            appMemoryStore = appMemoryStore,
            blacklistProvider = blacklistProvider
        )
        selfHealingOrchestrator = SelfHealingOrchestrator(
            openAiClient = openAiClient,
            hotPatchManager = hotPatchManager,
            gestureExecutorProvider = { GameAccessibilityService.instance?.gestureExecutor },
            viewportProvider = { currentViewport() },
            onStatusUpdate = { msg -> updateStatus(msg) },
            onShowBoxes = { boxes -> overlayController.showBoxes(boxes) }
        )

        overlayController = OverlayController(
            accessibilityContextProvider = { GameAccessibilityService.instance },
            onToggleAnnotationMode = { enabled -> setAnnotationMode(enabled) },
            onAnnotationPointPicked = { normPoint -> handleManualAnnotationPoint(normPoint) },
            onToggleVoice = { toggleVoiceDuplex() },
            onStartPushToTalk = { startPushToTalk() },
            onStopPushToTalk = { stopPushToTalk() },
            onToggleRecording = { toggleDemonstrationRecording() },
            onSubmitCommand = { text -> handleUserCommand(text) },
            onStartSavedPipeline = { pipelineId -> startFastPath(pipelineId) },
            onStopSavedPipeline = { stopFastPath() },
            onConfirmHotPatch = { confirmPendingHotPatch() },
            onDiscardHotPatch = { discardPendingHotPatch() },
            onRollbackHotPatch = { rollbackActivePipeline(null) },
            onRollbackSnapshot = { snapId -> rollbackActivePipeline(snapId) },
            onEmergencyStop = {
                val mode = loadKillSwitchModeSafely()
                killSwitchController.trigger(mode)
            },
            onRequestStopService = { stopSelf() },
            onResumeAfterTakeOver = { resumeAfterTakeOver() },
            onClearAnnotationHighlight = { orchestrator.clearAnnotationHighlightState() },
            onClearConversation = {
                orchestrator.clearConversation()
                updateStatus("已新建对话，历史上下文已重置")
            }
        )

        orchestrator = AgentOrchestrator(
            scope = serviceScope,
            openAiClient = openAiClient,
            demonstrationRecorder = demonstrationRecorder,
            captureFrame = { captureCleanBitmap() },
            viewportProvider = { currentViewport() },
            gestureExecutorProvider = { GameAccessibilityService.instance?.gestureExecutor },
            configProvider = { configStore.loadValidatedOrThrow() },
            onStatusUpdate = { msg -> updateStatus(msg) },
            onShowBoxes = { boxes -> overlayController.showBoxes(boxes) },
            onNeedHumanAnnotation = { reason ->
                updateStatus(reason)
                overlayController.updateIntentBanner(reason, isError = false)
                overlayController.showManualPinPrompt(reason)
                setAnnotationMode(true)
            },
            onNeedTakeOver = { reason ->
                _state.update {
                    it.copy(
                        isWaitingTakeOver = true,
                        statusText = "人工接管：$reason"
                    )
                }
                overlayController.updateStatus("人工接管：$reason")
                overlayController.updateIntentBanner("人工接管：$reason", isError = false)
                overlayController.showTakeOverPrompt(reason)
                syncOverlayRuntimeVisuals()
            },
            onCancelHumanAnnotation = {
                overlayController.showManualPinPrompt(null)
                setAnnotationMode(false)
            },
            onCancelTakeOver = { clearTakeOverUi() },
            onError = { err -> reportThrowable(err, "AI 调度异常") },
            captureA11ySnapshot = { width, height ->
                val a11yService = GameAccessibilityService.instance
                if (a11yService == null) {
                    A11ySnapshot.degraded("无障碍服务未连接，降级为纯视觉模式")
                } else {
                    a11yService.captureA11ySnapshot(width, height)
                }
            },
            appMemoryManager = appMemoryManager,
            foregroundPackageProvider = {
                val a11yService = GameAccessibilityService.instance
                (a11yService?.currentPackageName.orEmpty()) to (a11yService?.currentActivityName.orEmpty())
            },
            utgStore = utgStore,
            shortcutStore = shortcutStore,
            shortcutEvolver = shortcutEvolver,
            tieredExecutionEngine = tieredExecutionEngine,
            onAssistantReply = { replyText ->
                overlayController.appendAssistantReply(replyText)
                updateStatus(replyText)
            },
            onShowAnnotationHighlight = { box, label ->
                overlayController.showAnnotationHighlight(box, label)
            },
            onClearAnnotationHighlight = {
                overlayController.clearAnnotationHighlight()
            },
            onStepFeedback = { stepMsg ->
                overlayController.appendStepFeedback(stepMsg)
            }
        )

        pipelineExecutor = PipelineExecutor(
            scope = serviceScope,
            captureFrame = { captureCleanBitmap() },
            viewportProvider = { currentViewport() },
            gestureExecutorProvider = { GameAccessibilityService.instance?.gestureExecutor },
            a11ySnapshotProvider = { width, height ->
                val a11yService = GameAccessibilityService.instance
                if (a11yService == null) {
                    A11ySnapshot.degraded("无障碍服务未连接，降级为纯视觉模式")
                } else {
                    a11yService.captureA11ySnapshot(width, height)
                }
            },
            waitFreezesEngine = WaitFreezesEngine(),
            onStatusUpdate = { msg -> updateStatus(msg) },
            onShowBoxes = { boxes -> overlayController.showBoxes(boxes) },
            onCompleted = { finished ->
                activeLoopProgressLabel = null
                DiagnosticsLogCollector.shared.info(
                    "FastPath",
                    "离线任务执行完成: ${finished.effectiveDisplayName()} (id=${finished.id})"
                )
                _state.update {
                    it.copy(
                        isFastPathRunning = false,
                        statusText = "Fast Path 已完成: ${finished.effectiveDisplayName()}"
                    )
                }
                overlayController.updateStatus("Fast Path 已完成: ${finished.effectiveDisplayName()}")
                overlayController.updateIntentBanner("已完成: ${finished.effectiveDisplayName()}", isError = false)
                refreshOverlayPipelines()
                syncOverlayRuntimeVisuals()
            },
            onTimeout = { snapshot ->
                activeLoopProgressLabel = null
                DiagnosticsLogCollector.shared.warn(
                    "FastPath",
                    "离线任务异常挂起: ${snapshot.pipeline.id} node=${snapshot.lastNodeId} reason=${snapshot.failureReason}"
                )
                cancelInFlightSelfHealing()
                pendingPatchProposal = null
                clearPendingTimeoutSnapshot()
                pendingTimeoutSnapshot = snapshot
                overlayController.showPendingPatch(null)
                val reasonSuffix = snapshot.failureReason.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
                _state.update {
                    it.copy(
                        isFastPathRunning = false,
                        activePipelineId = snapshot.pipeline.id,
                        pendingPatchSummary = null,
                        statusText = "Fast Path 已挂起交由异常自愈接管$reasonSuffix"
                    )
                }
                refreshSnapshotsForPipeline(snapshot.pipeline.id)
                refreshOverlayPipelines()
                overlayController.updateError("异常挂起$reasonSuffix：请说明怎么修改以触发热修，或一键回滚")
                overlayController.updateStatus("异常挂起：请说出或输入修复要求")
                overlayController.updateIntentBanner("异常挂起$reasonSuffix", isError = true)
                syncOverlayRuntimeVisuals()
            },
            onError = { err ->
                activeLoopProgressLabel = null
                _state.update { it.copy(isFastPathRunning = false) }
                refreshOverlayPipelines()
                reportThrowable(err, "Fast Path 执行异常")
            },
            onLoopProgress = { completedLoops, maxLoops ->
                if (maxLoops > 0) {
                    val currentRound = (completedLoops + 1).coerceAtMost(maxLoops)
                    activeLoopProgressLabel = "第 $currentRound/$maxLoops 轮"
                    syncOverlayRuntimeVisuals()
                }
            },
            onAutoVisionRecover = { failure ->
                executeAutoVisionRecover(failure)
            },
            touchProfileProvider = { currentTouchProfile }
        )

        killSwitchController = GlobalKillSwitchController(
            cancelPendingGestures = {
                GameAccessibilityService.instance?.gestureExecutor?.cancelPendingGestures()
            },
            cancelInFlightNetwork = { openAiClient.cancelInFlight() },
            stopFastPath = {
                activeLoopProgressLabel = null
                pipelineExecutor.stop()
                _state.update { it.copy(isFastPathRunning = false) }
            },
            stopSlowPath = { reason -> orchestrator.emergencyStop(reason) },
            onKillSwitchActivated = { _, reason ->
                activeLoopProgressLabel = null
                DiagnosticsLogCollector.shared.warn("KillSwitch", reason)
                setAnnotationMode(false)
                cancelInFlightSelfHealing()
                pendingPatchProposal = null
                clearPendingTimeoutSnapshot()
                overlayController.showManualPinPrompt(null)
                overlayController.showPendingPatch(null)
                overlayController.showTakeOverPrompt(null)
                overlayController.clearVisualEffects()
                overlayController.updateError(reason)
                overlayController.updateStatus(reason)
                overlayController.updateIntentBanner("急停：$reason", isError = true)
                _state.update {
                    it.copy(
                        isFastPathRunning = false,
                        isAnnotationMode = false,
                        isWaitingTakeOver = false,
                        pendingPatchSummary = null,
                        statusText = reason,
                        lastError = reason
                    )
                }
                refreshOverlayPipelines()
                syncOverlayRuntimeVisuals()
            }
        )

        val initialCfg = loadConfigSafely("服务初始化")
        GameAccessibilityService.updateKillSwitchTriggerMode(
            initialCfg?.killSwitchTriggerMode ?: KillSwitchTriggerMode.VOLUME_DOWN_LONG_PRESS
        )
        if (initialCfg != null) {
            currentTouchProfile = initialCfg.humanizedTouchProfile
            GameAccessibilityService.updateHumanizedTouchProfile(initialCfg.humanizedTouchProfile)
            overlayController.setThemeMode(initialCfg.themeMode)
        }
        pttCoordinator = PushToTalkCoordinator(
            scope = serviceScope,
            onPrepareBargeIn = {
                stopContinuousVadCaptureOnly()
                handleVoiceBargeIn()
            },
            createRecognizer = {
                val cfg = configStore.loadValidatedOrThrow()
                buildSpeechRecognizer(cfg)
            },
            releaseRecognizer = { recognizer ->
                if (recognizer === activeRecognizer) {
                    asrCollectJob?.cancel()
                    asrCollectJob = null
                    activeRecognizer = null
                    if (::modelLifecycleManager.isInitialized) {
                        modelLifecycleManager.markRecognizerUnloaded()
                    }
                }
                releaseRecognizer(recognizer)
            },
            onRecognizerReady = { recognizer ->
                val prev = activeRecognizer
                activeRecognizer = recognizer
                if (prev !== recognizer) {
                    releaseRecognizer(prev)
                }
                startAsrEventCollector(recognizer)
                modelLifecycleManager.markRecognizerLoaded()
            },
            startRawAudioCapture = { onFrame, onFatal ->
                val cfg = configStore.loadValidatedOrThrow()
                audioPipeline.startRawPtt(
                    enableAec = cfg.enableAec,
                    onAudioFrame = onFrame,
                    onFatalError = onFatal
                )
            },
            stopRawAudioCapture = { audioPipeline.stop() },
            onListeningStateChanged = { listening, status ->
                _state.update {
                    it.copy(
                        isVoiceListening = listening,
                        lastError = if (listening) null else it.lastError
                    )
                }
                if (listening) {
                    overlayController.updateError(null)
                }
                overlayController.updateVoiceListening(listening)
                updateStatus(status)
            },
            onError = { err, fallback -> reportThrowable(err, fallback) }
        )
        modelLifecycleManager = ModelLifecycleManager(
            loadVadEngine = { vadEngine.initializeOrThrow() },
            loadRecognizer = { ensureActiveRecognizerLoaded() },
            stopAudioCapture = {
                pttCoordinator.forceStop()
                stopContinuousVadCaptureOnly()
            },
            closeRecognizer = {
                asrCollectJob?.cancel()
                asrCollectJob = null
                val prev = activeRecognizer
                activeRecognizer = null
                releaseRecognizer(prev)
            },
            closeVadEngine = { vadEngine.close() },
            releaseVisualCaches = {
                clearPendingTimeoutSnapshot()
                overlayController.clearVisualEffects()
            },
            isAudioOrTaskActive = {
                pttCoordinator.isCaptureActive ||
                    continuousVadDispatcher.isUtteranceActive ||
                    _state.value.isFastPathRunning ||
                    orchestrator.isRunning ||
                    orchestrator.isWaitingForManualPin ||
                    orchestrator.isWaitingForTakeOver
            },
            isContinuousVadListening = { audioPipeline.isRunning }
        )
        continuousVadDispatcher = ContinuousVadAsrDispatcher(
            lifecycleManager = modelLifecycleManager,
            activeRecognizerProvider = { activeRecognizer }
        )
        idleEvictionJob = serviceScope.launch {
            while (isActive) {
                delay(30_000L)
                val hadLocalOfflineModel = (activeRecognizer is SherpaOnnxRecognizer) ||
                    (vadEngine.isLoaded && !audioPipeline.isRunning)
                if (modelLifecycleManager.checkIdleEviction() && hadLocalOfflineModel) {
                    _state.update {
                        it.copy(statusText = "长时间未语音操作，已自动释放离线语音模型内存")
                    }
                }
                if (_state.value.isCaptureReady) {
                    refreshOverlayPipelines()
                }
            }
        }
        GameAccessibilityService.registerOverlayHost(
            clearWayHost = overlayController,
            onTapVisual = { pt -> overlayController.showTapRipple(pt) },
            onSwipeVisual = { start, end -> overlayController.showSwipeArrow(start, end) }
        )
        GameAccessibilityService.registerKillSwitchHandler { mode ->
            serviceScope.launch(Dispatchers.Main.immediate) {
                killSwitchController.trigger(mode)
            }
        }
        GameAccessibilityService.registerScreenConfigurationListener { newConfig ->
            serviceScope.launch(Dispatchers.Main.immediate) {
                handleScreenConfigurationChanged(newConfig)
            }
        }
        GameAccessibilityService.registerForegroundPackageListener { newPkg ->
            serviceScope.launch(Dispatchers.Main.immediate) {
                handleForegroundPackageChanged(newPkg)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        DiagnosticsLogCollector.shared.info("Service", "收到服务命令: ${intent?.action ?: "默认启动"}")
        val includeProjection = intent?.action == ACTION_START_PROJECTION ||
            captureManager.hasActiveMediaProjection
        if (!startForegroundWithTypes(includeProjection)) {
            return START_NOT_STICKY
        }
        _state.update { it.copy(isServiceRunning = true, statusText = "前台服务已就绪", lastError = null) }

        when (intent?.action) {
            ACTION_START_AGENT -> initAccessibilityAgentAndShowOverlay(
                autoStartPipelineId = intent.getStringExtra(EXTRA_PIPELINE_ID).orEmpty()
            )
            ACTION_START_PROJECTION -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Int.MIN_VALUE)
                @Suppress("DEPRECATION")
                val data: Intent? = intent.getParcelableExtra(EXTRA_RESULT_DATA)
                if (resultCode == Int.MIN_VALUE || data == null) {
                    reportError("缺少 MediaProjection 授权数据，无法启动安全采图。")
                    return START_NOT_STICKY
                }
                initProjectionAndShowOverlay(
                    resultCode = resultCode,
                    data = data,
                    autoStartPipelineId = intent.getStringExtra(EXTRA_PIPELINE_ID).orEmpty()
                )
            }
            ACTION_TOGGLE_VOICE -> toggleVoiceDuplex()
            ACTION_SUBMIT_COMMAND -> {
                val cmd = intent.getStringExtra(EXTRA_COMMAND_TEXT).orEmpty()
                handleUserCommand(cmd)
            }
            ACTION_START_FAST_PATH -> {
                val pipeId = intent.getStringExtra(EXTRA_PIPELINE_ID).orEmpty()
                startFastPath(pipeId)
            }
            ACTION_STOP_FAST_PATH -> stopFastPath()
            ACTION_CONFIRM_HOT_PATCH -> confirmPendingHotPatch()
            ACTION_DISCARD_HOT_PATCH -> discardPendingHotPatch()
            ACTION_ROLLBACK_PIPELINE -> {
                val pipeId = intent.getStringExtra(EXTRA_PIPELINE_ID)
                    ?: _state.value.activePipelineId.orEmpty()
                val snapId = intent.getStringExtra(EXTRA_SNAPSHOT_ID)
                rollbackPipeline(pipeId, snapId)
            }
            ACTION_SYNC_THEME -> {
                val explicitName = intent.getStringExtra(EXTRA_THEME_MODE)
                val resolvedMode = explicitName?.let { raw ->
                    ThemeMode.entries.firstOrNull { it.name == raw }
                } ?: loadConfigSafely("同步外观主题")?.themeMode ?: ThemeMode.FOLLOW_SYSTEM
                applyThemeModeChange(resolvedMode)
            }
            ACTION_STOP_SERVICE -> stopSelf()
        }
        return START_NOT_STICKY
    }

    private suspend fun captureCleanBitmap() = captureManager.captureCleanFrame(
        hideOverlays = { overlayController.hideForCapture() },
        restoreOverlays = { overlayController.restoreAfterCapture() }
    )

    private fun currentViewport(): ViewportRect {
        val wm = activeWindowManager()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val metrics = wm.currentWindowMetrics
            val bounds = metrics.bounds
            val cutout = metrics.windowInsets.displayCutout
            val left = cutout?.safeInsetLeft ?: 0
            val top = cutout?.safeInsetTop ?: 0
            val right = cutout?.safeInsetRight ?: 0
            val bottom = cutout?.safeInsetBottom ?: 0
            return ViewportMapper.fromScreenMetrics(
                screenWidth = bounds.width(),
                screenHeight = bounds.height(),
                safeLeft = left,
                safeTop = top,
                safeRight = right,
                safeBottom = bottom
            )
        }
        val (width, height, _) = queryScreenMetrics()
        return ViewportMapper.fromScreenMetrics(screenWidth = width, screenHeight = height)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        handleScreenConfigurationChanged(newConfig)
    }

    private fun handleScreenConfigurationChanged(newConfig: Configuration? = null) {
        val (width, height, _) = queryScreenMetrics()
        val insets = queryScreenSafeInsets()
        overlayController.onScreenConfigurationChanged(width, height, insets)
        overlayController.syncThemeWithSystem(newConfig ?: resources.configuration)
    }

    private fun startForegroundWithTypes(includeMediaProjection: Boolean): Boolean {
        val voiceMode = loadConfigSafely("启动前台服务")?.voiceMode ?: VoiceMode.TEXT_ONLY
        val modeLabel = when (voiceMode) {
            VoiceMode.TEXT_ONLY -> "纯文字模式"
            VoiceMode.PUSH_TO_TALK -> "按住说话模式"
            VoiceMode.CONTINUOUS_VAD -> "持续语音监听模式"
        }
        val notification = buildNotification("灵指运行中（$modeLabel）")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val micGranted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            val fgsType = ForegroundServiceTypeResolver.resolve(
                sdkInt = Build.VERSION.SDK_INT,
                hasMediaProjectionSession = includeMediaProjection,
                micGranted = micGranted && voiceMode != VoiceMode.TEXT_ONLY
            )
            if (fgsType != 0) {
                startForeground(NOTIFICATION_ID, notification, fgsType)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        return true
    }

    private fun initAccessibilityAgentAndShowOverlay(autoStartPipelineId: String = "") {
        if (ScreenCaptureRouteResolver.requiresMediaProjection(Build.VERSION.SDK_INT)) {
            reportError("当前系统低于 Android 11 (API 30)，请使用录屏授权模式启动。")
            return
        }
        if (GameAccessibilityService.instance == null) {
            reportError("无障碍服务未连接，请先在系统设置中开启「灵指触控」无障碍服务。")
            return
        }

        val (width, height, _) = queryScreenMetrics()
        try {
            val cfg = loadConfigSafely("初始化悬浮窗")
            overlayController.setThemeMode(cfg?.themeMode ?: ThemeMode.FOLLOW_SYSTEM)
            overlayController.show()
            val mode = cfg?.killSwitchTriggerMode ?: KillSwitchTriggerMode.VOLUME_DOWN_LONG_PRESS
            val voiceMode = cfg?.voiceMode ?: VoiceMode.TEXT_ONLY
            GameAccessibilityService.updateKillSwitchTriggerMode(mode)
            overlayController.updateKillSwitchHint(mode.displayName)
            overlayController.updateVoiceMode(voiceMode)
            overlayController.updateVoiceListening(_state.value.isVoiceListening)
            overlayController.updateError(null)
            overlayController.updateStatus("无障碍免弹窗模式已就绪 (${width}x${height})")
            overlayController.updateIntentBanner("待命中", isError = false)
            _state.update {
                it.copy(
                    isCaptureReady = true,
                    isProjectionReady = false,
                    statusText = "灵指已就绪 (${width}x${height})",
                    lastError = null
                )
            }
            refreshOverlayPipelines()
            syncOverlayRuntimeVisuals()
            if (autoStartPipelineId.isNotBlank()) {
                startFastPath(autoStartPipelineId)
            }
        } catch (err: Exception) {
            reportThrowable(err, "挂载无障碍悬浮层失败")
        }
    }

    private fun initProjectionAndShowOverlay(
        resultCode: Int,
        data: Intent,
        autoStartPipelineId: String = ""
    ) {
        val (width, height, density) = queryScreenMetrics()
        try {
            captureManager.initialize(
                resultCode = resultCode,
                data = data,
                width = width,
                height = height,
                densityDpi = density,
                onProjectionStopped = {
                    _state.update {
                        it.copy(
                            isCaptureReady = captureManager.isReady,
                            isProjectionReady = false,
                            statusText = "录屏会话已结束",
                            lastError = "MediaProjection 会话已停止，请重新授权。"
                        )
                    }
                    overlayController.updateError("MediaProjection 会话已停止，请重新授权。")
                    overlayController.updateStatus("录屏已断开，请重新授权")
                    overlayController.updateIntentBanner("录屏会话已断开", isError = true)
                }
            )
            val cfg = loadConfigSafely("初始化录屏悬浮窗")
            overlayController.setThemeMode(cfg?.themeMode ?: ThemeMode.FOLLOW_SYSTEM)
            overlayController.show()
            val mode = cfg?.killSwitchTriggerMode ?: KillSwitchTriggerMode.VOLUME_DOWN_LONG_PRESS
            val voiceMode = cfg?.voiceMode ?: VoiceMode.TEXT_ONLY
            GameAccessibilityService.updateKillSwitchTriggerMode(mode)
            overlayController.updateKillSwitchHint(mode.displayName)
            overlayController.updateVoiceMode(voiceMode)
            overlayController.updateVoiceListening(_state.value.isVoiceListening)
            overlayController.updateError(null)
            overlayController.updateStatus("兼容模式就绪 (${width}x${height})")
            overlayController.updateIntentBanner("待命中", isError = false)
            _state.update {
                it.copy(
                    isCaptureReady = true,
                    isProjectionReady = true,
                    statusText = "录屏与悬浮控制已就绪 (${width}x${height})",
                    lastError = null
                )
            }
            refreshOverlayPipelines()
            syncOverlayRuntimeVisuals()
            if (autoStartPipelineId.isNotBlank()) {
                startFastPath(autoStartPipelineId)
            }
        } catch (err: Exception) {
            reportThrowable(err, "MediaProjection 初始化失败")
        }
    }

    private fun toggleVoiceDuplex() {
        val voiceMode = loadConfigSafely("切换语音监听")?.voiceMode ?: VoiceMode.TEXT_ONLY
        if (voiceMode == VoiceMode.TEXT_ONLY) {
            reportError("当前为纯文字模式，如需开启持续语音监听请在「设置」切换语音模式。")
            return
        }
        if (audioPipeline.isRunning) {
            stopVoiceDuplex()
        } else {
            startVoiceDuplex()
        }
    }

    private fun applyVoiceModeChange(mode: VoiceMode) {
        if (mode == VoiceMode.TEXT_ONLY) {
            modelLifecycleManager.onVoiceModeChanged(VoiceMode.TEXT_ONLY)
            _state.update {
                it.copy(
                    isVoiceListening = false,
                    statusText = "已切换为纯文字模式，语音模型已释放"
                )
            }
            overlayController.updateVoiceListening(false)
            updateStatus("已切换为纯文字模式")
        } else {
            modelLifecycleManager.onVoiceModeChanged(mode)
        }
        overlayController.updateVoiceMode(mode)
        syncOverlayRuntimeVisuals()
        startForegroundWithTypes(captureManager.hasActiveMediaProjection)
    }

    private fun applyTouchProfileChange(profile: HumanizedTouchProfile) {
        currentTouchProfile = profile
        GameAccessibilityService.updateHumanizedTouchProfile(profile)
        DiagnosticsLogCollector.shared.info("TouchProfile", "已实时同步拟人触控档位: ${profile.displayName}")
    }

    private fun applyThemeModeChange(mode: ThemeMode) {
        overlayController.setThemeMode(mode)
        DiagnosticsLogCollector.shared.info("Theme", "已实时同步外观主题: ${mode.displayName}")
    }

    private fun invalidateActiveRecognizer() {
        pttCoordinator.forceStop()
        continuousVadDispatcher.resetUtterance()
        asrCollectJob?.cancel()
        asrCollectJob = null
        val prev = activeRecognizer
        activeRecognizer = null
        releaseRecognizer(prev)
        modelLifecycleManager.markRecognizerUnloaded()
    }

    private fun buildSpeechRecognizer(cfg: com.gameagent.assistant.core.config.ValidatedConfig): SpeechRecognizer =
        when (cfg.asrProvider) {
            AsrProvider.DASHSCOPE_FUNASR -> DashScopeFunAsrRecognizer(
                apiKeyProvider = { configStore.loadValidatedOrThrow().dashscopeApiKey },
                wsUrl = cfg.dashscopeWsEndpoint,
                modelName = cfg.dashscopeModel
            )
            AsrProvider.OPENAI_WHISPER_COMPATIBLE -> OpenAiWhisperRecognizer(
                endpointProvider = { configStore.loadValidatedOrThrow().whisperEndpoint },
                apiKeyProvider = { configStore.loadValidatedOrThrow().whisperApiKey },
                modelProvider = { configStore.loadValidatedOrThrow().whisperModel }
            )
            AsrProvider.SHERPA_ONNX -> SherpaOnnxRecognizer(assetDownloader)
        }

    private fun ensureActiveRecognizerLoaded() {
        if (activeRecognizer != null) return
        val cfg = configStore.loadValidatedOrThrow()
        val created = buildSpeechRecognizer(cfg)
        activeRecognizer = created
        startAsrEventCollector(created)
    }

    private fun startAsrEventCollector(recognizer: SpeechRecognizer) {
        asrCollectJob?.cancel()
        asrCollectJob = serviceScope.launch(start = CoroutineStart.UNDISPATCHED) {
            recognizer.events.collect { ev ->
                when (ev) {
                    is AsrEvent.PartialResult -> {
                        _state.update { it.copy(transcriptText = ev.text) }
                        overlayController.updateTranscript(ev.text)
                    }
                    is AsrEvent.FinalResult -> {
                        _state.update { it.copy(transcriptText = ev.text) }
                        overlayController.updateTranscript(ev.text)
                        handleUserCommand(ev.text)
                    }
                    is AsrEvent.Error -> reportError(ev.message)
                }
            }
        }
    }

    private fun releaseRecognizer(recognizer: SpeechRecognizer?) {
        if (recognizer == null) return
        recognizer.cancel()
        if (recognizer is AutoCloseable) {
            try {
                recognizer.close()
            } catch (_: Exception) {
                // Best-effort native OrtSession cleanup during swap or shutdown.
            }
        }
    }

    private fun clearTakeOverUi() {
        overlayController.showTakeOverPrompt(null)
        _state.update { it.copy(isWaitingTakeOver = false) }
        syncOverlayRuntimeVisuals()
    }

    private fun handleVoiceBargeIn() {
        pipelineExecutor.stop()
        setAnnotationMode(false)
        clearAnnotationHighlight()
        orchestrator.onBargeIn()
        clearTakeOverUi()
        _state.update {
            it.copy(
                isFastPathRunning = false,
                isAnnotationMode = false,
                isWaitingTakeOver = false
            )
        }
        refreshOverlayPipelines()
        syncOverlayRuntimeVisuals()
    }

    private fun stopContinuousVadCaptureOnly() {
        audioPipeline.stop()
        vadEventChannel?.close()
        vadEventChannel = null
        vadDispatchJob?.cancel()
        vadDispatchJob = null
        if (::continuousVadDispatcher.isInitialized) {
            continuousVadDispatcher.resetUtterance()
        }
    }

    private fun hasRecordAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

    private fun startVoiceDuplex() {
        if (!hasRecordAudioPermission()) {
            reportError("开启语音监听失败：尚未授予麦克风权限，请先在应用设置中开启麦克风权限。")
            return
        }
        startForegroundWithTypes(captureManager.hasActiveMediaProjection)
        serviceScope.launch {
            try {
                pttCoordinator.forceStop()
                stopContinuousVadCaptureOnly()

                val cfg = configStore.loadValidatedOrThrow()
                if (cfg.voiceMode == VoiceMode.TEXT_ONLY) {
                    reportError("当前为纯文字模式，如需开启语音监听请在「设置」切换语音模式。")
                    return@launch
                }
                vadEngine.updateConfig(cfg.vadSpeechThreshold, cfg.vadSilenceHangoverFrames())
                modelLifecycleManager.ensureVoiceModelsLoaded(
                    voiceMode = cfg.voiceMode,
                    requireVad = true,
                    requireRecognizer = true
                )

                val channel = Channel<VadEvent>(Channel.UNLIMITED)
                vadEventChannel = channel
                vadDispatchJob = serviceScope.launch {
                    for (vadEv in channel) {
                        try {
                            continuousVadDispatcher.handleEvent(vadEv)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (err: Exception) {
                            continuousVadDispatcher.resetUtterance()
                            reportThrowable(err, "ASR 会话处理失败")
                        }
                    }
                }

                audioPipeline.start(
                    enableAec = cfg.enableAec,
                    speechThreshold = cfg.vadSpeechThreshold,
                    silenceHangoverFrames = cfg.vadSilenceHangoverFrames(),
                    onVadEvent = { vadEv ->
                        if (vadEv is VadEvent.SpeechStart) {
                            serviceScope.launch(Dispatchers.Main.immediate) {
                                handleVoiceBargeIn()
                            }
                        }
                        channel.trySend(vadEv)
                    },
                    onFatalError = { err ->
                        stopVoiceDuplex()
                        reportThrowable(err, "音频采集失败")
                    }
                )
                _state.update { it.copy(isVoiceListening = true, lastError = null) }
                overlayController.updateVoiceListening(true)
                overlayController.updateError(null)
                updateStatus("语音双工监听中（随时插话打断）")
            } catch (e: CancellationException) {
                throw e
            } catch (err: Exception) {
                stopVoiceDuplex()
                reportThrowable(err, "无法启动语音双工")
            }
        }
    }

    private fun stopVoiceDuplex() {
        modelLifecycleManager.releaseVoiceModels()
        _state.update { it.copy(isVoiceListening = false) }
        overlayController.updateVoiceListening(false)
        updateStatus("语音监听已关闭")
    }

    private fun startPushToTalk() {
        val voiceMode = loadConfigSafely("按住说话")?.voiceMode ?: VoiceMode.TEXT_ONLY
        if (voiceMode == VoiceMode.TEXT_ONLY) {
            reportError("当前为纯文字模式，如需按住说话请在「设置」切换语音模式。")
            return
        }
        if (!hasRecordAudioPermission()) {
            reportError("按住说话失败：尚未授予麦克风权限，请先在应用设置中开启麦克风权限。")
            return
        }
        modelLifecycleManager.markActivity()
        clearAnnotationHighlight()
        startForegroundWithTypes(captureManager.hasActiveMediaProjection)
        pttCoordinator.onPressStart()
    }

    private fun stopPushToTalk() {
        modelLifecycleManager.markActivity()
        pttCoordinator.onPressRelease()
    }

    private fun toggleDemonstrationRecording() {
        val next = !orchestrator.isRecordingDemonstration
        orchestrator.setDemonstrationRecording(next)
        _state.update { it.copy(isRecording = next) }
        overlayController.updateRecordingState(next, demonstrationRecorder.currentStepCount)
        syncOverlayRuntimeVisuals()
    }

    private fun handleUserCommand(text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return

        modelLifecycleManager.markActivity()
        clearAnnotationHighlight()
        overlayController.updateError(null)
        overlayController.updateTranscript(clean)
        overlayController.appendUserMessage(clean)
        _state.update { it.copy(transcriptText = clean, lastError = null) }
        val timeoutSnap = pendingTimeoutSnapshot
        if (timeoutSnap != null) {
            requestHotPatchForTimeout(timeoutSnap, clean)
            return
        }
        orchestrator.submitIntent(clean)
        syncOverlayRuntimeVisuals()
    }

    private fun clearAnnotationHighlight() {
        orchestrator.clearAnnotationHighlightState()
        overlayController.clearAnnotationHighlight()
    }

    private fun handleForegroundPackageChanged(newPkg: String) {
        orchestrator.onForegroundPackageChanged(newPkg)
        overlayController.clearAnnotationHighlight()
    }

    private fun cancelInFlightSelfHealing() {
        selfHealingJob?.cancel()
        selfHealingJob = null
    }

    private fun requestHotPatchForTimeout(snapshot: PipelineTimeoutSnapshot, instruction: String) {
        cancelInFlightSelfHealing()
        selfHealingJob = serviceScope.launch {
            try {
                updateStatus("正在执行两阶段异常自愈（先接管恢复 + 再生成增量补丁）...")
                val cfg = configStore.loadValidatedOrThrow()
                val result = selfHealingOrchestrator.runSelfHealing(
                    config = cfg,
                    context = snapshot.toSelfHealingContext(),
                    userInstruction = instruction
                )
                if (!isActive || pendingTimeoutSnapshot !== snapshot) {
                    return@launch
                }
                pendingPatchProposal = result.proposal

                val recoveryBadge = when {
                    result.recoveryExecuted -> "已执行一次性接管 (${result.recoveryDecision.action})"
                    result.requiresManualAttention -> "接管需人工关注 (${result.recoveryDecision.action}): ${result.manualAttentionReason.orEmpty()}"
                    else -> "无需额外触控 (${result.recoveryDecision.action})"
                }
                val affectedNodesText = result.affectedNodeIds.joinToString(", ").ifBlank { "无" }
                val summaryCardText = buildString {
                    append("补丁摘要：").append(result.proposal.patchSummary)
                    append("\n接管状态：").append(recoveryBadge)
                    append("\n涉及节点：").append(affectedNodesText)
                    append("（共 ").append(result.totalOpCount).append(" 项操作）")
                }

                _state.update {
                    it.copy(
                        pendingPatchSummary = summaryCardText,
                        statusText = if (result.requiresManualAttention) {
                            "补丁已生成（接管需人工确认），请确认是否热更新"
                        } else {
                            "已完成现场接管并生成增量补丁，等待确认"
                        }
                    )
                }
                overlayController.showPendingPatch(summaryCardText)
                refreshSnapshotsForPipeline(snapshot.pipeline.id)
                syncOverlayRuntimeVisuals()
            } catch (e: CancellationException) {
                throw e
            } catch (err: Exception) {
                if (isActive && pendingTimeoutSnapshot === snapshot) {
                    reportThrowable(err, "异常自愈补丁生成失败")
                }
            } finally {
                if (selfHealingJob === coroutineContext[Job]) {
                    selfHealingJob = null
                }
            }
        }
    }

    private fun confirmPendingHotPatch() {
        val proposal = pendingPatchProposal ?: return
        val snapshot = pendingTimeoutSnapshot ?: return
        val targetPipelineId = snapshot.pipeline.id
        try {
            val snapId = hotPatchManager.applyPatch(
                pipelineId = targetPipelineId,
                proposal = proposal,
                failureScreenshot = snapshot.screenshot,
                currentA11ySnapshot = snapshot.a11ySnapshot
            )
            DiagnosticsLogCollector.shared.info(
                "HotPatch",
                "已应用热修补丁: pipeline=$targetPipelineId, 快照=$snapId, 摘要=${proposal.patchSummary}"
            )
            pendingPatchProposal = null
            clearPendingTimeoutSnapshot()
            overlayController.showPendingPatch(null)
            _state.update { it.copy(pendingPatchSummary = null, lastError = null) }
            overlayController.updateError(null)
            refreshSnapshotsForPipeline(targetPipelineId)
            updateStatus("增量热修已生效（已备份快照 $snapId），恢复 Fast Path")
            startFastPath(targetPipelineId)
        } catch (err: Exception) {
            reportThrowable(err, "应用热修补丁失败")
        }
    }

    private fun discardPendingHotPatch() {
        cancelInFlightSelfHealing()
        val hadPending = pendingPatchProposal != null || pendingTimeoutSnapshot != null
        if (hadPending) {
            DiagnosticsLogCollector.shared.info("HotPatch", "已放弃挂起的热修补丁")
        }
        pendingPatchProposal = null
        clearPendingTimeoutSnapshot()
        overlayController.showPendingPatch(null)
        overlayController.updateError(null)
        _state.update {
            it.copy(
                pendingPatchSummary = null,
                lastError = null,
                statusText = if (hadPending) "已放弃挂起的热修补丁" else it.statusText
            )
        }
        if (hadPending) {
            updateStatus("已放弃挂起的热修补丁（现场快照已释放）")
        } else {
            syncOverlayRuntimeVisuals()
        }
    }

    private fun rollbackActivePipeline(snapshotId: String? = null) {
        val pipeId = pendingTimeoutSnapshot?.pipeline?.id
            ?: _state.value.activePipelineId
            ?: run {
                reportError("当前没有选中的任务包，无法回滚快照")
                return
            }
        rollbackPipeline(pipeId, snapshotId)
    }

    private fun rollbackPipeline(pipelineId: String, snapshotId: String? = null) {
        if (pipelineId.isBlank()) {
            reportError("未指定需要回滚的 Pipeline ID")
            return
        }
        try {
            val resolvedSnapId = snapshotId?.takeIf { it.isNotBlank() }
                ?: hotPatchManager.listSnapshotIds(pipelineId).lastOrNull()
                ?: throw IllegalStateException("Pipeline ($pipelineId) 没有可回滚的历史快照。")
            val restored = hotPatchManager.rollbackToSnapshot(pipelineId, resolvedSnapId)
            DiagnosticsLogCollector.shared.info(
                "HotPatch",
                "已逐字节回滚任务 ${restored.effectiveDisplayName()} ($pipelineId) 至快照 $resolvedSnapId (v${restored.version})"
            )
            cancelInFlightSelfHealing()
            pendingPatchProposal = null
            clearPendingTimeoutSnapshot()
            overlayController.showPendingPatch(null)
            _state.update {
                it.copy(
                    pendingPatchSummary = null,
                    activePipelineId = pipelineId,
                    lastError = null
                )
            }
            overlayController.updateError(null)
            refreshSnapshotsForPipeline(pipelineId)
            refreshOverlayPipelines()
            updateStatus("已逐字节回滚 ${restored.effectiveDisplayName()} 至快照 $resolvedSnapId (v${restored.version})")
        } catch (err: Exception) {
            reportThrowable(err, "回滚快照失败")
        }
    }

    private fun refreshSnapshotsForPipeline(pipelineId: String) {
        val snapshots = try {
            hotPatchManager.listSnapshotIds(pipelineId)
        } catch (_: Exception) {
            emptyList()
        }
        _state.update {
            it.copy(
                activeSnapshots = snapshots,
                snapshotRevision = it.snapshotRevision + 1L
            )
        }
        overlayController.updateSnapshotList(pipelineId, snapshots)
    }

    private fun startFastPath(pipelineId: String) {
        if (pipelineId.isBlank()) {
            reportError("请选择有效的本地 Pipeline")
            return
        }
        try {
            modelLifecycleManager.markActivity()
            val pipeline = pipelineRepository.touchLastUsed(pipelineId)
            activeLoopProgressLabel = if (pipeline.runPolicy.maxLoops > 0) {
                "第 1/${pipeline.runPolicy.maxLoops} 轮"
            } else {
                null
            }
            DiagnosticsLogCollector.shared.info(
                "FastPath",
                "启动离线任务: ${pipeline.effectiveDisplayName()} (id=${pipeline.id}, loops=${pipeline.runPolicy.maxLoops}, mins=${pipeline.runPolicy.maxDurationMinutes}, onError=${pipeline.runPolicy.onErrorPolicy})"
            )
            _state.update {
                it.copy(
                    isFastPathRunning = true,
                    activePipelineId = pipeline.id,
                    lastError = null,
                    snapshotRevision = it.snapshotRevision + 1L
                )
            }
            overlayController.updateError(null)
            refreshSnapshotsForPipeline(pipeline.id)
            refreshOverlayPipelines()
            syncOverlayRuntimeVisuals()
            pipelineExecutor.start(pipeline)
        } catch (err: Exception) {
            activeLoopProgressLabel = null
            _state.update { it.copy(isFastPathRunning = false) }
            refreshOverlayPipelines()
            reportThrowable(err, "启动 Fast Path 失败")
        }
    }

    private fun stopFastPath() {
        activeLoopProgressLabel = null
        pipelineExecutor.stop()
        DiagnosticsLogCollector.shared.info("FastPath", "已手动停止离线任务")
        _state.update { it.copy(isFastPathRunning = false) }
        refreshOverlayPipelines()
        updateStatus("Fast Path 已停止")
    }

    private suspend fun executeAutoVisionRecover(failure: PipelineExecutionFailure): Boolean {
        val rawCfg = loadConfigSafely("自动视觉恢复")
        val knownSecrets = rawCfg?.let { DiagnosticsLogCollector.collectKnownSecrets(it) }.orEmpty()
        DiagnosticsLogCollector.shared.warn(
            "AutoVisionRecover",
            "节点 ${failure.failedNodeId} 异常(${failure.reason})，触发自动视觉恢复",
            knownSecrets
        )
        return try {
            val cfg = configStore.loadValidatedOrThrow()
            val bmpFrame = failure.frame as? BitmapPipelineFrame
                ?: throw IllegalStateException("自动视觉恢复缺少有效画面帧")
            val jpegCopy = bmpFrame.to720pBitmapCopy()
            val screenshotB64 = try {
                val baos = ByteArrayOutputStream()
                if (!jpegCopy.compress(Bitmap.CompressFormat.JPEG, 85, baos)) {
                    throw IllegalStateException("自动视觉恢复截图编码失败")
                }
                Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
            } finally {
                if (!jpegCopy.isRecycled) {
                    jpegCopy.recycle()
                }
            }

            val intentText = buildString {
                append("离线任务「${failure.pipeline.effectiveDisplayName()}」在节点「${failure.failedNodeId}」异常暂停。")
                append("失败原因：${failure.reason}。")
                append("请判断当前画面是否存在弹窗、遮挡或可点击的恢复按钮，给出一次性恢复动作；若无法自动处理请返回 need_manual_pin 或 take_over。")
            }
            val decision = openAiClient.decideNextAction(
                config = cfg,
                screenshotBase64Jpeg = screenshotB64,
                userIntent = intentText,
                historySummary = "pipeline=${failure.pipeline.id}, failedNode=${failure.failedNodeId}",
                uiTreeSummary = failure.a11ySnapshot?.toCompactPromptSummary().orEmpty()
            )

            val executor = GameAccessibilityService.instance?.gestureExecutor
            val viewport = currentViewport()
            when (decision.actionType()) {
                VlmActionType.TAP -> {
                    val box = decision.targetBoxOrNull() ?: return false
                    if (executor == null) return false
                    val pt = NormalizedPoint(
                        x = ((box.x1 + box.x2) / 2).coerceIn(0, 1000),
                        y = ((box.y1 + box.y2) / 2).coerceIn(0, 1000)
                    )
                    val normBox = box.toNormalizedBox("AI 自动恢复")
                    overlayController.showBoxes(listOf(normBox))
                    val ok = executor.tap(pt, viewport, targetClampBox = normBox)
                    overlayController.showBoxes(emptyList())
                    DiagnosticsLogCollector.shared.info(
                        "AutoVisionRecover",
                        "执行一次性 tap(${pt.x}, ${pt.y}) ok=$ok: ${decision.thought}",
                        knownSecrets
                    )
                    ok
                }
                VlmActionType.SWIPE -> {
                    val startBox = decision.targetBoxOrNull() ?: return false
                    val endBox = decision.endBoxOrNull() ?: return false
                    if (executor == null) return false
                    val startPt = NormalizedPoint(
                        x = ((startBox.x1 + startBox.x2) / 2).coerceIn(0, 1000),
                        y = ((startBox.y1 + startBox.y2) / 2).coerceIn(0, 1000)
                    )
                    val endPt = NormalizedPoint(
                        x = ((endBox.x1 + endBox.x2) / 2).coerceIn(0, 1000),
                        y = ((endBox.y1 + endBox.y2) / 2).coerceIn(0, 1000)
                    )
                    val ok = executor.swipe(startPt, endPt, viewport)
                    DiagnosticsLogCollector.shared.info(
                        "AutoVisionRecover",
                        "执行一次性 swipe ok=$ok: ${decision.thought}",
                        knownSecrets
                    )
                    ok
                }
                VlmActionType.BACK -> {
                    if (executor == null) return false
                    val ok = executor.back()
                    DiagnosticsLogCollector.shared.info(
                        "AutoVisionRecover",
                        "执行一次性 back ok=$ok: ${decision.thought}",
                        knownSecrets
                    )
                    ok
                }
                VlmActionType.WAIT -> {
                    val waitMs = decision.waitMs.coerceIn(100L, 10_000L)
                    delay(waitMs)
                    DiagnosticsLogCollector.shared.info(
                        "AutoVisionRecover",
                        "执行一次性 wait(${waitMs}ms): ${decision.thought}",
                        knownSecrets
                    )
                    true
                }
                VlmActionType.DONE -> {
                    DiagnosticsLogCollector.shared.info(
                        "AutoVisionRecover",
                        "视觉模型判定页面已恢复 (done): ${decision.thought}",
                        knownSecrets
                    )
                    true
                }
                VlmActionType.REPLY -> {
                    DiagnosticsLogCollector.shared.warn(
                        "AutoVisionRecover",
                        "自动恢复阶段返回文本回复 (${decision.reply.orEmpty()}), 转人工处理",
                        knownSecrets
                    )
                    false
                }
                VlmActionType.NEED_MANUAL_PIN, VlmActionType.TAKE_OVER -> {
                    DiagnosticsLogCollector.shared.warn(
                        "AutoVisionRecover",
                        "自动恢复请求人工介入 (${decision.action}): ${decision.thought}",
                        knownSecrets
                    )
                    false
                }
                VlmActionType.READ_PLAYBOOK -> {
                    DiagnosticsLogCollector.shared.warn(
                        "AutoVisionRecover",
                        "自动恢复阶段不支持 read_playbook，转人工处理",
                        knownSecrets
                    )
                    false
                }
                VlmActionType.CALL_SHORTCUT -> {
                    DiagnosticsLogCollector.shared.warn(
                        "AutoVisionRecover",
                        "自动恢复阶段不支持 call_shortcut，转人工处理",
                        knownSecrets
                    )
                    false
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (err: Exception) {
            DiagnosticsLogCollector.shared.error(
                "AutoVisionRecover",
                "自动视觉恢复失败，转挂起人工处理: ${err.message}",
                knownSecrets
            )
            false
        }
    }

    private fun refreshOverlayPipelines() {
        val pipelines = try {
            pipelineRepository.listAll()
        } catch (err: Exception) {
            if (BuildConfig.DEBUG) {
                Log.w(TAG, "刷新悬浮窗任务列表失败: ${err.message}", err)
            }
            emptyList()
        }
        val runningId = _state.value.activePipelineId
        val isRunning = _state.value.isFastPathRunning
        val items = pipelines.map { pipe ->
            OverlayPipelineItem(
                id = pipe.id,
                displayName = pipe.effectiveDisplayName(),
                sceneLabel = resolvePipelineSceneLabel(pipe),
                isRunning = isRunning && runningId == pipe.id
            )
        }
        overlayController.updateAvailablePipelines(items)
    }

    private fun resolvePipelineSceneLabel(pipe: PipelinePackage): String = pipe.sceneTypeLabel()

    private fun syncOverlayRuntimeVisuals() {
        val state = _state.value
        val waitingHuman = state.isWaitingTakeOver ||
            state.isAnnotationMode ||
            orchestrator.isWaitingForManualPin ||
            orchestrator.isWaitingForTakeOver ||
            pendingPatchProposal != null
        val hasError = !state.lastError.isNullOrBlank() || pendingTimeoutSnapshot != null
        val isRunning = state.isFastPathRunning ||
            orchestrator.isRunning ||
            state.isVoiceListening ||
            state.isRecording

        val lampState = when {
            waitingHuman -> CapsuleLampState.WAITING_HUMAN
            hasError -> CapsuleLampState.ERROR
            isRunning -> CapsuleLampState.RUNNING
            else -> CapsuleLampState.IDLE
        }
        val stepCount = demonstrationRecorder.currentStepCount
        val stateBadge = when {
            state.isWaitingTakeOver || orchestrator.isWaitingForTakeOver -> "等待人工接管"
            state.isAnnotationMode || orchestrator.isWaitingForManualPin -> "等待手动标点"
            pendingPatchProposal != null -> "待确认热修"
            hasError -> "异常暂停"
            state.isRecording -> "录制中 · 第 ${stepCount} 步"
            state.isFastPathRunning -> activeLoopProgressLabel?.let { "任务运行 · $it" } ?: "任务运行中"
            orchestrator.isRunning -> "AI 代操"
            state.isVoiceListening -> "语音监听中"
            else -> "待命中"
        }
        overlayController.updateCapsuleLampState(lampState)
        overlayController.updateStateBadge(stateBadge)
        overlayController.updateRecordingState(state.isRecording, stepCount)
    }

    private fun setAnnotationMode(enabled: Boolean) {
        if (!enabled) {
            overlayController.showManualPinPrompt(null)
        }
        overlayController.setAnnotationMode(enabled)
        _state.update {
            it.copy(
                isAnnotationMode = enabled,
                statusText = if (enabled) "标点模式：请点击目标位置" else "已退出标点模式"
            )
        }
        overlayController.updateStatus(if (enabled) "请在屏幕上点选目标" else "待命")
        overlayController.updateIntentBanner(
            if (enabled) "标点模式：请点选目标" else "待命",
            isError = false
        )
        syncOverlayRuntimeVisuals()
    }

    private fun resumeAfterTakeOver() {
        clearTakeOverUi()
        val resumed = orchestrator.resumeAfterTakeOver()
        if (resumed) {
            updateStatus("人工接管已完成，继续自动执行")
        }
    }

    private fun handleManualAnnotationPoint(point: NormalizedPoint) {
        setAnnotationMode(false)
        if (orchestrator.isWaitingForManualPin && orchestrator.submitManualPinPoint(point)) {
            return
        }
        val box = NormalizedBox(
            x1 = (point.x - 30).coerceAtLeast(0),
            y1 = (point.y - 30).coerceAtLeast(0),
            x2 = (point.x + 30).coerceAtMost(1000),
            y2 = (point.y + 30).coerceAtMost(1000),
            label = "人工标点 (${point.x}, ${point.y})"
        )
        overlayController.showBoxes(listOf(box))

        serviceScope.launch {
            try {
                // Allow WindowManager to restore FLAG_NOT_TOUCHABLE before dispatching tap.
                delay(50L)
                if (captureManager.isReady) {
                    val before = captureCleanBitmap()
                    orchestrator.handleManualAnnotationFallback(
                        point = point,
                        intentText = _state.value.transcriptText,
                        beforeBitmap = before
                    )
                } else {
                    val accessibility = GameAccessibilityService.instance
                        ?: throw IllegalStateException("无障碍服务未开启，无法穿透补点。")
                    val ok = accessibility.gestureExecutor.tap(point, currentViewport())
                    if (!ok) throw IllegalStateException("无障碍手势执行失败 (${point.x}, ${point.y})")
                    updateStatus("已穿透补点 (${point.x}, ${point.y})")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (err: Exception) {
                reportThrowable(err, "手动标点执行失败")
            }
        }
    }

    private fun resolveAppDisplayName(pkg: String): String {
        return try {
            val info = packageManager.getApplicationInfo(pkg, 0)
            packageManager.getApplicationLabel(info).toString().trim().ifEmpty { pkg }
        } catch (_: Exception) {
            pkg
        }
    }

    private fun loadConfigSafely(operation: String) = try {
        configStore.load()
    } catch (err: Exception) {
        Log.w(TAG, "读取配置失败（$operation），暂用安全默认策略: ${err.message}", err)
        null
    }

    private fun loadKillSwitchModeSafely(): KillSwitchTriggerMode {
        return loadConfigSafely("急停快捷键")?.killSwitchTriggerMode
            ?: KillSwitchTriggerMode.VOLUME_DOWN_LONG_PRESS
    }

    private fun updateStatus(message: String) {
        _state.update { it.copy(statusText = message) }
        overlayController.updateStatus(message)
        overlayController.updateIntentBanner(message, isError = false)
        syncOverlayRuntimeVisuals()
    }

    private fun reportThrowable(err: Throwable, fallbackMessage: String) {
        val knownSecrets = loadConfigSafely("脱敏错误日志")?.let {
            DiagnosticsLogCollector.collectKnownSecrets(it)
        }.orEmpty()
        val message = when (err) {
            is FlagSecureException -> "FLAG_SECURE 拦截：${err.message ?: "目标窗口禁止截屏"}"
            else -> err.message ?: fallbackMessage
        }
        DiagnosticsLogCollector.shared.error("Runtime", message, knownSecrets)
        reportError(message)
    }

    private fun reportError(message: String) {
        if (BuildConfig.DEBUG) {
            android.util.Log.e(TAG, message)
        }
        _state.update { it.copy(lastError = message, statusText = "错误：$message") }
        overlayController.updateError(message)
        overlayController.updateStatus("错误：$message")
        overlayController.updateIntentBanner("错误：$message", isError = true)
        syncOverlayRuntimeVisuals()
    }

    private fun activeWindowManager(): WindowManager {
        return (GameAccessibilityService.instance?.getSystemService(Context.WINDOW_SERVICE) as? WindowManager)
            ?: (getSystemService(Context.WINDOW_SERVICE) as WindowManager)
    }

    private fun queryScreenSafeInsets(): ScreenInsets {
        val wm = activeWindowManager()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val rawInsets = wm.currentWindowMetrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
            )
            return ScreenInsets(
                top = rawInsets.top.coerceAtLeast(0),
                bottom = rawInsets.bottom.coerceAtLeast(0),
                left = rawInsets.left.coerceAtLeast(0),
                right = rawInsets.right.coerceAtLeast(0)
            )
        }
        val statusBarResId = resources.getIdentifier("status_bar_height", "dimen", "android")
        val statusBarHeight = if (statusBarResId > 0) {
            resources.getDimensionPixelSize(statusBarResId).coerceAtLeast(0)
        } else {
            0
        }
        return ScreenInsets(top = statusBarHeight)
    }

    private fun queryScreenMetrics(): Triple<Int, Int, Int> {
        val wm = activeWindowManager()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            val density = (GameAccessibilityService.instance ?: this).resources.configuration.densityDpi
            Triple(bounds.width(), bounds.height(), density)
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)
            Triple(metrics.widthPixels, metrics.heightPixels, metrics.densityDpi)
        }
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "灵指运行服务",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "用于保持灵指悬浮助手与智能操作前台稳定运行"
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(content: String): Notification {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentTitle("灵指")
            .setContentText(content)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val allowBg = loadConfigSafely("划掉后台策略")?.allowBackgroundAfterSwipeKill ?: false
        DiagnosticsLogCollector.shared.info("Service", "后台任务卡片被划掉 (allowBackground=$allowBg)")
        modelLifecycleManager.onTaskRemoved(allowBackgroundAfterSwipeKill = allowBg) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
        super.onTaskRemoved(rootIntent)
    }

    private fun clearPendingTimeoutSnapshot() {
        pendingTimeoutSnapshot?.screenshot?.let { bmp ->
            if (!bmp.isRecycled) bmp.recycle()
        }
        pendingTimeoutSnapshot = null
    }

    override fun onDestroy() {
        activeInstance = null
        activeLoopProgressLabel = null
        DiagnosticsLogCollector.shared.info("Service", "灵指前台服务已停止销毁")
        GameAccessibilityService.registerForegroundPackageListener(null)
        GameAccessibilityService.registerScreenConfigurationListener(null)
        GameAccessibilityService.registerKillSwitchHandler(null)
        GameAccessibilityService.registerOverlayHost(null, null, null)
        demonstrationRecorder.setOnStepRecordedListener(null)
        idleEvictionJob?.cancel()
        idleEvictionJob = null
        cancelInFlightSelfHealing()
        pendingPatchProposal = null
        pipelineExecutor.stop()
        orchestrator.clearConversation()
        modelLifecycleManager.releaseAll()
        overlayController.destroy()
        captureManager.release()
        serviceScope.cancel()
        _state.update {
            it.copy(
                isServiceRunning = false,
                isCaptureReady = false,
                isProjectionReady = false,
                isAnnotationMode = false,
                isWaitingTakeOver = false,
                isVoiceListening = false,
                isRecording = false,
                isFastPathRunning = false,
                pendingPatchSummary = null,
                statusText = "已停止"
            )
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "AgentForegroundService"
        private const val CHANNEL_ID = "agent_foreground_service_v1"
        private const val NOTIFICATION_ID = 1001

        const val ACTION_START_AGENT = "com.gameagent.assistant.ACTION_START_AGENT"
        const val ACTION_START_PROJECTION = "com.gameagent.assistant.ACTION_START_PROJECTION"
        const val ACTION_TOGGLE_VOICE = "com.gameagent.assistant.ACTION_TOGGLE_VOICE"
        const val ACTION_SUBMIT_COMMAND = "com.gameagent.assistant.ACTION_SUBMIT_COMMAND"
        const val ACTION_START_FAST_PATH = "com.gameagent.assistant.ACTION_START_FAST_PATH"
        const val ACTION_STOP_FAST_PATH = "com.gameagent.assistant.ACTION_STOP_FAST_PATH"
        const val ACTION_CONFIRM_HOT_PATCH = "com.gameagent.assistant.ACTION_CONFIRM_HOT_PATCH"
        const val ACTION_DISCARD_HOT_PATCH = "com.gameagent.assistant.ACTION_DISCARD_HOT_PATCH"
        const val ACTION_ROLLBACK_PIPELINE = "com.gameagent.assistant.ACTION_ROLLBACK_PIPELINE"
        const val ACTION_SYNC_THEME = "com.gameagent.assistant.ACTION_SYNC_THEME"
        const val ACTION_STOP_SERVICE = "com.gameagent.assistant.ACTION_STOP_SERVICE"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"
        const val EXTRA_COMMAND_TEXT = "extra_command_text"
        const val EXTRA_PIPELINE_ID = "extra_pipeline_id"
        const val EXTRA_SNAPSHOT_ID = "extra_snapshot_id"
        const val EXTRA_THEME_MODE = "extra_theme_mode"

        @Volatile
        private var activeInstance: AgentForegroundService? = null

        private val _state = MutableStateFlow(AgentRuntimeState())
        val state: StateFlow<AgentRuntimeState> = _state.asStateFlow()

        fun updateKillSwitchHintIfRunning(mode: KillSwitchTriggerMode) {
            activeInstance?.overlayController?.updateKillSwitchHint(mode.displayName)
        }

        fun updateVadConfigIfRunning(speechThreshold: Float, silenceDurationMs: Int) {
            val hangoverFrames = (silenceDurationMs / 32).coerceAtLeast(1)
            activeInstance?.vadEngine?.updateConfig(speechThreshold, hangoverFrames)
        }

        fun updateVoiceModeIfRunning(mode: VoiceMode) {
            activeInstance?.applyVoiceModeChange(mode)
        }

        fun resetSpeechRecognizerIfRunning() {
            activeInstance?.invalidateActiveRecognizer()
        }

        fun refreshPipelinesIfRunning() {
            activeInstance?.refreshOverlayPipelines()
        }

        fun updateTouchProfileIfRunning(profile: HumanizedTouchProfile) {
            activeInstance?.applyTouchProfileChange(profile)
        }

        fun updateThemeModeIfRunning(mode: ThemeMode): Boolean {
            val instance = activeInstance ?: return false
            instance.applyThemeModeChange(mode)
            return true
        }

        fun refreshAppMemoryIfRunning(packageName: String) {
            val instance = activeInstance ?: return
            val cleanPkg = packageName.trim()
            if (cleanPkg.isEmpty()) return
            runCatching {
                instance.appMemoryStore.refreshPackage(cleanPkg)
                instance.utgStore.refreshPackage(cleanPkg)
                instance.shortcutStore.refreshPackage(cleanPkg)
                DiagnosticsLogCollector.shared.info("MemoryArchive", "已同步刷新应用记忆: $cleanPkg")
            }.onFailure { err ->
                DiagnosticsLogCollector.shared.warn("MemoryArchive", "刷新应用记忆失败 ($cleanPkg): ${err.message}")
            }
        }
    }
}
