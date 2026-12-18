package com.gameagent.assistant.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.gameagent.assistant.core.assets.ModelAssetDownloader
import com.gameagent.assistant.core.config.AsrProvider
import com.gameagent.assistant.core.config.MainModelPresets
import com.gameagent.assistant.core.config.ModelEndpointConfig
import com.gameagent.assistant.core.config.VisionModelPresets
import com.gameagent.assistant.core.config.VoiceMode
import com.gameagent.assistant.core.network.ConnectionTestResult
import com.gameagent.assistant.core.network.OpenAiCompatibleClient
import com.gameagent.assistant.core.network.PrivateNetworkPolicy
import com.gameagent.assistant.service.audio.DashScopeFunAsrRecognizer
import com.gameagent.assistant.service.audio.OpenAiWhisperRecognizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

internal fun buildVisionModelModeSummary(
    visionModelEnabled: Boolean,
    mainSupportsVision: Boolean
): String = when {
    visionModelEnabled ->
        "已启用独立视觉协同：所有看屏决策与局部精定位均独占路由至独立视觉模型，主模型专注规划、对话与脚本维护。"
    mainSupportsVision ->
        "当前关闭：由主模型统一处理看屏、局部定位与规划；若需将看屏职责拆出，可开启独立视觉模型。"
    else ->
        "当前主模型不支持图像输入，必须开启「启用独立视觉模型」并配置支持看图的视觉模型。"
}

internal fun buildCompactProtocolSummary(enabled: Boolean): String = if (enabled) {
    "已开启：使用短键名紧凑输出协议以减少输出长度并降低首字延迟；若当前模型连续出现格式错误，系统将提示切回标准协议。"
} else {
    "默认关闭：使用标准输出协议，跨模型兼容性最高。"
}

