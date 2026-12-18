package com.gameagent.assistant.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.gameagent.assistant.core.assets.CustomFileInstallSpec
import com.gameagent.assistant.core.assets.DownloadChannel
import com.gameagent.assistant.core.assets.DownloadProgress
import com.gameagent.assistant.core.assets.InstalledModelManifest
import com.gameagent.assistant.core.assets.ModelAssetDownloader
import com.gameagent.assistant.core.assets.ModelAssetGroup
import com.gameagent.assistant.core.assets.ModelCatalog
import com.gameagent.assistant.core.assets.ModelPreset
import com.gameagent.assistant.core.assets.ModelValidationException
import com.gameagent.assistant.core.assets.SherpaArchitecture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

private data class PendingSafImport(
    val group: ModelAssetGroup,
    val architectureId: String,
    val claimedStreaming: Boolean?,
    val targetFileName: String?, // null means .tar.bz2 or .zip archive
    val expectedSha256: String? = null,
    val expectedSha256ByFile: Map<String, String> = emptyMap()
)

private data class ModelSlotStatus(
    val ready: Boolean,
    val missing: List<String>,
    val manifest: InstalledModelManifest?,
    val manifestError: String?
)

private fun readSlotStatus(
    assetDownloader: ModelAssetDownloader,
    group: ModelAssetGroup
): ModelSlotStatus = try {
    val manifest = assetDownloader.readInstalledManifest(group)
    val missing = assetDownloader.missingFiles(group)
    ModelSlotStatus(
        ready = missing.isEmpty(),
        missing = missing,
        manifest = manifest,
        manifestError = null
    )
} catch (e: ModelValidationException) {
    ModelSlotStatus(
        ready = false,
        missing = emptyList(),
        manifest = null,
        manifestError = e.message ?: "模型清单损坏，请点击清理修复。"
    )
}

private fun formatBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format(Locale.US, "%.0f KB", kb)
    val mb = kb / 1024.0
    return String.format(Locale.US, "%.1f MB", mb)
}

private fun formatSpeed(speedBytesPerSec: Long): String {
    if (speedBytesPerSec <= 0L) return "计算中..."
    val kb = speedBytesPerSec / 1024.0
    return if (kb < 1024.0) {
        String.format(Locale.US, "%.0f KB/s", kb)
    } else {
        String.format(Locale.US, "%.2f MB/s", kb / 1024.0)
    }
}

@Stable
internal class ModelStoreDownloadState {
    var activePresetId by mutableStateOf<String?>(null)
    var activeJob by mutableStateOf<Job?>(null)
    var progress by mutableStateOf<DownloadProgress?>(null)

    val isDownloading: Boolean
        get() = activeJob?.isActive == true || activePresetId != null

    fun cancel() {
        activeJob?.cancel()
    }

