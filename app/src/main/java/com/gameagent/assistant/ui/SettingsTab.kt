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
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.gameagent.assistant.core.config.AppConfig
import com.gameagent.assistant.core.config.HumanizedTouchProfile
import com.gameagent.assistant.core.config.KillSwitchTriggerMode
import com.gameagent.assistant.core.config.ThemeMode
import com.gameagent.assistant.core.config.VoiceMode
import com.gameagent.assistant.core.memory.SensitiveAppBlacklist
import java.util.Locale
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SettingsTab(
    themeMode: ThemeMode,
    voiceMode: VoiceMode,
    enableAec: Boolean,
    vadSpeechThreshold: Float,
    vadSilenceDurationMs: Int,
    killSwitchTriggerMode: KillSwitchTriggerMode,
    allowBackgroundAfterSwipeKill: Boolean,
    humanizedTouchProfile: HumanizedTouchProfile,
    audioPermissionGranted: Boolean,
    feedbackError: String?,
    feedbackSuccess: String?,
    onDismissFeedback: () -> Unit,
    onThemeModeChange: (ThemeMode) -> Unit,
    onVoiceModeChange: (VoiceMode) -> Unit,
    onRequestAudioPermission: () -> Unit,
    onEnableAecChange: (Boolean) -> Unit,
    onVadParamsChanged: (threshold: Float, silenceMs: Int) -> Unit,
    onSaveVadParams: () -> Unit,
    onKillSwitchTriggerModeChange: (KillSwitchTriggerMode) -> Unit,
    onAllowBackgroundChange: (Boolean) -> Unit,
    onTouchProfileChange: (HumanizedTouchProfile) -> Unit,
    onCopyDiagnosticLog: () -> Unit,
    onReopenOnboarding: () -> Unit,
    sensitiveAppBlacklist: List<String> = SensitiveAppBlacklist.DEFAULT_RULES,
    onAddBlacklistRule: (String) -> Unit = {},
    onRemoveBlacklistRule: (String) -> Unit = {},
    onResetBlacklistDefaults: () -> Unit = {}
) {
    var newBlacklistRule by remember { mutableStateOf("") }
    var showAllBlacklistRules by remember { mutableStateOf(false) }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = "设置",
            style = MaterialTheme.typography.headlineSmall
        )

        FeedbackBanner(
            errorText = feedbackError,
            successText = feedbackSuccess,
            onDismiss = onDismissFeedback
        )

        // 0. Appearance theme mode
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                ConfigLabelWithHelp(
                    text = "外观主题",
                    hint = ConfigHelpHints.THEME_MODE,
                    style = MaterialTheme.typography.titleMedium
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ThemeMode.entries.forEach { mode ->
                        FilterChip(
                            selected = themeMode == mode,
                            onClick = { onThemeModeChange(mode) },
                            label = { Text(mode.displayName) }
                        )
                    }
                }
                Text(
                    text = themeMode.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // 1. Voice interaction mode & audio settings
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                ConfigLabelWithHelp(
                    text = "语音交互模式",
                    hint = ConfigHelpHints.VOICE_MODE,
                    style = MaterialTheme.typography.titleMedium
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    VoiceMode.entries.forEach { mode ->
                        FilterChip(
                            selected = voiceMode == mode,
                            onClick = { onVoiceModeChange(mode) },
                            label = { Text(mode.displayName) }
                        )
                    }
                }
                Text(
                    text = voiceMode.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                if (voiceMode != VoiceMode.TEXT_ONLY && !audioPermissionGranted) {
                    OutlinedButton(onClick = onRequestAudioPermission) {
                        Text("去开启麦克风权限")
                    }
                }

                if (voiceMode != VoiceMode.TEXT_ONLY) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            ConfigLabelWithHelp(
                                text = "收音降噪模式",
                                hint = ConfigHelpHints.AEC_SWITCH,
                                style = MaterialTheme.typography.labelLarge
                            )
                            Text(
                                text = if (enableAec) {
                                    "游戏外放降噪（减少游戏背景音误触发）"
                                } else {
                                    "耳机 / 静音直录（戴耳机或关闭游戏声音时更清晰）"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(checked = enableAec, onCheckedChange = onEnableAecChange)
                    }

                    ConfigLabelWithHelp(
                        text = "人声灵敏度阈值：${String.format(Locale.US, "%.2f", vadSpeechThreshold)}（越低越灵敏）",
                        hint = ConfigHelpHints.VAD_THRESHOLD
                    )
                    Slider(
                        value = vadSpeechThreshold,
                        onValueChange = { value ->
                            val snapped = ((value * 20f).roundToInt() / 20f)
                                .coerceIn(AppConfig.MIN_VAD_SPEECH_THRESHOLD, AppConfig.MAX_VAD_SPEECH_THRESHOLD)
                            onVadParamsChanged(snapped, vadSilenceDurationMs)
                        },
                        valueRange = AppConfig.MIN_VAD_SPEECH_THRESHOLD..AppConfig.MAX_VAD_SPEECH_THRESHOLD
                    )

                    ConfigLabelWithHelp(
                        text = "静音断句时长：${vadSilenceDurationMs} ms",
                        hint = ConfigHelpHints.VAD_SILENCE_MS
                    )
                    Slider(
                        value = vadSilenceDurationMs.toFloat(),
                        onValueChange = { value ->
                            val snapped = ((value / 32f).roundToInt() * 32)
                                .coerceIn(AppConfig.MIN_VAD_SILENCE_DURATION_MS, AppConfig.MAX_VAD_SILENCE_DURATION_MS)
                            onVadParamsChanged(vadSpeechThreshold, snapped)
                        },
                        valueRange = AppConfig.MIN_VAD_SILENCE_DURATION_MS.toFloat()..AppConfig.MAX_VAD_SILENCE_DURATION_MS.toFloat()
                    )

                    OutlinedButton(
                        onClick = onSaveVadParams,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("保存语音灵敏度与断句参数")
                    }
                }
            }
        }

        // 2. Kill switch & background lifecycle
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                ConfigLabelWithHelp(
                    text = "急停快捷键（音量下键）",
                    hint = ConfigHelpHints.KILL_SWITCH_MODE,
                    style = MaterialTheme.typography.titleMedium
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    KillSwitchTriggerMode.entries.forEach { mode ->
                        FilterChip(
                            selected = killSwitchTriggerMode == mode,
                            onClick = { onKillSwitchTriggerModeChange(mode) },
                            label = { Text(mode.displayName) }
                        )
                    }
                }
                Text(
                    text = killSwitchTriggerMode.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        ConfigLabelWithHelp(
                            text = "允许划掉后台卡片后继续挂机",
                            hint = ConfigHelpHints.BACKGROUND_SURVIVAL,
                            style = MaterialTheme.typography.labelLarge
                        )
                        Text(
                            text = if (allowBackgroundAfterSwipeKill) {
                                "已开启：从手机最近任务划掉灵指卡片后仍保持运行"
                            } else {
                                "默认关闭：从最近任务划掉卡片立即自动停服释放内存"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = allowBackgroundAfterSwipeKill,
                        onCheckedChange = onAllowBackgroundChange
                    )
                }
            }
        }

        // 3. Global humanized touch profile
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                ConfigLabelWithHelp(
                    text = "全局拟人触控档位",
                    hint = ConfigHelpHints.TOUCH_PROFILE,
                    style = MaterialTheme.typography.titleMedium
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    HumanizedTouchProfile.entries.forEach { profile ->
                        FilterChip(
                            selected = humanizedTouchProfile == profile,
                            onClick = { onTouchProfileChange(profile) },
                            label = { Text(profile.displayName) }
                        )
                    }
                }
                Text(
                    text = humanizedTouchProfile.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // 4. Sensitive App Blacklist
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                ConfigLabelWithHelp(
                    text = "敏感应用黑名单（${sensitiveAppBlacklist.size} 条）",
                    hint = ConfigHelpHints.SENSITIVE_APP_BLACKLIST,
                    style = MaterialTheme.typography.titleMedium
                )
                Text(
                    text = "名单内的银行、支付、密码管理或安全设置应用会完全跳过记忆，不记录任何步骤与提示。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedTextField(
                        value = newBlacklistRule,
                        onValueChange = { newBlacklistRule = it },
                        label = { Text("应用包名或特征（如 com.example.bank）") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    Button(
                        enabled = newBlacklistRule.isNotBlank(),
                        onClick = {
                            onAddBlacklistRule(newBlacklistRule.trim())
                            newBlacklistRule = ""
                        }
                    ) {
                        Text("添加")
                    }
                }
                val visibleRules = if (showAllBlacklistRules) {
                    sensitiveAppBlacklist
                } else {
                    sensitiveAppBlacklist.take(6)
                }
                visibleRules.forEach { rule ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = SensitiveAppBlacklist.formatRuleForDisplay(rule),
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier
                                .weight(1f)
                                .padding(end = 8.dp)
                        )
                        TextButton(onClick = { onRemoveBlacklistRule(rule) }) {
                            Text("移除", color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (sensitiveAppBlacklist.size > 6) {
                        TextButton(onClick = { showAllBlacklistRules = !showAllBlacklistRules }) {
                            Text(
                                if (showAllBlacklistRules) {
                                    "收起名单"
                                } else {
                                    "展开全部 (${sensitiveAppBlacklist.size})"
                                }
                            )
                        }
                    }
                    TextButton(onClick = onResetBlacklistDefaults) {
                        Text("恢复默认保护名单")
                    }
                }
            }
        }

        // 5. Diagnostics & onboarding replay
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                ConfigLabelWithHelp(
                    text = "诊断与帮助",
                    hint = ConfigHelpHints.DIAGNOSTIC_LOG,
                    style = MaterialTheme.typography.titleMedium
                )
                Button(
                    onClick = onCopyDiagnosticLog,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("一键复制脱敏诊断日志")
                }
                OutlinedButton(
                    onClick = onReopenOnboarding,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("重新查看新手引导")
                }
            }
        }

        BuildVariantDiagnostics.DebugPanel()
    }
}
