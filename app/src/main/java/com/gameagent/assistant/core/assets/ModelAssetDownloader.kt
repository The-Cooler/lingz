package com.gameagent.assistant.core.assets

import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

class ModelAssetMissingException(
    val group: ModelAssetGroup,
    val missingFiles: List<String>
) : IllegalStateException(
    "缺少端侧模型 [${group.displayName}] 的必要文件: ${missingFiles.joinToString()}，请前往模型商店下载或导入。"
)

class ModelChecksumMismatchException(
    val fileName: String,
    val expectedSha256: String,
    val actualSha256: String
) : IllegalStateException(
    "模型文件 [$fileName] SHA-256 校验失败: expected=$expectedSha256, actual=$actualSha256（已自动清理损坏文件）。"
)

class ModelArchitectureMismatchException(message: String) : IllegalArgumentException(message)

class ModelValidationException(message: String, cause: Throwable? = null) :
    IllegalStateException(message, cause)

data class DownloadProgress(
    val fileName: String,
    val bytesDownloaded: Long,
    val totalBytes: Long,
    val percent: Int,
    val speedBytesPerSec: Long,
    val sourceLabel: String
)

fun interface OnnxModelValidator {
    fun validateOnnxFile(file: File)
}

object OrtOnnxModelValidator : OnnxModelValidator {
    override fun validateOnnxFile(file: File) {
        if (!file.exists() || file.length() <= 0L) {
            throw ModelValidationException("ONNX 文件不存在或为空: ${file.name}")
        }
        val env = OrtEnvironment.getEnvironment()
        try {
            OrtSession.SessionOptions().use { opts ->
                env.createSession(file.absolutePath, opts).use { session ->
                    if (session.inputNames.isEmpty()) {
                        throw ModelValidationException("ONNX 模型 ${file.name} 不包含有效输入节点。")
                    }
                }
            }
        } catch (e: ModelValidationException) {
            throw e
        } catch (e: Throwable) {
            throw ModelValidationException("ONNX 模型试加载失败 (${file.name}): ${e.message}", e)
        }
    }
}

/**
 * Unified local ONNX speech model manager (Silero VAD + Sherpa-ONNX only):
 * - Silero VAD (~2.2 MB) is bundled in APK assets/models/silero_vad/ via Gradle build task (zero network at runtime),
 *   extracted on demand, and supports overwrite replacement via multi-mirror presets, custom URL, or SAF local import.
 * - Optional Sherpa-ONNX (streaming-zipformer / paraformer) is NEVER bundled in the base APK;
 *   supports multi-mirror failover (ModelScope primary -> GitHub fallback), per-source independent SHA-256,
 *   streaming .tar.bz2 / .zip extraction with path-traversal guard, coroutine cancellation cleanup,
 *   user-editable custom URLs, and Android SAF local import.
 */
