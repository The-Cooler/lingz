package com.gameagent.assistant.ui

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.gameagent.assistant.core.assets.ModelAssetDownloader
import com.gameagent.assistant.core.config.AppConfig
import com.gameagent.assistant.core.config.AppConfigStore
import com.gameagent.assistant.core.config.AppConfigValidator
import com.gameagent.assistant.core.config.ConfigValidationException
import com.gameagent.assistant.core.config.ModelEndpointConfig
import com.gameagent.assistant.core.config.ThemeMode
import com.gameagent.assistant.core.config.VoiceMode
import com.gameagent.assistant.core.config.resolveIsDarkTheme
import com.gameagent.assistant.core.diagnostics.DiagnosticsLogCollector
import com.gameagent.assistant.core.memory.AppMemoryStore
import com.gameagent.assistant.core.memory.AppMemoryUiSummary
import com.gameagent.assistant.core.memory.PlaybookArchiveException
import com.gameagent.assistant.core.memory.PlaybookExportResult
import com.gameagent.assistant.core.memory.PlaybookImportConflictStrategy
import com.gameagent.assistant.core.memory.PlaybookImportResult
import com.gameagent.assistant.core.memory.PlaybookPackageArchive
import com.gameagent.assistant.core.memory.PlaybookPackageInspection
import com.gameagent.assistant.core.memory.PrivacySanitizer
import com.gameagent.assistant.core.memory.SensitiveAppBlacklist
import com.gameagent.assistant.core.network.OpenAiCompatibleClient
import java.io.File
import com.gameagent.assistant.core.patch.HotPatchManager
import com.gameagent.assistant.core.pipeline.PipelineArchiveException
import com.gameagent.assistant.core.pipeline.PipelinePackage
import com.gameagent.assistant.core.pipeline.PipelinePackageArchive
import com.gameagent.assistant.core.pipeline.PipelineRepository
import com.gameagent.assistant.core.pipeline.PipelineRunPolicy
import com.gameagent.assistant.core.pipeline.TrajectoryCompiler
import com.gameagent.assistant.service.accessibility.GameAccessibilityService
import com.gameagent.assistant.service.agent.DemonstrationRecorder
import com.gameagent.assistant.service.capture.AgentForegroundService
import com.gameagent.assistant.service.capture.ScreenCaptureRouteResolver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

class MainActivity : ComponentActivity() {

    private val configStore by lazy { AppConfigStore(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val startupConfigPair = remember {
                try {
                    configStore.load() to null
                } catch (err: Exception) {
                    AppConfig() to "读取本地配置失败：${err.message}"
                }
            }
            var activeThemeMode by remember { mutableStateOf(startupConfigPair.first.themeMode) }
            val systemDark = isSystemInDarkTheme()
            val isDarkTheme = resolveIsDarkTheme(activeThemeMode, systemDark)

            LingZhiTheme(darkTheme = isDarkTheme) {
                SystemBarsThemeEffect(darkTheme = isDarkTheme)
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    LingZhiApp(
                        configStore = configStore,
                        initialConfig = startupConfigPair.first,
                        initialConfigLoadError = startupConfigPair.second,
                        themeMode = activeThemeMode,
                        onThemeModeChanged = { activeThemeMode = it }
                    )
                }
            }
        }
    }
}

private enum class FeedbackActionTarget {
    MODEL_CENTER,
    MODEL_CENTER_ENABLE_VISION,
    ACCESSIBILITY,
    NOTIFICATION,
    AUDIO
}

