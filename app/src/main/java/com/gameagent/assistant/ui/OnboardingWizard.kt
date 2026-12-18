package com.gameagent.assistant.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.gameagent.assistant.core.config.KillSwitchTriggerMode
import com.gameagent.assistant.core.config.MainModelPreset
import com.gameagent.assistant.core.config.MainModelPresets
import com.gameagent.assistant.core.config.ModelEndpointConfig
import com.gameagent.assistant.core.network.ConnectionTestResult
import com.gameagent.assistant.core.network.OpenAiCompatibleClient
import com.gameagent.assistant.core.network.PrivateNetworkPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun OnboardingWizard(
    permissions: PermissionSnapshot,
    mainBaseUrl: String,
    mainApiKey: String,
    mainModel: String,
    mainSupportsVision: Boolean,
    killSwitchTriggerMode: KillSwitchTriggerMode,
    openAiClient: OpenAiCompatibleClient,
    onMainModelChange: (baseUrl: String, apiKey: String, model: String, supportsVision: Boolean) -> Unit,
    onRequestAccessibility: () -> Unit,
    onRequestNotification: () -> Unit,
    onRequestBatteryOptimization: () -> Unit,
    onRequestAudio: () -> Unit,
    onSaveModelAndAdvance: () -> String?,
    onComplete: () -> Unit,
    onSkip: () -> Unit
) {
    var step by remember { mutableIntStateOf(1) }
    var explicitCustomSelected by remember { mutableStateOf(false) }
    var isTestingConnection by remember { mutableStateOf(false) }
    var connectionResult by remember { mutableStateOf<ConnectionTestResult?>(null) }
    var stepError by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    Scaffold { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(
                        text = "欢迎使用 灵指",
                        style = MaterialTheme.typography.headlineSmall
                    )
                    Text(
                        text = "第 $step / 3 步",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                TextButton(onClick = onSkip) {
                    Text("跳过")
                }
            }

            LinearProgressIndicator(
                progress = { step / 3f },
                modifier = Modifier.fillMaxWidth()
            )

            if (stepError != null) {
                FeedbackBanner(
                    errorText = stepError,
                    successText = null,
                    onDismiss = { stepError = null }
                )
            }

            when (step) {
                1 -> {
                    Text(
                        text = "步骤 1 · 系统权限体检",
                        style = MaterialTheme.typography.titleMedium
                    )
                    Text(
                        text = "先把必需权限打开，灵指才能看懂屏幕并帮你点击操作；默认纯文字模式无需开启麦克风。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    OnboardingPermissionItem(
                        title = "灵指触控无障碍服务（必选）",
                        description = "用于读取界面内容、模拟真人点击滑动，以及随时按音量下键急停。",
                        granted = permissions.accessibilityEnabled,
                        onOpenSettings = onRequestAccessibility
                    )
                    OnboardingPermissionItem(
                        title = "前台通知权限（必选）",
                        description = "用于在状态栏显示运行状态，保证悬浮助手稳定不被误关。",
                        granted = permissions.notificationGranted,
                        onOpenSettings = onRequestNotification
                    )
                    OnboardingPermissionItem(
                        title = "电池不限制（推荐防杀后台）",
                        description = "防止连续执行任务时被系统省电策略自动清理。",
                        granted = permissions.batteryOptimizationIgnored,
                        onOpenSettings = onRequestBatteryOptimization
                    )
                    OnboardingPermissionItem(
                        title = "麦克风权限（仅语音需要，可先跳过）",
                        description = "只有当你在设置里开启按住说话或持续监听时才需要用到。",
                        granted = permissions.audioGranted,
                        onOpenSettings = onRequestAudio
                    )

                    Spacer(modifier = Modifier.height(4.dp))
                    Button(
                        onClick = {
                            stepError = null
                            step = 2
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("下一步：接入一个 AI 模型")
                    }
                }

                2 -> {
                    Text(
                        text = "步骤 2 · 接入一个 AI 模型",
                        style = MaterialTheme.typography.titleMedium
                    )
                    Text(
                        text = "选一个常用的大模型服务商，粘贴密钥并点「测试连接」确认可用即可。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    val activePresetId = resolveSelectedMainPresetId(mainBaseUrl, explicitCustomSelected)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        MainModelPresets.ALL.forEach { preset: MainModelPreset ->
                            FilterChip(
                                selected = activePresetId == preset.id,
                                onClick = {
                                    explicitCustomSelected = preset.id == "custom"
                                    val nextKey = applyMainPresetApiKey(preset, mainApiKey)
                                    onMainModelChange(
                                        preset.baseUrl,
                                        nextKey,
                                        preset.defaultModel,
                                        preset.supportsVision
                                    )
                                    connectionResult = null
                                    stepError = null
                                },
                                label = { Text(preset.displayName) }
                            )
                        }
                    }

                    if (!mainSupportsVision) {
                        Card(
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.secondaryContainer
                            ),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = "提示：当前主模型不支持图像输入。进入工作台后，请在「模型中心」开启并配置「独立视觉模型」。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.padding(12.dp)
                            )
                        }
                    }

                    val isPrivateUrl = PrivateNetworkPolicy.isPrivateOrLoopbackEndpoint(mainBaseUrl)
                    OutlinedTextField(
                        value = mainBaseUrl,
                        onValueChange = {
                            explicitCustomSelected = false
                            onMainModelChange(it, mainApiKey, mainModel, mainSupportsVision)
                            connectionResult = null
                        },
                        label = { Text("接口地址") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = mainModel,
                        onValueChange = {
                            onMainModelChange(mainBaseUrl, mainApiKey, it, mainSupportsVision)
                            connectionResult = null
                        },
                        label = { Text("模型名称") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    ApiKeyTextField(
                        value = mainApiKey,
                        onValueChange = {
                            onMainModelChange(mainBaseUrl, it, mainModel, mainSupportsVision)
                            connectionResult = null
                        },
                        label = if (isPrivateUrl) "模型密钥（私网/本地服务可选留空）" else "模型密钥 (API Key)",
                        modifier = Modifier.fillMaxWidth()
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "支持图像输入（可直接看屏）",
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f)
                        )
                        Switch(
                            checked = mainSupportsVision,
                            onCheckedChange = { checked ->
                                onMainModelChange(mainBaseUrl, mainApiKey, mainModel, checked)
                            }
                        )
                    }

                    OutlinedButton(
                        onClick = {
                            if (isTestingConnection) return@OutlinedButton
                            isTestingConnection = true
                            connectionResult = null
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
                                    connectionResult = result
                                    result.supportsVision?.let { detected ->
                                        onMainModelChange(mainBaseUrl, mainApiKey, mainModel, detected)
                                    }
                                } catch (e: CancellationException) {
                                    throw e
                                } finally {
                                    isTestingConnection = false
                                }
                            }
                        },
                        enabled = !isTestingConnection,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(if (isTestingConnection) "正在测试连接与图像能力..." else "测试连接")
                    }

                    ConnectionTestResultBanner(
                        result = connectionResult,
                        isTesting = isTestingConnection
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                stepError = null
                                step = 1
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("上一步")
                        }
                        Button(
                            onClick = {
                                val err = onSaveModelAndAdvance()
                                if (err != null) {
                                    stepError = err
                                } else {
                                    stepError = null
                                    step = 3
                                }
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("保存并下一步")
                        }
                    }
                }

                else -> {
                    Text(
                        text = "步骤 3 · 完成起飞",
                        style = MaterialTheme.typography.titleMedium
                    )
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = "已准备就绪！",
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Text(
                                text = "• 起步模式：纯文字模式（不占用麦克风、零语音模型内存占用，随时可在「设置」开启语音）。",
                                style = MaterialTheme.typography.bodySmall
                            )
                            Text(
                                text = "• 保命急停快捷键：${killSwitchTriggerMode.displayName}。遇到点错或弹窗失控时，按下实体音量下键即可一秒全部停下。",
                                style = MaterialTheme.typography.bodySmall
                            )
                            Text(
                                text = "• 需要重温指引时，可随时前往「设置 → 重新查看新手引导」。",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = { step = 2 },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("上一步")
                        }
                        Button(
                            onClick = onComplete,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("进入工作台")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun OnboardingPermissionItem(
    title: String,
    description: String,
    granted: Boolean,
    onOpenSettings: () -> Unit
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall
                )
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (granted) {
                Text(
                    text = "✓ 已开启",
                    color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.labelLarge
                )
            } else {
                OutlinedButton(onClick = onOpenSettings) {
                    Text("去开启")
                }
            }
        }
    }
}