class ModelAssetDownloader internal constructor(
    private val modelsRoot: File,
    private val bundledAssetOpener: ((String) -> InputStream)?,
    private val contentUriOpener: ((Uri) -> InputStream?)?,
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val onnxValidator: OnnxModelValidator = OrtOnnxModelValidator
) {
    constructor(
        context: Context,
        httpClient: OkHttpClient = defaultHttpClient(),
        onnxValidator: OnnxModelValidator = OrtOnnxModelValidator
    ) : this(
        modelsRoot = File(context.applicationContext.filesDir, "models"),
        bundledAssetOpener = { assetPath -> context.applicationContext.assets.open(assetPath) },
        contentUriOpener = { uri -> context.applicationContext.contentResolver.openInputStream(uri) },
        httpClient = httpClient,
        onnxValidator = onnxValidator
    )

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
    }

    fun groupDir(group: ModelAssetGroup): File = File(modelsRoot, group.id)

    fun manifestFile(group: ModelAssetGroup): File = File(groupDir(group), MANIFEST_FILE_NAME)

    fun readInstalledManifest(group: ModelAssetGroup): InstalledModelManifest? {
        val file = manifestFile(group)
        if (!file.exists()) return null
        if (!file.isFile || file.length() <= 0L) {
            throw ModelValidationException(
                "模型清单 manifest.json 损坏或为空 (${group.displayName})，请点击清理后重新下载或导入: ${file.absolutePath}"
            )
        }
        return try {
            val manifest = json.decodeFromString(InstalledModelManifest.serializer(), file.readText())
            if (manifest.requiredFiles.isEmpty()) {
                throw ModelValidationException(
                    "模型清单 manifest.json 缺少必需文件列表 (${group.displayName})，请点击清理后重新下载或导入。"
                )
            }
            manifest
        } catch (e: ModelValidationException) {
            throw e
        } catch (e: Throwable) {
            throw ModelValidationException(
                "模型清单 manifest.json 损坏 (${group.displayName})，请点击清理后重新下载或导入: ${e.message}",
                e
            )
        }
    }

    fun requiredFilesFor(group: ModelAssetGroup): List<String> {
        val manifest = readInstalledManifest(group)
        if (manifest != null && manifest.requiredFiles.isNotEmpty()) {
            return manifest.requiredFiles
        }
        return ModelCatalog.requiredFilesForArchitecture(
            group = group,
            architectureId = ModelCatalog.defaultArchitectureIdFor(group)
        )
    }

    /**
     * Extracts bundled APK asset (Silero VAD only) into filesDir/models/silero_vad/ if missing.
     */
    fun ensureBundledExtracted(group: ModelAssetGroup) {
        if (!group.isBundledInApk) return
        val dir = groupDir(group)
        val required = ModelCatalog.requiredFilesForArchitecture(
            group,
            ModelCatalog.defaultArchitectureIdFor(group)
        )
        val alreadyPresent = required.all { name ->
            val f = File(dir, name)
            f.isFile && f.length() > 0L
        }
        if (alreadyPresent) return
        extractBundledFromApk(group, overwrite = false)
    }

    fun restoreBundledAsset(group: ModelAssetGroup) {
        if (!group.isBundledInApk) {
            throw IllegalArgumentException("${group.displayName} 未内置于 APK，无法执行恢复内置操作。")
        }
        extractBundledFromApk(group, overwrite = true)
    }

    private fun extractBundledFromApk(group: ModelAssetGroup, overwrite: Boolean) {
        val opener = bundledAssetOpener
            ?: throw IllegalStateException("未配置 APK 资产读取器，无法提取内置模型: ${group.id}")
        val dir = groupDir(group)
        if (!dir.exists() && !dir.mkdirs()) {
            throw IllegalStateException("无法创建内置模型目录: ${dir.absolutePath}")
        }
        val assetPrefix = "models/${group.id}"
        val required = ModelCatalog.requiredFilesForArchitecture(
            group,
            ModelCatalog.defaultArchitectureIdFor(group)
        )
        val hashes = linkedMapOf<String, String>()
        for (fileName in required) {
            val target = File(dir, fileName)
            if (!overwrite && target.exists() && target.length() > 0L) {
                hashes[fileName] = sha256Hex(target)
                continue
            }
            val tmp = File(dir, "$fileName.tmp")
            val assetPath = "$assetPrefix/$fileName"
            try {
                opener(assetPath).use { input ->
                    FileOutputStream(tmp).use { output ->
                        input.copyTo(output, bufferSize = 32 * 1024)
                    }
                }
                if (tmp.length() <= 0L) {
                    throw IllegalStateException("APK 内置模型资产为空: $assetPath")
                }
                if (fileName.endsWith(".onnx", ignoreCase = true)) {
                    onnxValidator.validateOnnxFile(tmp)
                }
                hashes[fileName] = sha256Hex(tmp)
                replaceFile(tmp, target)
            } catch (e: Throwable) {
                tmp.delete()
                if (e is ModelValidationException) throw e
                throw IllegalStateException("APK 内置模型资产缺失或损坏: $assetPath", e)
            }
        }
        writeManifest(
            group = group,
            manifest = InstalledModelManifest(
                groupId = group.id,
                presetId = if (group == ModelAssetGroup.SILERO_VAD) ModelCatalog.SILERO_VAD_V5.id else null,
                architectureId = ModelCatalog.defaultArchitectureIdFor(group),
                isStreaming = if (group == ModelAssetGroup.SILERO_VAD) true else null,
                source = "apk_bundled",
                requiredFiles = required,
                fileSha256 = hashes
            )
        )
    }

    /**
     * Pure status check with zero side effects or error swallowing.
     */
    fun isReady(group: ModelAssetGroup): Boolean = missingFiles(group).isEmpty()

    fun missingFiles(group: ModelAssetGroup): List<String> {
        val dir = groupDir(group)
        return requiredFilesFor(group).mapNotNull { name ->
            val f = File(dir, name)
            if (!f.exists() || f.length() <= 0L) name else null
        }
    }

    fun requireReady(group: ModelAssetGroup): File {
        if (group.isBundledInApk) {
            ensureBundledExtracted(group)
        }
        val missing = missingFiles(group)
        if (missing.isNotEmpty()) {
            throw ModelAssetMissingException(group, missing)
        }
        return groupDir(group)
    }

    fun clearGroup(group: ModelAssetGroup) {
        val dir = groupDir(group)
        if (dir.exists()) {
            dir.deleteRecursively()
        }
    }

    /**
     * Verifies required file checklist AND trial-loads every .onnx file via [onnxValidator].
     */
    suspend fun trialLoadGroupOrThrow(group: ModelAssetGroup) = withContext(Dispatchers.IO) {
        val dir = requireReady(group)
        for (fileName in requiredFilesFor(group)) {
            if (!fileName.endsWith(".onnx", ignoreCase = true)) continue
            onnxValidator.validateOnnxFile(File(dir, fileName))
        }
    }

    /**
     * Downloads and installs a catalog preset using multi-mirror failover ([DownloadChannel]).
     * Enforces each source's independent SHA-256 (NEVER skipped for built-in presets),
     * extracts .tar.bz2/.zip bundles when applicable (removing the archive afterward),
     * and validates ONNX trial-load before committing.
     */
    suspend fun installFromPreset(
        preset: ModelPreset,
        channel: DownloadChannel = DownloadChannel.AUTO_PREFERRED,
        onProgress: (DownloadProgress) -> Unit = {}
    ): InstalledModelManifest = withContext(Dispatchers.IO) {
        val validatedStreaming = ModelCatalog.validateArchitectureClaim(
            group = preset.group,
            architectureId = preset.architectureId,
            claimedStreaming = preset.isStreaming
        )
        val stagingDir = createStagingDir(preset.group)
        try {
            when (val spec = preset.packageSpec) {
                is ModelPresetPackage.MultiFile -> {
                    val required = spec.files.map { it.targetFileName }
                    val actualHashes = linkedMapOf<String, String>()
                    for (fileSpec in spec.files) {
                        val sources = fileSpec.sourcesFor(channel)
                        if (sources.isEmpty()) {
                            throw IllegalStateException(
                                "模型 [${preset.displayName}] 在「${channel.displayName}」下无可用镜像源，请切换为「自动优选」。"
                            )
                        }
                        val stagedFile = File(stagingDir, fileSpec.targetFileName)
                        val actualHash = downloadWithMirrorFailover(
                            sources = sources,
                            targetFile = stagedFile,
                            label = fileSpec.targetFileName,
                            onProgress = onProgress
                        )
                        actualHashes[fileSpec.targetFileName] = actualHash
                    }
                    validateStagedFilesOrThrow(preset.group, stagingDir, required)
                    val manifest = InstalledModelManifest(
                        groupId = preset.group.id,
                        presetId = preset.id,
                        architectureId = preset.architectureId,
                        isStreaming = validatedStreaming,
                        source = "preset:${preset.id}:${channel.name}",
                        requiredFiles = required,
                        fileSha256 = actualHashes
                    )
                    commitStagingDir(preset.group, stagingDir, required, manifest)
                    manifest
                }

                is ModelPresetPackage.ArchiveBundle -> {
                    val sources = spec.sourcesFor(channel)
                    if (sources.isEmpty()) {
                        throw IllegalStateException(
                            "模型 [${preset.displayName}] 在「${channel.displayName}」下无可用镜像源，请切换为「自动优选」。"
                        )
                    }
                    val archiveTmp = File(stagingDir, "${spec.archiveFileName}.tmp")
                    try {
                        downloadWithMirrorFailover(
                            sources = sources,
                            targetFile = archiveTmp,
                            label = spec.archiveFileName,
                            onProgress = onProgress
                        )
                        val extraction = FileInputStream(archiveTmp).use { ins ->
                            extractArchiveToStaging(
                                group = preset.group,
                                architectureId = preset.architectureId,
                                archiveStream = ins,
                                fileNameHint = spec.archiveFileName,
                                stagingDir = stagingDir,
                                preferInt8Only = spec.preferInt8Only
                            )
                        }
                        val missingExpected = spec.expectedExtractedFiles.filterNot { it in extraction.extractedFiles }
                        if (missingExpected.isNotEmpty()) {
                            throw ModelArchitectureMismatchException(
                                "归档 [${spec.archiveFileName}] 解压后缺少预期文件: ${missingExpected.joinToString()}"
                            )
                        }
                        val actualHashes = computeHashesForFiles(stagingDir, extraction.extractedFiles)
                        validateStagedFilesOrThrow(preset.group, stagingDir, extraction.extractedFiles)
                        val manifest = InstalledModelManifest(
                            groupId = preset.group.id,
                            presetId = preset.id,
                            architectureId = preset.architectureId,
                            isStreaming = validatedStreaming,
                            source = "preset:${preset.id}:${channel.name}",
                            requiredFiles = extraction.extractedFiles,
                            fileSha256 = actualHashes
                        )
                        commitStagingDir(preset.group, stagingDir, extraction.extractedFiles, manifest)
                        manifest
                    } finally {
                        archiveTmp.delete()
                    }
                }
            }
        } catch (t: Throwable) {
            stagingDir.deleteRecursively()
            throw t
        }
    }

    private suspend fun downloadWithMirrorFailover(
        sources: List<MirrorSource>,
        targetFile: File,
        label: String,
        onProgress: (DownloadProgress) -> Unit
    ): String {
        val failureDetails = mutableListOf<String>()
        var lastChecksumError: ModelChecksumMismatchException? = null

        for (source in sources) {
            currentCoroutineContext().ensureActive()
            val expectedSha = source.sha256.trim().lowercase()
            require(expectedSha.matches(SHA256_REGEX)) {
                "内置镜像源 SHA-256 配置无效 ($label / ${source.channel.displayName}): $expectedSha"
            }
            if (targetFile.exists()) targetFile.delete()
            try {
                downloadSingleFile(
                    url = source.url.trim(),
                    targetFile = targetFile,
                    label = label,
                    sourceLabel = source.channel.displayName,
                    onProgress = onProgress
                )
                return verifySha256IfProvided(targetFile, label, expectedSha)
            } catch (e: CancellationException) {
                targetFile.delete()
                throw e
            } catch (e: ModelChecksumMismatchException) {
                targetFile.delete()
                lastChecksumError = e
                failureDetails += "${source.channel.displayName}: ${e.message}"
            } catch (t: Throwable) {
                targetFile.delete()
                failureDetails += "${source.channel.displayName}: ${t.message ?: t.javaClass.simpleName}"
            }
        }

        if (lastChecksumError != null && failureDetails.size == 1) {
            throw lastChecksumError
        }
        if (lastChecksumError != null) {
            throw ModelChecksumMismatchException(
                fileName = lastChecksumError.fileName,
                expectedSha256 = lastChecksumError.expectedSha256,
                actualSha256 = lastChecksumError.actualSha256
            )
        }
        throw IllegalStateException(
            "下载 [$label] 所有镜像源均失败：\n${failureDetails.joinToString("\n")}"
        )
    }

    /**
     * Downloads a same-architecture custom model into an isolated staging directory,
     * checks required file checklist, optional SHA-256 (when provided), and ONNX Session trial-load before committing.
     * Any failure immediately deletes the staging directory and throws Fail-Loud.
     */
    suspend fun installCustomFromUrls(
        group: ModelAssetGroup,
        architectureId: String,
        claimedStreaming: Boolean? = null,
        files: List<CustomFileInstallSpec>,
        presetId: String? = null,
        sourceTag: String = "custom_url",
        onProgress: (DownloadProgress) -> Unit = {}
    ): InstalledModelManifest = withContext(Dispatchers.IO) {
        val validatedStreaming = ModelCatalog.validateArchitectureClaim(group, architectureId, claimedStreaming)
        val normalizedSpecs = linkedMapOf<String, CustomFileInstallSpec>()

        for (spec in files) {
            val mappedName = resolveCustomTargetNameOrThrow(group, architectureId, spec.targetFileName)
            val cleanUrl = spec.url.trim()
            if (!cleanUrl.startsWith("http://", ignoreCase = true) &&
                !cleanUrl.startsWith("https://", ignoreCase = true)
            ) {
                throw IllegalArgumentException("文件 [$mappedName] 下载地址无效，必须以 http:// 或 https:// 开头: $cleanUrl")
            }

            val cleanSha = spec.expectedSha256?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            if (cleanSha != null && !cleanSha.matches(SHA256_REGEX)) {
                throw IllegalArgumentException("文件 [$mappedName] 的 SHA-256 格式无效（需 64 位十六进制）: $cleanSha")
            }

            normalizedSpecs[mappedName] = spec.copy(
                targetFileName = mappedName,
                url = cleanUrl,
                expectedSha256 = cleanSha
            )
        }

        val missingRequired = missingRequiredRoles(group, architectureId, normalizedSpecs.keys)
        if (missingRequired.isNotEmpty()) {
            throw ModelAssetMissingException(group, missingRequired)
        }

        val requiredNames = normalizedSpecs.keys.toList()
        val stagingDir = createStagingDir(group)
        try {
            val actualHashes = linkedMapOf<String, String>()
            for (fileName in requiredNames) {
                val spec = normalizedSpecs.getValue(fileName)
                val stagedFile = File(stagingDir, fileName)
                downloadSingleFile(
                    url = spec.url,
                    targetFile = stagedFile,
                    label = fileName,
                    sourceLabel = "自定义地址",
                    onProgress = onProgress
                )
                val actualHash = verifySha256IfProvided(stagedFile, fileName, spec.expectedSha256)
                actualHashes[fileName] = actualHash
            }

            validateStagedFilesOrThrow(group, stagingDir, requiredNames)
            val manifest = InstalledModelManifest(
                groupId = group.id,
                presetId = presetId,
                architectureId = architectureId,
                isStreaming = validatedStreaming,
                source = sourceTag,
                requiredFiles = requiredNames,
                fileSha256 = actualHashes
            )
            commitStagingDir(group, stagingDir, requiredNames, manifest)
            manifest
        } catch (t: Throwable) {
            stagingDir.deleteRecursively()
            throw t
        }
    }

    /**
     * Imports a local archive (.tar.bz2 / .tbz2 / .zip) via Android SAF [Uri].
     */
    suspend fun importLocalArchiveUri(
        group: ModelAssetGroup,
        architectureId: String,
        sourceUri: Uri,
        fileNameHint: String = "",
        claimedStreaming: Boolean? = null,
        expectedSha256ByFile: Map<String, String> = emptyMap(),
        preferInt8Only: Boolean = false
    ): InstalledModelManifest = withContext(Dispatchers.IO) {
        val opener = contentUriOpener
            ?: throw IllegalStateException("未配置 SAF ContentResolver，无法读取本地文件: $sourceUri")
        val input = opener(sourceUri)
            ?: throw IllegalStateException("无法打开本地压缩包: $sourceUri")
        val hint = fileNameHint.ifBlank { sourceUri.lastPathSegment.orEmpty() }
        input.use { stream ->
            importLocalArchiveStream(
                group = group,
                architectureId = architectureId,
                archiveStream = stream,
                fileNameHint = hint,
                claimedStreaming = claimedStreaming,
                expectedSha256ByFile = expectedSha256ByFile,
                preferInt8Only = preferInt8Only
            )
        }
    }

    suspend fun importLocalZipUri(
        group: ModelAssetGroup,
        architectureId: String,
        sourceUri: Uri,
        claimedStreaming: Boolean? = null,
        expectedSha256ByFile: Map<String, String> = emptyMap()
    ): InstalledModelManifest = importLocalArchiveUri(
        group = group,
        architectureId = architectureId,
        sourceUri = sourceUri,
        fileNameHint = ".zip",
        claimedStreaming = claimedStreaming,
        expectedSha256ByFile = expectedSha256ByFile
    )

    suspend fun importLocalTarBz2Uri(
        group: ModelAssetGroup,
        architectureId: String,
        sourceUri: Uri,
        claimedStreaming: Boolean? = null,
        expectedSha256ByFile: Map<String, String> = emptyMap(),
        preferInt8Only: Boolean = false
    ): InstalledModelManifest = importLocalArchiveUri(
        group = group,
        architectureId = architectureId,
        sourceUri = sourceUri,
        fileNameHint = ".tar.bz2",
        claimedStreaming = claimedStreaming,
        expectedSha256ByFile = expectedSha256ByFile,
        preferInt8Only = preferInt8Only
    )

    suspend fun importLocalZipStream(
        group: ModelAssetGroup,
        architectureId: String,
        zipStream: InputStream,
        claimedStreaming: Boolean? = null,
        expectedSha256ByFile: Map<String, String> = emptyMap()
    ): InstalledModelManifest = importLocalArchiveStream(
        group = group,
        architectureId = architectureId,
        archiveStream = zipStream,
        fileNameHint = ".zip",
        claimedStreaming = claimedStreaming,
        expectedSha256ByFile = expectedSha256ByFile,
        preferInt8Only = false
    )

    suspend fun importLocalTarBz2Stream(
        group: ModelAssetGroup,
        architectureId: String,
        tarBz2Stream: InputStream,
        claimedStreaming: Boolean? = null,
        expectedSha256ByFile: Map<String, String> = emptyMap(),
        preferInt8Only: Boolean = false
    ): InstalledModelManifest = importLocalArchiveStream(
        group = group,
        architectureId = architectureId,
        archiveStream = tarBz2Stream,
        fileNameHint = ".tar.bz2",
        claimedStreaming = claimedStreaming,
        expectedSha256ByFile = expectedSha256ByFile,
        preferInt8Only = preferInt8Only
    )

    suspend fun importLocalArchiveStream(
        group: ModelAssetGroup,
        architectureId: String,
        archiveStream: InputStream,
        fileNameHint: String = "",
        claimedStreaming: Boolean? = null,
        expectedSha256ByFile: Map<String, String> = emptyMap(),
        preferInt8Only: Boolean = false,
        sourceTagOverride: String? = null
    ): InstalledModelManifest = withContext(Dispatchers.IO) {
        val validatedStreaming = ModelCatalog.validateArchitectureClaim(group, architectureId, claimedStreaming)
        val stagingDir = createStagingDir(group)

        try {
            val extraction = extractArchiveToStaging(
                group = group,
                architectureId = architectureId,
                archiveStream = archiveStream,
                fileNameHint = fileNameHint,
                stagingDir = stagingDir,
                preferInt8Only = preferInt8Only
            )

            val missing = missingRequiredRoles(group, architectureId, extraction.extractedFiles)
            if (missing.isNotEmpty()) {
                val hint = if (extraction.unrecognizedOnnx.isNotEmpty()) {
                    "（压缩包内包含与架构 [$architectureId] 不匹配的 ONNX: ${extraction.unrecognizedOnnx.joinToString()}）"
                } else {
                    ""
                }
                throw ModelArchitectureMismatchException(
                    "导入压缩包缺少架构 [$architectureId] 必需文件: ${missing.joinToString()}$hint"
                )
            }

            val actualHashes = linkedMapOf<String, String>()
            for (fileName in extraction.extractedFiles) {
                val stagedFile = File(stagingDir, fileName)
                val expectedSha = expectedSha256ByFile[fileName]?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
                if (expectedSha != null && !expectedSha.matches(SHA256_REGEX)) {
                    throw IllegalArgumentException("文件 [$fileName] 的 SHA-256 格式无效（需 64 位十六进制）: $expectedSha")
                }
                actualHashes[fileName] = verifySha256IfProvided(stagedFile, fileName, expectedSha)
            }

            validateStagedFilesOrThrow(group, stagingDir, extraction.extractedFiles)
            val sourceTag = sourceTagOverride ?: if (extraction.format == ArchiveFormat.TAR_BZ2) {
                "local_saf_tar_bz2"
            } else {
                "local_saf_zip"
            }
            val manifest = InstalledModelManifest(
                groupId = group.id,
                presetId = null,
                architectureId = architectureId,
                isStreaming = validatedStreaming,
                source = sourceTag,
                requiredFiles = extraction.extractedFiles,
                fileSha256 = actualHashes
            )
            commitStagingDir(group, stagingDir, extraction.extractedFiles, manifest)
            manifest
        } catch (t: Throwable) {
            stagingDir.deleteRecursively()
            throw t
        }
    }

    /**
     * Imports a single local file via Android SAF [Uri] into the specified target slot.
     */
    suspend fun importLocalSingleFileUri(
        group: ModelAssetGroup,
        architectureId: String,
        sourceUri: Uri,
        explicitTargetFileName: String? = null,
        claimedStreaming: Boolean? = null,
        expectedSha256: String? = null
    ): File = withContext(Dispatchers.IO) {
        val opener = contentUriOpener
            ?: throw IllegalStateException("未配置 SAF ContentResolver，无法读取本地文件: $sourceUri")
        val rawName = explicitTargetFileName ?: sourceUri.lastPathSegment.orEmpty()
        val input = opener(sourceUri)
            ?: throw IllegalStateException("无法读取本地文件: $sourceUri")
        input.use { stream ->
            importLocalSingleFileStream(
                group = group,
                architectureId = architectureId,
                rawOrTargetFileName = rawName,
                inputStream = stream,
                claimedStreaming = claimedStreaming,
                expectedSha256 = expectedSha256
            )
        }
    }

    /**
     * Imports a single local file stream with immediate SHA-256 (when provided) and ONNX trial-load validation.
     * On any validation failure, the staged temp file is deleted immediately so no corrupt file enters [groupDir].
     */
    suspend fun importLocalSingleFileStream(
        group: ModelAssetGroup,
        architectureId: String,
        rawOrTargetFileName: String,
        inputStream: InputStream,
        claimedStreaming: Boolean? = null,
        expectedSha256: String? = null
    ): File = withContext(Dispatchers.IO) {
        val validatedStreaming = ModelCatalog.validateArchitectureClaim(group, architectureId, claimedStreaming)
        val defaultRequired = ModelCatalog.requiredFilesForArchitecture(group, architectureId)
        val targetName = resolveCustomTargetNameOrThrow(group, architectureId, rawOrTargetFileName)

        val cleanSha = expectedSha256?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if (cleanSha != null && !cleanSha.matches(SHA256_REGEX)) {
            throw IllegalArgumentException("文件 [$targetName] 的 SHA-256 格式无效（需 64 位十六进制）: $cleanSha")
        }

        val dir = groupDir(group)
        if (!dir.exists() && !dir.mkdirs()) {
            throw IllegalStateException("无法创建模型目录: ${dir.absolutePath}")
        }

        val tmp = File(dir, "$targetName.${UUID.randomUUID()}.tmp")
        try {
            var copied = 0L
            FileOutputStream(tmp).use { out ->
                copied = inputStream.copyTo(out, bufferSize = 32 * 1024)
            }
            if (copied <= 0L) {
                throw ModelValidationException("导入的文件为空: $targetName")
            }

            val actualSha = verifySha256IfProvided(tmp, targetName, cleanSha)
            if (targetName.endsWith(".onnx", ignoreCase = true)) {
                onnxValidator.validateOnnxFile(tmp)
            }

            val existingManifest = readInstalledManifest(group)
            val isArchitectureSwitch = existingManifest != null &&
                !existingManifest.architectureId.equals(architectureId, ignoreCase = true)
            if (isArchitectureSwitch) {
                for (oldFile in existingManifest.requiredFiles) {
                    File(dir, oldFile).delete()
                }
            } else if (group == ModelAssetGroup.SHERPA_ONNX &&
                SherpaArchitecture.fromIdOrThrow(architectureId) == SherpaArchitecture.STREAMING_ZIPFORMER
            ) {
                // Replace alternate int8/fp32 file in the same Zipformer role if switching e.g. decoder.int8.onnx <-> decoder.onnx
                val role = ModelCatalog.zipformerRoleOf(targetName)
                if (role != null) {
                    existingManifest?.requiredFiles.orEmpty().forEach { oldName ->
                        if (oldName != targetName && ModelCatalog.zipformerRoleOf(oldName) == role) {
                            File(dir, oldName).delete()
                        }
                    }
                }
            }

            val target = File(dir, targetName)
            replaceFile(tmp, target)

            val updatedRequired = if (isArchitectureSwitch || existingManifest == null) {
                replaceRoleFileName(defaultRequired, group, architectureId, targetName)
            } else {
                replaceRoleFileName(existingManifest.requiredFiles, group, architectureId, targetName)
            }

            val updatedHashes = if (isArchitectureSwitch) {
                mapOf(targetName to actualSha)
            } else {
                existingManifest?.fileSha256?.filterKeys { it in updatedRequired }.orEmpty() +
                    (targetName to actualSha)
            }
            writeManifest(
                group = group,
                manifest = InstalledModelManifest(
                    groupId = group.id,
                    presetId = null,
                    architectureId = architectureId,
                    isStreaming = validatedStreaming,
                    source = "local_saf_file",
                    requiredFiles = updatedRequired,
                    fileSha256 = updatedHashes
                )
            )
            target
        } catch (t: Throwable) {
            tmp.delete()
            throw t
        }
    }

    /**
     * Downloads Sherpa-ONNX from a user-supplied URL (directory base URL, .zip URL, or .tar.bz2 URL).
     */
    suspend fun downloadSherpaFromUserUrl(
        userUrl: String,
        architecture: SherpaArchitecture = SherpaArchitecture.STREAMING_ZIPFORMER,
        claimedStreaming: Boolean = architecture.isStreaming,
        expectedArchiveSha256: String? = null,
        onProgress: (DownloadProgress) -> Unit = {}
    ): InstalledModelManifest = withContext(Dispatchers.IO) {
        val cleanUrl = userUrl.trim()
        if (!cleanUrl.startsWith("http://", ignoreCase = true) &&
            !cleanUrl.startsWith("https://", ignoreCase = true)
        ) {
            throw IllegalArgumentException("请填写有效的 Sherpa-ONNX 模型下载地址 (http:// 或 https://)。")
        }
        ModelCatalog.validateArchitectureClaim(ModelAssetGroup.SHERPA_ONNX, architecture.id, claimedStreaming)

        val cleanSha = expectedArchiveSha256?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if (cleanSha != null && !cleanSha.matches(SHA256_REGEX)) {
            throw IllegalArgumentException("归档 SHA-256 格式无效（需 64 位十六进制）: $cleanSha")
        }

        val lowerPath = cleanUrl.substringBefore('?').lowercase()
        if (lowerPath.endsWith(".tar.bz2") || lowerPath.endsWith(".tbz2") || lowerPath.endsWith(".zip")) {
            val isTarBz2 = lowerPath.endsWith(".tar.bz2") || lowerPath.endsWith(".tbz2")
            val archiveLabel = cleanUrl.substringBefore('?').substringAfterLast('/').ifBlank {
                if (isTarBz2) "sherpa-bundle.tar.bz2" else "sherpa-bundle.zip"
            }
            val stagingDir = createStagingDir(ModelAssetGroup.SHERPA_ONNX)
            val archiveTmp = File(stagingDir, "$archiveLabel.tmp")
            try {
                downloadSingleFile(
                    url = cleanUrl,
                    targetFile = archiveTmp,
                    label = archiveLabel,
                    sourceLabel = "自定义地址",
                    onProgress = onProgress
                )
                verifySha256IfProvided(archiveTmp, archiveLabel, cleanSha)
                val manifest = FileInputStream(archiveTmp).use { ins ->
                    importLocalArchiveStream(
                        group = ModelAssetGroup.SHERPA_ONNX,
                        architectureId = architecture.id,
                        archiveStream = ins,
                        fileNameHint = archiveLabel,
                        claimedStreaming = claimedStreaming,
                        preferInt8Only = false,
                        sourceTagOverride = "custom_url"
                    )
                }
                manifest
            } finally {
                archiveTmp.delete()
                stagingDir.deleteRecursively()
            }
        } else {
            val base = cleanUrl.trimEnd('/')
            val specs = architecture.requiredFiles.map { fileName ->
                CustomFileInstallSpec(
                    targetFileName = fileName,
                    url = "$base/$fileName",
                    expectedSha256 = null
                )
            }
            installCustomFromUrls(
                group = ModelAssetGroup.SHERPA_ONNX,
                architectureId = architecture.id,
                claimedStreaming = claimedStreaming,
                files = specs,
                sourceTag = "custom_base_url",
                onProgress = onProgress
            )
        }
    }

    private enum class ArchiveFormat {
        TAR_BZ2,
        ZIP
    }

    private data class ArchiveExtractionResult(
        val format: ArchiveFormat,
        val extractedFiles: List<String>,
        val unrecognizedOnnx: List<String>
    )

    private suspend fun extractArchiveToStaging(
        group: ModelAssetGroup,
        architectureId: String,
        archiveStream: InputStream,
        fileNameHint: String,
        stagingDir: File,
        preferInt8Only: Boolean
    ): ArchiveExtractionResult {
        val buffered = BufferedInputStream(archiveStream, 64 * 1024)
        val format = detectArchiveFormat(buffered, fileNameHint)
        val extractedMap = linkedMapOf<String, String>() // roleKeyOrName -> stagedFileName
        val unrecognizedOnnx = mutableListOf<String>()

        suspend fun processEntry(entryName: String, isDirectory: Boolean, entryStream: InputStream) {
            currentCoroutineContext().ensureActive()
            validateArchiveEntryPathOrThrow(entryName)
            if (isDirectory) return

            val baseName = entryName.replace('\\', '/').substringAfterLast('/').trim()
            if (baseName.isEmpty()) return

            val mapped = ModelCatalog.normalizeFileNameForArchitecture(
                group = group,
                architectureId = architectureId,
                rawName = baseName,
                preferInt8Only = preferInt8Only
            )
            if (mapped != null) {
                val roleKey = roleKeyFor(group, architectureId, mapped)
                val previousMapped = extractedMap[roleKey]
                if (previousMapped != null && previousMapped != mapped) {
                    // Prefer int8 over non-int8 if both exist in the archive
                    if (mapped.contains("int8") && !previousMapped.contains("int8")) {
                        File(stagingDir, previousMapped).delete()
                    } else if (!mapped.contains("int8") && previousMapped.contains("int8")) {
                        return
                    }
                }
                val outFile = File(stagingDir, mapped)
                FileOutputStream(outFile).use { out ->
                    copyStreamCancellable(entryStream, out)
                }
                extractedMap[roleKey] = mapped
            } else if (baseName.endsWith(".onnx", ignoreCase = true)) {
                unrecognizedOnnx += baseName
            }
        }

        when (format) {
            ArchiveFormat.TAR_BZ2 -> {
                BZip2CompressorInputStream(buffered).use { bzIn ->
                    TarArchiveInputStream(bzIn).use { tarIn ->
                        var entry = tarIn.nextEntry
                        while (entry != null) {
                            processEntry(entry.name, entry.isDirectory, tarIn)
                            entry = tarIn.nextEntry
                        }
                    }
                }
            }
            ArchiveFormat.ZIP -> {
                ZipInputStream(buffered).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        processEntry(entry.name, entry.isDirectory, zis)
                        zis.closeEntry()
                        entry = zis.nextEntry
                    }
                }
            }
        }

        return ArchiveExtractionResult(
            format = format,
            extractedFiles = extractedMap.values.toList(),
            unrecognizedOnnx = unrecognizedOnnx
        )
    }

    private suspend fun copyStreamCancellable(input: InputStream, output: FileOutputStream) {
        val buf = ByteArray(32 * 1024)
        while (true) {
            currentCoroutineContext().ensureActive()
            val read = input.read(buf)
            if (read <= 0) break
            output.write(buf, 0, read)
        }
    }

    private fun detectArchiveFormat(buffered: BufferedInputStream, fileNameHint: String): ArchiveFormat {
        buffered.mark(4)
        val header = ByteArray(3)
        val read = buffered.read(header)
        buffered.reset()
        if (read >= 3 && header[0] == 'B'.code.toByte() && header[1] == 'Z'.code.toByte() && header[2] == 'h'.code.toByte()) {
            return ArchiveFormat.TAR_BZ2
        }
        if (read >= 2 && header[0] == 'P'.code.toByte() && header[1] == 'K'.code.toByte()) {
            return ArchiveFormat.ZIP
        }
        val lowerHint = fileNameHint.lowercase()
        return if (lowerHint.endsWith(".tar.bz2") || lowerHint.endsWith(".tbz2") || lowerHint.endsWith(".bz2")) {
            ArchiveFormat.TAR_BZ2
        } else {
            ArchiveFormat.ZIP
        }
    }

    private fun validateArchiveEntryPathOrThrow(entryName: String) {
        val normalized = entryName.replace('\\', '/')
        if (normalized.startsWith("/") || Regex("^[a-zA-Z]:").containsMatchIn(normalized)) {
            throw ModelValidationException("归档包含非法绝对路径（安全拦截）: $entryName")
        }
        val segments = normalized.split('/')
        if (segments.any { it == ".." }) {
            throw ModelValidationException("归档包含路径穿越条目（安全拦截）: $entryName")
        }
    }

    private fun resolveCustomTargetNameOrThrow(
        group: ModelAssetGroup,
        architectureId: String,
        rawName: String
    ): String {
        val clean = rawName.substringAfterLast('/').substringAfterLast('\\').trim()
        val defaultRequired = ModelCatalog.requiredFilesForArchitecture(group, architectureId)
        if (clean in defaultRequired) return clean
        return ModelCatalog.normalizeFileNameForArchitecture(
            group = group,
            architectureId = architectureId,
            rawName = clean,
            preferInt8Only = false
        ) ?: throw ModelArchitectureMismatchException(
            "文件 [$rawName] 与目标架构 [$architectureId] 不匹配。期望文件: ${defaultRequired.joinToString()}"
        )
    }

    private fun roleKeyFor(group: ModelAssetGroup, architectureId: String, fileName: String): String {
        if (group == ModelAssetGroup.SHERPA_ONNX &&
            SherpaArchitecture.fromIdOrThrow(architectureId) == SherpaArchitecture.STREAMING_ZIPFORMER
        ) {
            ModelCatalog.zipformerRoleOf(fileName)?.let { return it.name }
        }
        return fileName
    }

    private fun replaceRoleFileName(
        baseList: List<String>,
        group: ModelAssetGroup,
        architectureId: String,
        newFileName: String
    ): List<String> {
        if (newFileName in baseList) return baseList
        val targetRole = roleKeyFor(group, architectureId, newFileName)
        var replaced = false
        val mapped = baseList.map { existing ->
            if (!replaced && roleKeyFor(group, architectureId, existing) == targetRole) {
                replaced = true
                newFileName
            } else {
                existing
            }
        }
        return if (replaced) mapped else (mapped + newFileName)
    }

    private fun missingRequiredRoles(
        group: ModelAssetGroup,
        architectureId: String,
        presentFileNames: Collection<String>
    ): List<String> {
        val defaultRequired = ModelCatalog.requiredFilesForArchitecture(group, architectureId)
        if (group == ModelAssetGroup.SHERPA_ONNX &&
            SherpaArchitecture.fromIdOrThrow(architectureId) == SherpaArchitecture.STREAMING_ZIPFORMER
        ) {
            val presentRoles = presentFileNames.mapNotNull { ModelCatalog.zipformerRoleOf(it) }.toSet()
            return defaultRequired.filter { req ->
                val role = ModelCatalog.zipformerRoleOf(req)
                role == null || role !in presentRoles
            }
        }
        return defaultRequired.filterNot { it in presentFileNames }
    }

    private fun computeHashesForFiles(dir: File, files: List<String>): Map<String, String> =
        files.associateWith { name -> sha256Hex(File(dir, name)) }

    private fun createStagingDir(group: ModelAssetGroup): File {
        val dir = File(modelsRoot, ".staging_${group.id}_${UUID.randomUUID()}")
        if (!dir.mkdirs()) {
            throw IllegalStateException("无法创建模型暂存目录: ${dir.absolutePath}")
        }
        return dir
    }

    private fun validateStagedFilesOrThrow(
        group: ModelAssetGroup,
        stagingDir: File,
        requiredFiles: List<String>
    ) {
        val missing = requiredFiles.filter { name ->
            val f = File(stagingDir, name)
            !f.isFile || f.length() <= 0L
        }
        if (missing.isNotEmpty()) {
            throw ModelAssetMissingException(group, missing)
        }
        for (fileName in requiredFiles) {
            if (!fileName.endsWith(".onnx", ignoreCase = true)) continue
            onnxValidator.validateOnnxFile(File(stagingDir, fileName))
        }
    }

    private fun commitStagingDir(
        group: ModelAssetGroup,
        stagingDir: File,
        requiredFiles: List<String>,
        manifest: InstalledModelManifest
    ) {
        val targetDir = groupDir(group)
        if (!targetDir.exists() && !targetDir.mkdirs()) {
            throw IllegalStateException("无法创建模型目录: ${targetDir.absolutePath}")
        }

        targetDir.listFiles()?.forEach { existing ->
            if (existing.isFile && existing.name != MANIFEST_FILE_NAME && existing.name !in requiredFiles) {
                existing.delete()
            }
        }

        for (fileName in requiredFiles) {
            val staged = File(stagingDir, fileName)
            val dest = File(targetDir, fileName)
            replaceFile(staged, dest)
        }
        writeManifest(group, manifest)
        stagingDir.deleteRecursively()
    }

    private fun writeManifest(group: ModelAssetGroup, manifest: InstalledModelManifest) {
        val file = manifestFile(group)
        val tmp = File(file.parentFile, "$MANIFEST_FILE_NAME.tmp")
        tmp.writeText(json.encodeToString(manifest))
        replaceFile(tmp, file)
    }

    private fun verifySha256IfProvided(file: File, label: String, expectedSha256: String?): String {
        val actual = sha256Hex(file)
        if (!expectedSha256.isNullOrBlank() && !actual.equals(expectedSha256.trim(), ignoreCase = true)) {
            file.delete()
            throw ModelChecksumMismatchException(
                fileName = label,
                expectedSha256 = expectedSha256.trim().lowercase(),
                actualSha256 = actual
            )
        }
        return actual
    }

    private fun replaceFile(source: File, target: File) {
        if (target.exists() && !target.delete()) {
            throw IllegalStateException("无法覆盖旧模型文件: ${target.absolutePath}")
        }
        if (!source.renameTo(target)) {
            source.copyTo(target, overwrite = true)
            source.delete()
        }
    }

    private suspend fun downloadSingleFile(
        url: String,
        targetFile: File,
        label: String,
        sourceLabel: String,
        onProgress: (DownloadProgress) -> Unit
    ) {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "LingZhi-Android/2.0")
            .build()
        val call = httpClient.newCall(request)
        val job = currentCoroutineContext()[Job]
        val cancelHandle = job?.invokeOnCompletion { cause ->
            if (cause is CancellationException) {
                call.cancel()
            }
        }
        try {
            currentCoroutineContext().ensureActive()
            call.execute().use { response ->
                currentCoroutineContext().ensureActive()
                if (!response.isSuccessful) {
                    throw IllegalStateException("下载 $label 失败 (HTTP ${response.code}): $url")
                }
                val body = response.body
                    ?: throw IllegalStateException("下载 $label 响应体为空: $url")
                val total = body.contentLength()
                var downloaded = 0L
                val startNs = System.nanoTime()
                var lastEmitNs = startNs
                var lastEmitBytes = 0L
                body.byteStream().use { input ->
                    FileOutputStream(targetFile).use { output ->
                        val buffer = ByteArray(32 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            val nowNs = System.nanoTime()
                            if (nowNs - lastEmitNs >= PROGRESS_EMIT_INTERVAL_NS) {
                                val elapsedSec = ((nowNs - lastEmitNs) / 1_000_000_000.0).coerceAtLeast(0.001)
                                val speed = ((downloaded - lastEmitBytes) / elapsedSec).toLong().coerceAtLeast(0L)
                                val pct = if (total > 0L) ((downloaded * 100L) / total).toInt().coerceIn(0, 100) else 0
                                onProgress(
                                    DownloadProgress(
                                        fileName = label,
                                        bytesDownloaded = downloaded,
                                        totalBytes = total,
                                        percent = pct,
                                        speedBytesPerSec = speed,
                                        sourceLabel = sourceLabel
                                    )
                                )
                                lastEmitNs = nowNs
                                lastEmitBytes = downloaded
                            }
                        }
                    }
                }
                currentCoroutineContext().ensureActive()
                if (downloaded <= 0L) {
                    targetFile.delete()
                    throw IllegalStateException("下载的 $label 文件为空: $url")
                }
                val totalSec = ((System.nanoTime() - startNs) / 1_000_000_000.0).coerceAtLeast(0.001)
                val avgSpeed = (downloaded / totalSec).toLong().coerceAtLeast(0L)
                onProgress(
                    DownloadProgress(
                        fileName = label,
                        bytesDownloaded = downloaded,
                        totalBytes = total.coerceAtLeast(downloaded),
                        percent = 100,
                        speedBytesPerSec = avgSpeed,
                        sourceLabel = sourceLabel
                    )
                )
            }
        } catch (e: IOException) {
            if (call.isCanceled() || !currentCoroutineContext().isActive) {
                targetFile.delete()
                throw CancellationException("下载 $label 已取消", e)
            }
            throw e
        } finally {
            cancelHandle?.dispose()
        }
    }

    companion object {
        private const val MANIFEST_FILE_NAME = "manifest.json"
        private const val PROGRESS_EMIT_INTERVAL_NS = 100_000_000L
        private val SHA256_REGEX = Regex("^[0-9a-f]{64}$")

        fun sha256Hex(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().buffered().use { input ->
                val buffer = ByteArray(32 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    digest.update(buffer, 0, read)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        private val sharedHttpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(180, TimeUnit.SECONDS)
                .followRedirects(true)
                .build()
        }

        fun defaultHttpClient(): OkHttpClient = sharedHttpClient
    }
}