    fun clear() {
        activePresetId = null
        activeJob = null
        progress = null
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ModelManagementCenterCard(
    assetDownloader: ModelAssetDownloader,
    coroutineScope: CoroutineScope,
    downloadState: ModelStoreDownloadState,
    assetRefreshTick: Int,
    onRefreshAssets: () -> Unit,
    onFeedback: (success: String?, error: String?) -> Unit
) {
    var pendingSafImport by remember { mutableStateOf<PendingSafImport?>(null) }
    var advancedPreset by remember { mutableStateOf<ModelPreset?>(null) }

    // Explicitly extract bundled Silero VAD on Dispatchers.IO and Fail-Loud on any asset error.
    LaunchedEffect(assetRefreshTick) {
        var extractedNow = false
        try {
            withContext(Dispatchers.IO) {
                if (!assetDownloader.isReady(ModelAssetGroup.SILERO_VAD)) {
                    assetDownloader.ensureBundledExtracted(ModelAssetGroup.SILERO_VAD)
                    extractedNow = true
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            onFeedback(null, "内置语音断句模型提取失败：${e.message}")
        }
        if (extractedNow) {
            onRefreshAssets()
        }
    }

    val safImportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        val req = pendingSafImport
        pendingSafImport = null
        if (uri == null || req == null) return@rememberLauncherForActivityResult

        coroutineScope.launch {
            try {
                if (req.targetFileName == null) {
                    assetDownloader.importLocalArchiveUri(
                        group = req.group,
                        architectureId = req.architectureId,
                        sourceUri = uri,
                        claimedStreaming = req.claimedStreaming,
                        expectedSha256ByFile = req.expectedSha256ByFile
                    )
                } else {
                    assetDownloader.importLocalSingleFileUri(
                        group = req.group,
                        architectureId = req.architectureId,
                        sourceUri = uri,
                        explicitTargetFileName = req.targetFileName,
                        claimedStreaming = req.claimedStreaming,
                        expectedSha256 = req.expectedSha256
                    )
                }
                onFeedback(
                    "已成功导入并验证「${req.group.displayName}」(${req.targetFileName ?: "本地归档包"})。",
                    null
                )
                onRefreshAssets()
            } catch (err: CancellationException) {
                throw err
            } catch (err: Throwable) {
                onFeedback(null, err.message ?: "本地模型导入失败")
            }
        }
    }

    fun launchModelDownload(
        presetId: String,
        initialProgress: DownloadProgress,
        successMessage: String,
        cancelMessage: String,
        failureFallback: String,
        block: suspend (onProgress: (DownloadProgress) -> Unit) -> Unit
    ) {
        if (downloadState.isDownloading) {
            onFeedback(null, "已有模型正在下载中，请等待完成或先取消当前下载。")
            return
        }
        downloadState.activePresetId = presetId
        downloadState.progress = initialProgress
        val job = coroutineScope.launch {
            try {
                block { progress ->
                    downloadState.progress = progress
                }
                downloadState.clear()
                onFeedback(successMessage, null)
                onRefreshAssets()
            } catch (err: CancellationException) {
                downloadState.clear()
                onFeedback(cancelMessage, null)
            } catch (err: Throwable) {
                downloadState.clear()
                onFeedback(null, err.message ?: failureFallback)
            }
        }
        downloadState.activeJob = job
    }

    fun launchPresetDownload(preset: ModelPreset, channel: DownloadChannel) {
        launchModelDownload(
            presetId = preset.id,
            initialProgress = DownloadProgress(
                fileName = preset.displayName,
                bytesDownloaded = 0L,
                totalBytes = 0L,
                percent = 0,
                speedBytesPerSec = 0L,
                sourceLabel = channel.displayName
            ),
            successMessage = "「${preset.displayName}」下载并校验通过，已可离线使用。",
            cancelMessage = "已取消下载「${preset.displayName}」并清理暂存文件。",
            failureFallback = "模型下载失败"
        ) { onProgress ->
            assetDownloader.installFromPreset(
                preset = preset,
                channel = channel,
                onProgress = onProgress
            )
        }
    }

    val vadStatus = remember(assetRefreshTick) {
        readSlotStatus(assetDownloader, ModelAssetGroup.SILERO_VAD)
    }
    val sherpaStatus = remember(assetRefreshTick) {
        readSlotStatus(assetDownloader, ModelAssetGroup.SHERPA_ONNX)
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            text = "语音模型商店",
            style = MaterialTheme.typography.titleMedium
        )
        Text(
            text = "仅按需下载语音识别模型；主界面默认优选国内直连源，点击右上角「高级」可切线路或从本地导入。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        // Section 1: Silero VAD (Built-in)
        val vadPreset = ModelCatalog.SILERO_VAD_V5
        val isVadDownloading = downloadState.activePresetId == vadPreset.id
        val vadStatusLabel = when {
            isVadDownloading -> "下载中"
            vadStatus.manifestError != null -> "文件异常"
            vadStatus.ready && vadStatus.manifest?.source == "apk_bundled" -> "已内置"
            vadStatus.ready -> "已就绪"
            else -> "未就绪"
        }
        VoiceModelStoreCard(
            preset = vadPreset,
            statusLabel = vadStatusLabel,
            isReady = vadStatus.ready,
            errorDetail = vadStatus.manifestError,
            isDownloading = isVadDownloading,
            progress = if (isVadDownloading) downloadState.progress else null,
            primaryActions = {
                if (isVadDownloading) {
                    OutlinedButton(onClick = { downloadState.cancel() }) {
                        Text("取消")
                    }
                } else {
                    OutlinedButton(
                        onClick = {
                            coroutineScope.launch {
                                try {
                                    assetDownloader.trialLoadGroupOrThrow(ModelAssetGroup.SILERO_VAD)
                                    onFeedback("Silero VAD 自检通过，可正常使用。", null)
                                } catch (err: CancellationException) {
                                    throw err
                                } catch (err: Throwable) {
                                    onFeedback(null, err.message ?: "Silero VAD 自检失败")
                                }
                            }
                        }
                    ) {
                        Text("自检")
                    }
                    OutlinedButton(
                        onClick = {
                            coroutineScope.launch {
                                try {
                                    withContext(Dispatchers.IO) {
                                        assetDownloader.restoreBundledAsset(ModelAssetGroup.SILERO_VAD)
                                    }
                                    onFeedback("已恢复安装包内置的 Silero VAD 模型。", null)
                                    onRefreshAssets()
                                } catch (err: CancellationException) {
                                    throw err
                                } catch (err: Throwable) {
                                    onFeedback(null, err.message ?: "恢复内置模型失败")
                                }
                            }
                        }
                    ) {
                        Text("恢复内置")
                    }
                    if (vadStatus.manifestError != null) {
                        OutlinedButton(
                            onClick = {
                                assetDownloader.clearGroup(ModelAssetGroup.SILERO_VAD)
                                onFeedback("已清理异常清单，正在恢复内置模型。", null)
                                onRefreshAssets()
                            }
                        ) {
                            Text("清理修复")
                        }
                    }
                }
            },
            onOpenAdvanced = { advancedPreset = vadPreset }
        )

        // Section 2: Sherpa-ONNX (Light + Large)
        Text(
            text = "离线语音识别（二选一，按需下载）",
            style = MaterialTheme.typography.titleSmall
        )
        if (sherpaStatus.manifestError != null) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = sherpaStatus.manifestError,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedButton(
                        onClick = {
                            assetDownloader.clearGroup(ModelAssetGroup.SHERPA_ONNX)
                            onFeedback("已清理损坏的离线语音模型记录。", null)
                            onRefreshAssets()
                        }
                    ) {
                        Text("清理修复")
                    }
                }
            }
        } else if (sherpaStatus.ready && sherpaStatus.manifest != null &&
            sherpaStatus.manifest.presetId !in listOf(
                ModelCatalog.SHERPA_ZH_14M_LIGHT.id,
                ModelCatalog.SHERPA_ZIPFORMER_LARGE.id
            )
        ) {
            val modeText = if (sherpaStatus.manifest.isStreaming == true) "真流式" else "非流式整句"
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "当前已安装自定义离线语音（${sherpaStatus.manifest.architectureId} · $modeText）",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(
                        onClick = {
                            assetDownloader.clearGroup(ModelAssetGroup.SHERPA_ONNX)
                            onFeedback("已清理自定义离线语音模型。", null)
                            onRefreshAssets()
                        }
                    ) {
                        Text("清理")
                    }
                }
            }
        }

        val sherpaPresets = listOf(
            ModelCatalog.SHERPA_ZH_14M_LIGHT,
            ModelCatalog.SHERPA_ZIPFORMER_LARGE
        )
        sherpaPresets.forEach { preset ->
            val isDownloadingThis = downloadState.activePresetId == preset.id
            val isInstalledThis = sherpaStatus.ready && sherpaStatus.manifest?.presetId == preset.id
            val statusLabel = when {
                isDownloadingThis -> "下载中"
                isInstalledThis -> "已就绪"
                else -> "未安装"
            }

            VoiceModelStoreCard(
                preset = preset,
                statusLabel = statusLabel,
                isReady = isInstalledThis,
                errorDetail = null,
                isDownloading = isDownloadingThis,
                progress = if (isDownloadingThis) downloadState.progress else null,
                primaryActions = {
                    if (isDownloadingThis) {
                        OutlinedButton(onClick = { downloadState.cancel() }) {
                            Text("取消")
                        }
                    } else if (isInstalledThis) {
                        OutlinedButton(
                            onClick = {
                                coroutineScope.launch {
                                    try {
                                        assetDownloader.trialLoadGroupOrThrow(ModelAssetGroup.SHERPA_ONNX)
                                        onFeedback("「${preset.displayName}」自检通过，可离线使用。", null)
                                    } catch (err: CancellationException) {
                                        throw err
                                    } catch (err: Throwable) {
                                        onFeedback(null, err.message ?: "离线语音自检失败")
                                    }
                                }
                            }
                        ) {
                            Text("自检")
                        }
                        OutlinedButton(
                            onClick = {
                                assetDownloader.clearGroup(ModelAssetGroup.SHERPA_ONNX)
                                onFeedback("已清理「${preset.displayName}」。", null)
                                onRefreshAssets()
                            }
                        ) {
                            Text("清理")
                        }
                    } else {
                        Button(
                            onClick = { launchPresetDownload(preset, DownloadChannel.AUTO_PREFERRED) },
                            enabled = !downloadState.isDownloading
                        ) {
                            Text("一键下载")
                        }
                    }
                },
                onOpenAdvanced = { advancedPreset = preset }
            )
        }
    }

    // Advanced ModalBottomSheet drawer (all URL / SHA-256 / SAF / architecture switch controls stay here)
    val sheetPreset = advancedPreset
    if (sheetPreset != null) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { advancedPreset = null },
            sheetState = sheetState
        ) {
            AdvancedModelOptionsSheet(
                preset = sheetPreset,
                isDownloading = downloadState.isDownloading,
                onDownloadWithChannel = { channel ->
                    advancedPreset = null
                    launchPresetDownload(sheetPreset, channel)
                },
                onDownloadCustomSilero = { customUrl, customSha ->
                    advancedPreset = null
                    launchModelDownload(
                        presetId = sheetPreset.id,
                        initialProgress = DownloadProgress(
                            fileName = "silero_vad.onnx",
                            bytesDownloaded = 0L,
                            totalBytes = 0L,
                            percent = 0,
                            speedBytesPerSec = 0L,
                            sourceLabel = "自定义地址"
                        ),
                        successMessage = "自定义 Silero VAD 已下载并校验通过。",
                        cancelMessage = "已取消下载并清理暂存。",
                        failureFallback = "自定义 Silero VAD 下载失败"
                    ) { onProgress ->
                        assetDownloader.installCustomFromUrls(
                            group = ModelAssetGroup.SILERO_VAD,
                            architectureId = ModelCatalog.SILERO_VAD_ARCH_ID,
                            claimedStreaming = true,
                            files = listOf(
                                CustomFileInstallSpec(
                                    targetFileName = "silero_vad.onnx",
                                    url = customUrl,
                                    expectedSha256 = customSha.ifBlank { null }
                                )
                            ),
                            sourceTag = "custom_url",
                            onProgress = onProgress
                        )
                    }
                },
                onDownloadCustomSherpaBundleUrl = { arch, bundleUrl, bundleSha ->
                    advancedPreset = null
                    launchModelDownload(
                        presetId = sheetPreset.id,
                        initialProgress = DownloadProgress(
                            fileName = arch.displayName,
                            bytesDownloaded = 0L,
                            totalBytes = 0L,
                            percent = 0,
                            speedBytesPerSec = 0L,
                            sourceLabel = "自定义地址"
                        ),
                        successMessage = "自定义离线语音模型 (${arch.id}) 已安装并自检通过。",
                        cancelMessage = "已取消下载并清理暂存。",
                        failureFallback = "自定义离线语音下载失败"
                    ) { onProgress ->
                        assetDownloader.downloadSherpaFromUserUrl(
                            userUrl = bundleUrl,
                            architecture = arch,
                            claimedStreaming = arch.isStreaming,
                            expectedArchiveSha256 = bundleSha.ifBlank { null },
                            onProgress = onProgress
                        )
                    }
                },
                onDownloadCustomSherpaPerFile = { arch, specs ->
                    advancedPreset = null
                    launchModelDownload(
                        presetId = sheetPreset.id,
                        initialProgress = DownloadProgress(
                            fileName = arch.displayName,
                            bytesDownloaded = 0L,
                            totalBytes = 0L,
                            percent = 0,
                            speedBytesPerSec = 0L,
                            sourceLabel = "自定义分文件"
                        ),
                        successMessage = "自定义离线语音模型 (${arch.id}) 已安装并自检通过。",
                        cancelMessage = "已取消下载并清理暂存。",
                        failureFallback = "自定义离线语音下载失败"
                    ) { onProgress ->
                        assetDownloader.installCustomFromUrls(
                            group = ModelAssetGroup.SHERPA_ONNX,
                            architectureId = arch.id,
                            claimedStreaming = arch.isStreaming,
                            files = specs,
                            sourceTag = "custom_per_file",
                            onProgress = onProgress
                        )
                    }
                },
                onLaunchSafImport = { req ->
                    advancedPreset = null
                    pendingSafImport = req
                    safImportLauncher.launch(arrayOf("*/*"))
                },
                onClose = { advancedPreset = null }
            )
        }
    }
}

