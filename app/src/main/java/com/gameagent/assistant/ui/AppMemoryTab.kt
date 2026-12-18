package com.gameagent.assistant.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.gameagent.assistant.core.memory.AppMemoryStore
import com.gameagent.assistant.core.memory.AppMemoryUiSummary
import com.gameagent.assistant.core.memory.PlaybookPackageInspection
import com.gameagent.assistant.core.memory.PlaybookUiItem
import com.gameagent.assistant.core.memory.PrivacySanitizer

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AppMemorySection(
    appMemories: List<AppMemoryUiSummary>,
    onToggleMemoryEnabled: (packageName: String, enabled: Boolean) -> Unit,
    onUpdateOverview: (packageName: String, overview: String) -> Unit,
    onAddTip: (packageName: String, tip: String) -> Unit,
    onUpdateTip: (packageName: String, index: Int, tip: String) -> Unit,
    onDeleteTip: (packageName: String, index: Int) -> Unit,
    onUpdatePlaybook: (packageName: String, docId: String, title: String, summary: String, content: String) -> Unit,
    onDeletePlaybook: (packageName: String, docId: String) -> Unit,
    onClearAppMemory: (packageName: String) -> Unit,
    onImportPlaybookZip: () -> Unit = {},
    onExportPlaybookZip: (AppMemoryUiSummary) -> Unit = {}
) {
    val expandedApps = remember { mutableStateMapOf<String, Boolean>() }

    var editingOverviewTarget by remember { mutableStateOf<AppMemoryUiSummary?>(null) }
    var editingTipTarget by remember { mutableStateOf<Triple<String, Int?, String>?>(null) }
    var editingPlaybookTarget by remember { mutableStateOf<Pair<String, PlaybookUiItem>?>(null) }
    var pendingClearTarget by remember { mutableStateOf<AppMemoryUiSummary?>(null) }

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
                ConfigLabelWithHelp(
                    text = "按应用隔离的操作记忆",
                    hint = ConfigHelpHints.APP_MEMORY_SECTION,
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f)
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    ConfigHelpIcon(hint = ConfigHelpHints.PLAYBOOK_PACKAGE_SHARING)
                    OutlinedButton(onClick = onImportPlaybookZip) {
                        Text("导入攻略包")
                    }
                }
            }
            Text(
                text = "灵指仅在对应软件运行时读取该软件自己的攻略与避坑提示，绝不跨软件混用，也不保存隐私敏感信息。可导入好友分享的攻略包快速上手，或导出脱敏包分享。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }

    if (appMemories.isEmpty()) {
        Card(modifier = Modifier.fillMaxWidth()) {
            Text(
                text = "还没有学到任何应用操作记忆。使用语音或文字让灵指在常用软件里多跑通几步操作（或直接说“记住这个操作”），它就会自动把经验整理到这里。",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(14.dp)
            )
        }
    } else {
        appMemories.forEach { appMem ->
            val isExpanded = expandedApps[appMem.packageName] == true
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
                                .padding(end = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Text(
                                text = appMem.displayName,
                                style = MaterialTheme.typography.titleMedium
                            )
                            Text(
                                text = appMem.packageName,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = "${appMem.playbooks.size} 篇操作攻略 · ${appMem.tips.size} 条避坑提示",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            ConfigLabelWithHelp(
                                text = if (appMem.memoryEnabled) "记忆已开" else "记忆已关",
                                hint = ConfigHelpHints.APP_MEMORY_TOGGLE,
                                style = MaterialTheme.typography.labelSmall
                            )
                            Switch(
                                checked = appMem.memoryEnabled,
                                onCheckedChange = { enabled ->
                                    onToggleMemoryEnabled(appMem.packageName, enabled)
                                }
                            )
                        }
                    }

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        OutlinedButton(
                            onClick = { expandedApps[appMem.packageName] = !isExpanded }
                        ) {
                            Text(if (isExpanded) "收起详情" else "查看与编辑")
                        }
                        OutlinedButton(
                            onClick = { onExportPlaybookZip(appMem) }
                        ) {
                            Text("导出攻略包")
                        }
                        TextButton(
                            onClick = { pendingClearTarget = appMem }
                        ) {
                            Text("一键清空记忆", color = MaterialTheme.colorScheme.error)
                        }
                    }

                    if (isExpanded) {
                        HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

                        // 1. 界面布局常识
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            ConfigLabelWithHelp(
                                text = "界面布局常识",
                                hint = ConfigHelpHints.APP_MEMORY_OVERVIEW,
                                style = MaterialTheme.typography.labelLarge
                            )
                            TextButton(onClick = { editingOverviewTarget = appMem }) {
                                Text("手改文案")
                            }
                        }
                        Text(
                            text = appMem.overview.ifBlank { "暂未记录界面布局常识" },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

                        // 2. 避坑提示
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            ConfigLabelWithHelp(
                                text = "避坑提示 (${appMem.tips.size})",
                                hint = ConfigHelpHints.APP_MEMORY_TIPS,
                                style = MaterialTheme.typography.labelLarge
                            )
                            TextButton(
                                onClick = { editingTipTarget = Triple(appMem.packageName, null, "") }
                            ) {
                                Text("+ 新增提示")
                            }
                        }
                        if (appMem.tips.isEmpty()) {
                            Text(
                                text = "暂无避坑提示",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            appMem.tips.forEachIndexed { tipIdx, tipText ->
                                Surface(
                                    color = MaterialTheme.colorScheme.surfaceVariant,
                                    shape = RoundedCornerShape(8.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 10.dp, vertical = 6.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = tipText,
                                            style = MaterialTheme.typography.bodySmall,
                                            modifier = Modifier
                                                .weight(1f)
                                                .padding(end = 8.dp)
                                        )
                                        Row {
                                            TextButton(
                                                onClick = {
                                                    editingTipTarget = Triple(appMem.packageName, tipIdx, tipText)
                                                }
                                            ) {
                                                Text("改")
                                            }
                                            TextButton(
                                                onClick = { onDeleteTip(appMem.packageName, tipIdx) }
                                            ) {
                                                Text("删", color = MaterialTheme.colorScheme.error)
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

                        // 3. 已学操作攻略
                        ConfigLabelWithHelp(
                            text = "已学操作攻略 (${appMem.playbooks.size})",
                            hint = ConfigHelpHints.APP_MEMORY_PLAYBOOKS,
                            style = MaterialTheme.typography.labelLarge
                        )
                        if (appMem.playbooks.isEmpty()) {
                            Text(
                                text = "暂无已学操作攻略",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            appMem.playbooks.forEach { playbook ->
                                Surface(
                                    color = MaterialTheme.colorScheme.surfaceVariant,
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Column(
                                        modifier = Modifier.padding(10.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(
                                                text = playbook.title,
                                                style = MaterialTheme.typography.titleSmall,
                                                modifier = Modifier.weight(1f)
                                            )
                                            if (playbook.needsRevision) {
                                                Surface(
                                                    color = MaterialTheme.colorScheme.errorContainer,
                                                    shape = RoundedCornerShape(999.dp)
                                                ) {
                                                    Text(
                                                        text = "待自动更新",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = MaterialTheme.colorScheme.onErrorContainer,
                                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                                                    )
                                                }
                                            }
                                        }
                                        Text(
                                            text = playbook.summary,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            OutlinedButton(
                                                onClick = { editingPlaybookTarget = appMem.packageName to playbook }
                                            ) {
                                                Text("查看 / 修改")
                                            }
                                            TextButton(
                                                onClick = { onDeletePlaybook(appMem.packageName, playbook.docId) }
                                            ) {
                                                Text("删除此条", color = MaterialTheme.colorScheme.error)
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
    }

    editingOverviewTarget?.let { target ->
        var draftOverview by remember(target.packageName) { mutableStateOf(target.overview) }
        AlertDialog(
            onDismissRequest = { editingOverviewTarget = null },
            title = { Text("修改界面布局常识") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "${target.displayName}（最多 ${AppMemoryStore.MAX_OVERVIEW_CHARS} 字，请勿写入账号密码等隐私）",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = draftOverview,
                        onValueChange = { draftOverview = it.take(AppMemoryStore.MAX_OVERVIEW_CHARS) },
                        label = { Text("界面常识") },
                        minLines = 3,
                        maxLines = 6,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        onUpdateOverview(target.packageName, draftOverview)
                        editingOverviewTarget = null
                    }
                ) {
                    Text("保存")
                }
            },
            dismissButton = {
                TextButton(onClick = { editingOverviewTarget = null }) {
                    Text("取消")
                }
            }
        )
    }

    editingTipTarget?.let { (pkg, tipIndex, initialText) ->
        var draftTip by remember(pkg, tipIndex) { mutableStateOf(initialText) }
        AlertDialog(
            onDismissRequest = { editingTipTarget = null },
            title = { Text(if (tipIndex == null) "新增避坑提示" else "修改避坑提示") },
            text = {
                OutlinedTextField(
                    value = draftTip,
                    onValueChange = { draftTip = it },
                    label = { Text("简短避坑提示（不要包含手机号或密码）") },
                    minLines = 2,
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    enabled = draftTip.isNotBlank(),
                    onClick = {
                        if (tipIndex == null) {
                            onAddTip(pkg, draftTip)
                        } else {
                            onUpdateTip(pkg, tipIndex, draftTip)
                        }
                        editingTipTarget = null
                    }
                ) {
                    Text("保存")
                }
            },
            dismissButton = {
                TextButton(onClick = { editingTipTarget = null }) {
                    Text("取消")
                }
            }
        )
    }

    editingPlaybookTarget?.let { (pkg, playbook) ->
        var draftTitle by remember(pkg, playbook.docId) { mutableStateOf(playbook.title) }
        var draftSummary by remember(pkg, playbook.docId) { mutableStateOf(playbook.summary) }
        var draftContent by remember(pkg, playbook.docId) { mutableStateOf(playbook.content) }

        AlertDialog(
            onDismissRequest = { editingPlaybookTarget = null },
            title = { Text("查看与修改攻略") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = draftTitle,
                        onValueChange = { draftTitle = it },
                        label = { Text("攻略标题") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = draftSummary,
                        onValueChange = { draftSummary = it.take(AppMemoryStore.MAX_INDEX_SUMMARY_CHARS) },
                        label = { Text("一句话摘要（最多 ${AppMemoryStore.MAX_INDEX_SUMMARY_CHARS} 字）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = draftContent,
                        onValueChange = { draftContent = it.take(AppMemoryStore.MAX_PLAYBOOK_CHARS) },
                        label = { Text("详细操作步骤（最多 ${AppMemoryStore.MAX_PLAYBOOK_CHARS} 字）") },
                        minLines = 4,
                        maxLines = 8,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    enabled = draftTitle.isNotBlank() && draftContent.isNotBlank(),
                    onClick = {
                        onUpdatePlaybook(pkg, playbook.docId, draftTitle, draftSummary, draftContent)
                        editingPlaybookTarget = null
                    }
                ) {
                    Text("保存修改")
                }
            },
            dismissButton = {
                TextButton(onClick = { editingPlaybookTarget = null }) {
                    Text("取消")
                }
            }
        )
    }

    pendingClearTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingClearTarget = null },
            title = { Text("确认清空该应用记忆？") },
            text = {
                Text("将永久删除「${target.displayName}」下所有已学操作攻略、避坑提示和界面常识，不可恢复。")
            },
            confirmButton = {
                Button(
                    onClick = {
                        onClearAppMemory(target.packageName)
                        pendingClearTarget = null
                    }
                ) {
                    Text("确认清空")
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingClearTarget = null }) {
                    Text("取消")
                }
            }
        )
    }
}

@Composable
internal fun PlaybookPrivacyBlockedDialog(
    appDisplayName: String,
    findings: List<PrivacySanitizer.PrivacyFinding>,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("导出已拦截：发现疑似隐私信息") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "为保护您的隐私与账号安全，「$appDisplayName」共有 ${findings.size} 处内容疑似包含敏感信息，已阻止打包导出。请先前往对应条目清理或修改后再重试。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 280.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    findings.forEach { finding ->
                        Surface(
                            color = MaterialTheme.colorScheme.errorContainer,
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = "${finding.fileName} · 第 ${finding.lineNumber} 行",
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.onErrorContainer
                                    )
                                    Surface(
                                        color = MaterialTheme.colorScheme.error,
                                        shape = RoundedCornerShape(999.dp)
                                    ) {
                                        Text(
                                            text = finding.category.displayName,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onError,
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                                        )
                                    }
                                }
                                Text(
                                    text = "命中片段：${finding.matchedSnippet}",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.Medium,
                                    color = MaterialTheme.colorScheme.onErrorContainer
                                )
                                Text(
                                    text = finding.reason,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = onDismiss) {
                Text("我知道了，去清理")
            }
        }
    )
}

@Composable
internal fun PlaybookImportConflictDialog(
    inspection: PlaybookPackageInspection,
    onSmartMerge: () -> Unit,
    onOverwriteWithBackup: () -> Unit,
    onCancel: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text("发现本机已有「${inspection.appDisplayName}」记忆") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "待导入攻略包包含 ${inspection.playbookCount} 篇操作攻略、${inspection.tipCount} 条避坑提示、${inspection.shortcutCount} 条快捷操作；本机当前已有 ${inspection.localPlaybookCount} 篇操作攻略、${inspection.localTipCount} 条避坑提示。",
                    style = MaterialTheme.typography.bodySmall
                )
                Text(
                    text = "请选择处理方式：",
                    style = MaterialTheme.typography.labelLarge
                )
                Text(
                    text = "• 智能合并：保留双方独有攻略与提示，相同主题自动保留更新的一份。\n• 完全覆盖：覆盖前先把本机现有记忆完整备份一份快照，随时可留底。\n• 取消：不改动本机任何数据。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = onSmartMerge,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("智能合并（保留较新条目）")
                }
                OutlinedButton(
                    onClick = onOverwriteWithBackup,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("完全覆盖（先自动备份旧版）")
                }
                TextButton(
                    onClick = onCancel,
                    modifier = Modifier.align(Alignment.End)
                ) {
                    Text("取消")
                }
            }
        }
    )
}