@Composable
private fun LingZhiApp(
    configStore: AppConfigStore,
    initialConfig: AppConfig,
    initialConfigLoadError: String?,
    themeMode: ThemeMode,
    onThemeModeChanged: (ThemeMode) -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val runtimeState by AgentForegroundService.state.collectAsState()
    val coroutineScope = rememberCoroutineScope()

    val openAiClient = remember { OpenAiCompatibleClient() }
    val assetDownloader = remember { ModelAssetDownloader(context) }
    val modelStoreDownloadState = remember { ModelStoreDownloadState() }
    val recorder = remember { DemonstrationRecorder(context) }
    val pipelineRepo = remember { PipelineRepository(context) }
    val pipelineArchive = remember { PipelinePackageArchive(pipelineRepo) }
    val appMemoryRootDir = remember { File(context.filesDir, "app_memory") }
    val appMemoryStore = remember { AppMemoryStore(appMemoryRootDir) }
    val playbookArchive = remember {
        PlaybookPackageArchive(
            appMemoryRootDir = appMemoryRootDir,
            appMemoryStore = appMemoryStore,
            onPackageImported = { pkg ->
                AgentForegroundService.refreshAppMemoryIfRunning(pkg)
            }
        )
    }
    val compiler = remember {
        TrajectoryCompiler(
            demonstrationRecorder = recorder,
            pipelineRepository = pipelineRepo,
            openAiClient = openAiClient
        )
    }
    val hotPatchManager = remember {
        HotPatchManager(pipelineRepo, openAiClient)
    }

    var assetRefreshTick by remember { mutableIntStateOf(0) }
    val sessions = remember(assetRefreshTick) { recorder.listSessions() }
    val pipelines = remember(assetRefreshTick, runtimeState.snapshotRevision) { pipelineRepo.listAll() }
    val appMemories = remember(assetRefreshTick) { appMemoryStore.listAppMemorySummaries() }
    val snapshotRecordsByPipeline = remember(pipelines, assetRefreshTick, runtimeState.snapshotRevision) {
        pipelines.associate { pipe -> pipe.id to pipelineRepo.listSnapshotRecords(pipe.id) }
    }

    var permissions by remember { mutableStateOf(readPermissions(context)) }
    var feedbackError by remember { mutableStateOf<String?>(initialConfigLoadError) }
    var feedbackSuccess by remember { mutableStateOf<String?>(null) }
    var feedbackActionTarget by remember { mutableStateOf<FeedbackActionTarget?>(null) }
    var selectedTab by remember { mutableStateOf(MainTab.WORKBENCH) }
    var pendingAutoRunPipelineId by remember { mutableStateOf<String?>(null) }
    var pendingExportPipelineId by remember { mutableStateOf<String?>(null) }
    var pendingExportPlaybookPackage by remember { mutableStateOf<String?>(null) }
    var privacyBlockedExportState by remember {
        mutableStateOf<Pair<AppMemoryUiSummary, List<PrivacySanitizer.PrivacyFinding>>?>(null)
    }
    var pendingImportPlaybookConflict by remember {
        mutableStateOf<Pair<Uri, PlaybookPackageInspection>?>(null)
    }
    var isCompilingSession by remember { mutableStateOf(false) }

    var savedConfig by remember { mutableStateOf(initialConfig) }
    var onboardingCompleted by remember { mutableStateOf(initialConfig.onboardingCompleted) }
    var showOnboarding by remember { mutableStateOf(!initialConfig.onboardingCompleted) }

    var mainBaseUrl by remember { mutableStateOf(initialConfig.mainModel.baseUrl) }
    var mainApiKey by remember { mutableStateOf(initialConfig.mainModel.apiKey) }
    var mainModel by remember { mutableStateOf(initialConfig.mainModel.model) }
    var mainSupportsVision by remember { mutableStateOf(initialConfig.mainModel.supportsVision) }

    var visionModelEnabled by remember { mutableStateOf(initialConfig.visionModelEnabled) }
    var groundingBaseUrl by remember { mutableStateOf(initialConfig.groundingModel.baseUrl) }
    var groundingApiKey by remember { mutableStateOf(initialConfig.groundingModel.apiKey) }
    var groundingModel by remember { mutableStateOf(initialConfig.groundingModel.model) }
    var groundingSupportsVision by remember { mutableStateOf(initialConfig.groundingModel.supportsVision) }
    var compactActionProtocolEnabled by remember { mutableStateOf(initialConfig.compactActionProtocolEnabled) }
    var focusModelCenterInferenceSignal by remember { mutableIntStateOf(0) }

    var voiceMode by remember { mutableStateOf(initialConfig.voiceMode) }
    var asrProvider by remember { mutableStateOf(initialConfig.asrProvider) }
    var dashscopeWsEndpoint by remember { mutableStateOf(initialConfig.dashscopeWsEndpoint) }
    var dashscopeApiKey by remember { mutableStateOf(initialConfig.dashscopeApiKey) }
    var dashscopeModel by remember { mutableStateOf(initialConfig.dashscopeModel) }
    var whisperEndpoint by remember { mutableStateOf(initialConfig.whisperEndpoint) }
    var whisperApiKey by remember { mutableStateOf(initialConfig.whisperApiKey) }
    var whisperModel by remember { mutableStateOf(initialConfig.whisperModel) }
    var enableAec by remember { mutableStateOf(initialConfig.enableAec) }
    var vadSpeechThreshold by remember { mutableFloatStateOf(initialConfig.vadSpeechThreshold) }
    var vadSilenceDurationMs by remember { mutableIntStateOf(initialConfig.vadSilenceDurationMs) }
    var killSwitchTriggerMode by remember { mutableStateOf(initialConfig.killSwitchTriggerMode) }
    var allowBackgroundAfterSwipeKill by remember { mutableStateOf(initialConfig.allowBackgroundAfterSwipeKill) }
    var humanizedTouchProfile by remember { mutableStateOf(initialConfig.humanizedTouchProfile) }
    val sherpaDownloadUrl = initialConfig.sherpaDownloadUrl
    var sensitiveAppBlacklist by remember { mutableStateOf(initialConfig.sensitiveAppBlacklist) }

    val requiresMediaProjection = remember {
        ScreenCaptureRouteResolver.requiresMediaProjection(Build.VERSION.SDK_INT)
    }

    fun resetDraftsFromSaved(target: AppConfig = savedConfig) {
        mainBaseUrl = target.mainModel.baseUrl
        mainApiKey = target.mainModel.apiKey
        mainModel = target.mainModel.model
        mainSupportsVision = target.mainModel.supportsVision
        visionModelEnabled = target.visionModelEnabled
        groundingBaseUrl = target.groundingModel.baseUrl
        groundingApiKey = target.groundingModel.apiKey
        groundingModel = target.groundingModel.model
        groundingSupportsVision = target.groundingModel.supportsVision
        compactActionProtocolEnabled = target.compactActionProtocolEnabled
        voiceMode = target.voiceMode
        asrProvider = target.asrProvider
        dashscopeWsEndpoint = target.dashscopeWsEndpoint
        dashscopeApiKey = target.dashscopeApiKey
        dashscopeModel = target.dashscopeModel
        whisperEndpoint = target.whisperEndpoint
        whisperApiKey = target.whisperApiKey
        whisperModel = target.whisperModel
        enableAec = target.enableAec
        vadSpeechThreshold = target.vadSpeechThreshold
        vadSilenceDurationMs = target.vadSilenceDurationMs
        killSwitchTriggerMode = target.killSwitchTriggerMode
        allowBackgroundAfterSwipeKill = target.allowBackgroundAfterSwipeKill
        humanizedTouchProfile = target.humanizedTouchProfile
        sensitiveAppBlacklist = target.sensitiveAppBlacklist
        onThemeModeChanged(target.themeMode)
    }

    fun buildCandidateConfig(completedOnboarding: Boolean = onboardingCompleted): AppConfig = AppConfig(
        mainModel = ModelEndpointConfig(
            baseUrl = mainBaseUrl,
            apiKey = mainApiKey,
            model = mainModel,
            supportsVision = mainSupportsVision
        ),
        visionModelEnabled = visionModelEnabled,
        groundingModel = ModelEndpointConfig(
            baseUrl = groundingBaseUrl,
            apiKey = groundingApiKey,
            model = groundingModel,
            supportsVision = groundingSupportsVision
        ),
        voiceMode = voiceMode,
        asrProvider = asrProvider,
        dashscopeWsEndpoint = dashscopeWsEndpoint,
        dashscopeApiKey = dashscopeApiKey,
        dashscopeModel = dashscopeModel,
        whisperEndpoint = whisperEndpoint,
        whisperApiKey = whisperApiKey,
        whisperModel = whisperModel,
        enableAec = enableAec,
        vadSpeechThreshold = vadSpeechThreshold,
        vadSilenceDurationMs = vadSilenceDurationMs,
        killSwitchTriggerMode = killSwitchTriggerMode,
        allowBackgroundAfterSwipeKill = allowBackgroundAfterSwipeKill,
        humanizedTouchProfile = humanizedTouchProfile,
        onboardingCompleted = completedOnboarding,
        sherpaDownloadUrl = sherpaDownloadUrl,
        sensitiveAppBlacklist = sensitiveAppBlacklist,
        compactActionProtocolEnabled = compactActionProtocolEnabled,
        themeMode = themeMode
    )

    fun saveValidatedConfig(showSuccessBanner: Boolean = true): String? {
        val candidate = buildCandidateConfig()
        return try {
            AppConfigValidator.validateOrThrow(candidate)
            configStore.save(candidate)
            savedConfig = configStore.load()
            resetDraftsFromSaved(savedConfig)
            GameAccessibilityService.updateKillSwitchTriggerMode(candidate.killSwitchTriggerMode)
            GameAccessibilityService.updateHumanizedTouchProfile(candidate.humanizedTouchProfile)
            AgentForegroundService.updateTouchProfileIfRunning(candidate.humanizedTouchProfile)
            AgentForegroundService.updateKillSwitchHintIfRunning(candidate.killSwitchTriggerMode)
            AgentForegroundService.updateVadConfigIfRunning(
                candidate.vadSpeechThreshold,
                candidate.vadSilenceDurationMs
            )
            AgentForegroundService.updateVoiceModeIfRunning(candidate.voiceMode)
            AgentForegroundService.updateThemeModeIfRunning(candidate.themeMode)
            AgentForegroundService.resetSpeechRecognizerIfRunning()
            feedbackActionTarget = null
            feedbackError = null
            if (showSuccessBanner) {
                feedbackSuccess = "配置已加密保存。"
            }
            null
        } catch (err: Exception) {
            val msg = err.message ?: "配置校验失败"
            feedbackActionTarget = null
            feedbackSuccess = null
            feedbackError = msg
            msg
        }
    }

    fun saveVadParamsOnly() {
        try {
            configStore.saveVadParams(vadSpeechThreshold, vadSilenceDurationMs)
            savedConfig = savedConfig.copy(
                vadSpeechThreshold = vadSpeechThreshold,
                vadSilenceDurationMs = vadSilenceDurationMs
            )
            AgentForegroundService.updateVadConfigIfRunning(vadSpeechThreshold, vadSilenceDurationMs)
            feedbackActionTarget = null
            feedbackError = null
            feedbackSuccess = "语音灵敏度与断句参数已保存（阈值 ${String.format(Locale.US, "%.2f", vadSpeechThreshold)}，断句 ${vadSilenceDurationMs} ms）。"
        } catch (err: Exception) {
            feedbackActionTarget = null
            feedbackSuccess = null
            feedbackError = err.message ?: "语音参数保存失败"
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                permissions = readPermissions(context)
                assetRefreshTick++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val audioPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { permissions = readPermissions(context) }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { permissions = readPermissions(context) }

    val importZipLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        coroutineScope.launch {
            try {
                val imported = withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.use { stream ->
                        pipelineArchive.importFromZip(stream)
                    } ?: throw PipelineArchiveException("无法读取所选压缩包文件。")
                }
                DiagnosticsLogCollector.shared.info(
                    "Archive",
                    "已导入任务包: ${imported.effectiveDisplayName()} (id=${imported.id})"
                )
                assetRefreshTick++
                AgentForegroundService.refreshPipelinesIfRunning()
                feedbackActionTarget = null
                feedbackError = null
                feedbackSuccess = "已导入任务包：${imported.effectiveDisplayName()}"
            } catch (e: CancellationException) {
                throw e
            } catch (err: Exception) {
                DiagnosticsLogCollector.shared.warn("Archive", "导入任务包失败: ${err.message}")
                feedbackActionTarget = null
                feedbackSuccess = null
                feedbackError = err.message ?: "导入任务包失败，请检查是否为合法的灵指 .zip 任务包"
            }
        }
    }

    val exportZipLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        val pipeId = pendingExportPipelineId
        pendingExportPipelineId = null
        if (uri == null || pipeId.isNullOrBlank()) return@rememberLauncherForActivityResult
        coroutineScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        pipelineArchive.exportToZip(pipeId, out)
                    } ?: throw PipelineArchiveException("无法创建目标导出文件。")
                }
                DiagnosticsLogCollector.shared.info("Archive", "已导出任务包: id=$pipeId")
                feedbackActionTarget = null
                feedbackError = null
                feedbackSuccess = "任务包已导出保存为 .zip，可直接分享给好友导入使用。"
            } catch (e: CancellationException) {
                throw e
            } catch (err: Exception) {
                DiagnosticsLogCollector.shared.warn("Archive", "导出任务包失败: ${err.message}")
                feedbackActionTarget = null
                feedbackSuccess = null
                feedbackError = err.message ?: "导出任务包失败"
            }
        }
    }

    fun executePlaybookImportWithStrategy(
        uri: Uri,
        strategy: PlaybookImportConflictStrategy
    ) {
        coroutineScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.use { stream ->
                        playbookArchive.importZip(stream, strategy)
                    } ?: throw PlaybookArchiveException("无法读取所选攻略包文件。")
                }
                when (result) {
                    is PlaybookImportResult.Imported -> {
                        DiagnosticsLogCollector.shared.info(
                            "MemoryArchive",
                            "已导入应用攻略包: ${result.packageName}, strategy=${result.strategyApplied}"
                        )
                        assetRefreshTick++
                        selectedTab = MainTab.TASK_LIBRARY
                        feedbackActionTarget = null
                        feedbackError = null
                        feedbackSuccess = when (result.strategyApplied) {
                            PlaybookImportConflictStrategy.SMART_MERGE ->
                                "已智能合并「${result.appDisplayName}」攻略包（共 ${result.playbookCount} 篇攻略、${result.tipCount} 条提示）。"
                            PlaybookImportConflictStrategy.OVERWRITE_WITH_SNAPSHOT ->
                                "已先自动备份旧版记忆并覆盖导入「${result.appDisplayName}」攻略包（共 ${result.playbookCount} 篇攻略）。"
                            PlaybookImportConflictStrategy.CANCEL, null ->
                                "已成功导入「${result.appDisplayName}」攻略包（共 ${result.playbookCount} 篇攻略、${result.tipCount} 条提示）。"
                        }
                    }
                    is PlaybookImportResult.Cancelled -> {
                        feedbackActionTarget = null
                        feedbackError = null
                        feedbackSuccess = "已取消导入，本机原有记忆未作任何改动。"
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (err: Exception) {
                DiagnosticsLogCollector.shared.warn("MemoryArchive", "导入攻略包失败: ${err.message}")
                feedbackActionTarget = null
                feedbackSuccess = null
                feedbackError = err.message ?: "导入攻略包失败，请检查是否为有效的灵指攻略包。"
            }
        }
    }

    val importPlaybookZipLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        coroutineScope.launch {
            try {
                val inspection = withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.use { stream ->
                        playbookArchive.inspectZip(stream)
                    } ?: throw PlaybookArchiveException("无法读取所选攻略包文件。")
                }
                if (inspection.hasLocalConflict) {
                    pendingImportPlaybookConflict = uri to inspection
                } else {
                    executePlaybookImportWithStrategy(uri, PlaybookImportConflictStrategy.SMART_MERGE)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (err: Exception) {
                DiagnosticsLogCollector.shared.warn("MemoryArchive", "校验攻略包失败: ${err.message}")
                feedbackActionTarget = null
                feedbackSuccess = null
                feedbackError = err.message ?: "导入攻略包失败，请确认压缩包来源安全且未损坏。"
            }
        }
    }

    val exportPlaybookZipLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        val targetPkg = pendingExportPlaybookPackage
        pendingExportPlaybookPackage = null
        if (uri == null || targetPkg.isNullOrBlank()) return@rememberLauncherForActivityResult
        coroutineScope.launch {
            try {
                val exportResult = withContext(Dispatchers.IO) {
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        playbookArchive.exportToZip(targetPkg, out)
                    } ?: throw PlaybookArchiveException("无法创建目标导出文件。")
                }
                when (exportResult) {
                    is PlaybookExportResult.Success -> {
                        DiagnosticsLogCollector.shared.info(
                            "MemoryArchive",
                            "已安全导出攻略包: $targetPkg (${exportResult.exportedFiles.size} files)"
                        )
                        feedbackActionTarget = null
                        feedbackError = null
                        feedbackSuccess = "已安全导出脱敏攻略包（共 ${exportResult.exportedFiles.size} 个文件），可分享给好友导入。"
                    }
                    is PlaybookExportResult.PrivacyBlocked -> {
                        runCatching { DocumentsContract.deleteDocument(context.contentResolver, uri) }
                        val summary = appMemories.firstOrNull { it.packageName == targetPkg }
                            ?: AppMemoryUiSummary(
                                packageName = targetPkg,
                                displayName = targetPkg,
                                memoryEnabled = true,
                                overview = "",
                                tips = emptyList(),
                                playbooks = emptyList(),
                                lastActiveAt = 0L
                            )
                        privacyBlockedExportState = summary to exportResult.findings
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (err: Exception) {
                DiagnosticsLogCollector.shared.warn("MemoryArchive", "导出攻略包失败: ${err.message}")
                feedbackActionTarget = null
                feedbackSuccess = null
                feedbackError = err.message ?: "导出攻略包失败"
            }
        }
    }

    fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            openAppDetailsSettings(context)
        }
    }

    val projectionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val autoRunId = pendingAutoRunPipelineId
        pendingAutoRunPipelineId = null
        if (result.resultCode != Activity.RESULT_OK || result.data == null) {
            feedbackError = "未授予屏幕录制权限，无法启动桌面画面读取。"
            return@rememberLauncherForActivityResult
        }
        val serviceIntent = Intent(context, AgentForegroundService::class.java).apply {
            action = AgentForegroundService.ACTION_START_PROJECTION
            putExtra(AgentForegroundService.EXTRA_RESULT_CODE, result.resultCode)
            putExtra(AgentForegroundService.EXTRA_RESULT_DATA, result.data)
            if (!autoRunId.isNullOrBlank()) {
                putExtra(AgentForegroundService.EXTRA_PIPELINE_ID, autoRunId)
            }
        }
        ContextCompat.startForegroundService(context, serviceIntent)
        feedbackActionTarget = null
        feedbackError = null
        feedbackSuccess = if (autoRunId.isNullOrBlank()) {
            "悬浮助手已启动。"
        } else {
            "悬浮助手已启动，正在运行所选任务。"
        }
    }

    fun startAssistant(autoRunPipelineId: String? = null) {
        val currentPermissions = readPermissions(context)
        permissions = currentPermissions
        val currentConfig = try {
            configStore.load()
        } catch (_: Exception) {
            savedConfig
        }

        val missing = mutableListOf<String>()
        var firstMissingTarget: FeedbackActionTarget? = null
        if (!currentPermissions.accessibilityEnabled) {
            missing += "灵指触控无障碍服务"
            firstMissingTarget = FeedbackActionTarget.ACCESSIBILITY
        }
        if (!currentPermissions.notificationGranted) {
            missing += "前台通知权限"
            if (firstMissingTarget == null) firstMissingTarget = FeedbackActionTarget.NOTIFICATION
        }
        if (currentConfig.voiceMode != VoiceMode.TEXT_ONLY && !currentPermissions.audioGranted) {
            missing += "麦克风权限"
            if (firstMissingTarget == null) firstMissingTarget = FeedbackActionTarget.AUDIO
        }
        if (missing.isNotEmpty()) {
            feedbackActionTarget = firstMissingTarget
            feedbackSuccess = null
            feedbackError = "启动前请先开启以下权限：${missing.joinToString("、")}"
            return
        }

        try {
            configStore.loadValidatedOrThrow()
        } catch (e: ConfigValidationException) {
            feedbackActionTarget = if (!currentConfig.mainModel.supportsVision && !currentConfig.visionModelEnabled) {
                FeedbackActionTarget.MODEL_CENTER_ENABLE_VISION
            } else {
                FeedbackActionTarget.MODEL_CENTER
            }
            feedbackSuccess = null
            feedbackError = "请先在「模型中心」补全必填模型配置并保存：\n${e.message}"
            return
        }

        if (requiresMediaProjection) {
            pendingAutoRunPipelineId = autoRunPipelineId
            val mpm = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projectionLauncher.launch(mpm.createScreenCaptureIntent())
        } else {
            val serviceIntent = Intent(context, AgentForegroundService::class.java).apply {
                action = AgentForegroundService.ACTION_START_AGENT
                if (!autoRunPipelineId.isNullOrBlank()) {
                    putExtra(AgentForegroundService.EXTRA_PIPELINE_ID, autoRunPipelineId)
                }
            }
            ContextCompat.startForegroundService(context, serviceIntent)
            feedbackActionTarget = null
            feedbackError = null
            feedbackSuccess = if (autoRunPipelineId.isNullOrBlank()) {
                "悬浮助手已启动。"
            } else {
                "悬浮助手已启动，正在运行所选任务。"
            }
        }
    }

    fun launchOrRunPipeline(pipe: PipelinePackage) {
        if (runtimeState.isServiceRunning) {
            val intent = Intent(context, AgentForegroundService::class.java).apply {
                action = AgentForegroundService.ACTION_START_FAST_PATH
                putExtra(AgentForegroundService.EXTRA_PIPELINE_ID, pipe.id)
            }
            context.startService(intent)
            feedbackError = null
            feedbackSuccess = "已启动任务：${pipe.effectiveDisplayName()}"
        } else {
            startAssistant(autoRunPipelineId = pipe.id)
        }
    }

    fun executeRollback(pipeId: String, snapshotId: String?) {
        if (runtimeState.isServiceRunning) {
            val intent = Intent(context, AgentForegroundService::class.java).apply {
                action = AgentForegroundService.ACTION_ROLLBACK_PIPELINE
                putExtra(AgentForegroundService.EXTRA_PIPELINE_ID, pipeId)
                if (!snapshotId.isNullOrBlank()) {
                    putExtra(AgentForegroundService.EXTRA_SNAPSHOT_ID, snapshotId)
                }
            }
            context.startService(intent)
            feedbackError = null
            feedbackSuccess = "已请求回滚至：${snapshotId ?: "上一版快照"}"
            assetRefreshTick++
        } else {
            try {
                val targetSnap = snapshotId?.takeIf { it.isNotBlank() }
                    ?: hotPatchManager.listSnapshotIds(pipeId).lastOrNull()
                    ?: throw IllegalStateException("该任务暂无可回滚的历史备份。")
                val restored = hotPatchManager.rollbackToSnapshot(pipeId, targetSnap)
                feedbackError = null
                feedbackSuccess = "已逐字节回滚「${restored.effectiveDisplayName()}」至备份 $targetSnap (v${restored.version})"
                assetRefreshTick++
            } catch (err: Exception) {
                feedbackSuccess = null
                feedbackError = "回滚备份失败：${err.message}"
            }
        }
    }

    if (showOnboarding) {
        OnboardingWizard(
            permissions = permissions,
            mainBaseUrl = mainBaseUrl,
            mainApiKey = mainApiKey,
            mainModel = mainModel,
            mainSupportsVision = mainSupportsVision,
            killSwitchTriggerMode = killSwitchTriggerMode,
            openAiClient = openAiClient,
            onMainModelChange = { url, key, model, supportsVision ->
                mainBaseUrl = url
                mainApiKey = key
                mainModel = model
                mainSupportsVision = supportsVision
            },
            onRequestAccessibility = { GameAccessibilityService.openAccessibilitySettings(context) },
            onRequestNotification = { requestNotificationPermission() },
            onRequestBatteryOptimization = {
                val err = openBatteryOptimizationSettings(context)
                if (err != null) {
                    feedbackError = err
                }
            },
            onRequestAudio = { audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO) },
            onSaveModelAndAdvance = {
                val endpoint = ModelEndpointConfig(
                    baseUrl = mainBaseUrl,
                    apiKey = mainApiKey,
                    model = mainModel,
                    supportsVision = mainSupportsVision
                )
                try {
                    val validatedMain = AppConfigValidator.validateMainModelEndpointOrThrow(endpoint)
                    val updated = savedConfig.copy(mainModel = validatedMain)
                    configStore.save(updated)
                    savedConfig = configStore.load()
                    mainBaseUrl = validatedMain.baseUrl
                    mainApiKey = validatedMain.apiKey
                    mainModel = validatedMain.model
                    mainSupportsVision = validatedMain.supportsVision
                    feedbackError = null
                    null
                } catch (err: Exception) {
                    err.message ?: "请检查接口地址、密钥和模型名称是否填写完整且格式合法"
                }
            },
            onComplete = {
                onboardingCompleted = true
                showOnboarding = false
                configStore.saveOnboardingCompleted(true)
                savedConfig = savedConfig.copy(onboardingCompleted = true)
            },
            onSkip = {
                resetDraftsFromSaved(savedConfig)
                onboardingCompleted = true
                showOnboarding = false
                configStore.saveOnboardingCompleted(true)
                savedConfig = savedConfig.copy(onboardingCompleted = true)
            }
        )
        return
    }

    val feedbackActionLabel = when (feedbackActionTarget) {
        FeedbackActionTarget.MODEL_CENTER -> "去模型中心修复"
        FeedbackActionTarget.MODEL_CENTER_ENABLE_VISION -> "去开启独立视觉模型"
        FeedbackActionTarget.ACCESSIBILITY -> "去开启无障碍"
        FeedbackActionTarget.NOTIFICATION -> "去开启通知"
        FeedbackActionTarget.AUDIO -> "去开启麦克风"
        null -> null
    }
    val onFeedbackAction: (() -> Unit)? = when (feedbackActionTarget) {
        FeedbackActionTarget.MODEL_CENTER -> {
            {
                feedbackActionTarget = null
                focusModelCenterInferenceSignal++
                selectedTab = MainTab.MODEL_CENTER
            }
        }
        FeedbackActionTarget.MODEL_CENTER_ENABLE_VISION -> {
            {
                feedbackActionTarget = null
                visionModelEnabled = true
                focusModelCenterInferenceSignal++
                selectedTab = MainTab.MODEL_CENTER
            }
        }
        FeedbackActionTarget.ACCESSIBILITY -> {
            { GameAccessibilityService.openAccessibilitySettings(context) }
        }
        FeedbackActionTarget.NOTIFICATION -> {
            { requestNotificationPermission() }
        }
        FeedbackActionTarget.AUDIO -> {
            { audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO) }
        }
        null -> null
    }

    Scaffold(
        bottomBar = {
            NavigationBar {
                MainTab.entries.forEach { tab ->
                    NavigationBarItem(
                        selected = selectedTab == tab,
                        onClick = { selectedTab = tab },
                        icon = {
                            Icon(
                                painter = painterResource(id = tab.iconRes),
                                contentDescription = tab.title
                            )
                        },
                        label = { Text(tab.title, maxLines = 1) }
                    )
                }
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            when (selectedTab) {
                MainTab.WORKBENCH -> WorkbenchTab(
                    config = savedConfig,
                    permissions = permissions,
                    runtimeState = runtimeState,
                    pipelines = pipelines,
                    requiresMediaProjection = requiresMediaProjection,
                    feedbackError = feedbackError,
                    feedbackSuccess = feedbackSuccess,
                    feedbackActionLabel = feedbackActionLabel,
                    onFeedbackAction = onFeedbackAction,
                    onDismissFeedback = {
                        feedbackError = null
                        feedbackSuccess = null
                        feedbackActionTarget = null
                    },
                    onJumpToModelCenter = {
                        feedbackActionTarget = null
                        focusModelCenterInferenceSignal++
                        selectedTab = MainTab.MODEL_CENTER
                    },
                    onJumpToFixVision = {
                        feedbackActionTarget = null
                        visionModelEnabled = true
                        focusModelCenterInferenceSignal++
                        selectedTab = MainTab.MODEL_CENTER
                    },
                    onJumpToTaskLibrary = { selectedTab = MainTab.TASK_LIBRARY },
                    onOpenAccessibilitySettings = { GameAccessibilityService.openAccessibilitySettings(context) },
                    onRequestNotificationPermission = { requestNotificationPermission() },
                    onRequestAudioPermission = { audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO) },
                    onStartAssistant = { startAssistant() },
                    onStopAssistant = {
                        context.stopService(Intent(context, AgentForegroundService::class.java))
                    },
                    onQuickRunPipeline = { pipe -> launchOrRunPipeline(pipe) },
                    onStopFastPath = {
                        val intent = Intent(context, AgentForegroundService::class.java).apply {
                            action = AgentForegroundService.ACTION_STOP_FAST_PATH
                        }
                        context.startService(intent)
                    }
                )

                MainTab.TASK_LIBRARY -> TaskLibraryTab(
                    pipelines = pipelines,
                    sessions = sessions,
                    runtimeState = runtimeState,
                    snapshotRecordsByPipeline = snapshotRecordsByPipeline,
                    isCompilingSession = isCompilingSession,
                    feedbackError = feedbackError,
                    feedbackSuccess = feedbackSuccess,
                    feedbackActionLabel = feedbackActionLabel,
                    onFeedbackAction = onFeedbackAction,
                    onDismissFeedback = {
                        feedbackError = null
                        feedbackSuccess = null
                        feedbackActionTarget = null
                    },
                    onRunPipeline = { pipe -> launchOrRunPipeline(pipe) },
                    onStopPipeline = {
                        val intent = Intent(context, AgentForegroundService::class.java).apply {
                            action = AgentForegroundService.ACTION_STOP_FAST_PATH
                        }
                        context.startService(intent)
                    },
                    onUpdatePipelineConfig = { pipeId, newDisplayName, pinned, runPolicy ->
                        try {
                            pipelineRepo.updateMetadata(pipeId, newDisplayName, pinned)
                            val updated = pipelineRepo.updateRunPolicy(pipeId, runPolicy)
                            assetRefreshTick++
                            AgentForegroundService.refreshPipelinesIfRunning()
                            feedbackActionTarget = null
                            feedbackError = null
                            feedbackSuccess = "已更新「${updated.effectiveDisplayName()}」的运行规则与名称。"
                        } catch (err: Exception) {
                            feedbackSuccess = null
                            feedbackError = "保存任务规则失败：${err.message}"
                        }
                    },
                    onTogglePinned = { pipe ->
                        try {
                            val updated = pipelineRepo.updateMetadata(
                                pipelineId = pipe.id,
                                displayName = pipe.effectiveDisplayName(),
                                pinned = !pipe.pinned
                            )
                            assetRefreshTick++
                            AgentForegroundService.refreshPipelinesIfRunning()
                            feedbackActionTarget = null
                            feedbackError = null
                            feedbackSuccess = if (updated.pinned) {
                                "已置顶「${updated.effectiveDisplayName()}」到工作台快捷栏"
                            } else {
                                "已取消置顶「${updated.effectiveDisplayName()}」"
                            }
                        } catch (err: Exception) {
                            feedbackSuccess = null
                            feedbackError = "更新置顶状态失败：${err.message}"
                        }
                    },
                    onDeletePipeline = { pipeId ->
                        try {
                            if (runtimeState.isFastPathRunning && runtimeState.activePipelineId == pipeId) {
                                val intent = Intent(context, AgentForegroundService::class.java).apply {
                                    action = AgentForegroundService.ACTION_STOP_FAST_PATH
                                }
                                context.startService(intent)
                            }
                            pipelineRepo.deletePipeline(pipeId)
                            assetRefreshTick++
                            AgentForegroundService.refreshPipelinesIfRunning()
                            feedbackActionTarget = null
                            feedbackError = null
                            feedbackSuccess = "已删除离线任务。"
                        } catch (err: Exception) {
                            feedbackSuccess = null
                            feedbackError = "删除任务失败：${err.message}"
                        }
                    },
                    onImportPipelineZip = {
                        importZipLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*"))
                    },
                    onExportPipelineZip = { pipe ->
                        pendingExportPipelineId = pipe.id
                        exportZipLauncher.launch("lingzhi-task-${pipe.id}.zip")
                    },
                    onLoadSessionSteps = { sessionId ->
                        try {
                            recorder.loadSession(sessionId)
                        } catch (err: Exception) {
                            feedbackError = "读取录制步骤失败：${err.message}"
                            emptyList()
                        }
                    },
                    onDeleteSessionStep = { sessionId, stepIndex ->
                        try {
                            val remaining = recorder.deleteStep(sessionId, stepIndex)
                            assetRefreshTick++
                            feedbackError = null
                            feedbackSuccess = "已删除误点步骤，剩余 ${remaining.size} 步。"
                            remaining
                        } catch (err: Exception) {
                            feedbackSuccess = null
                            feedbackError = "删除步骤失败：${err.message}"
                            try {
                                recorder.loadSession(sessionId)
                            } catch (_: Exception) {
                                emptyList()
                            }
                        }
                    },
                    onDeleteSession = { sessionId ->
                        try {
                            recorder.deleteSession(sessionId)
                            assetRefreshTick++
                            feedbackError = null
                            feedbackSuccess = "已删除录制草稿。"
                        } catch (err: Exception) {
                            feedbackSuccess = null
                            feedbackError = "删除草稿失败：${err.message}"
                        }
                    },
                    onCompileSession = { sessionId, taskName, onDone ->
                        coroutineScope.launch {
                            isCompilingSession = true
                            try {
                                val cfg = configStore.loadValidatedOrThrow()
                                val compiled = withContext(Dispatchers.IO) {
                                    compiler.compileSession(sessionId, taskName, cfg)
                                }
                                feedbackActionTarget = null
                                feedbackError = null
                                feedbackSuccess = "离线任务生成成功：${compiled.effectiveDisplayName()}（共 ${compiled.resolvePipelineNodes().size} 步）"
                                assetRefreshTick++
                                AgentForegroundService.refreshPipelinesIfRunning()
                                onDone()
                            } catch (e: ConfigValidationException) {
                                val currentCfg = runCatching { configStore.load() }.getOrDefault(savedConfig)
                                feedbackActionTarget = if (!currentCfg.mainModel.supportsVision && !currentCfg.visionModelEnabled) {
                                    FeedbackActionTarget.MODEL_CENTER_ENABLE_VISION
                                } else {
                                    FeedbackActionTarget.MODEL_CENTER
                                }
                                feedbackSuccess = null
                                feedbackError = "生成离线任务前，请先在「模型中心」补全模型配置：\n${e.message}"
                            } catch (err: CancellationException) {
                                throw err
                            } catch (err: Throwable) {
                                feedbackActionTarget = null
                                feedbackSuccess = null
                                feedbackError = err.message ?: "生成离线任务失败"
                            } finally {
                                isCompilingSession = false
                            }
                        }
                    },
                    onConfirmHotPatch = {
                        val intent = Intent(context, AgentForegroundService::class.java).apply {
                            action = AgentForegroundService.ACTION_CONFIRM_HOT_PATCH
                        }
                        context.startService(intent)
                    },
                    onDiscardHotPatch = {
                        val intent = Intent(context, AgentForegroundService::class.java).apply {
                            action = AgentForegroundService.ACTION_DISCARD_HOT_PATCH
                        }
                        context.startService(intent)
                    },
                    onRollbackPipeline = { pipeId, snapId -> executeRollback(pipeId, snapId) },
                    appMemories = appMemories,
                    onToggleAppMemoryEnabled = { pkg, enabled ->
                        try {
                            appMemoryStore.setMemoryEnabled(pkg, enabled)
                            assetRefreshTick++
                            feedbackError = null
                            feedbackSuccess = if (enabled) "已开启该应用的记忆功能" else "已关闭该应用的记忆功能"
                        } catch (err: Exception) {
                            feedbackSuccess = null
                            feedbackError = "更新记忆开关失败：${err.message}"
                        }
                    },
                    onUpdateAppOverview = { pkg, overview ->
                        try {
                            val res = appMemoryStore.updateOverview(pkg, overview)
                            assetRefreshTick++
                            if (res.rejected) {
                                feedbackSuccess = null
                                feedbackError = res.rejectReason ?: "内容包含敏感凭据，未保存"
                            } else {
                                feedbackError = null
                                feedbackSuccess = if (res.findings.isNotEmpty()) {
                                    "界面布局常识已保存（已自动脱敏隐私信息）"
                                } else {
                                    "界面布局常识已保存"
                                }
                            }
                        } catch (err: Exception) {
                            feedbackSuccess = null
                            feedbackError = "保存界面常识失败：${err.message}"
                        }
                    },
                    onAddAppTip = { pkg, tip ->
                        try {
                            val res = appMemoryStore.addTip(pkg, tip)
                            assetRefreshTick++
                            if (res.rejected) {
                                feedbackSuccess = null
                                feedbackError = res.rejectReason ?: "内容包含敏感凭据，已拒绝写入"
                            } else {
                                feedbackError = null
                                feedbackSuccess = "已添加避坑提示"
                            }
                        } catch (err: Exception) {
                            feedbackSuccess = null
                            feedbackError = "添加避坑提示失败：${err.message}"
                        }
                    },
                    onUpdateAppTip = { pkg, idx, tip ->
                        try {
                            val res = appMemoryStore.updateTip(pkg, idx, tip)
                            assetRefreshTick++
                            if (res.rejected) {
                                feedbackSuccess = null
                                feedbackError = res.rejectReason ?: "内容包含敏感凭据，未保存"
                            } else {
                                feedbackError = null
                                feedbackSuccess = "避坑提示已更新"
                            }
                        } catch (err: Exception) {
                            feedbackSuccess = null
                            feedbackError = "更新避坑提示失败：${err.message}"
                        }
                    },
                    onDeleteAppTip = { pkg, idx ->
                        try {
                            appMemoryStore.deleteTip(pkg, idx)
                            assetRefreshTick++
                            feedbackError = null
                            feedbackSuccess = "已删除该条避坑提示"
                        } catch (err: Exception) {
                            feedbackSuccess = null
                            feedbackError = "删除避坑提示失败：${err.message}"
                        }
                    },
                    onUpdateAppPlaybook = { pkg, docId, title, summary, content ->
                        try {
                            val res = appMemoryStore.updatePlaybook(pkg, docId, title, summary, content)
                            assetRefreshTick++
                            if (res.rejected) {
                                feedbackSuccess = null
                                feedbackError = res.rejectReason ?: "攻略内容包含敏感凭据，已拒绝写入"
                            } else {
                                feedbackError = null
                                feedbackSuccess = if (res.findings.isNotEmpty()) {
                                    "攻略修改已保存（已自动脱敏隐私信息）"
                                } else {
                                    "攻略修改已保存"
                                }
                            }
                        } catch (err: Exception) {
                            feedbackSuccess = null
                            feedbackError = "保存攻略修改失败：${err.message}"
                        }
                    },
                    onDeleteAppPlaybook = { pkg, docId ->
                        try {
                            appMemoryStore.deletePlaybook(pkg, docId)
                            assetRefreshTick++
                            feedbackError = null
                            feedbackSuccess = "已删除该条操作攻略"
                        } catch (err: Exception) {
                            feedbackSuccess = null
                            feedbackError = "删除操作攻略失败：${err.message}"
                        }
                    },
                    onClearAppMemory = { pkg ->
                        try {
                            appMemoryStore.clearAppMemory(pkg)
                            assetRefreshTick++
                            feedbackError = null
                            feedbackSuccess = "已清空该应用的所有操作记忆"
                        } catch (err: Exception) {
                            feedbackSuccess = null
                            feedbackError = "清空应用记忆失败：${err.message}"
                        }
                    },
                    onImportPlaybookZip = {
                        importPlaybookZipLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*"))
                    },
                    onExportPlaybookZip = { appMem ->
                        coroutineScope.launch {
                            try {
                                val findings = withContext(Dispatchers.IO) {
                                    playbookArchive.inspectExportPrivacy(appMem.packageName)
                                }
                                if (findings.isNotEmpty()) {
                                    privacyBlockedExportState = appMem to findings
                                } else {
                                    pendingExportPlaybookPackage = appMem.packageName
                                    exportPlaybookZipLauncher.launch(
                                        playbookArchive.suggestedExportFileName(appMem.packageName, appMem.displayName)
                                    )
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (err: Exception) {
                                feedbackSuccess = null
                                feedbackError = err.message ?: "准备导出攻略包失败"
                            }
                        }
                    }
                )

                MainTab.MODEL_CENTER -> ModelCenterTab(
                    mainBaseUrl = mainBaseUrl,
                    mainApiKey = mainApiKey,
                    mainModel = mainModel,
                    mainSupportsVision = mainSupportsVision,
                    visionModelEnabled = visionModelEnabled,
                    groundingBaseUrl = groundingBaseUrl,
                    groundingApiKey = groundingApiKey,
                    groundingModel = groundingModel,
                    groundingSupportsVision = groundingSupportsVision,
                    compactActionProtocolEnabled = compactActionProtocolEnabled,
                    voiceMode = voiceMode,
                    asrProvider = asrProvider,
                    dashscopeWsEndpoint = dashscopeWsEndpoint,
                    dashscopeApiKey = dashscopeApiKey,
                    dashscopeModel = dashscopeModel,
                    whisperEndpoint = whisperEndpoint,
                    whisperApiKey = whisperApiKey,
                    whisperModel = whisperModel,
                    openAiClient = openAiClient,
                    assetDownloader = assetDownloader,
                    modelStoreDownloadState = modelStoreDownloadState,
                    coroutineScope = coroutineScope,
                    assetRefreshTick = assetRefreshTick,
                    focusInferenceSignal = focusModelCenterInferenceSignal,
                    feedbackError = feedbackError,
                    feedbackSuccess = feedbackSuccess,
                    onDismissFeedback = {
                        feedbackError = null
                        feedbackSuccess = null
                    },
                    onMainModelChange = { url, key, model, supportsVision ->
                        mainBaseUrl = url
                        mainApiKey = key
                        mainModel = model
                        mainSupportsVision = supportsVision
                    },
                    onVisionModelEnabledChange = { enabled ->
                        visionModelEnabled = enabled
                    },
                    onGroundingModelChange = { url, key, model, supportsVision ->
                        groundingBaseUrl = url
                        groundingApiKey = key
                        groundingModel = model
                        groundingSupportsVision = supportsVision
                    },
                    onCompactActionProtocolChange = { compactActionProtocolEnabled = it },
                    onAsrProviderChange = { asrProvider = it },
                    onDashscopeChange = { ws, key, model ->
                        dashscopeWsEndpoint = ws
                        dashscopeApiKey = key
                        dashscopeModel = model
                    },
                    onWhisperChange = { endpoint, key, model ->
                        whisperEndpoint = endpoint
                        whisperApiKey = key
                        whisperModel = model
                    },
                    onSaveModelConfig = { saveValidatedConfig(showSuccessBanner = true) },
                    onRefreshAssets = { assetRefreshTick++ },
                    onStoreFeedback = { success, error ->
                        feedbackActionTarget = null
                        feedbackSuccess = success
                        feedbackError = error
                    },
                    hasUnsavedChanges = buildCandidateConfig() != savedConfig,
                    onResetDrafts = {
                        resetDraftsFromSaved(savedConfig)
                        feedbackError = null
                        feedbackSuccess = "已还原为上次保存的配置。"
                    }
                )

                MainTab.SETTINGS -> SettingsTab(
                    themeMode = themeMode,
                    voiceMode = voiceMode,
                    enableAec = enableAec,
                    vadSpeechThreshold = vadSpeechThreshold,
                    vadSilenceDurationMs = vadSilenceDurationMs,
                    killSwitchTriggerMode = killSwitchTriggerMode,
                    allowBackgroundAfterSwipeKill = allowBackgroundAfterSwipeKill,
                    humanizedTouchProfile = humanizedTouchProfile,
                    audioPermissionGranted = permissions.audioGranted,
                    feedbackError = feedbackError,
                    feedbackSuccess = feedbackSuccess,
                    onDismissFeedback = {
                        feedbackError = null
                        feedbackSuccess = null
                    },
                    onThemeModeChange = { mode ->
                        onThemeModeChanged(mode)
                        try {
                            configStore.saveThemeMode(mode)
                            savedConfig = savedConfig.copy(themeMode = mode)
                            val updatedDirect = AgentForegroundService.updateThemeModeIfRunning(mode)
                            if (!updatedDirect && runtimeState.isServiceRunning) {
                                val intent = Intent(context, AgentForegroundService::class.java).apply {
                                    action = AgentForegroundService.ACTION_SYNC_THEME
                                    putExtra(AgentForegroundService.EXTRA_THEME_MODE, mode.name)
                                }
                                context.startService(intent)
                            }
                            feedbackError = null
                            feedbackSuccess = "已切换外观主题：${mode.displayName}"
                        } catch (err: Exception) {
                            feedbackSuccess = null
                            feedbackError = "保存外观主题失败：${err.message}"
                        }
                    },
                    onVoiceModeChange = { mode ->
                        voiceMode = mode
                        try {
                            configStore.saveVoiceMode(mode)
                            savedConfig = savedConfig.copy(voiceMode = mode)
                            AgentForegroundService.updateVoiceModeIfRunning(mode)
                            feedbackError = null
                            feedbackSuccess = "已切换为：${mode.displayName}"
                        } catch (err: Exception) {
                            feedbackSuccess = null
                            feedbackError = "保存语音模式失败：${err.message}"
                        }
                    },
                    onRequestAudioPermission = {
                        audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    },
                    onEnableAecChange = { enabled ->
                        enableAec = enabled
                        try {
                            configStore.saveEnableAec(enabled)
                            savedConfig = savedConfig.copy(enableAec = enabled)
                            feedbackError = null
                            feedbackSuccess = if (enabled) {
                                "已切换为游戏外放降噪模式"
                            } else {
                                "已切换为耳机 / 静音直录模式"
                            }
                        } catch (err: Exception) {
                            feedbackSuccess = null
                            feedbackError = "保存收音设置失败：${err.message}"
                        }
                    },
                    onVadParamsChanged = { threshold, silenceMs ->
                        vadSpeechThreshold = threshold
                        vadSilenceDurationMs = silenceMs
                    },
                    onSaveVadParams = { saveVadParamsOnly() },
                    onKillSwitchTriggerModeChange = { mode ->
                        killSwitchTriggerMode = mode
                        try {
                            configStore.saveKillSwitchTriggerMode(mode)
                            savedConfig = savedConfig.copy(killSwitchTriggerMode = mode)
                            GameAccessibilityService.updateKillSwitchTriggerMode(mode)
                            AgentForegroundService.updateKillSwitchHintIfRunning(mode)
                            feedbackError = null
                            feedbackSuccess = "已切换急停快捷键：${mode.displayName}"
                        } catch (err: Exception) {
                            feedbackSuccess = null
                            feedbackError = "保存急停快捷键失败：${err.message}"
                        }
                    },
                    onAllowBackgroundChange = { allow ->
                        allowBackgroundAfterSwipeKill = allow
                        try {
                            configStore.saveAllowBackgroundAfterSwipeKill(allow)
                            savedConfig = savedConfig.copy(allowBackgroundAfterSwipeKill = allow)
                            feedbackError = null
                            feedbackSuccess = if (allow) {
                                "已开启划掉后台卡片后继续挂机"
                            } else {
                                "已恢复默认：划掉后台卡片自动停服释放内存"
                            }
                        } catch (err: Exception) {
                            feedbackSuccess = null
                            feedbackError = "保存后台策略失败：${err.message}"
                        }
                    },
                    onTouchProfileChange = { profile ->
                        humanizedTouchProfile = profile
                        try {
                            configStore.saveHumanizedTouchProfile(profile)
                            savedConfig = savedConfig.copy(humanizedTouchProfile = profile)
                            GameAccessibilityService.updateHumanizedTouchProfile(profile)
                            AgentForegroundService.updateTouchProfileIfRunning(profile)
                            feedbackError = null
                            feedbackSuccess = "已切换拟人触控档位：${profile.displayName}"
                        } catch (err: Exception) {
                            feedbackSuccess = null
                            feedbackError = "保存触控档位失败：${err.message}"
                        }
                    },
                    onCopyDiagnosticLog = {
                        val summary = buildSanitizedDiagnosticSummary(
                            config = savedConfig,
                            permissions = permissions,
                            runtimeState = runtimeState
                        )
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("灵指诊断摘要", summary))
                        feedbackError = null
                        feedbackSuccess = "已复制脱敏诊断日志到剪贴板。"
                    },
                    onReopenOnboarding = {
                        showOnboarding = true
                    },
                    sensitiveAppBlacklist = sensitiveAppBlacklist,
                    onAddBlacklistRule = { rule ->
                        val updated = SensitiveAppBlacklist.normalizeRules(listOf(rule) + sensitiveAppBlacklist)
                        sensitiveAppBlacklist = updated
                        try {
                            configStore.saveSensitiveAppBlacklist(updated)
                            savedConfig = savedConfig.copy(sensitiveAppBlacklist = updated)
                            feedbackError = null
                            feedbackSuccess = "已添加到敏感应用黑名单：$rule"
                        } catch (err: Exception) {
                            feedbackSuccess = null
                            feedbackError = "保存敏感应用黑名单失败：${err.message}"
                        }
                    },
                    onRemoveBlacklistRule = { rule ->
                        val updated = sensitiveAppBlacklist.filterNot { it == rule }
                        sensitiveAppBlacklist = updated
                        try {
                            configStore.saveSensitiveAppBlacklist(updated)
                            savedConfig = savedConfig.copy(sensitiveAppBlacklist = updated)
                            feedbackError = null
                            feedbackSuccess = "已从黑名单移除：$rule"
                        } catch (err: Exception) {
                            feedbackSuccess = null
                            feedbackError = "移除黑名单条目失败：${err.message}"
                        }
                    },
                    onResetBlacklistDefaults = {
                        val defaults = SensitiveAppBlacklist.DEFAULT_RULES
                        sensitiveAppBlacklist = defaults
                        try {
                            configStore.saveSensitiveAppBlacklist(defaults)
                            savedConfig = savedConfig.copy(sensitiveAppBlacklist = defaults)
                            feedbackError = null
                            feedbackSuccess = "已恢复默认敏感应用保护名单（${defaults.size} 条）"
                        } catch (err: Exception) {
                            feedbackSuccess = null
                            feedbackError = "恢复默认名单失败：${err.message}"
                        }
                    }
                )
            }
        }
    }

    privacyBlockedExportState?.let { (appMem, findings) ->
        PlaybookPrivacyBlockedDialog(
            appDisplayName = appMem.displayName,
            findings = findings,
            onDismiss = { privacyBlockedExportState = null }
        )
    }

    pendingImportPlaybookConflict?.let { (uri, inspection) ->
        PlaybookImportConflictDialog(
            inspection = inspection,
            onSmartMerge = {
                pendingImportPlaybookConflict = null
                executePlaybookImportWithStrategy(uri, PlaybookImportConflictStrategy.SMART_MERGE)
            },
            onOverwriteWithBackup = {
                pendingImportPlaybookConflict = null
                executePlaybookImportWithStrategy(uri, PlaybookImportConflictStrategy.OVERWRITE_WITH_SNAPSHOT)
            },
            onCancel = {
                pendingImportPlaybookConflict = null
            }
        )
    }
}