@Composable
private fun VoiceModelStoreCard(
    preset: ModelPreset,
    statusLabel: String,
    isReady: Boolean,
    errorDetail: String?,
    isDownloading: Boolean,
    progress: DownloadProgress?,
    primaryActions: @Composable () -> Unit,
    onOpenAdvanced: () -> Unit
) {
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
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = preset.displayName,
                            style = MaterialTheme.typography.titleSmall
                        )
                        Surface(
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            shape = MaterialTheme.shapes.small
                        ) {
                            Text(
                                text = preset.badgeLabel,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                }
                TextButton(onClick = onOpenAdvanced) {
                    Text("高级")
                }
            }

            Text(
                text = preset.description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "体积：${preset.sizeLabel}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = "状态：$statusLabel",
                    style = MaterialTheme.typography.labelMedium,
                    color = when {
                        errorDetail != null -> MaterialTheme.colorScheme.error
                        isDownloading -> MaterialTheme.colorScheme.primary
                        isReady -> MaterialTheme.colorScheme.primary
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
            }

            if (errorDetail != null) {
                Text(
                    text = errorDetail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }

            if (isDownloading && progress != null) {
                if (progress.totalBytes > 0L) {
                    LinearProgressIndicator(
                        progress = { (progress.percent / 100f).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth()
                    )
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                val sizeProgress = if (progress.totalBytes > 0L) {
                    "${formatBytes(progress.bytesDownloaded)} / ${formatBytes(progress.totalBytes)}"
                } else {
                    formatBytes(progress.bytesDownloaded)
                }
                Text(
                    text = "${progress.sourceLabel} · ${progress.fileName} (${progress.percent}%) · ${formatSpeed(progress.speedBytesPerSec)} · $sizeProgress",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                primaryActions()
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AdvancedModelOptionsSheet(
    preset: ModelPreset,
    isDownloading: Boolean,
    onDownloadWithChannel: (DownloadChannel) -> Unit,
    onDownloadCustomSilero: (url: String, sha256: String) -> Unit,
    onDownloadCustomSherpaBundleUrl: (SherpaArchitecture, url: String, sha256: String) -> Unit,
    onDownloadCustomSherpaPerFile: (SherpaArchitecture, List<CustomFileInstallSpec>) -> Unit,
    onLaunchSafImport: (PendingSafImport) -> Unit,
    onClose: () -> Unit
) {
    var selectedChannel by remember(preset.id) { mutableStateOf(DownloadChannel.AUTO_PREFERRED) }
    var selectedArch by remember(preset.id) { mutableStateOf(SherpaArchitecture.STREAMING_ZIPFORMER) }

    var sileroCustomUrl by remember(preset.id) { mutableStateOf("") }
    var sileroCustomSha by remember(preset.id) { mutableStateOf("") }

    var sherpaBundleUrl by remember(preset.id) { mutableStateOf("") }
    var sherpaBundleSha by remember(preset.id) { mutableStateOf("") }
    val sherpaFileUrls = remember(preset.id, selectedArch) {
        mutableStateMapOf<String, String>().apply {
            selectedArch.requiredFiles.forEach { put(it, "") }
        }
    }
    val sherpaFileShas = remember(preset.id, selectedArch) {
        mutableStateMapOf<String, String>().apply {
            selectedArch.requiredFiles.forEach { put(it, "") }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "高级选项 · ${preset.displayName}",
                style = MaterialTheme.typography.titleMedium
            )
            TextButton(onClick = onClose) {
                Text("关闭")
            }
        }

        Text(
            text = "1. 指定下载线路（内置预设强制执行每源独立 SHA-256 校验，绝不跳过）",
            style = MaterialTheme.typography.labelLarge
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            preset.availableChannels.forEach { channel ->
                FilterChip(
                    selected = selectedChannel == channel,
                    onClick = { selectedChannel = channel },
                    label = { Text(channel.displayName) }
                )
            }
        }
        Button(
            onClick = { onDownloadWithChannel(selectedChannel) },
            enabled = !isDownloading,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("使用「${selectedChannel.displayName}」下载预设")
        }

        HorizontalDivider()
        Text(
            text = "2. 从手机本地导入（系统文件选择器 SAF）",
            style = MaterialTheme.typography.labelLarge
        )
        Text(
            text = "可选 SHA-256 仅适用于自定义链接或本地导入校验。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        if (preset.group == ModelAssetGroup.SILERO_VAD) {
            OutlinedTextField(
                value = sileroCustomUrl,
                onValueChange = { sileroCustomUrl = it },
                label = { Text("自定义 silero_vad.onnx 下载地址") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = sileroCustomSha,
                onValueChange = { sileroCustomSha = it },
                label = { Text("可选 SHA-256（仅限自定义/SAF，留空跳过）") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = { onDownloadCustomSilero(sileroCustomUrl, sileroCustomSha) },
                    enabled = !isDownloading && sileroCustomUrl.isNotBlank(),
                    modifier = Modifier.weight(1f)
                ) {
                    Text("自定义下载")
                }
                OutlinedButton(
                    onClick = {
                        onLaunchSafImport(
                            PendingSafImport(
                                group = ModelAssetGroup.SILERO_VAD,
                                architectureId = ModelCatalog.SILERO_VAD_ARCH_ID,
                                claimedStreaming = true,
                                targetFileName = "silero_vad.onnx",
                                expectedSha256 = sileroCustomSha.ifBlank { null }
                            )
                        )
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("SAF 本地导入")
                }
            }
        } else {
            Text(
                text = "同架构自定义模型切换（严格区分流式与非流式整句）",
                style = MaterialTheme.typography.labelMedium
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SherpaArchitecture.entries.forEach { arch ->
                    FilterChip(
                        selected = selectedArch == arch,
                        onClick = { selectedArch = arch },
                        label = { Text(arch.displayName) }
                    )
                }
            }

            OutlinedButton(
                onClick = {
                    onLaunchSafImport(
                        PendingSafImport(
                            group = ModelAssetGroup.SHERPA_ONNX,
                            architectureId = selectedArch.id,
                            claimedStreaming = selectedArch.isStreaming,
                            targetFileName = null,
                            expectedSha256ByFile = sherpaFileShas
                                .filterValues { it.isNotBlank() }
                                .mapValues { (_, v) -> v.trim() }
                        )
                    )
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("SAF 导入压缩包 (.tar.bz2 / .zip)")
            }

            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                selectedArch.requiredFiles.forEach { fileName ->
                    OutlinedButton(
                        onClick = {
                            onLaunchSafImport(
                                PendingSafImport(
                                    group = ModelAssetGroup.SHERPA_ONNX,
                                    architectureId = selectedArch.id,
                                    claimedStreaming = selectedArch.isStreaming,
                                    targetFileName = fileName,
                                    expectedSha256 = sherpaFileShas[fileName]?.ifBlank { null }
                                )
                            )
                        }
                    ) {
                        Text("导入 $fileName")
                    }
                }
            }

            HorizontalDivider()
            Text(
                text = "3. 自定义下载地址（压缩包 / 目录 / 分文件）",
                style = MaterialTheme.typography.labelLarge
            )
            OutlinedTextField(
                value = sherpaBundleUrl,
                onValueChange = { sherpaBundleUrl = it },
                label = { Text("压缩包 (.tar.bz2/.zip) 或目录基准 URL") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = sherpaBundleSha,
                onValueChange = { sherpaBundleSha = it },
                label = { Text("归档可选 SHA-256（仅限自定义）") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedButton(
                onClick = {
                    onDownloadCustomSherpaBundleUrl(selectedArch, sherpaBundleUrl, sherpaBundleSha)
                },
                enabled = !isDownloading && sherpaBundleUrl.isNotBlank(),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("从自定义压缩包/目录地址下载")
            }

            selectedArch.requiredFiles.forEach { fileName ->
                OutlinedTextField(
                    value = sherpaFileUrls[fileName].orEmpty(),
                    onValueChange = { sherpaFileUrls[fileName] = it },
                    label = { Text("$fileName 自定义 URL") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = sherpaFileShas[fileName].orEmpty(),
                    onValueChange = { sherpaFileShas[fileName] = it },
                    label = { Text("$fileName 可选 SHA-256") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
            OutlinedButton(
                onClick = {
                    val specs = selectedArch.requiredFiles.map { fileName ->
                        CustomFileInstallSpec(
                            targetFileName = fileName,
                            url = sherpaFileUrls[fileName].orEmpty(),
                            expectedSha256 = sherpaFileShas[fileName]?.ifBlank { null }
                        )
                    }
                    onDownloadCustomSherpaPerFile(selectedArch, specs)
                },
                enabled = !isDownloading && selectedArch.requiredFiles.all {
                    sherpaFileUrls[it]?.isNotBlank() == true
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("按分文件自定义地址下载")
            }
        }

        Spacer(modifier = Modifier.height(16.dp))
    }
}
