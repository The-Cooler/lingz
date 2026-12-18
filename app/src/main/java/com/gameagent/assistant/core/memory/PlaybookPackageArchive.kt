package com.gameagent.assistant.core.memory

import com.gameagent.assistant.core.memory.PrivacySanitizer.PrivacyCategory
import com.gameagent.assistant.core.memory.PrivacySanitizer.PrivacyFinding
import com.gameagent.assistant.core.shortcut.ShortcutDefinition
import com.gameagent.assistant.core.shortcut.ShortcutLibrary
import com.gameagent.assistant.core.shortcut.ShortcutRouteStat
import com.gameagent.assistant.core.shortcut.ShortcutStore
import com.gameagent.assistant.core.utg.UtgEdge
import com.gameagent.assistant.core.utg.UtgGraph
import com.gameagent.assistant.core.utg.UtgNode
import com.gameagent.assistant.core.utg.UtgSelector
import com.gameagent.assistant.core.utg.UtgStore
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.concurrent.withLock
import kotlin.math.hypot

class PlaybookArchiveException(
    message: String,
    cause: Throwable? = null
) : IllegalStateException(message, cause)

enum class PlaybookImportConflictStrategy {
    SMART_MERGE,
    OVERWRITE_WITH_SNAPSHOT,
    CANCEL
}

sealed class PlaybookExportResult {
    data class Success(
        val packageName: String,
        val exportedFiles: List<String>,
        val totalUncompressedBytes: Long
    ) : PlaybookExportResult()

    data class PrivacyBlocked(
        val packageName: String,
        val findings: List<PrivacyFinding>
    ) : PlaybookExportResult()
}

data class PlaybookPackageInspection(
    val packageName: String,
    val appDisplayName: String,
    val playbookCount: Int,
    val tipCount: Int,
    val hasOverview: Boolean,
    val pageNodeCount: Int,
    val shortcutCount: Int,
    val hasLocalConflict: Boolean,
    val localPlaybookCount: Int = 0,
    val localTipCount: Int = 0
)

sealed class PlaybookImportResult {
    data class Imported(
        val packageName: String,
        val appDisplayName: String,
        val strategyApplied: PlaybookImportConflictStrategy?,
        val snapshotDir: File? = null,
        val playbookCount: Int,
        val tipCount: Int,
        val pageNodeCount: Int,
        val shortcutCount: Int
    ) : PlaybookImportResult()

    data class Cancelled(
        val packageName: String
    ) : PlaybookImportResult()
}

private data class ValidatedStagedPackage(
    val packageName: String,
    val meta: AppMemoryMeta,
    val index: AppMemoryIndex,
    val playbooks: Map<String, String>,
    val tips: List<String>,
    val overview: String,
    val utgGraph: UtgGraph?,
    val shortcutLibrary: ShortcutLibrary?
)

/**
 * 脱敏「应用攻略记忆包」本地打包导出与安全冷启动导入归档器。
 *
 * - 导出前强制调用 [PrivacySanitizer.scanFindings] 逐文件逐行扫描，命中任何疑似隐私立即阻断；
 * - 仅打包纯文本记忆白名单，严禁打包 `snapshots/` 与临时文件；
 * - 导入全程在隔离暂存目录内执行四重安全校验：路径穿越防护、白名单与 2 MB 上限、数据格式与配额校验、冲突三选一（含覆盖前强制备份）。
 */
