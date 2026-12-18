package com.gameagent.assistant.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.gameagent.assistant.core.config.AppConfig
import com.gameagent.assistant.core.config.AsrProvider
import com.gameagent.assistant.core.config.VoiceMode
import com.gameagent.assistant.core.network.PrivateNetworkPolicy
import com.gameagent.assistant.core.pipeline.PipelinePackage
import com.gameagent.assistant.service.capture.AgentRuntimeState

internal fun buildWorkbenchAiSummary(config: AppConfig): String {
    val mainName = config.mainModel.model.trim().ifBlank { "未配置主模型" }
    val visionName = config.groundingModel.model.trim()
    val compactTag = if (config.compactActionProtocolEnabled) " · 紧凑输出协议" else ""
    return when {
        config.mainModel.isAllBlank() -> "尚未接入主模型，请先前往「模型中心」配置"
        config.visionModelEnabled -> {
            if (!config.groundingModel.isComplete() || !config.groundingModel.supportsVision) {
                "独立视觉协同（待补全有效配置）· 规划：$mainName$compactTag"
            } else {
                val scopeLabel = if (PrivateNetworkPolicy.isPrivateOrLoopbackEndpoint(config.groundingModel.baseUrl)) {
                    "本地/局域网服务"
                } else {
                    "独立视觉协同"
                }
                "看屏（$scopeLabel）：$visionName · 规划总结：$mainName$compactTag"
            }
        }
        config.mainModel.supportsVision ->
            "主模型统一处理：$mainName$compactTag"
        else ->
            "$mainName（不支持图像输入，请开启独立视觉模型）$compactTag"
    }
}

internal fun buildWorkbenchVoiceSummary(config: AppConfig): String = when (config.voiceMode) {
    VoiceMode.TEXT_ONLY -> "纯文字模式（不占麦克风）"
    VoiceMode.PUSH_TO_TALK -> {
        val engine = if (config.asrProvider == AsrProvider.SHERPA_ONNX) "本地离线语音" else "云端语音"
        "按住悬浮胶囊说话（$engine）"
    }
    VoiceMode.CONTINUOUS_VAD -> {
        val engine = if (config.asrProvider == AsrProvider.SHERPA_ONNX) "本地离线语音" else "云端语音"
        "持续监听自动断句（$engine）"
    }
}

