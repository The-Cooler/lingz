package com.gameagent.assistant.core.pipeline

import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class PipelineArchiveException(
    message: String,
    cause: Throwable? = null
) : IllegalStateException(message, cause)

/**
 * Validated `.zip` export and SAF import for [PipelinePackage] bundles:
 * - Export packs `pipeline.json` (with portable relative `templates/<file>.png` paths) + `templates/`
 *   and excludes local `snapshots/`.
 * - Import unpacks strictly inside an isolated `.import_staging_<uuid>/` directory, guards against
 *   Zip-Slip, zip bombs, malformed `pipeline.json`, invalid entry nodes, and missing/empty templates,
 *   and never overwrites existing pipelines unless [allowOverwriteExisting] is true.
 */
class PipelinePackageArchive(
    private val pipelineRepository: PipelineRepository
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    fun exportToZip(pipelineId: String, outputStream: OutputStream) {
        val pkg = try {
            pipelineRepository.validatePipelineId(pipelineId)
            pipelineRepository.load(pipelineId)
        } catch (err: Exception) {
            throw PipelineArchiveException("导出任务包失败：${err.message}", err)
        }

        val resolvedNodes = pkg.resolvePipelineNodes()
        if (resolvedNodes.isEmpty()) {
            throw PipelineArchiveException("导出任务包失败：任务 ${pkg.id} 不包含任何可执行节点。")
        }
        if (resolvedNodes.none { it.id == pkg.entryNodeId }) {
            throw PipelineArchiveException("导出任务包失败：入口节点 '${pkg.entryNodeId}' 不存在。")
        }

        val pipeDir = pipelineRepository.pipelineDir(pipelineId)
        val templatesDir = pipelineRepository.templatesDir(pipelineId)
        val pathMapping = linkedMapOf<String, String>() // original templatePath -> "templates/<name>"
        val filesToPack = linkedMapOf<String, File>() // "templates/<name>" -> source File
        val usedZipNames = hashMapOf<String, File>()

        fun registerTemplatePath(rawPath: String?, nodeDesc: String) {
            val clean = rawPath?.trim().orEmpty()
            if (clean.isEmpty()) return
            pathMapping[clean]?.let { return }

            val sourceFile = resolveSourceTemplateFile(clean, pipeDir, templatesDir)
                ?: throw PipelineArchiveException("导出任务包失败：节点 [$nodeDesc] 引用的模板文件不存在 ($clean)。")
            if (!sourceFile.isFile || sourceFile.length() <= 0L) {
                throw PipelineArchiveException("导出任务包失败：节点 [$nodeDesc] 引用的模板文件为空或无效 (${sourceFile.name})。")
            }

            var candidateName = sanitizeSingleFileName(sourceFile.name)
            val existingForName = usedZipNames[candidateName]
            if (existingForName != null && existingForName.canonicalFile != sourceFile.canonicalFile) {
                var idx = 1
                while (usedZipNames.containsKey("${idx}_$candidateName")) {
                    idx++
                }
                candidateName = "${idx}_$candidateName"
            }
            usedZipNames[candidateName] = sourceFile
            val relZipPath = "templates/$candidateName"
            pathMapping[clean] = relZipPath
            filesToPack[relZipPath] = sourceFile
        }

        for (node in resolvedNodes) {
            if (node.matcherType == MatcherType.TEMPLATE || node.matcherType == MatcherType.FEATURE) {
                if (node.matcherType == MatcherType.FEATURE && node.templatePath.isNullOrBlank()) {
                    throw PipelineArchiveException("导出任务包失败：特征节点 [${node.name}] 缺少模板文件引用。")
                }
                registerTemplatePath(node.templatePath, node.name)
            }
        }
        for (sNode in pkg.nodes) {
            for (cond in sNode.matchConditions) {
                when (cond) {
                    is MatchCondition.TemplateMatch -> registerTemplatePath(cond.templatePath, sNode.name)
                    is MatchCondition.FeatureMatch -> registerTemplatePath(cond.templatePath, sNode.name)
                    else -> Unit
                }
            }
        }

        val exportPkg = rewriteTemplatePaths(pkg, pathMapping)
            .copy(lastUsedAtMs = 0L, pinned = false)
        val jsonBytes = json.encodeToString(exportPkg).toByteArray(Charsets.UTF_8)

        try {
            ZipOutputStream(BufferedOutputStream(outputStream)).use { zos ->
                val manifestEntry = ZipEntry(PIPELINE_JSON_ENTRY)
                zos.putNextEntry(manifestEntry)
                zos.write(jsonBytes)
                zos.closeEntry()

                for ((zipRelPath, file) in filesToPack) {
                    val entry = ZipEntry(zipRelPath)
                    zos.putNextEntry(entry)
                    file.inputStream().buffered().use { input ->
                        input.copyTo(zos)
                    }
                    zos.closeEntry()
                }
            }
        } catch (err: PipelineArchiveException) {
            throw err
        } catch (err: Exception) {
            throw PipelineArchiveException("写入 .zip 任务包失败：${err.message}", err)
        }
    }

    fun importFromZip(
        inputStream: InputStream,
        allowOverwriteExisting: Boolean = false
    ): PipelinePackage {
        val rootDir = pipelineRepository.rootDir()
        if (!rootDir.exists() && !rootDir.mkdirs()) {
            throw PipelineArchiveException("无法创建任务存储根目录: ${rootDir.absolutePath}")
        }
        val stagingDir = File(rootDir, ".import_staging_${UUID.randomUUID()}")
        if (!stagingDir.mkdirs()) {
            throw PipelineArchiveException("无法创建导入校验暂存目录: ${stagingDir.absolutePath}")
        }

        try {
            unpackZipSafely(inputStream, stagingDir)

            val stagedJsonFile = File(stagingDir, PIPELINE_JSON_ENTRY)
            if (!stagedJsonFile.exists() || !stagedJsonFile.isFile || stagedJsonFile.length() <= 0L) {
                throw PipelineArchiveException("无效的任务包：压缩包内缺少合法的 pipeline.json。")
            }

            val parsedPkg = try {
                json.decodeFromString(PipelinePackage.serializer(), stagedJsonFile.readText(Charsets.UTF_8))
            } catch (err: SerializationException) {
                throw PipelineArchiveException("任务包 pipeline.json 解析失败：${err.message}", err)
            } catch (err: IllegalArgumentException) {
                throw PipelineArchiveException("任务包 pipeline.json 参数无效：${err.message}", err)
            }

            try {
                pipelineRepository.validatePipelineId(parsedPkg.id)
            } catch (err: IllegalArgumentException) {
                throw PipelineArchiveException("任务包 ID 非法：${err.message}", err)
            }

            val resolvedNodes = parsedPkg.resolvePipelineNodes()
            if (resolvedNodes.isEmpty()) {
                throw PipelineArchiveException("无效的任务包：节点图不能为空。")
            }
            val nodeIdSet = resolvedNodes.map { it.id }.toSet()
            if (parsedPkg.entryNodeId !in nodeIdSet) {
                throw PipelineArchiveException("无效的任务包：入口节点 '${parsedPkg.entryNodeId}' 不存在于节点列表中。")
            }
            for (node in resolvedNodes) {
                validateSafeSingleSegment(node.id, "节点 ID")
            }

            val stagedTemplatesDir = File(stagingDir, TEMPLATES_DIR_NAME)
            val stagingTemplatesPath = stagedTemplatesDir.canonicalFile.toPath()
            val referencedFiles = linkedMapOf<String, String>() // original templatePath -> template fileName

            fun verifyTemplateReference(rawPath: String?, nodeDesc: String) {
                val clean = rawPath?.trim().orEmpty()
                if (clean.isEmpty()) return
                if (clean in referencedFiles) return

                if (clean.contains("..") || clean.contains('\u0000') || clean.contains('\\')) {
                    throw PipelineArchiveException("无效的任务包：节点 [$nodeDesc] 包含非法的模板路径 ($clean)。")
                }
                val fileName = when {
                    clean.startsWith("$TEMPLATES_DIR_NAME/") -> {
                        val rel = clean.removePrefix("$TEMPLATES_DIR_NAME/")
                        validateSafeSingleSegment(rel, "模板文件名")
                        rel
                    }
                    !clean.contains('/') -> {
                        validateSafeSingleSegment(clean, "模板文件名")
                        clean
                    }
                    else -> {
                        val candidate = File(clean).name
                        validateSafeSingleSegment(candidate, "模板文件名")
                        candidate
                    }
                }
                val stagedTemplateFile = File(stagedTemplatesDir, fileName)
                if (!stagedTemplateFile.canonicalFile.toPath().startsWith(stagingTemplatesPath)) {
                    throw PipelineArchiveException("无效的任务包：模板路径越界 ($clean)。")
                }
                if (!stagedTemplateFile.exists() || !stagedTemplateFile.isFile || stagedTemplateFile.length() <= 0L) {
                    throw PipelineArchiveException("无效的任务包：缺少或损坏的模板文件 templates/$fileName。")
                }
                referencedFiles[clean] = fileName
            }

            for (node in resolvedNodes) {
                if (node.matcherType == MatcherType.TEMPLATE || node.matcherType == MatcherType.FEATURE) {
                    if (node.matcherType == MatcherType.FEATURE && node.templatePath.isNullOrBlank()) {
                        throw PipelineArchiveException("无效的任务包：特征节点 [${node.name}] 缺少模板文件引用。")
                    }
                    verifyTemplateReference(node.templatePath, node.name)
                }
            }
            for (sNode in parsedPkg.nodes) {
                for (cond in sNode.matchConditions) {
                    when (cond) {
                        is MatchCondition.TemplateMatch -> verifyTemplateReference(cond.templatePath, sNode.name)
                        is MatchCondition.FeatureMatch -> verifyTemplateReference(cond.templatePath, sNode.name)
                        else -> Unit
                    }
                }
            }

            val finalId = resolveTargetPipelineId(parsedPkg.id, allowOverwriteExisting)
            val targetDir = pipelineRepository.pipelineDir(finalId)
            val targetTemplatesDir = pipelineRepository.templatesDir(finalId)
            if (!targetDir.exists() && !targetDir.mkdirs()) {
                throw PipelineArchiveException("无法创建目标任务目录: ${targetDir.absolutePath}")
            }
            if (allowOverwriteExisting && targetTemplatesDir.exists()) {
                targetTemplatesDir.deleteRecursively()
            }
            if (!targetTemplatesDir.exists() && !targetTemplatesDir.mkdirs()) {
                throw PipelineArchiveException("无法创建目标模板目录: ${targetTemplatesDir.absolutePath}")
            }

            val targetMapping = linkedMapOf<String, String>()
            for ((origPath, fileName) in referencedFiles) {
                val srcFile = File(stagedTemplatesDir, fileName)
                val dstFile = File(targetTemplatesDir, fileName)
                srcFile.inputStream().buffered().use { input ->
                    FileOutputStream(dstFile).buffered().use { output ->
                        input.copyTo(output)
                    }
                }
                targetMapping[origPath] = dstFile.absolutePath
            }

            val finalPkg = rewriteTemplatePaths(parsedPkg, targetMapping).copy(
                id = finalId,
                lastUsedAtMs = 0L,
                pinned = false
            )
            pipelineRepository.save(finalPkg)
            return finalPkg
        } catch (err: PipelineArchiveException) {
            throw err
        } catch (err: Exception) {
            throw PipelineArchiveException("导入任务包失败：${err.message}", err)
        } finally {
            stagingDir.deleteRecursively()
        }
    }

    private fun unpackZipSafely(inputStream: InputStream, stagingDir: File) {
        val stagingCanonPath = stagingDir.canonicalFile.toPath()
        var entryCount = 0
        var totalBytes = 0L

        ZipInputStream(BufferedInputStream(inputStream)).use { zis ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val entry = zis.nextEntry ?: break
                entryCount++
                if (entryCount > MAX_ZIP_ENTRIES) {
                    throw PipelineArchiveException("无效的任务包：压缩包内文件数超过限制 ($MAX_ZIP_ENTRIES)。")
                }
                val entryName = validateZipEntryName(entry.name)
                val target = File(stagingDir, entryName)
                if (!target.canonicalFile.toPath().startsWith(stagingCanonPath)) {
                    throw PipelineArchiveException("拒绝导入：检测到路径穿越条目 ($entryName)。")
                }

                if (entry.isDirectory) {
                    if (!target.exists() && !target.mkdirs()) {
                        throw PipelineArchiveException("无法创建导入目录: $entryName")
                    }
                    zis.closeEntry()
                    continue
                }

                if (entryName != PIPELINE_JSON_ENTRY && !entryName.startsWith("$TEMPLATES_DIR_NAME/")) {
                    throw PipelineArchiveException("无效的任务包：包含未授权条目 ($entryName)。")
                }
                if (entryName.startsWith("$TEMPLATES_DIR_NAME/")) {
                    val rel = entryName.removePrefix("$TEMPLATES_DIR_NAME/")
                    validateSafeSingleSegment(rel, "模板文件名")
                }

                target.parentFile?.let { parent ->
                    if (!parent.exists() && !parent.mkdirs()) {
                        throw PipelineArchiveException("无法创建模板父目录: ${parent.name}")
                    }
                }

                var entryBytes = 0L
                FileOutputStream(target).buffered().use { out ->
                    while (true) {
                        val read = zis.read(buf)
                        if (read <= 0) break
                        entryBytes += read
                        totalBytes += read
                        if (entryBytes > MAX_ENTRY_UNCOMPRESSED_BYTES) {
                            throw PipelineArchiveException("拒绝导入：单个条目体积超限 ($entryName)。")
                        }
                        if (totalBytes > MAX_TOTAL_UNCOMPRESSED_BYTES) {
                            throw PipelineArchiveException("拒绝导入：解压总大小超限。")
                        }
                        out.write(buf, 0, read)
                    }
                }
                zis.closeEntry()
            }
        }

        if (entryCount == 0) {
            throw PipelineArchiveException("无效的任务包：压缩包为空或格式不受支持。")
        }
    }

    private fun validateZipEntryName(rawName: String): String {
        val name = rawName.trim()
        if (name.isEmpty()) {
            throw PipelineArchiveException("拒绝导入：存在空条目名。")
        }
        if (name.startsWith("/") || name.startsWith("\\") || name.contains('\\') ||
            name.contains("..") || name.contains('\u0000') || WINDOWS_DRIVE_REGEX.containsMatchIn(name)
        ) {
            throw PipelineArchiveException("拒绝导入：非法压缩条目路径 ($rawName)。")
        }
        return name
    }

    private fun validateSafeSingleSegment(segment: String, label: String) {
        if (segment.isBlank() || segment == "." || segment == ".." ||
            segment.contains("..") || segment.contains('/') || segment.contains('\\') || segment.contains('\u0000')
        ) {
            throw PipelineArchiveException("非法的$label: $segment")
        }
    }

    private fun sanitizeSingleFileName(name: String): String {
        val clean = name.trim()
        validateSafeSingleSegment(clean, "模板文件名")
        return clean
    }

    private fun resolveSourceTemplateFile(
        rawPath: String,
        pipeDir: File,
        templatesDir: File
    ): File? {
        val direct = File(rawPath)
        if (direct.isAbsolute && direct.exists()) return direct
        val underPipe = File(pipeDir, rawPath)
        if (underPipe.exists()) return underPipe
        val underTemplates = File(templatesDir, direct.name)
        if (underTemplates.exists()) return underTemplates
        return null
    }

    private fun resolveTargetPipelineId(
        baseId: String,
        allowOverwriteExisting: Boolean
    ): String {
        if (allowOverwriteExisting || !pipelineRepository.exists(baseId)) {
            return baseId
        }
        val ts = System.currentTimeMillis()
        var candidate = "${baseId}_imported_$ts"
        var seq = 1
        while (pipelineRepository.exists(candidate)) {
            candidate = "${baseId}_imported_${ts}_$seq"
            seq++
        }
        return candidate
    }

    private fun rewriteTemplatePaths(
        pkg: PipelinePackage,
        mapping: Map<String, String>
    ): PipelinePackage {
        val updatedPipelineNodes = pkg.pipelineNodes.map { node ->
            val mapped = node.templatePath?.trim()?.let { mapping[it] }
            if (mapped != null) node.copy(templatePath = mapped) else node
        }
        val updatedStateNodes = pkg.nodes.map { sNode ->
            val updatedConds = sNode.matchConditions.map { cond ->
                when (cond) {
                    is MatchCondition.TemplateMatch -> {
                        val mapped = mapping[cond.templatePath.trim()]
                        if (mapped != null) cond.copy(templatePath = mapped) else cond
                    }
                    is MatchCondition.FeatureMatch -> {
                        val mapped = mapping[cond.templatePath.trim()]
                        if (mapped != null) cond.copy(templatePath = mapped) else cond
                    }
                    else -> cond
                }
            }
            sNode.copy(matchConditions = updatedConds)
        }
        return pkg.copy(
            nodes = updatedStateNodes,
            pipelineNodes = updatedPipelineNodes
        )
    }

    companion object {
        private const val PIPELINE_JSON_ENTRY = "pipeline.json"
        private const val TEMPLATES_DIR_NAME = "templates"
        private const val MAX_ZIP_ENTRIES = 256
        private const val MAX_ENTRY_UNCOMPRESSED_BYTES = 32L * 1024L * 1024L
        private const val MAX_TOTAL_UNCOMPRESSED_BYTES = 64L * 1024L * 1024L
        private val WINDOWS_DRIVE_REGEX = Regex("^[A-Za-z]:")
    }
}