class PlaybookPackageArchive(
    private val appMemoryRootDir: File,
    private val appMemoryStore: AppMemoryStore? = null,
    private val utgStore: UtgStore? = null,
    private val shortcutStore: ShortcutStore? = null,
    private val onPackageImported: ((String) -> Unit)? = null
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    private val packageLocks = ConcurrentHashMap<String, ReentrantLock>()

    init {
        if (!appMemoryRootDir.exists()) {
            appMemoryRootDir.mkdirs()
        }
    }

    private fun lockFor(packageName: String): ReentrantLock =
        packageLocks.computeIfAbsent(packageName) { ReentrantLock() }

    fun suggestedExportFileName(packageName: String, displayName: String = ""): String {
        val rawBase = displayName.trim().ifBlank { packageName.trim() }
        val sanitized = rawBase
            .replace(SAFE_SLUG_DISALLOWED_REGEX, "-")
            .replace(MULTI_DASH_REGEX, "-")
            .trim('-', '.')
            .take(48)
            .ifBlank { "app" }
        return "lingzhi-playbook-$sanitized.zip"
    }

    fun inspectExportPrivacy(packageName: String): List<PrivacyFinding> {
        val validPkg = validatePackageOrThrow(packageName)
        return lockFor(validPkg).withLock {
            val appDir = resolveAppDirSafely(validPkg)
            val entries = collectExportableEntries(validPkg, appDir)
            scanExportEntriesForPrivacy(entries)
        }
    }

    fun exportToZip(packageName: String, outputStream: OutputStream): PlaybookExportResult {
        val validPkg = validatePackageOrThrow(packageName)
        val entries: LinkedHashMap<String, String>
        val findings: List<PrivacyFinding>
        lockFor(validPkg).withLock {
            val appDir = resolveAppDirSafely(validPkg)
            entries = collectExportableEntries(validPkg, appDir)
            findings = scanExportEntriesForPrivacy(entries)
        }

        if (findings.isNotEmpty()) {
            return PlaybookExportResult.PrivacyBlocked(
                packageName = validPkg,
                findings = findings
            )
        }

        var totalBytes = 0L
        try {
            ZipOutputStream(BufferedOutputStream(outputStream)).use { zos ->
                for ((relPath, text) in entries) {
                    val bytes = text.toByteArray(Charsets.UTF_8)
                    totalBytes += bytes.size
                    zos.putNextEntry(ZipEntry(relPath))
                    zos.write(bytes)
                    zos.closeEntry()
                }
            }
        } catch (err: Exception) {
            throw PlaybookArchiveException("导出攻略包写入文件失败，请检查存储空间后重试。", err)
        }

        return PlaybookExportResult.Success(
            packageName = validPkg,
            exportedFiles = entries.keys.toList(),
            totalUncompressedBytes = totalBytes
        )
    }

    fun inspectZip(inputStream: InputStream): PlaybookPackageInspection {
        val stagingDir = createStagingDir()
        try {
            val staged = unpackAndValidateToStaging(inputStream, stagingDir)
            return lockFor(staged.packageName).withLock {
                val appDir = resolveAppDirSafely(staged.packageName)
                val hasConflict = hasExistingLocalMemory(appDir)
                val localPlaybookCount = if (hasConflict) {
                    readIndexIfPresent(appDir)?.entries?.size ?: 0
                } else {
                    0
                }
                val localTipCount = if (hasConflict) {
                    readTipsIfPresent(appDir).size
                } else {
                    0
                }
                PlaybookPackageInspection(
                    packageName = staged.packageName,
                    appDisplayName = staged.meta.appDisplayName.ifBlank { staged.packageName },
                    playbookCount = staged.index.entries.size,
                    tipCount = staged.tips.size,
                    hasOverview = staged.overview.isNotBlank(),
                    pageNodeCount = staged.utgGraph?.nodes?.size ?: 0,
                    shortcutCount = staged.shortcutLibrary?.shortcuts?.size ?: 0,
                    hasLocalConflict = hasConflict,
                    localPlaybookCount = localPlaybookCount,
                    localTipCount = localTipCount
                )
            }
        } finally {
            stagingDir.deleteRecursively()
        }
    }

    fun importZip(
        inputStream: InputStream,
        conflictStrategy: PlaybookImportConflictStrategy = PlaybookImportConflictStrategy.CANCEL
    ): PlaybookImportResult {
        val stagingDir = createStagingDir()
        try {
            val staged = unpackAndValidateToStaging(inputStream, stagingDir)
            val result = lockFor(staged.packageName).withLock {
                val appDir = resolveAppDirSafely(staged.packageName)
                val hasConflict = hasExistingLocalMemory(appDir)
                if (!hasConflict) {
                    commitCleanOverwriteLocked(appDir, staged)
                    return@withLock PlaybookImportResult.Imported(
                        packageName = staged.packageName,
                        appDisplayName = staged.meta.appDisplayName.ifBlank { staged.packageName },
                        strategyApplied = null,
                        snapshotDir = null,
                        playbookCount = staged.index.entries.size,
                        tipCount = staged.tips.size,
                        pageNodeCount = staged.utgGraph?.nodes?.size ?: 0,
                        shortcutCount = staged.shortcutLibrary?.shortcuts?.size ?: 0
                    )
                }

                when (conflictStrategy) {
                    PlaybookImportConflictStrategy.CANCEL -> {
                        PlaybookImportResult.Cancelled(staged.packageName)
                    }

                    PlaybookImportConflictStrategy.OVERWRITE_WITH_SNAPSHOT -> {
                        val snapshotDir = createLocalSnapshotLocked(appDir)
                        commitCleanOverwriteLocked(appDir, staged)
                        PlaybookImportResult.Imported(
                            packageName = staged.packageName,
                            appDisplayName = staged.meta.appDisplayName.ifBlank { staged.packageName },
                            strategyApplied = PlaybookImportConflictStrategy.OVERWRITE_WITH_SNAPSHOT,
                            snapshotDir = snapshotDir,
                            playbookCount = staged.index.entries.size,
                            tipCount = staged.tips.size,
                            pageNodeCount = staged.utgGraph?.nodes?.size ?: 0,
                            shortcutCount = staged.shortcutLibrary?.shortcuts?.size ?: 0
                        )
                    }

                    PlaybookImportConflictStrategy.SMART_MERGE -> {
                        commitSmartMergeLocked(appDir, staged)
                    }
                }
            }

            if (result is PlaybookImportResult.Imported) {
                notifyStoresRefreshed(result.packageName)
            }
            return result
        } finally {
            stagingDir.deleteRecursively()
        }
    }

    private fun notifyStoresRefreshed(packageName: String) {
        appMemoryStore?.refreshPackage(packageName)
        utgStore?.refreshPackage(packageName)
        shortcutStore?.refreshPackage(packageName)
        onPackageImported?.invoke(packageName)
    }

    private fun collectExportableEntries(
        validPkg: String,
        appDir: File
    ): LinkedHashMap<String, String> {
        if (!appDir.exists() || !appDir.isDirectory) {
            throw PlaybookArchiveException("未找到该应用的操作记忆，无法导出。")
        }

        val entries = LinkedHashMap<String, String>()
        val metaFile = File(appDir, FILE_META)
        val indexFile = File(appDir, FILE_INDEX)
        val tipsFile = File(appDir, FILE_TIPS)
        val overviewFile = File(appDir, FILE_OVERVIEW)
        val utgFile = File(appDir, FILE_UTG)
        val shortcutsFile = File(appDir, FILE_SHORTCUTS)
        val playbooksDir = File(appDir, DIR_PLAYBOOKS)

        val playbookFiles = if (playbooksDir.isDirectory) {
            playbooksDir.listFiles { file ->
                file.isFile &&
                    file.name.endsWith(".md") &&
                    AppMemoryStore.isValidDocId(file.name.removeSuffix(".md"))
            }?.sortedBy { it.name }.orEmpty()
        } else {
            emptyList()
        }

        val hasAnyMemoryFile = metaFile.isFile ||
            indexFile.isFile ||
            tipsFile.isFile ||
            overviewFile.isFile ||
            utgFile.isFile ||
            shortcutsFile.isFile ||
            playbookFiles.isNotEmpty()
        if (!hasAnyMemoryFile) {
            throw PlaybookArchiveException("该应用暂无可导出的操作记忆。")
        }

        if (metaFile.isFile) {
            entries[FILE_META] = metaFile.readText(Charsets.UTF_8)
        } else {
            entries[FILE_META] = json.encodeToString(
                AppMemoryMeta.serializer(),
                AppMemoryMeta(packageName = validPkg, appDisplayName = validPkg)
            )
        }

        if (indexFile.isFile) {
            entries[FILE_INDEX] = indexFile.readText(Charsets.UTF_8)
        }
        if (tipsFile.isFile) {
            val content = tipsFile.readText(Charsets.UTF_8)
            if (content.isNotBlank()) {
                entries[FILE_TIPS] = content
            }
        }
        if (overviewFile.isFile) {
            val content = overviewFile.readText(Charsets.UTF_8)
            if (content.isNotBlank()) {
                entries[FILE_OVERVIEW] = content
            }
        }
        if (utgFile.isFile) {
            entries[FILE_UTG] = utgFile.readText(Charsets.UTF_8)
        }
        if (shortcutsFile.isFile) {
            entries[FILE_SHORTCUTS] = shortcutsFile.readText(Charsets.UTF_8)
        }
        for (pbFile in playbookFiles) {
            val relPath = "$DIR_PLAYBOOKS/${pbFile.name}"
            entries[relPath] = pbFile.readText(Charsets.UTF_8)
        }

        return entries
    }

    private fun scanExportEntriesForPrivacy(entries: Map<String, String>): List<PrivacyFinding> {
        val allFindings = mutableListOf<PrivacyFinding>()
        for ((relPath, content) in entries) {
            val rawFindings = PrivacySanitizer.scanFindings(relPath, content)
            if (relPath == FILE_UTG && rawFindings.isNotEmpty()) {
                allFindings += filterKnownStructuralHashFalsePositives(content, rawFindings)
            } else {
                allFindings += rawFindings
            }
        }
        return allFindings
    }

    /**
     * 过滤界面跳转图中纯十六进制结构指纹字段被高熵密钥规则误判的情况，
     * 同时对文本、类名、真实密钥前缀等所有真实风险保持零漏报。
     */
    private fun filterKnownStructuralHashFalsePositives(
        utgContent: String,
        findings: List<PrivacyFinding>
    ): List<PrivacyFinding> {
        val parsedGraph = runCatching {
            json.decodeFromString(UtgGraph.serializer(), utgContent)
        }.getOrNull() ?: return findings

        val structuralHexValues = HashSet<String>()
        parsedGraph.nodes.forEach { node ->
            listOf(node.structureId, node.stateId, node.dhashHex, node.gridDhashHex)
                .filter { it.length >= 28 && LOWER_HEX_REGEX.matches(it) }
                .forEach { structuralHexValues += it }
        }
        parsedGraph.edges.forEach { edge ->
            val patch = edge.selector.patchDhash
            if (patch.length >= 28 && LOWER_HEX_REGEX.matches(patch)) {
                structuralHexValues += patch
            }
        }
        if (structuralHexValues.isEmpty()) return findings

        val lines = utgContent.split('\n')
        return findings.filterNot { finding ->
            if (finding.category != PrivacyCategory.API_KEY) return@filterNot false
            if (finding.matchedSnippet !in structuralHexValues) return@filterNot false
            val lineText = lines.getOrNull(finding.lineNumber - 1).orEmpty()
            STRUCTURAL_HASH_FIELD_KEYS.any { key -> lineText.contains("\"$key\"") }
        }
    }

    private fun unpackAndValidateToStaging(
        inputStream: InputStream,
        stagingDir: File
    ): ValidatedStagedPackage {
        unpackZipToStagingSafely(inputStream, stagingDir)
        return validateStagedDirectory(stagingDir)
    }

    private fun unpackZipToStagingSafely(inputStream: InputStream, stagingDir: File) {
        val stagingCanonPrefix = stagingDir.canonicalFile.path + File.separator
        val seenFiles = HashSet<String>()
        var entryCount = 0
        var totalBytes = 0L

        try {
            ZipInputStream(BufferedInputStream(inputStream)).use { zis ->
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    val entry = zis.nextEntry ?: break
                    entryCount++
                    if (entryCount > MAX_ZIP_ENTRIES) {
                        throw PlaybookArchiveException("攻略包内文件数量过多，已中止导入以保护设备安全。")
                    }

                    val normalizedName = validateAndNormalizeZipEntryName(entry.name, entry.isDirectory)
                    val targetFile = File(stagingDir, normalizedName)
                    val canonicalTargetPath = targetFile.canonicalPath
                    if (!canonicalTargetPath.startsWith(stagingCanonPrefix)) {
                        throw PlaybookArchiveException("攻略包文件结构异常，已中止导入以保护设备安全。")
                    }

                    if (entry.isDirectory) {
                        if (normalizedName != DIR_PLAYBOOKS) {
                            throw PlaybookArchiveException("攻略包包含不支持的目录（$normalizedName），已中止导入。")
                        }
                        if (!targetFile.exists() && !targetFile.mkdirs()) {
                            throw PlaybookArchiveException("无法创建导入临时目录。")
                        }
                        zis.closeEntry()
                        continue
                    }

                    if (!isWhitelistedRelativePath(normalizedName)) {
                        throw PlaybookArchiveException(
                            "攻略包包含不支持的文件（$normalizedName），仅允许纯文本记忆文件。"
                        )
                    }
                    if (!seenFiles.add(normalizedName)) {
                        throw PlaybookArchiveException("攻略包内存在重复文件（$normalizedName），无法导入。")
                    }

                    targetFile.parentFile?.let { parent ->
                        if (!parent.exists() && !parent.mkdirs()) {
                            throw PlaybookArchiveException("无法创建导入临时目录。")
                        }
                    }

                    FileOutputStream(targetFile).buffered().use { out ->
                        while (true) {
                            val read = zis.read(buffer)
                            if (read <= 0) break
                            totalBytes += read
                            if (totalBytes > MAX_TOTAL_UNCOMPRESSED_BYTES) {
                                throw PlaybookArchiveException("攻略包解压后体积超过 2 MB 安全上限，已中止导入。")
                            }
                            out.write(buffer, 0, read)
                        }
                    }
                    zis.closeEntry()
                }
            }
        } catch (err: PlaybookArchiveException) {
            throw err
        } catch (err: Exception) {
            throw PlaybookArchiveException("读取攻略压缩包失败，请确认文件未损坏。", err)
        }

        if (entryCount == 0 || seenFiles.isEmpty()) {
            throw PlaybookArchiveException("所选文件为空或不是有效的灵指攻略包。")
        }
    }

    private fun validateAndNormalizeZipEntryName(rawName: String, isDirectory: Boolean): String {
        val trimmed = rawName.trim()
        if (trimmed.isEmpty() ||
            trimmed.startsWith("/") ||
            trimmed.startsWith("\\") ||
            trimmed.contains('\\') ||
            trimmed.contains("..") ||
            trimmed.contains('\u0000') ||
            WINDOWS_DRIVE_REGEX.containsMatchIn(trimmed)
        ) {
            throw PlaybookArchiveException("攻略包文件结构异常，已中止导入以保护设备安全。")
        }
        val normalized = if (isDirectory) trimmed.trimEnd('/') else trimmed
        if (normalized.isEmpty() || normalized == "." || normalized.split('/').any { it.isEmpty() || it == "." }) {
            throw PlaybookArchiveException("攻略包文件结构异常，已中止导入以保护设备安全。")
        }
        return normalized
    }

    private fun isWhitelistedRelativePath(relPath: String): Boolean {
        if (relPath in ROOT_WHITELIST_FILES) return true
        if (relPath.startsWith("$DIR_PLAYBOOKS/")) {
            val child = relPath.removePrefix("$DIR_PLAYBOOKS/")
            if (child.contains('/') || !child.endsWith(".md")) return false
            val docId = child.removeSuffix(".md")
            return AppMemoryStore.isValidDocId(docId)
        }
        return false
    }

    private fun validateStagedDirectory(stagingDir: File): ValidatedStagedPackage {
        // 1. 校验 meta.json
        val metaFile = File(stagingDir, FILE_META)
        if (!metaFile.isFile || metaFile.length() <= 0L) {
            throw PlaybookArchiveException("攻略包缺少应用信息文件，无法导入。")
        }
        val metaRaw = readCleanUtf8Text(metaFile, "应用信息")
        val parsedMeta = try {
            json.decodeFromString(AppMemoryMeta.serializer(), metaRaw)
        } catch (err: Exception) {
            throw PlaybookArchiveException("攻略包内的应用信息格式有误，无法导入。", err)
        }
        val validPkg = try {
            AppMemoryStore.validatePackageNameOrThrow(parsedMeta.packageName)
        } catch (err: IllegalArgumentException) {
            throw PlaybookArchiveException("攻略包内的应用标识不合法，无法导入。", err)
        }
        val normalizedMeta = parsedMeta.copy(
            packageName = validPkg,
            appDisplayName = parsedMeta.appDisplayName.trim().ifBlank { validPkg },
            memoryEnabled = true
        )

        // 2. 校验 overview.md
        val overviewFile = File(stagingDir, FILE_OVERVIEW)
        val overviewText = if (overviewFile.isFile) {
            val raw = readCleanUtf8Text(overviewFile, "界面常识").trim()
            if (raw.length > AppMemoryStore.MAX_OVERVIEW_CHARS) {
                throw PlaybookArchiveException(
                    "攻略包内的界面常识超过 ${AppMemoryStore.MAX_OVERVIEW_CHARS} 字上限，无法导入。"
                )
            }
            raw
        } else {
            ""
        }

        // 3. 校验 tips.md
        val tipsFile = File(stagingDir, FILE_TIPS)
        val tipsList = if (tipsFile.isFile) {
            val raw = readCleanUtf8Text(tipsFile, "避坑提示")
            if (raw.trim().length > AppMemoryStore.MAX_TIPS_TOTAL_CHARS) {
                throw PlaybookArchiveException(
                    "攻略包内的避坑提示总字数超过 ${AppMemoryStore.MAX_TIPS_TOTAL_CHARS} 字上限，无法导入。"
                )
            }
            val parsedTips = parseTipsLines(raw)
            if (parsedTips.size > AppMemoryStore.MAX_TIPS_COUNT) {
                throw PlaybookArchiveException(
                    "攻略包内的避坑提示超过 ${AppMemoryStore.MAX_TIPS_COUNT} 条上限，无法导入。"
                )
            }
            if (formatTipsMarkdown(parsedTips).length > AppMemoryStore.MAX_TIPS_TOTAL_CHARS) {
                throw PlaybookArchiveException(
                    "攻略包内的避坑提示总字数超过 ${AppMemoryStore.MAX_TIPS_TOTAL_CHARS} 字上限，无法导入。"
                )
            }
            parsedTips
        } else {
            emptyList()
        }

        // 4. 校验 playbooks/*.md 与 index.json 对应关系及配额
        val stagedPlaybooksDir = File(stagingDir, DIR_PLAYBOOKS)
        val playbookContents = LinkedHashMap<String, String>()
        if (stagedPlaybooksDir.isDirectory) {
            val pbFiles = stagedPlaybooksDir.listFiles()?.sortedBy { it.name }.orEmpty()
            for (pbFile in pbFiles) {
                if (!pbFile.isFile || !pbFile.name.endsWith(".md")) {
                    throw PlaybookArchiveException("攻略包包含无效的攻略文件，无法导入。")
                }
                val docId = pbFile.name.removeSuffix(".md")
                if (!AppMemoryStore.isValidDocId(docId)) {
                    throw PlaybookArchiveException("攻略包内的攻略编号不合法（$docId），无法导入。")
                }
                val content = readCleanUtf8Text(pbFile, "攻略正文 ($docId)").trim()
                if (content.isEmpty()) {
                    throw PlaybookArchiveException("攻略包内的攻略「$docId」内容为空，无法导入。")
                }
                if (content.length > AppMemoryStore.MAX_PLAYBOOK_CHARS) {
                    throw PlaybookArchiveException(
                        "攻略包内的攻略「$docId」超过单篇 ${AppMemoryStore.MAX_PLAYBOOK_CHARS} 字上限，无法导入。"
                    )
                }
                playbookContents[docId] = content
            }
        }

        val indexFile = File(stagingDir, FILE_INDEX)
        val parsedIndex = if (indexFile.isFile) {
            val indexRaw = readCleanUtf8Text(indexFile, "攻略目录")
            val decoded = try {
                json.decodeFromString(AppMemoryIndex.serializer(), indexRaw)
            } catch (err: Exception) {
                throw PlaybookArchiveException("攻略包内的攻略目录格式有误，无法导入。", err)
            }
            if (decoded.entries.size > AppMemoryStore.MAX_PLAYBOOKS_PER_APP) {
                throw PlaybookArchiveException(
                    "攻略包内的攻略篇数超过 ${AppMemoryStore.MAX_PLAYBOOKS_PER_APP} 篇上限，无法导入。"
                )
            }
            val seenDocIds = HashSet<String>()
            for (entry in decoded.entries) {
                val docId = entry.docId.trim()
                if (!AppMemoryStore.isValidDocId(docId)) {
                    throw PlaybookArchiveException("攻略包内的攻略编号不合法（$docId），无法导入。")
                }
                if (!seenDocIds.add(docId)) {
                    throw PlaybookArchiveException("攻略包内的攻略目录存在重复条目（$docId），无法导入。")
                }
                if (entry.title.trim().isEmpty()) {
                    throw PlaybookArchiveException("攻略包内的攻略「$docId」缺少标题，无法导入。")
                }
                if (entry.summary.trim().length > AppMemoryStore.MAX_INDEX_SUMMARY_CHARS) {
                    throw PlaybookArchiveException(
                        "攻略包内的攻略「${entry.title}」摘要超过 ${AppMemoryStore.MAX_INDEX_SUMMARY_CHARS} 字上限，无法导入。"
                    )
                }
                if (docId !in playbookContents) {
                    throw PlaybookArchiveException("攻略包目录与正文不一致（缺少攻略「$docId」），无法导入。")
                }
            }
            if (playbookContents.keys != seenDocIds) {
                throw PlaybookArchiveException("攻略包目录与正文文件数量不一致，无法导入。")
            }
            decoded.copy(entries = decoded.entries.map {
                it.copy(
                    docId = it.docId.trim(),
                    title = it.title.trim(),
                    summary = it.summary.trim()
                )
            })
        } else {
            if (playbookContents.isNotEmpty()) {
                throw PlaybookArchiveException("攻略包缺少攻略目录文件，无法导入。")
            }
            AppMemoryIndex()
        }

        // 5. 校验 utg.json
        val utgFile = File(stagingDir, FILE_UTG)
        val parsedUtg = if (utgFile.isFile) {
            val utgRaw = readCleanUtf8Text(utgFile, "界面跳转记录")
            val graph = try {
                json.decodeFromString(UtgGraph.serializer(), utgRaw)
            } catch (err: Exception) {
                throw PlaybookArchiveException("攻略包内的界面跳转记录格式有误，无法导入。", err)
            }
            if (graph.packageName.isNotBlank() && graph.packageName.trim() != validPkg) {
                throw PlaybookArchiveException("攻略包内的界面跳转记录所属应用不一致，无法导入。")
            }
            if (graph.nodes.size > UtgStore.MAX_NODES_PER_APP) {
                throw PlaybookArchiveException(
                    "攻略包内的界面记录超过 ${UtgStore.MAX_NODES_PER_APP} 个上限，无法导入。"
                )
            }
            if (graph.edges.size > UtgStore.MAX_EDGES_PER_APP) {
                throw PlaybookArchiveException(
                    "攻略包内的跳转路径超过 ${UtgStore.MAX_EDGES_PER_APP} 条上限，无法导入。"
                )
            }
            val nodeIds = HashSet<String>()
            for (node in graph.nodes) {
                if (node.nodeId.isBlank() || node.structureId.isBlank() || !nodeIds.add(node.nodeId)) {
                    throw PlaybookArchiveException("攻略包内的界面节点数据无效或重复，无法导入。")
                }
            }
            for (edge in graph.edges) {
                if (edge.fromId !in nodeIds ||
                    edge.toId !in nodeIds ||
                    edge.fromId == edge.toId ||
                    edge.actionType.isBlank()
                ) {
                    throw PlaybookArchiveException("攻略包内的界面跳转路径无效，无法导入。")
                }
            }
            graph.copy(packageName = validPkg)
        } else {
            null
        }

        // 6. 校验 shortcuts.json
        val shortcutsFile = File(stagingDir, FILE_SHORTCUTS)
        val parsedShortcuts = if (shortcutsFile.isFile) {
            val shortcutsRaw = readCleanUtf8Text(shortcutsFile, "快捷操作库")
            val library = try {
                json.decodeFromString(ShortcutLibrary.serializer(), shortcutsRaw)
            } catch (err: Exception) {
                throw PlaybookArchiveException("攻略包内的快捷操作数据格式有误，无法导入。", err)
            }
            if (library.packageName.isNotBlank() && library.packageName.trim() != validPkg) {
                throw PlaybookArchiveException("攻略包内的快捷操作所属应用不一致，无法导入。")
            }
            if (library.shortcuts.size > ShortcutStore.MAX_SHORTCUTS_PER_APP) {
                throw PlaybookArchiveException(
                    "攻略包内的快捷操作超过 ${ShortcutStore.MAX_SHORTCUTS_PER_APP} 条上限，无法导入。"
                )
            }
            val seenIds = HashSet<String>()
            for (sc in library.shortcuts) {
                val cleanId = sc.id.trim()
                if (!AppMemoryStore.isValidDocId(cleanId) || !seenIds.add(cleanId)) {
                    throw PlaybookArchiveException("攻略包内的快捷操作编号无效或重复，无法导入。")
                }
                if (sc.name.isBlank()) {
                    throw PlaybookArchiveException("攻略包内的快捷操作「$cleanId」缺少名称，无法导入。")
                }
                if (sc.steps.isEmpty() || sc.steps.size > ShortcutStore.MAX_STEPS_PER_SHORTCUT) {
                    throw PlaybookArchiveException(
                        "攻略包内的快捷操作「${sc.name}」步数无效或超过 ${ShortcutStore.MAX_STEPS_PER_SHORTCUT} 步上限，无法导入。"
                    )
                }
            }
            library.copy(packageName = validPkg)
        } else {
            null
        }

        return ValidatedStagedPackage(
            packageName = validPkg,
            meta = normalizedMeta,
            index = parsedIndex,
            playbooks = playbookContents,
            tips = tipsList,
            overview = overviewText,
            utgGraph = parsedUtg,
            shortcutLibrary = parsedShortcuts
        )
    }

    private fun readCleanUtf8Text(file: File, label: String): String {
        val text = try {
            file.readText(Charsets.UTF_8)
        } catch (err: Exception) {
            throw PlaybookArchiveException("攻略包内的${label}文件无法读取。", err)
        }
        if (text.contains('\u0000')) {
            throw PlaybookArchiveException("攻略包内的${label}包含异常二进制内容，已中止导入。")
        }
        return text
    }

    private fun createLocalSnapshotLocked(appDir: File): File {
        val snapshotsRoot = File(appDir, DIR_SNAPSHOTS)
        if (!snapshotsRoot.exists() && !snapshotsRoot.mkdirs()) {
            throw PlaybookArchiveException("无法创建覆盖前备份快照目录。")
        }
        val baseTs = System.currentTimeMillis()
        var snapshotDir = File(snapshotsRoot, "v$baseTs")
        var suffix = 1
        while (snapshotDir.exists()) {
            snapshotDir = File(snapshotsRoot, "v${baseTs}_$suffix")
            suffix++
        }
        if (!snapshotDir.mkdirs()) {
            throw PlaybookArchiveException("无法创建覆盖前备份快照目录。")
        }

        try {
            copyLiveFilesToSnapshot(appDir, appDir, snapshotDir)
        } catch (err: Exception) {
            snapshotDir.deleteRecursively()
            throw PlaybookArchiveException("备份本机原有记忆失败，已中止覆盖操作。", err)
        }
        return snapshotDir
    }

    private fun copyLiveFilesToSnapshot(
        appRootDir: File,
        currentDir: File,
        snapshotRootDir: File
    ) {
        val children = currentDir.listFiles().orEmpty()
        for (child in children) {
            if (currentDir == appRootDir && child.name == DIR_SNAPSHOTS) {
                continue
            }
            if (child.name.endsWith(".tmp")) {
                continue
            }
            val relative = appRootDir.toPath().relativize(child.toPath()).toString()
            val target = File(snapshotRootDir, relative)
            if (child.isDirectory) {
                if (!target.exists() && !target.mkdirs()) {
                    throw IllegalStateException("无法创建备份子目录: $relative")
                }
                copyLiveFilesToSnapshot(appRootDir, child, snapshotRootDir)
            } else if (child.isFile) {
                target.parentFile?.let { parent ->
                    if (!parent.exists() && !parent.mkdirs()) {
                        throw IllegalStateException("无法创建备份父目录: $relative")
                    }
                }
                Files.copy(
                    child.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING
                )
                check(target.isFile && target.length() == child.length()) {
                    "快照校验失败: $relative"
                }
            }
        }
    }

    private fun commitCleanOverwriteLocked(
        appDir: File,
        staged: ValidatedStagedPackage
    ) {
        if (!appDir.exists() && !appDir.mkdirs()) {
            throw PlaybookArchiveException("无法创建本地应用记忆目录。")
        }

        writeTextAtomically(File(appDir, FILE_META), json.encodeToString(AppMemoryMeta.serializer(), staged.meta))

        if (staged.index.entries.isNotEmpty() || File(appDir, FILE_INDEX).exists()) {
            writeTextAtomically(File(appDir, FILE_INDEX), json.encodeToString(AppMemoryIndex.serializer(), staged.index))
        }

        if (staged.tips.isNotEmpty()) {
            writeTextAtomically(File(appDir, FILE_TIPS), formatTipsMarkdown(staged.tips))
        } else {
            File(appDir, FILE_TIPS).deleteIfExists()
        }

        if (staged.overview.isNotBlank()) {
            writeTextAtomically(File(appDir, FILE_OVERVIEW), staged.overview.take(AppMemoryStore.MAX_OVERVIEW_CHARS))
        } else {
            File(appDir, FILE_OVERVIEW).deleteIfExists()
        }

        if (staged.utgGraph != null) {
            writeTextAtomically(File(appDir, FILE_UTG), json.encodeToString(UtgGraph.serializer(), staged.utgGraph))
        } else {
            File(appDir, FILE_UTG).deleteIfExists()
        }

        if (staged.shortcutLibrary != null) {
            writeTextAtomically(
                File(appDir, FILE_SHORTCUTS),
                json.encodeToString(ShortcutLibrary.serializer(), staged.shortcutLibrary)
            )
        } else {
            File(appDir, FILE_SHORTCUTS).deleteIfExists()
        }

        val playbooksDir = File(appDir, DIR_PLAYBOOKS)
        if (!playbooksDir.exists() && staged.playbooks.isNotEmpty()) {
            playbooksDir.mkdirs()
        }
        if (playbooksDir.isDirectory) {
            val keepFileNames = staged.playbooks.keys.mapTo(HashSet()) { "$it.md" }
            playbooksDir.listFiles().orEmpty().forEach { existing ->
                if (existing.isFile && existing.name !in keepFileNames) {
                    existing.delete()
                }
            }
        }
        for ((docId, content) in staged.playbooks) {
            val pbFile = resolvePlaybookFileSafely(appDir, docId)
            writeTextAtomically(pbFile, content.take(AppMemoryStore.MAX_PLAYBOOK_CHARS))
        }
    }

    private fun commitSmartMergeLocked(
        appDir: File,
        staged: ValidatedStagedPackage
    ): PlaybookImportResult.Imported {
        if (!appDir.exists() && !appDir.mkdirs()) {
            throw PlaybookArchiveException("无法创建本地应用记忆目录。")
        }

        val localMeta = readMetaIfPresent(appDir, staged.packageName)
        val mergedMeta = AppMemoryMeta(
            packageName = staged.packageName,
            appDisplayName = when {
                localMeta != null &&
                    localMeta.lastActiveAt >= staged.meta.lastActiveAt &&
                    localMeta.appDisplayName.isNotBlank() -> localMeta.appDisplayName
                staged.meta.appDisplayName.isNotBlank() -> staged.meta.appDisplayName
                else -> localMeta?.appDisplayName?.ifBlank { staged.packageName } ?: staged.packageName
            },
            renderMode = when {
                localMeta != null && localMeta.renderMode != "UNKNOWN" -> localMeta.renderMode
                else -> staged.meta.renderMode
            },
            lastActiveAt = maxOf(localMeta?.lastActiveAt ?: 0L, staged.meta.lastActiveAt),
            memoryEnabled = localMeta?.memoryEnabled ?: true
        )

        // 1. 合并 overview.md（保留非空较新）
        val localOverview = readOverviewIfPresent(appDir)
        val mergedOverview = when {
            localOverview.isBlank() -> staged.overview
            staged.overview.isBlank() -> localOverview
            staged.meta.lastActiveAt > (localMeta?.lastActiveAt ?: 0L) -> staged.overview
            else -> localOverview
        }.take(AppMemoryStore.MAX_OVERVIEW_CHARS)

        // 2. 合并去重 tips.md（守 15 条 / 800 字）
        val localTips = readTipsIfPresent(appDir)
        val mergedTips = mergeAndBoundTips(localTips, staged.tips)

        // 3. 合并 playbooks 与 index.json（同 docId 保留 updatedAt 较新，超 50 篇按 LRU 淘汰）
        val localIndex = readIndexIfPresent(appDir) ?: AppMemoryIndex()
        val mergedEntries = LinkedHashMap<String, PlaybookIndexEntry>()
        val mergedContents = LinkedHashMap<String, String>()

        for (entry in localIndex.entries) {
            val pbFile = resolvePlaybookFileSafely(appDir, entry.docId)
            val content = if (pbFile.isFile) pbFile.readText(Charsets.UTF_8).trim() else ""
            if (content.isNotEmpty()) {
                mergedEntries[entry.docId] = entry
                mergedContents[entry.docId] = content.take(AppMemoryStore.MAX_PLAYBOOK_CHARS)
            }
        }
        for (impEntry in staged.index.entries) {
            val impContent = staged.playbooks[impEntry.docId]?.trim().orEmpty()
            if (impContent.isEmpty()) continue
            val existing = mergedEntries[impEntry.docId]
            if (existing == null || impEntry.updatedAt > existing.updatedAt) {
                mergedEntries[impEntry.docId] = impEntry
                mergedContents[impEntry.docId] = impContent.take(AppMemoryStore.MAX_PLAYBOOK_CHARS)
            }
        }
        while (mergedEntries.size > AppMemoryStore.MAX_PLAYBOOKS_PER_APP) {
            val victim = mergedEntries.values.minByOrNull { playbookEvictionScore(it) } ?: break
            mergedEntries.remove(victim.docId)
            mergedContents.remove(victim.docId)
        }
        val finalIndex = AppMemoryIndex(
            schemaVersion = maxOf(localIndex.schemaVersion, staged.index.schemaVersion),
            entries = mergedEntries.values.toList()
        )

        // 4. 合并 utg.json（守 200 节点 / 500 边）
        val localUtg = readUtgIfPresent(appDir, staged.packageName)
        val mergedUtg = mergeUtgGraphs(staged.packageName, localUtg, staged.utgGraph)

        // 5. 合并 shortcuts.json（同 id 保留较新，守 30 条）
        val localShortcuts = readShortcutsIfPresent(appDir, staged.packageName)
        val mergedShortcuts = mergeShortcutLibraries(staged.packageName, localShortcuts, staged.shortcutLibrary)

        // 全部先在内存中合并验证完毕，再逐文件原子写盘
        writeTextAtomically(File(appDir, FILE_META), json.encodeToString(AppMemoryMeta.serializer(), mergedMeta))
        if (finalIndex.entries.isNotEmpty() || File(appDir, FILE_INDEX).exists()) {
            writeTextAtomically(File(appDir, FILE_INDEX), json.encodeToString(AppMemoryIndex.serializer(), finalIndex))
        }
        if (mergedTips.isNotEmpty()) {
            writeTextAtomically(File(appDir, FILE_TIPS), formatTipsMarkdown(mergedTips))
        }
        if (mergedOverview.isNotBlank()) {
            writeTextAtomically(File(appDir, FILE_OVERVIEW), mergedOverview)
        }
        if (mergedUtg != null) {
            writeTextAtomically(File(appDir, FILE_UTG), json.encodeToString(UtgGraph.serializer(), mergedUtg))
        }
        if (mergedShortcuts != null) {
            writeTextAtomically(
                File(appDir, FILE_SHORTCUTS),
                json.encodeToString(ShortcutLibrary.serializer(), mergedShortcuts)
            )
        }

        val playbooksDir = File(appDir, DIR_PLAYBOOKS)
        if (!playbooksDir.exists() && mergedContents.isNotEmpty()) {
            playbooksDir.mkdirs()
        }
        if (playbooksDir.isDirectory) {
            val keepNames = mergedContents.keys.mapTo(HashSet()) { "$it.md" }
            playbooksDir.listFiles().orEmpty().forEach { existing ->
                if (existing.isFile && existing.name !in keepNames) {
                    existing.delete()
                }
            }
        }
        for ((docId, content) in mergedContents) {
            writeTextAtomically(resolvePlaybookFileSafely(appDir, docId), content)
        }

        return PlaybookImportResult.Imported(
            packageName = staged.packageName,
            appDisplayName = mergedMeta.appDisplayName.ifBlank { staged.packageName },
            strategyApplied = PlaybookImportConflictStrategy.SMART_MERGE,
            snapshotDir = null,
            playbookCount = finalIndex.entries.size,
            tipCount = mergedTips.size,
            pageNodeCount = mergedUtg?.nodes?.size ?: 0,
            shortcutCount = mergedShortcuts?.shortcuts?.size ?: 0
        )
    }

    private fun mergeAndBoundTips(localTips: List<String>, importedTips: List<String>): List<String> {
        val deduped = LinkedHashSet<String>()
        (localTips + importedTips).forEach { raw ->
            val clean = raw.replace('\n', ' ').trim()
            if (clean.isNotEmpty()) {
                deduped += clean
            }
        }
        val selected = mutableListOf<String>()
        for (tip in deduped) {
            if (selected.size >= AppMemoryStore.MAX_TIPS_COUNT) break
            val candidate = selected + tip
            if (formatTipsMarkdown(candidate).length <= AppMemoryStore.MAX_TIPS_TOTAL_CHARS) {
                selected += tip
            } else if (selected.isEmpty()) {
                val maxSingle = (AppMemoryStore.MAX_TIPS_TOTAL_CHARS - 2).coerceAtLeast(1)
                selected += tip.take(maxSingle)
                break
            }
        }
        return selected
    }

    private fun mergeUtgGraphs(
        packageName: String,
        localGraph: UtgGraph?,
        importedGraph: UtgGraph?
    ): UtgGraph? {
        if (localGraph == null && importedGraph == null) return null
        if (localGraph == null) return importedGraph
        if (importedGraph == null) return localGraph

        val nodesById = LinkedHashMap<String, UtgNode>()
        localGraph.nodes.forEach { nodesById[it.nodeId] = it }
        importedGraph.nodes.forEach { impNode ->
            val existing = nodesById[impNode.nodeId]
            nodesById[impNode.nodeId] = if (existing == null) {
                impNode
            } else {
                val useImportedMeta = impNode.lastSeenAt > existing.lastSeenAt
                existing.copy(
                    activity = if (useImportedMeta) impNode.activity.ifBlank { existing.activity } else existing.activity.ifBlank { impNode.activity },
                    summary = if (useImportedMeta) impNode.summary.ifBlank { existing.summary } else existing.summary.ifBlank { impNode.summary },
                    visitCount = maxOf(existing.visitCount, impNode.visitCount),
                    lastSeenAt = maxOf(existing.lastSeenAt, impNode.lastSeenAt)
                )
            }
        }

        val mergedNodes = nodesById.values.toMutableList()
        while (mergedNodes.size > UtgStore.MAX_NODES_PER_APP) {
            val victim = mergedNodes.minWithOrNull(
                compareBy<UtgNode> { it.lastSeenAt }.thenBy { it.visitCount }
            ) ?: break
            mergedNodes.removeAll { it.nodeId == victim.nodeId }
        }
        val validNodeIds = mergedNodes.mapTo(HashSet()) { it.nodeId }

        val mergedEdges = mutableListOf<UtgEdge>()
        fun absorbEdges(sourceEdges: List<UtgEdge>) {
            for (edge in sourceEdges) {
                if (edge.fromId == edge.toId ||
                    edge.fromId !in validNodeIds ||
                    edge.toId !in validNodeIds ||
                    edge.shouldPruneZombie()
                ) {
                    continue
                }
                val matchIdx = mergedEdges.indexOfFirst {
                    it.fromId == edge.fromId &&
                        it.toId == edge.toId &&
                        it.actionType == edge.actionType &&
                        utgSelectorsMatch(it.selector, edge.selector)
                }
                if (matchIdx < 0) {
                    mergedEdges += edge
                } else {
                    val existing = mergedEdges[matchIdx]
                    mergedEdges[matchIdx] = if (edge.lastUsedAt > existing.lastUsedAt) {
                        edge.copy(
                            successCount = maxOf(existing.successCount, edge.successCount),
                            lastUsedAt = maxOf(existing.lastUsedAt, edge.lastUsedAt)
                        )
                    } else {
                        existing.copy(
                            successCount = maxOf(existing.successCount, edge.successCount),
                            lastUsedAt = maxOf(existing.lastUsedAt, edge.lastUsedAt)
                        )
                    }
                }
            }
        }
        absorbEdges(localGraph.edges)
        absorbEdges(importedGraph.edges)

        while (mergedEdges.size > UtgStore.MAX_EDGES_PER_APP) {
            val victimIdx = mergedEdges.indices.minWithOrNull(
                compareBy<Int> { mergedEdges[it].lastUsedAt }
                    .thenBy { mergedEdges[it].successCount - mergedEdges[it].failCount }
            ) ?: break
            mergedEdges.removeAt(victimIdx)
        }

        return UtgGraph(
            schemaVersion = maxOf(localGraph.schemaVersion, importedGraph.schemaVersion),
            packageName = packageName,
            nodes = mergedNodes,
            edges = mergedEdges
        )
    }

    private fun mergeShortcutLibraries(
        packageName: String,
        localLib: ShortcutLibrary?,
        importedLib: ShortcutLibrary?
    ): ShortcutLibrary? {
        if (localLib == null && importedLib == null) return null
        if (localLib == null) return importedLib
        if (importedLib == null) return localLib

        val shortcutsById = LinkedHashMap<String, ShortcutDefinition>()
        localLib.shortcuts.forEach { shortcutsById[it.id] = it }
        importedLib.shortcuts.forEach { imp ->
            val existing = shortcutsById[imp.id]
            if (existing == null || imp.updatedAt > existing.updatedAt) {
                shortcutsById[imp.id] = imp
            }
        }
        val mergedShortcuts = shortcutsById.values.toMutableList()
        while (mergedShortcuts.size > ShortcutStore.MAX_SHORTCUTS_PER_APP) {
            val victim = mergedShortcuts.maxWithOrNull(
                compareBy<ShortcutDefinition> { it.failureRate }
                    .thenByDescending { it.failCount }
                    .thenBy { it.successCount }
                    .thenBy { maxOf(it.lastUsedAt, it.updatedAt) }
            ) ?: break
            mergedShortcuts.removeAll { it.id == victim.id }
        }

        val statsByPair = LinkedHashMap<Pair<String, String>, ShortcutRouteStat>()
        localLib.routeStats.forEach { statsByPair[it.startNodeId to it.endNodeId] = it }
        importedLib.routeStats.forEach { imp ->
            val key = imp.startNodeId to imp.endNodeId
            val existing = statsByPair[key]
            statsByPair[key] = if (existing == null) {
                imp
            } else {
                val samples = (existing.intentSamples + imp.intentSamples)
                    .distinct()
                    .takeLast(ShortcutStore.MAX_INTENT_SAMPLES_PER_ROUTE)
                if (imp.lastSeenAt > existing.lastSeenAt) {
                    imp.copy(
                        occurrenceCount = maxOf(existing.occurrenceCount, imp.occurrenceCount),
                        intentSamples = samples
                    )
                } else {
                    existing.copy(
                        occurrenceCount = maxOf(existing.occurrenceCount, imp.occurrenceCount),
                        intentSamples = samples
                    )
                }
            }
        }
        val mergedStats = statsByPair.values
            .sortedByDescending { it.lastSeenAt }
            .take(ShortcutStore.MAX_ROUTE_STATS_PER_APP)

        return ShortcutLibrary(
            schemaVersion = maxOf(localLib.schemaVersion, importedLib.schemaVersion),
            packageName = packageName,
            shortcuts = mergedShortcuts,
            routeStats = mergedStats
        )
    }

    private fun utgSelectorsMatch(a: UtgSelector, b: UtgSelector): Boolean {
        if (a.viewId.isNotEmpty() && b.viewId.isNotEmpty()) {
            return a.viewId == b.viewId
        }
        val dist = hypot(
            (a.normCenter[0] - b.normCenter[0]).toDouble(),
            (a.normCenter[1] - b.normCenter[1]).toDouble()
        )
        if (dist > SELECTOR_CENTER_MATCH_RADIUS) return false
        val endA = a.endNormCenter
        val endB = b.endNormCenter
        if (endA != null && endB != null) {
            val endDist = hypot(
                (endA[0] - endB[0]).toDouble(),
                (endA[1] - endB[1]).toDouble()
            )
            if (endDist > SELECTOR_END_MATCH_RADIUS) return false
        }
        return true
    }

    private fun playbookEvictionScore(entry: PlaybookIndexEntry): Long {
        val recency = maxOf(entry.lastUsedAt, entry.updatedAt)
        val hitBonus = (entry.hitCount.toLong() - entry.failCount.toLong() * 2L) * EVICTION_HIT_WEIGHT_MS
        val revisionPenalty = if (entry.needsRevision) -EVICTION_HIT_WEIGHT_MS * 3L else 0L
        return recency + hitBonus + revisionPenalty
    }

    private fun hasExistingLocalMemory(appDir: File): Boolean {
        if (!appDir.exists() || !appDir.isDirectory) return false
        if (ROOT_WHITELIST_FILES.any { File(appDir, it).isFile }) return true
        val playbooksDir = File(appDir, DIR_PLAYBOOKS)
        if (playbooksDir.isDirectory) {
            val hasPlaybook = playbooksDir.listFiles()?.any { it.isFile && it.name.endsWith(".md") } == true
            if (hasPlaybook) return true
        }
        return false
    }

    private fun readMetaIfPresent(appDir: File, packageName: String): AppMemoryMeta? {
        val file = File(appDir, FILE_META)
        if (!file.isFile) return null
        return runCatching {
            json.decodeFromString(AppMemoryMeta.serializer(), file.readText(Charsets.UTF_8))
                .copy(packageName = packageName)
        }.getOrNull()
    }

    private fun readIndexIfPresent(appDir: File): AppMemoryIndex? {
        val file = File(appDir, FILE_INDEX)
        if (!file.isFile) return null
        return runCatching {
            json.decodeFromString(AppMemoryIndex.serializer(), file.readText(Charsets.UTF_8))
        }.getOrNull()
    }

    private fun readOverviewIfPresent(appDir: File): String {
        val file = File(appDir, FILE_OVERVIEW)
        if (!file.isFile) return ""
        return file.readText(Charsets.UTF_8).trim().take(AppMemoryStore.MAX_OVERVIEW_CHARS)
    }

    private fun readTipsIfPresent(appDir: File): List<String> {
        val file = File(appDir, FILE_TIPS)
        if (!file.isFile) return emptyList()
        return parseTipsLines(file.readText(Charsets.UTF_8)).take(AppMemoryStore.MAX_TIPS_COUNT)
    }

    private fun readUtgIfPresent(appDir: File, packageName: String): UtgGraph? {
        val file = File(appDir, FILE_UTG)
        if (!file.isFile) return null
        return runCatching {
            json.decodeFromString(UtgGraph.serializer(), file.readText(Charsets.UTF_8))
                .copy(packageName = packageName)
        }.getOrNull()
    }

    private fun readShortcutsIfPresent(appDir: File, packageName: String): ShortcutLibrary? {
        val file = File(appDir, FILE_SHORTCUTS)
        if (!file.isFile) return null
        return runCatching {
            json.decodeFromString(ShortcutLibrary.serializer(), file.readText(Charsets.UTF_8))
                .copy(packageName = packageName)
        }.getOrNull()
    }

    private fun parseTipsLines(raw: String): List<String> =
        raw.split('\n')
            .map { line ->
                val trimmed = line.trimEnd('\r').trim()
                when {
                    trimmed.startsWith("- ") -> trimmed.substring(2).trim()
                    trimmed.startsWith("* ") -> trimmed.substring(2).trim()
                    else -> trimmed
                }
            }
            .filter { it.isNotEmpty() }

    private fun formatTipsMarkdown(tips: List<String>): String {
        if (tips.isEmpty()) return ""
        return tips.joinToString("\n") { "- $it" }
    }

    private fun createStagingDir(): File {
        if (!appMemoryRootDir.exists() && !appMemoryRootDir.mkdirs()) {
            throw PlaybookArchiveException("无法创建导入校验临时目录。")
        }
        val stagingDir = File(appMemoryRootDir, ".import_staging_${UUID.randomUUID()}")
        if (!stagingDir.mkdirs()) {
            throw PlaybookArchiveException("无法创建导入校验临时目录。")
        }
        return stagingDir
    }

    private fun validatePackageOrThrow(raw: String): String = try {
        AppMemoryStore.validatePackageNameOrThrow(raw)
    } catch (err: IllegalArgumentException) {
        throw PlaybookArchiveException("应用标识不合法，无法处理攻略包。", err)
    }

    private fun resolveAppDirSafely(validPkg: String): File {
        val rootCanonical = appMemoryRootDir.canonicalFile
        val target = File(rootCanonical, validPkg).canonicalFile
        require(target.path.startsWith(rootCanonical.path + File.separator)) {
            "应用记忆目录路径不合法"
        }
        return target
    }

    private fun resolvePlaybookFileSafely(appDir: File, validDocId: String): File {
        val playbooksDir = File(appDir, DIR_PLAYBOOKS).canonicalFile
        val target = File(playbooksDir, "$validDocId.md").canonicalFile
        require(target.path.startsWith(playbooksDir.path + File.separator)) {
            "攻略文档路径不合法"
        }
        return target
    }

    private fun writeTextAtomically(targetFile: File, content: String) {
        val parent = targetFile.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val tmpFile = File(parent, "${targetFile.name}.tmp")
        if (tmpFile.exists()) {
            tmpFile.delete()
        }
        tmpFile.writeText(content, Charsets.UTF_8)
        try {
            Files.move(
                tmpFile.toPath(),
                targetFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE
            )
        } catch (_: UnsupportedOperationException) {
            Files.move(
                tmpFile.toPath(),
                targetFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING
            )
        }
    }

    private fun File.deleteIfExists() {
        if (exists()) delete()
    }

    companion object {
        const val MAX_TOTAL_UNCOMPRESSED_BYTES = 2L * 1024L * 1024L
        private const val MAX_ZIP_ENTRIES = 256
        private const val EVICTION_HIT_WEIGHT_MS = 86_400_000L
        private const val SELECTOR_CENTER_MATCH_RADIUS = 0.05
        private const val SELECTOR_END_MATCH_RADIUS = 0.08

        private const val FILE_META = "meta.json"
        private const val FILE_INDEX = "index.json"
        private const val FILE_TIPS = "tips.md"
        private const val FILE_OVERVIEW = "overview.md"
        private const val FILE_UTG = "utg.json"
        private const val FILE_SHORTCUTS = "shortcuts.json"
        private const val DIR_PLAYBOOKS = "playbooks"
        private const val DIR_SNAPSHOTS = "snapshots"

        private val ROOT_WHITELIST_FILES = setOf(
            FILE_META,
            FILE_INDEX,
            FILE_TIPS,
            FILE_OVERVIEW,
            FILE_UTG,
            FILE_SHORTCUTS
        )

        private val STRUCTURAL_HASH_FIELD_KEYS = setOf(
            "structureId",
            "stateId",
            "dhashHex",
            "gridDhashHex",
            "patchDhash"
        )

        private val LOWER_HEX_REGEX = Regex("^[0-9a-f]+$")
        private val WINDOWS_DRIVE_REGEX = Regex("^[A-Za-z]:")
        private val SAFE_SLUG_DISALLOWED_REGEX = Regex("""[^A-Za-z0-9._\-\u4e00-\u9fa5]""")
        private val MULTI_DASH_REGEX = Regex("-{2,}")
    }
}