@Composable
internal fun WorkbenchTab(
    config: AppConfig,
    permissions: PermissionSnapshot,
    runtimeState: AgentRuntimeState,
    pipelines: List<PipelinePackage>,
    requiresMediaProjection: Boolean,
    feedbackError: String?,
    feedbackSuccess: String?,
    feedbackActionLabel: String? = null,
    onFeedbackAction: (() -> Unit)? = null,
    onDismissFeedback: () -> Unit,
    onJumpToModelCenter: () -> Unit,
    onJumpToFixVision: () -> Unit = onJumpToModelCenter,
    onJumpToTaskLibrary: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onRequestNotificationPermission: () -> Unit,
    onRequestAudioPermission: () -> Unit,
    onStartAssistant: () -> Unit,
    onStopAssistant: () -> Unit,
    onQuickRunPipeline: (PipelinePackage) -> Unit,
    onStopFastPath: () -> Unit
) {
    val scrollState = rememberScrollState()

    val aiSummary = remember(config) { buildWorkbenchAiSummary(config) }
    val voiceSummary = remember(config) { buildWorkbenchVoiceSummary(config) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = "灵指 · 工作台",
            style = MaterialTheme.typography.headlineSmall
        )

        val activeError = feedbackError ?: runtimeState.lastError
        FeedbackBanner(
            errorText = activeError,
            successText = feedbackSuccess,
            actionLabel = feedbackActionLabel,
            onActionClick = onFeedbackAction,
            onDismiss = onDismissFeedback
        )

        // Missing permissions or model quick-action guidance bars
        if (!permissions.accessibilityEnabled) {
            GuidanceActionCard(
                title = "尚未开启「灵指触控」无障碍服务",
                subtitle = "开启后才能显示桌面悬浮胶囊并帮你点击操作",
                buttonLabel = "去开启",
                onClick = onOpenAccessibilitySettings
            )
        }
        if (!permissions.notificationGranted) {
            GuidanceActionCard(
                title = "尚未开启前台通知权限",
                subtitle = "用于稳定显示运行状态与快速返回助手",
                buttonLabel = "去开启",
                onClick = onRequestNotificationPermission
            )
        }
        if (config.voiceMode != VoiceMode.TEXT_ONLY && !permissions.audioGranted) {
            GuidanceActionCard(
                title = "当前已启用语音模式，需要麦克风权限",
                subtitle = "授予麦克风权限后即可通过语音下达指令",
                buttonLabel = "去开启",
                onClick = onRequestAudioPermission
            )
        }
        if (!config.mainModel.isComplete()) {
            GuidanceActionCard(
                title = "尚未配置主模型",
                subtitle = "只需填入 1 个大模型接口与模型名称（公网需密钥）即可开始",
                buttonLabel = "去模型中心",
                onClick = onJumpToModelCenter
            )
        }
        if (!config.mainModel.supportsVision && !config.visionModelEnabled) {
            GuidanceActionCard(
                title = "主模型不支持图像输入",
                subtitle = "请前往「模型中心」开启并配置「独立视觉模型」，或更换支持看图的主模型",
                buttonLabel = "去配置视觉模型",
                onClick = onJumpToFixVision
            )
        } else if (config.visionModelEnabled && (!config.groundingModel.isComplete() || !config.groundingModel.supportsVision)) {
            GuidanceActionCard(
                title = "独立视觉模型配置未完成",
                subtitle = "已开启独立视觉模型，请补全接口地址、模型名称并确认支持图像输入",
                buttonLabel = "去模型中心",
                onClick = onJumpToFixVision
            )
        }

        // Core status & start/stop card
        Card(
            colors = CardDefaults.cardColors(
                containerColor = if (runtimeState.isServiceRunning) {
                    MaterialTheme.colorScheme.primaryContainer
                } else {
                    MaterialTheme.colorScheme.surfaceVariant
                }
            ),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = if (runtimeState.isServiceRunning) "悬浮助手运行中" else "待命中",
                    style = MaterialTheme.typography.titleLarge,
                    color = if (runtimeState.isServiceRunning) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
                if (runtimeState.isServiceRunning && runtimeState.statusText.isNotBlank()) {
                    Text(
                        text = "当前进展：${runtimeState.statusText}",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                Text(
                    text = "AI 协同：$aiSummary",
                    style = MaterialTheme.typography.bodySmall
                )
                Text(
                    text = "交互方式：$voiceSummary",
                    style = MaterialTheme.typography.bodySmall
                )

                if (!runtimeState.isServiceRunning) {
                    Button(
                        onClick = onStartAssistant,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(if (requiresMediaProjection) "授权屏幕录制并启动悬浮助手" else "启动悬浮助手")
                    }
                } else {
                    Button(
                        onClick = onStopAssistant,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error
                        ),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("停止运行")
                    }
                }
            }
        }

        // Quick offline tasks (up to 3)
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
                    Text(
                        text = "快捷运行我的任务",
                        style = MaterialTheme.typography.titleMedium
                    )
                    if (pipelines.isNotEmpty()) {
                        OutlinedButton(onClick = onJumpToTaskLibrary) {
                            Text("全部 (${pipelines.size})")
                        }
                    }
                }

                if (pipelines.isEmpty()) {
                    Text(
                        text = "暂无离线任务。开启悬浮助手并录制 1～2 轮操作后，可在「任务库」一键生成本地离线任务。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    pipelines.take(3).forEach { pipe ->
                        val isRunningThis = runtimeState.isFastPathRunning &&
                            runtimeState.activePipelineId == pipe.id
                        Card(
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surface
                            ),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(
                                    modifier = Modifier
                                        .weight(1f)
                                        .padding(end = 8.dp)
                                ) {
                                    Text(
                                        text = if (pipe.pinned) "【置顶】${pipe.effectiveDisplayName()}" else pipe.effectiveDisplayName(),
                                        style = MaterialTheme.typography.titleSmall
                                    )
                                    Text(
                                        text = "${pipe.sceneTypeLabel()} · 共 ${pipe.resolvePipelineNodes().size} 步 · v${pipe.version}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                if (isRunningThis) {
                                    OutlinedButton(onClick = onStopFastPath) {
                                        Text("停止")
                                    }
                                } else {
                                    Button(onClick = { onQuickRunPipeline(pipe) }) {
                                        Text("立即开跑")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun GuidanceActionCard(
    title: String,
    subtitle: String,
    buttonLabel: String,
    onClick: () -> Unit
) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 8.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer
                )
            }
            OutlinedButton(onClick = onClick) {
                Text(buttonLabel)
            }
        }
    }
}
