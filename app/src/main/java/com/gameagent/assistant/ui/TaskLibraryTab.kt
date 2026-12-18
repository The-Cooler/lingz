package com.gameagent.assistant.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.gameagent.assistant.core.memory.AppMemoryUiSummary
import com.gameagent.assistant.core.pipeline.OnErrorPolicy
import com.gameagent.assistant.core.pipeline.PipelinePackage
import com.gameagent.assistant.core.pipeline.PipelineRunPolicy
import com.gameagent.assistant.core.pipeline.PipelineSnapshotRecord
import com.gameagent.assistant.service.agent.TrajectorySessionSummary
import com.gameagent.assistant.service.agent.TrajectoryStepRecord
import com.gameagent.assistant.service.capture.AgentRuntimeState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TaskLibraryTab(
    pipelines: List<PipelinePackage>,
    sessions: List<TrajectorySessionSummary>,
    runtimeState: AgentRuntimeState,
    snapshotRecordsByPipeline: Map<String, List<PipelineSnapshotRecord>>,
    isCompilingSession: Boolean,
    feedbackError: String?,
    feedbackSuccess: String?,
    feedbackActionLabel: String? = null,
    onFeedbackAction: (() -> Unit)? = null,
    onDismissFeedback: () -> Unit,
    onRunPipeline: (PipelinePackage) -> Unit,
    onStopPipeline: () -> Unit,
    onUpdatePipelineConfig: (
        pipelineId: String,
        displayName: String,
        pinned: Boolean,
        runPolicy: PipelineRunPolicy
    ) -> Unit,
    onTogglePinned: (PipelinePackage) -> Unit,
    onDeletePipeline: (String) -> Unit,
    onImportPipelineZip: () -> Unit,
    onExportPipelineZip: (PipelinePackage) -> Unit,
    onLoadSessionSteps: (String) -> List<TrajectoryStepRecord>,
    onDeleteSessionStep: (sessionId: String, stepIndex: Int) -> List<TrajectoryStepRecord>,
    onDeleteSession: (String) -> Unit,
    onCompileSession: (sessionId: String, taskName: String, onDone: () -> Unit) -> Unit,
    onConfirmHotPatch: () -> Unit,
    onDiscardHotPatch: () -> Unit,
    onRollbackPipeline: (pipelineId: String, snapshotId: String?) -> Unit,
    appMemories: List<AppMemoryUiSummary> = emptyList(),
    onToggleAppMemoryEnabled: (packageName: String, enabled: Boolean) -> Unit = { _, _ -> },
    onUpdateAppOverview: (packageName: String, overview: String) -> Unit = { _, _ -> },
    onAddAppTip: (packageName: String, tip: String) -> Unit = { _, _ -> },
    onUpdateAppTip: (packageName: String, index: Int, tip: String) -> Unit = { _, _, _ -> },
    onDeleteAppTip: (packageName: String, index: Int) -> Unit = { _, _ -> },
    onUpdateAppPlaybook: (packageName: String, docId: String, title: String, summary: String, content: String) -> Unit = { _, _, _, _, _ -> },
    onDeleteAppPlaybook: (packageName: String, docId: String) -> Unit = { _, _ -> },
    onClearAppMemory: (packageName: String) -> Unit = {},
    onImportPlaybookZip: () -> Unit = {},
    onExportPlaybookZip: (AppMemoryUiSummary) -> Unit = {}
) {
    var selectedSegment by remember { mutableIntStateOf(0) }
    val draftTaskNames = remember { mutableStateMapOf<String, String>() }
    val expandedTimelineMap = remember { mutableStateMapOf<String, Boolean>() }

    var editingPolicyPipeline by remember { mutableStateOf<PipelinePackage?>(null) }
    var pendingRollbackTarget by remember { mutableStateOf<Pair<PipelinePackage, PipelineSnapshotRecord>?>(null) }
    var pendingDeletePipeline by remember { mutableStateOf<PipelinePackage?>(null) }

    var previewSessionId by remember { mutableStateOf<String?>(null) }
    var previewSteps by remember { mutableStateOf<List<TrajectoryStepRecord>>(emptyList()) }

    fun openDraftPreview(sessionId: String) {
        previewSteps = onLoadSessionSteps(sessionId)
        previewSessionId = sessionId
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = "任务库",
            style = MaterialTheme.typography.headlineSmall
        )

        FeedbackBanner(
            errorText = feedbackError,
            successText = feedbackSuccess,
            actionLabel = feedbackActionLabel,
            onActionClick = onFeedbackAction,
            onDismiss = onDismissFeedback
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            FilterChip(
                selected = selectedSegment == 0,
                onClick = { selectedSegment = 0 },
                label = { Text("我的任务 (${pipelines.size})", maxLines = 1) },
                modifier = Modifier.weight(1f)
            )
            FilterChip(
                selected = selectedSegment == 1,
                onClick = { selectedSegment = 1 },
                label = { Text("录制草稿 (${sessions.size})", maxLines = 1) },
                modifier = Modifier.weight(1f)
            )
            FilterChip(
                selected = selectedSegment == 2,
                onClick = { selectedSegment = 2 },
                label = { Text("应用记忆 (${appMemories.size})", maxLines = 1) },
                modifier = Modifier.weight(1f)
            )
        }

        val pendingSummary = runtimeState.pendingPatchSummary
        if (!pendingSummary.isNullOrBlank()) {
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.secondaryContainer
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "待确认自动修复方案",
                        style = MaterialTheme.typography.titleSmall
                    )
                    Text(
                        text = pendingSummary,
                        style = MaterialTheme.typography.bodySmall
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = onConfirmHotPatch,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("确认更新（先备份快照）")
                        }
                        OutlinedButton(onClick = onDiscardHotPatch) {
                            Text("放弃修改")
                        }
                    }
                }
            }
        }

        if (selectedSegment == 0) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "置顶与最近使用的任务会优先显示在工作台",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f)
                )
                OutlinedButton(onClick = onImportPipelineZip) {
                    Text("导入任务包 (.zip)")
                }
            }

            if (pipelines.isEmpty()) {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "还没有离线任务。先在桌面用悬浮助手开启「示教录制」跑通 1～2 轮操作，再切换到「录制草稿」修剪误点并一键生成，或导入他人分享的 .zip 任务包。",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(14.dp)
                    )
                }
            } else {
                pipelines.forEach { pipe ->
                    val records = snapshotRecordsByPipeline[pipe.id].orEmpty()
                    val isRunningThis = runtimeState.isFastPathRunning &&
                        runtimeState.activePipelineId == pipe.id
                    val timelineExpanded = expandedTimelineMap[pipe.id] == true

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
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Text(
                                        text = "${pipe.effectiveDisplayName()} · v${pipe.version}",
                                        style = MaterialTheme.typography.titleMedium
                                    )
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Surface(
                                            color = MaterialTheme.colorScheme.secondaryContainer,
                                            shape = RoundedCornerShape(999.dp)
                                        ) {
                                            Text(
                                                text = pipe.sceneTypeLabel(),
                                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                                style = MaterialTheme.typography.labelSmall,
                                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                            )
                                        }
                                        if (pipe.pinned) {
                                            Surface(
                                                color = MaterialTheme.colorScheme.primaryContainer,
                                                shape = RoundedCornerShape(999.dp)
                                            ) {
                                                Text(
                                                    text = "已置顶",
                                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                                )
                                            }
                                        }
                                    }
                                }

                                if (isRunningThis) {
                                    OutlinedButton(onClick = onStopPipeline) {
                                        Text("停止")
                                    }
                                } else {
                                    Button(onClick = { onRunPipeline(pipe) }) {
                                        Text("运行")
                                    }
                                }
                            }

                            val loopLabel = if (pipe.runPolicy.maxLoops <= 0) {
                                "不限循环"
                            } else {
                                "最多 ${pipe.runPolicy.maxLoops} 轮"
                            }
                            val durationLabel = if (pipe.runPolicy.maxDurationMinutes <= 0) {
                                "不限时"
                            } else {
                                "最长 ${pipe.runPolicy.maxDurationMinutes} 分钟"
                            }
                            val errorLabel = if (pipe.runPolicy.onErrorPolicy == OnErrorPolicy.AUTO_VISION_RECOVER) {
                                "异常时 AI 自动恢复"
                            } else {
                                "异常时暂停等我修"
                            }

                            Text(
                                text = "$loopLabel · $durationLabel · $errorLabel",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = "共 ${pipe.resolvePipelineNodes().size} 个步骤 · 历史备份 ${records.size} 份",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )

                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                OutlinedButton(onClick = { editingPolicyPipeline = pipe }) {
                                    Text("规则与名称")
                                }
                                OutlinedButton(onClick = { onTogglePinned(pipe) }) {
                                    Text(if (pipe.pinned) "取消置顶" else "置顶")
                                }
                                OutlinedButton(onClick = { onExportPipelineZip(pipe) }) {
                                    Text("导出分享 (.zip)")
                                }
                                if (records.isNotEmpty()) {
                                    OutlinedButton(
                                        onClick = { expandedTimelineMap[pipe.id] = !timelineExpanded }
                                    ) {
                                        Text(
                                            if (timelineExpanded) {
                                                "收起历史快照 (${records.size})"
                                            } else {
                                                "历史快照时间轴 (${records.size})"
                                            }
                                        )
                                    }
                                }
                                TextButton(onClick = { pendingDeletePipeline = pipe }) {
                                    Text("删除", color = MaterialTheme.colorScheme.error)
                                }
                            }

                            if (timelineExpanded && records.isNotEmpty()) {
                                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                                SnapshotTimelineSection(
                                    records = records.reversed(),
                                    onRequestRollback = { rec ->
                                        pendingRollbackTarget = pipe to rec
                                    }
                                )
                            }
                        }
                    }
                }
            }
        } else if (selectedSegment == 1) {
            if (sessions.isEmpty()) {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "暂无录制草稿。启动悬浮助手后点击「示教录制」，演示一遍操作并结束录制，草稿就会出现在这里。",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(14.dp)
                    )
                }
            } else {
                sessions.forEach { session ->
                    val defaultName = "新任务_${session.sessionId.takeLast(4)}"
                    val editedName = draftTaskNames[session.sessionId] ?: defaultName
                    val dateStr = remember(session.lastModifiedMs) {
                        SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date(session.lastModifiedMs))
                    }
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { openDraftPreview(session.sessionId) }
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "录制记录 · 共 ${session.stepCount} 步",
                                        style = MaterialTheme.typography.titleSmall
                                    )
                                    Text(
                                        text = "录制时间 $dateStr · 点击查看每步截图并删除误点",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                OutlinedButton(onClick = { openDraftPreview(session.sessionId) }) {
                                    Text("查看与修剪")
                                }
                            }
                            OutlinedTextField(
                                value = editedName,
                                onValueChange = { draftTaskNames[session.sessionId] = it },
                                label = { Text("任务名称") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Button(
                                onClick = {
                                    onCompileSession(
                                        session.sessionId,
                                        editedName.trim().ifEmpty { defaultName }
                                    ) {
                                        selectedSegment = 0
                                    }
                                },
                                enabled = !isCompilingSession && session.stepCount > 0,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(if (isCompilingSession) "正在生成离线任务..." else "一键生成离线任务")
                            }
                        }
                    }
                }
            }
        } else {
            AppMemorySection(
                appMemories = appMemories,
                onToggleMemoryEnabled = onToggleAppMemoryEnabled,
                onUpdateOverview = onUpdateAppOverview,
                onAddTip = onAddAppTip,
                onUpdateTip = onUpdateAppTip,
                onDeleteTip = onDeleteAppTip,
                onUpdatePlaybook = onUpdateAppPlaybook,
                onDeletePlaybook = onDeleteAppPlaybook,
                onClearAppMemory = onClearAppMemory,
                onImportPlaybookZip = onImportPlaybookZip,
                onExportPlaybookZip = onExportPlaybookZip
            )
        }
    }

    val activePreviewSessionId = previewSessionId
    if (activePreviewSessionId != null) {
        val defaultName = "新任务_${activePreviewSessionId.takeLast(4)}"
        val editedName = draftTaskNames[activePreviewSessionId] ?: defaultName
        DraftPreviewSheet(
            sessionId = activePreviewSessionId,
            initialTaskName = editedName,
            steps = previewSteps,
            isCompiling = isCompilingSession,
            onTaskNameChange = { draftTaskNames[activePreviewSessionId] = it },
            onDeleteStep = { stepIdx ->
                previewSteps = onDeleteSessionStep(activePreviewSessionId, stepIdx)
            },
            onDeleteSession = {
                onDeleteSession(activePreviewSessionId)
                previewSessionId = null
                previewSteps = emptyList()
            },
            onCompile = { finalTaskName ->
                draftTaskNames[activePreviewSessionId] = finalTaskName
                onCompileSession(activePreviewSessionId, finalTaskName) {
                    previewSessionId = null
                    previewSteps = emptyList()
                    selectedSegment = 0
                }
            },
            onDismiss = {
                previewSessionId = null
                previewSteps = emptyList()
            }
        )
    }

    editingPolicyPipeline?.let { pipe ->
        RunPolicyEditorDialog(
            pipeline = pipe,
            onDismiss = { editingPolicyPipeline = null },
            onSave = { newName, newPolicy ->
                onUpdatePipelineConfig(pipe.id, newName, pipe.pinned, newPolicy)
                editingPolicyPipeline = null
            }
        )
    }

    pendingRollbackTarget?.let { (pipe, record) ->
        val timeText = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date(record.timestampMs))
        AlertDialog(
            onDismissRequest = { pendingRollbackTarget = null },
            title = { Text("确认回滚到此版本？") },
            text = {
                Text(
                    "将把「${pipe.effectiveDisplayName()}」的配置与画面模板逐字节恢复至快照 ${record.snapshotId}（$timeText）。当前版本不会丢失其它更早快照。"
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        onRollbackPipeline(pipe.id, record.snapshotId)
                        pendingRollbackTarget = null
                    }
                ) {
                    Text("确认回滚")
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingRollbackTarget = null }) {
                    Text("取消")
                }
            }
        )
    }

    pendingDeletePipeline?.let { pipe ->
        AlertDialog(
            onDismissRequest = { pendingDeletePipeline = null },
            title = { Text("确认删除任务？") },
            text = {
                Text("将永久删除离线任务「${pipe.effectiveDisplayName()}」及其本地模板和快照备份。")
            },
            confirmButton = {
                Button(
                    onClick = {
                        onDeletePipeline(pipe.id)
                        pendingDeletePipeline = null
                    }
                ) {
                    Text("确认删除")
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeletePipeline = null }) {
                    Text("取消")
                }
            }
        )
    }
}