@Composable
internal fun ModelCenterTab(
    mainBaseUrl: String,
    mainApiKey: String,
    mainModel: String,
    mainSupportsVision: Boolean,
    visionModelEnabled: Boolean,
    groundingBaseUrl: String,
    groundingApiKey: String,
    groundingModel: String,
    groundingSupportsVision: Boolean,
    compactActionProtocolEnabled: Boolean,
    voiceMode: VoiceMode,
    asrProvider: AsrProvider,
    dashscopeWsEndpoint: String,
    dashscopeApiKey: String,
    dashscopeModel: String,
    whisperEndpoint: String,
    whisperApiKey: String,
    whisperModel: String,
    openAiClient: OpenAiCompatibleClient,
    assetDownloader: ModelAssetDownloader,
    modelStoreDownloadState: ModelStoreDownloadState,
    coroutineScope: CoroutineScope,
    assetRefreshTick: Int,
    focusInferenceSignal: Int = 0,
    feedbackError: String?,
    feedbackSuccess: String?,
    onDismissFeedback: () -> Unit,
    onMainModelChange: (String, String, String, Boolean) -> Unit,
    onVisionModelEnabledChange: (Boolean) -> Unit,
    onGroundingModelChange: (String, String, String, Boolean) -> Unit,
    onCompactActionProtocolChange: (Boolean) -> Unit,
    onAsrProviderChange: (AsrProvider) -> Unit,
    onDashscopeChange: (ws: String, key: String, model: String) -> Unit,
    onWhisperChange: (endpoint: String, key: String, model: String) -> Unit,
    onSaveModelConfig: () -> Unit,
    onRefreshAssets: () -> Unit,
    onStoreFeedback: (success: String?, error: String?) -> Unit,
    hasUnsavedChanges: Boolean = false,
    onResetDrafts: () -> Unit = {}
) {
    var selectedSubTab by remember { mutableIntStateOf(0) }

    LaunchedEffect(focusInferenceSignal) {
        if (focusInferenceSignal > 0) {
            selectedSubTab = 0
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = "模型中心",
            style = MaterialTheme.typography.headlineSmall
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            ModelCenterSubTab.entries.forEachIndexed { idx, subTab ->
                FilterChip(
                    selected = selectedSubTab == idx,
                    onClick = { selectedSubTab = idx },
                    label = { Text(subTab.title) },
                    modifier = Modifier.weight(1f)
                )
            }
        }

        FeedbackBanner(
            errorText = feedbackError,
            successText = feedbackSuccess,
            onDismiss = onDismissFeedback
        )

        if (selectedSubTab == 0) {
            InferenceModelsTabContent(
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
                hasUnsavedChanges = hasUnsavedChanges,
                onResetDrafts = onResetDrafts,
                onMainModelChange = onMainModelChange,
                onVisionModelEnabledChange = onVisionModelEnabledChange,
                onGroundingModelChange = onGroundingModelChange,
                onCompactActionProtocolChange = onCompactActionProtocolChange,
                onAsrProviderChange = onAsrProviderChange,
                onDashscopeChange = onDashscopeChange,
                onWhisperChange = onWhisperChange,
                onSaveModelConfig = onSaveModelConfig
            )
        } else {
            ModelManagementCenterCard(
                assetDownloader = assetDownloader,
                coroutineScope = coroutineScope,
                downloadState = modelStoreDownloadState,
                assetRefreshTick = assetRefreshTick,
                onRefreshAssets = onRefreshAssets,
                onFeedback = onStoreFeedback
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun InferenceModelsTabContent(
    mainBaseUrl: String,
    mainApiKey: String,
    mainModel: String,
    mainSupportsVision: Boolean,
    visionModelEnabled: Boolean,
    groundingBaseUrl: String,
    groundingApiKey: String,
    groundingModel: String,
    groundingSupportsVision: Boolean,
    compactActionProtocolEnabled: Boolean,
    voiceMode: VoiceMode,
    asrProvider: AsrProvider,
    dashscopeWsEndpoint: String,
    dashscopeApiKey: String,
    dashscopeModel: String,
    whisperEndpoint: String,
    whisperApiKey: String,
    whisperModel: String,
    openAiClient: OpenAiCompatibleClient,
    hasUnsavedChanges: Boolean,
    onResetDrafts: () -> Unit,
    onMainModelChange: (String, String, String, Boolean) -> Unit,
    onVisionModelEnabledChange: (Boolean) -> Unit,
    onGroundingModelChange: (String, String, String, Boolean) -> Unit,
    onCompactActionProtocolChange: (Boolean) -> Unit,
    onAsrProviderChange: (AsrProvider) -> Unit,
    onDashscopeChange: (ws: String, key: String, model: String) -> Unit,
    onWhisperChange: (endpoint: String, key: String, model: String) -> Unit,
    onSaveModelConfig: () -> Unit
) {
    val scope = rememberCoroutineScope()

    var explicitCustomMainPreset by remember { mutableStateOf(false) }
    var isTestingMain by remember { mutableStateOf(false) }
    var mainTestResult by remember { mutableStateOf<ConnectionTestResult?>(null) }

    var isTestingVision by remember { mutableStateOf(false) }
    var visionTestResult by remember { mutableStateOf<ConnectionTestResult?>(null) }

    var isTestingAsr by remember { mutableStateOf(false) }
    var asrTestResult by remember { mutableStateOf<ConnectionTestResult?>(null) }

    // 1. Main model card (thinking, dialogue, planning, and screen reading when vision model is off)
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            ConfigLabelWithHelp(
                text = "主模型（思考、对话与规划）",
                hint = ConfigHelpHints.MAIN_MODEL_SECTION,
                style = MaterialTheme.typography.titleMedium
            )
            val activeMainPresetId = resolveSelectedMainPresetId(mainBaseUrl, explicitCustomMainPreset)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                MainModelPresets.ALL.forEach { preset ->
                    FilterChip(
                        selected = activeMainPresetId == preset.id,
                        onClick = {
                            explicitCustomMainPreset = preset.id == "custom"
                            val nextKey = applyMainPresetApiKey(preset, mainApiKey)
                            onMainModelChange(
                                preset.baseUrl,
                                nextKey,
                                preset.defaultModel,
                                preset.supportsVision
                            )
                            mainTestResult = null
                        },
                        label = { Text(preset.displayName) }
                    )
                }
            }

            ModelEndpointForm(
                baseUrl = mainBaseUrl,
                modelName = mainModel,
                apiKey = mainApiKey,
                supportsVision = mainSupportsVision,
                baseUrlLabel = "接口地址 *",
                modelLabel = "模型名称 *",
                supportsVisionLabel = "支持图像输入",
                supportsVisionSummary = if (mainSupportsVision) {
                    "已开启：主模型可处理图像输入；测试连接将自动探测并同步该状态。"
                } else {
                    "已关闭：主模型仅处理文本与规划，需开启下方「独立视觉模型」。"
                },
                baseUrlHint = ConfigHelpHints.MAIN_BASE_URL,
                modelHint = ConfigHelpHints.MAIN_MODEL_NAME,
                apiKeyHint = ConfigHelpHints.MAIN_API_KEY,
                supportsVisionHint = ConfigHelpHints.MAIN_SUPPORTS_VISION,
                testButtonLabel = "测试主模型连接",
                testingButtonLabel = "正在测试连接与图像能力...",
                isTesting = isTestingMain,
                testResult = mainTestResult,
                onBaseUrlChange = {
                    explicitCustomMainPreset = false
                    onMainModelChange(it, mainApiKey, mainModel, mainSupportsVision)
                    mainTestResult = null
                },
                onModelNameChange = {
                    onMainModelChange(mainBaseUrl, mainApiKey, it, mainSupportsVision)
                    mainTestResult = null
                },
                onApiKeyChange = {
                    onMainModelChange(mainBaseUrl, it, mainModel, mainSupportsVision)
                    mainTestResult = null
                },
                onSupportsVisionChange = { checked ->
                    onMainModelChange(mainBaseUrl, mainApiKey, mainModel, checked)
                },
                onTestConnection = {
                    if (isTestingMain) return@ModelEndpointForm
                    isTestingMain = true
                    mainTestResult = null
                    scope.launch {
                        try {
                            val result = openAiClient.testConnection(
                                ModelEndpointConfig(
                                    baseUrl = mainBaseUrl,
                                    apiKey = mainApiKey,
                                    model = mainModel,
                                    supportsVision = mainSupportsVision
                                )
                            )
                            mainTestResult = result
                            result.supportsVision?.let { detected ->
                                onMainModelChange(mainBaseUrl, mainApiKey, mainModel, detected)
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } finally {
                            isTestingMain = false
                        }
                    }
                }
            )
        }
    }

    // 2. Independent Vision Model card (single master switch: visionModelEnabled)
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = 8.dp)
                ) {
                    ConfigLabelWithHelp(
                        text = "独立视觉模型",
                        hint = ConfigHelpHints.VISION_MODEL_SECTION,
                        style = MaterialTheme.typography.titleMedium
                    )
                    Text(
                        text = if (visionModelEnabled) "已启用独立视觉协同" else "启用独立视觉模型",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (visionModelEnabled) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                }
                Switch(
                    checked = visionModelEnabled,
                    onCheckedChange = onVisionModelEnabledChange
                )
            }

            Text(
                text = buildVisionModelModeSummary(
                    visionModelEnabled = visionModelEnabled,
                    mainSupportsVision = mainSupportsVision
                ),
                style = MaterialTheme.typography.bodySmall,
                color = if (!visionModelEnabled && !mainSupportsVision) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                }
            )

            if (visionModelEnabled) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    VisionModelPresets.ALL.forEach { preset ->
                        FilterChip(
                            selected = groundingBaseUrl.trim().trimEnd('/') == preset.baseUrl &&
                                groundingModel.trim() == preset.defaultModel,
                            onClick = {
                                val nextKey = if (PrivateNetworkPolicy.isPrivateOrLoopbackEndpoint(preset.baseUrl)) {
                                    ""
                                } else {
                                    groundingApiKey
                                }
                                onGroundingModelChange(
                                    preset.baseUrl,
                                    nextKey,
                                    preset.defaultModel,
                                    true
                                )
                                visionTestResult = null
                            },
                            label = { Text(preset.displayName) }
                        )
                    }
                }

                ModelEndpointForm(
                    baseUrl = groundingBaseUrl,
                    modelName = groundingModel,
                    apiKey = groundingApiKey,
                    supportsVision = groundingSupportsVision,
                    baseUrlLabel = "接口地址 *",
                    modelLabel = "模型名称 *",
                    supportsVisionLabel = "支持图像输入",
                    supportsVisionSummary = if (groundingSupportsVision) {
                        "已确认支持图像输入：所有看屏与局部放大定位将独占路由至此模型。"
                    } else {
                        "当前未确认支持图像输入：请更换视觉模型并重新测试连接。"
                    },
                    baseUrlHint = ConfigHelpHints.VISION_BASE_URL,
                    modelHint = ConfigHelpHints.VISION_MODEL_NAME,
                    apiKeyHint = ConfigHelpHints.VISION_API_KEY,
                    supportsVisionHint = ConfigHelpHints.VISION_SUPPORTS_VISION,
                    testButtonLabel = "测试独立视觉模型连接",
                    testingButtonLabel = "正在测试连接与图像能力...",
                    isTesting = isTestingVision,
                    testResult = visionTestResult,
                    onBaseUrlChange = {
                        onGroundingModelChange(it, groundingApiKey, groundingModel, groundingSupportsVision)
                        visionTestResult = null
                    },
                    onModelNameChange = {
                        onGroundingModelChange(groundingBaseUrl, groundingApiKey, it, groundingSupportsVision)
                        visionTestResult = null
                    },
                    onApiKeyChange = {
                        onGroundingModelChange(groundingBaseUrl, it, groundingModel, groundingSupportsVision)
                        visionTestResult = null
                    },
                    onSupportsVisionChange = { checked ->
                        onGroundingModelChange(groundingBaseUrl, groundingApiKey, groundingModel, checked)
                    },
                    onTestConnection = {
                        if (isTestingVision) return@ModelEndpointForm
                        isTestingVision = true
                        visionTestResult = null
                        scope.launch {
                            try {
                                val result = openAiClient.testConnection(
                                    ModelEndpointConfig(
                                        baseUrl = groundingBaseUrl,
                                        apiKey = groundingApiKey,
                                        model = groundingModel,
                                        supportsVision = groundingSupportsVision
                                    )
                                )
                                visionTestResult = result
                                result.supportsVision?.let { detected ->
                                    onGroundingModelChange(groundingBaseUrl, groundingApiKey, groundingModel, detected)
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } finally {
                                isTestingVision = false
                            }
                        }
                    }
                )
            }
        }
    }

    // 3. Protocol options & on-demand ASR card
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = "协议选项与按需语音识别",
                style = MaterialTheme.typography.titleMedium
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = 8.dp)
                ) {
                    ConfigLabelWithHelp(
                        text = "紧凑输出协议",
                        hint = ConfigHelpHints.COMPACT_ACTION_PROTOCOL,
                        style = MaterialTheme.typography.labelLarge
                    )
                    Text(
                        text = buildCompactProtocolSummary(compactActionProtocolEnabled),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = compactActionProtocolEnabled,
                    onCheckedChange = onCompactActionProtocolChange
                )
            }

            HorizontalDivider()

            ConfigLabelWithHelp(
                text = "按需语音识别 (ASR)",
                hint = ConfigHelpHints.ASR_ENGINE_SECTION,
                style = MaterialTheme.typography.labelLarge
            )

            if (voiceMode == VoiceMode.TEXT_ONLY) {
                Text(
                    text = "当前为纯文字模式，无需配置语音接口密钥，也不占用录音或离线语音内存；如需语音指令，请在「设置」开启语音交互模式。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                Text(
                    text = "当前已开启「${voiceMode.displayName}」，请选择语音识别引擎：",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AsrProvider.entries.forEach { provider ->
                        FilterChip(
                            selected = asrProvider == provider,
                            onClick = {
                                onAsrProviderChange(provider)
                                asrTestResult = null
                            },
                            label = { Text(provider.displayName) }
                        )
                    }
                }

                when (asrProvider) {
                    AsrProvider.DASHSCOPE_FUNASR -> {
                        OutlinedTextField(
                            value = dashscopeWsEndpoint,
                            onValueChange = {
                                onDashscopeChange(it, dashscopeApiKey, dashscopeModel)
                                asrTestResult = null
                            },
                            label = { Text("阿里云百炼实时语音地址") },
                            trailingIcon = { ConfigHelpIcon(ConfigHelpHints.DASHSCOPE_WS_ENDPOINT) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        ApiKeyTextField(
                            value = dashscopeApiKey,
                            onValueChange = {
                                onDashscopeChange(dashscopeWsEndpoint, it, dashscopeModel)
                                asrTestResult = null
                            },
                            label = "阿里云百炼语音密钥",
                            helpHint = ConfigHelpHints.DASHSCOPE_API_KEY,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = dashscopeModel,
                            onValueChange = {
                                onDashscopeChange(dashscopeWsEndpoint, dashscopeApiKey, it)
                                asrTestResult = null
                            },
                            label = { Text("语音模型名称") },
                            trailingIcon = { ConfigHelpIcon(ConfigHelpHints.DASHSCOPE_MODEL) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    AsrProvider.OPENAI_WHISPER_COMPATIBLE -> {
                        OutlinedTextField(
                            value = whisperEndpoint,
                            onValueChange = {
                                onWhisperChange(it, whisperApiKey, whisperModel)
                                asrTestResult = null
                            },
                            label = { Text("Whisper 接口地址") },
                            trailingIcon = { ConfigHelpIcon(ConfigHelpHints.WHISPER_ENDPOINT) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        ApiKeyTextField(
                            value = whisperApiKey,
                            onValueChange = {
                                onWhisperChange(whisperEndpoint, it, whisperModel)
                                asrTestResult = null
                            },
                            label = "Whisper 接口密钥",
                            helpHint = ConfigHelpHints.WHISPER_API_KEY,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = whisperModel,
                            onValueChange = {
                                onWhisperChange(whisperEndpoint, whisperApiKey, it)
                                asrTestResult = null
                            },
                            label = { Text("Whisper 模型名称") },
                            trailingIcon = { ConfigHelpIcon(ConfigHelpHints.WHISPER_MODEL) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    AsrProvider.SHERPA_ONNX -> {
                        Text(
                            text = "已选择本地离线语音识别：请切换到上方「离线语音模型」标签下载模型即可离线使用。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                if (asrProvider != AsrProvider.SHERPA_ONNX) {
                    OutlinedButton(
                        onClick = {
                            if (isTestingAsr) return@OutlinedButton
                            isTestingAsr = true
                            asrTestResult = null
                            scope.launch {
                                try {
                                    asrTestResult = when (asrProvider) {
                                        AsrProvider.DASHSCOPE_FUNASR -> DashScopeFunAsrRecognizer(
                                            apiKeyProvider = { dashscopeApiKey },
                                            wsUrl = dashscopeWsEndpoint,
                                            modelName = dashscopeModel
                                        ).testConfiguration()
                                        AsrProvider.OPENAI_WHISPER_COMPATIBLE -> OpenAiWhisperRecognizer(
                                            endpoint = whisperEndpoint,
                                            apiKey = whisperApiKey,
                                            model = whisperModel
                                        ).testConfiguration()
                                        AsrProvider.SHERPA_ONNX -> null
                                    }
                                } catch (e: CancellationException) {
                                    throw e
                                } finally {
                                    isTestingAsr = false
                                }
                            }
                        },
                        enabled = !isTestingAsr,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(if (isTestingAsr) "正在测试语音配置..." else "测试配置")
                    }
                    ConnectionTestResultBanner(result = asrTestResult, isTesting = isTestingAsr)
                }
            }
        }
    }

    if (hasUnsavedChanges) {
        Card(
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.secondaryContainer
            ),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "当前有未保存修改，保存后才会对工作台生效。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.weight(1f)
                )
                TextButton(onClick = onResetDrafts) {
                    Text("还原")
                }
            }
        }
    }

    Button(
        onClick = onSaveModelConfig,
        modifier = Modifier.fillMaxWidth()
    ) {
        Text(if (hasUnsavedChanges) "保存模型配置（有未保存修改）" else "保存模型配置")
    }
}

@Composable
private fun ModelEndpointForm(
    baseUrl: String,
    modelName: String,
    apiKey: String,
    supportsVision: Boolean,
    baseUrlLabel: String,
    modelLabel: String,
    supportsVisionLabel: String,
    supportsVisionSummary: String,
    baseUrlHint: ConfigHelpHint,
    modelHint: ConfigHelpHint,
    apiKeyHint: ConfigHelpHint,
    supportsVisionHint: ConfigHelpHint,
    testButtonLabel: String,
    testingButtonLabel: String,
    isTesting: Boolean,
    testResult: ConnectionTestResult?,
    onBaseUrlChange: (String) -> Unit,
    onModelNameChange: (String) -> Unit,
    onApiKeyChange: (String) -> Unit,
    onSupportsVisionChange: (Boolean) -> Unit,
    onTestConnection: () -> Unit
) {
    val isPrivateUrl = PrivateNetworkPolicy.isPrivateOrLoopbackEndpoint(baseUrl)
    val effectiveApiKeyLabel = if (isPrivateUrl) {
        "API Key（私网/本地服务可选留空）"
    } else {
        "API Key *"
    }

    OutlinedTextField(
        value = baseUrl,
        onValueChange = onBaseUrlChange,
        label = { Text(baseUrlLabel) },
        trailingIcon = { ConfigHelpIcon(baseUrlHint) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth()
    )
    OutlinedTextField(
        value = modelName,
        onValueChange = onModelNameChange,
        label = { Text(modelLabel) },
        trailingIcon = { ConfigHelpIcon(modelHint) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth()
    )
    ApiKeyTextField(
        value = apiKey,
        onValueChange = onApiKeyChange,
        label = effectiveApiKeyLabel,
        helpHint = apiKeyHint,
        modifier = Modifier.fillMaxWidth()
    )

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = 8.dp)
        ) {
            ConfigLabelWithHelp(
                text = supportsVisionLabel,
                hint = supportsVisionHint,
                style = MaterialTheme.typography.labelLarge
            )
            Text(
                text = supportsVisionSummary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(
            checked = supportsVision,
            onCheckedChange = onSupportsVisionChange
        )
    }

    OutlinedButton(
        onClick = onTestConnection,
        enabled = !isTesting,
        modifier = Modifier.fillMaxWidth()
    ) {
        Text(if (isTesting) testingButtonLabel else testButtonLabel)
    }
    ConnectionTestResultBanner(result = testResult, isTesting = isTesting)

    if (testResult?.success == false && isPrivateUrl) {
        Card(
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant
            ),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = "本地/局域网连接排查建议：",
                    style = MaterialTheme.typography.labelLarge
                )
                Text(
                    text = "1. 确认手机与目标主机处于同一局域网 Wi-Fi 下；\n" +
                        "2. 确认服务端已监听 0.0.0.0（而非仅 127.0.0.1）；\n" +
                        "3. 确认主机防火墙已放行对应服务端口。",
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
    }
}
