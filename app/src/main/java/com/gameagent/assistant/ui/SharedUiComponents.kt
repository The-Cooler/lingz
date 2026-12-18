package com.gameagent.assistant.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.gameagent.assistant.BuildConfig
import com.gameagent.assistant.R
import com.gameagent.assistant.core.config.AppConfig
import com.gameagent.assistant.core.config.MainModelPreset
import com.gameagent.assistant.core.config.MainModelPresets
import com.gameagent.assistant.core.diagnostics.DiagnosticsLogCollector
import com.gameagent.assistant.core.network.ConnectionTestResult
import com.gameagent.assistant.service.accessibility.GameAccessibilityService
import com.gameagent.assistant.service.capture.AgentRuntimeState

internal enum class MainTab(
    val title: String,
    @DrawableRes val iconRes: Int
) {
    WORKBENCH("工作台", R.drawable.ic_tab_workbench),
    TASK_LIBRARY("任务库", R.drawable.ic_tab_tasks),
    MODEL_CENTER("模型中心", R.drawable.ic_tab_models),
    SETTINGS("设置", R.drawable.ic_tab_settings)
}

internal enum class ModelCenterSubTab(val title: String) {
    INFERENCE_MODELS("推理模型接入"),
    LOCAL_STORE("离线语音模型")
}

internal data class PermissionSnapshot(
    val accessibilityEnabled: Boolean,
    val audioGranted: Boolean,
    val notificationGranted: Boolean,
    val batteryOptimizationIgnored: Boolean
)

internal fun readPermissions(context: Context): PermissionSnapshot {
    val audioGranted = ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.RECORD_AUDIO
    ) == PackageManager.PERMISSION_GRANTED

    val notificationGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
    } else {
        true
    }

    val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    val batteryIgnored = pm.isIgnoringBatteryOptimizations(context.packageName)

    return PermissionSnapshot(
        accessibilityEnabled = GameAccessibilityService.isServiceEnabled(context),
        audioGranted = audioGranted,
        notificationGranted = notificationGranted,
        batteryOptimizationIgnored = batteryIgnored
    )
}

internal fun openBatteryOptimizationSettings(context: Context): String? {
    @SuppressLint("BatteryLife")
    val directIntent = Intent(
        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
        Uri.parse("package:${context.packageName}")
    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    return try {
        context.startActivity(directIntent)
        null
    } catch (_: ActivityNotFoundException) {
        val fallbackIntent = Intent(
            Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(fallbackIntent)
            null
        } catch (fallbackErr: Exception) {
            "无法自动打开电池省电设置，请在系统设置中将「灵指」电池策略设为无限制：${fallbackErr.message}"
        }
    }
}

internal fun openAppDetailsSettings(context: Context) {
    val intent = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.parse("package:${context.packageName}")
    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    context.startActivity(intent)
}

@Composable
internal fun ApiKeyTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    helpHint: ConfigHelpHint? = null,
    modifier: Modifier = Modifier
) {
    var visible by remember { mutableStateOf(false) }

    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        singleLine = true,
        visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
        trailingIcon = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { visible = !visible }) {
                    Text(if (visible) "隐藏" else "显示")
                }
                if (helpHint != null) {
                    ConfigHelpIcon(helpHint)
                }
            }
        },
        modifier = modifier
    )
}

@Composable
internal fun ConnectionTestResultBanner(
    result: ConnectionTestResult?,
    isTesting: Boolean,
    modifier: Modifier = Modifier
) {
    if (isTesting) {
        Text(
            text = "正在测试模型连接，请稍候...",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = modifier
        )
        return
    }
    if (result == null) return

    Card(
        colors = CardDefaults.cardColors(
            containerColor = if (result.success) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.errorContainer
            }
        ),
        modifier = modifier.fillMaxWidth()
    ) {
        Text(
            text = if (result.success) "✓ ${result.message}" else "✕ ${result.message}",
            color = if (result.success) {
                MaterialTheme.colorScheme.onPrimaryContainer
            } else {
                MaterialTheme.colorScheme.onErrorContainer
            },
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
        )
    }
}

@Composable
internal fun FeedbackBanner(
    errorText: String?,
    successText: String?,
    actionLabel: String? = null,
    onActionClick: (() -> Unit)? = null,
    onDismiss: () -> Unit = {}
) {
    if (errorText != null) {
        Card(
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.errorContainer
            ),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = errorText,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    style = MaterialTheme.typography.bodyMedium
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (actionLabel != null && onActionClick != null) {
                        OutlinedButton(onClick = onActionClick) {
                            Text(actionLabel)
                        }
                    }
                    TextButton(onClick = onDismiss) {
                        Text("知道了")
                    }
                }
            }
        }
    } else if (successText != null) {
        Card(
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.primaryContainer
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
                    text = successText,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f)
                )
                TextButton(onClick = onDismiss) {
                    Text("关闭")
                }
            }
        }
    }
}

internal fun resolveSelectedMainPresetId(
    baseUrl: String,
    explicitCustomSelected: Boolean
): String? {
    val normalized = baseUrl.trim().trimEnd('/')
    if (normalized.isEmpty()) {
        return if (explicitCustomSelected) "custom" else null
    }
    val matched = MainModelPresets.ALL.firstOrNull { preset ->
        preset.id != "custom" && preset.baseUrl == normalized
    }
    return matched?.id ?: "custom"
}

internal fun applyMainPresetApiKey(
    preset: MainModelPreset,
    currentApiKey: String
): String {
    if (preset.defaultApiKeyHint.isNotEmpty()) {
        return if (currentApiKey.isBlank()) preset.defaultApiKeyHint else currentApiKey
    }
    return if (currentApiKey.trim() == "ollama") "" else currentApiKey
}

internal fun maskApiKey(rawKey: String): String {
    val trimmed = rawKey.trim()
    if (trimmed.isEmpty()) return "未填写"
    return DiagnosticsLogCollector.maskSecret(trimmed)
}

internal fun buildSanitizedDiagnosticSummary(
    config: AppConfig,
    permissions: PermissionSnapshot,
    runtimeState: AgentRuntimeState
): String {
    val permSummary = "无障碍=${if (permissions.accessibilityEnabled) "已开启" else "未开启"}, " +
        "通知=${if (permissions.notificationGranted) "已开启" else "未开启"}, " +
        "麦克风=${if (permissions.audioGranted) "已开启" else "未开启"}, " +
        "电池不限制=${if (permissions.batteryOptimizationIgnored) "已开启" else "未开启"}, " +
        "运行中=${runtimeState.isServiceRunning}, 当前状态=${runtimeState.statusText}"
    val report = DiagnosticsLogCollector.shared.buildSanitizedReport(
        appVersion = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
        sdkInt = Build.VERSION.SDK_INT,
        deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
        permissionsSummary = permSummary,
        config = config
    )
    return if (runtimeState.lastError.isNullOrBlank()) {
        report
    } else {
        val safeError = DiagnosticsLogCollector.sanitizeText(
            runtimeState.lastError,
            DiagnosticsLogCollector.collectKnownSecrets(config)
        )
        "$report\n当前异常: $safeError"
    }
}