@Composable
private fun SnapshotTimelineSection(
    records: List<PipelineSnapshotRecord>,
    onRequestRollback: (PipelineSnapshotRecord) -> Unit
) {
    val timeFormatter = remember { SimpleDateFormat("MM-dd HH:mm:ss", Locale.US) }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            text = "历史快照时间轴（热修前自动全量备份）",
            style = MaterialTheme.typography.labelLarge
        )
        records.forEachIndexed { index, record ->
            val isLast = index == records.lastIndex
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.Top
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.padding(top = 4.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primary)
                    )
                    if (!isLast) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Box(
                            modifier = Modifier
                                .width(2.dp)
                                .height(46.dp)
                                .background(MaterialTheme.colorScheme.outlineVariant)
                        )
                    }
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    Text(
                        text = "${timeFormatter.format(Date(record.timestampMs))} · ${record.snapshotId}",
                        style = MaterialTheme.typography.labelMedium
                    )
                    Text(
                        text = "${record.summary}（${record.templateCount} 个画面模板）",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                OutlinedButton(onClick = { onRequestRollback(record) }) {
                    Text("回滚到此版本")
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RunPolicyEditorDialog(
    pipeline: PipelinePackage,
    onDismiss: () -> Unit,
    onSave: (displayName: String, runPolicy: PipelineRunPolicy) -> Unit
) {
    var displayName by remember(pipeline.id) { mutableStateOf(pipeline.effectiveDisplayName()) }
    var maxLoopsText by remember(pipeline.id) { mutableStateOf(pipeline.runPolicy.maxLoops.toString()) }
    var maxDurationText by remember(pipeline.id) { mutableStateOf(pipeline.runPolicy.maxDurationMinutes.toString()) }
    var onErrorPolicy by remember(pipeline.id) { mutableStateOf(pipeline.runPolicy.onErrorPolicy) }
    var validationError by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("任务名称与运行规则") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = displayName,
                    onValueChange = { displayName = it },
                    label = { Text("中文任务名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = maxLoopsText,
                    onValueChange = { input ->
                        maxLoopsText = input.filter { it.isDigit() }
                    },
                    label = { Text("循环次数上限（0 表示不限）") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = maxDurationText,
                    onValueChange = { input ->
                        maxDurationText = input.filter { it.isDigit() }
                    },
                    label = { Text("最长运行时长 / 分钟（0 表示不限）") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    text = "异常应对策略",
                    style = MaterialTheme.typography.labelLarge
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = onErrorPolicy == OnErrorPolicy.PAUSE_FOR_HUMAN,
                        onClick = { onErrorPolicy = OnErrorPolicy.PAUSE_FOR_HUMAN },
                        label = { Text("暂停等待我来修（默认）") }
                    )
                    FilterChip(
                        selected = onErrorPolicy == OnErrorPolicy.AUTO_VISION_RECOVER,
                        onClick = { onErrorPolicy = OnErrorPolicy.AUTO_VISION_RECOVER },
                        label = { Text("自动让 AI 视觉兜底恢复") }
                    )
                }
                if (validationError != null) {
                    Text(
                        text = validationError.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val loops = maxLoopsText.ifBlank { "0" }.toIntOrNull()
                    val mins = maxDurationText.ifBlank { "0" }.toIntOrNull()
                    if (loops == null || loops < 0) {
                        validationError = "循环次数上限必须为 >= 0 的整数"
                        return@Button
                    }
                    if (mins == null || mins < 0) {
                        validationError = "最长运行时长必须为 >= 0 的整数"
                        return@Button
                    }
                    val cleanName = displayName.trim().ifEmpty { pipeline.effectiveDisplayName() }
                    onSave(
                        cleanName,
                        PipelineRunPolicy(
                            maxLoops = loops,
                            maxDurationMinutes = mins,
                            onErrorPolicy = onErrorPolicy
                        )
                    )
                }
            ) {
                Text("保存")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消")
            }
        }
    )
}
