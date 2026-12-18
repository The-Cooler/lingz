package com.gameagent.assistant.core.memory

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 纯单端本地应用记忆持久化仓库（按安卓真实 packageName 物理隔离）。
 *
 * 目录布局：
 * filesDir/app_memory/<packageName>/
 * ├── meta.json
 * ├── index.json
 * ├── tips.md
 * ├── overview.md
 * └── playbooks/<docId>.md
 */
class AppMemoryStore(
    private val rootDir: File,
    private val onPackageCleared: ((String) -> Unit)? = null
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    private val packageLocks = ConcurrentHashMap<String, ReentrantLock>()

    init {
        if (!rootDir.exists()) {
            rootDir.mkdirs()
        }
    }

    private fun lockFor(packageName: String): ReentrantLock =
        packageLocks.computeIfAbsent(packageName) { ReentrantLock() }

    /**
     * 进入目标应用时仅读取该应用的紧凑视图：
     * - 命中敏感应用黑名单或单应用开关关闭时返回 null（0 字节记忆注入）；
     * - 仅读取该应用经本地关键词预筛 Top-20 的 index.json（每条摘要 <= 30 字）+ tips.md + overview.md；
     * - 绝不读取 playbooks/ 正文，绝不跨包读取。
     */
    fun buildTaskMemoryView(
        packageName: String,
        userIntent: String,
        blacklistRules: List<String> = SensitiveAppBlacklist.DEFAULT_RULES,
        activityName: String = "",
        appDisplayName: String = ""
    ): TaskMemoryView? {
        val cleanPkg = packageName.trim()
        if (cleanPkg.isEmpty()) return null
        if (SensitiveAppBlacklist.isSensitive(cleanPkg, activityName, blacklistRules)) {
            return null
        }
        val validPkg = validatePackageNameOrThrow(cleanPkg)
        return lockFor(validPkg).withLock {
            val appDir = resolveAppDirSafely(validPkg)
            val meta = readMetaLocked(appDir, validPkg, appDisplayName)
            if (!meta.memoryEnabled) {
                return@withLock null
            }
            val overview = readOverviewLocked(appDir)
            val tips = readTipsLocked(appDir)
            val fullIndex = readIndexLocked(appDir)
            val topEntries = selectTopEntries(fullIndex.entries, userIntent, MAX_INDEX_INJECT_COUNT)
                .map { entry ->
                    entry.copy(summary = entry.summary.take(MAX_INDEX_SUMMARY_CHARS))
                }
            TaskMemoryView(
                packageName = validPkg,
                appDisplayName = meta.appDisplayName.ifBlank { appDisplayName.ifBlank { validPkg } },
                overview = overview,
                tips = tips,
                topEntries = topEntries
            )
        }
    }

    /**
     * 第 2 步按需披露：仅根据模型请求的 docIds（最多 2 篇）读取对应的 playbooks/<docId>.md 正文。
     */
    fun readPlaybooks(
        packageName: String,
        docIds: List<String>,
        maxDocs: Int = MAX_READ_PLAYBOOKS_PER_CALL,
        blacklistRules: List<String> = SensitiveAppBlacklist.DEFAULT_RULES,
        activityName: String = ""
    ): Map<String, String> {
        val cleanPkg = packageName.trim()
        if (cleanPkg.isEmpty()) return emptyMap()
        if (SensitiveAppBlacklist.isSensitive(cleanPkg, activityName, blacklistRules)) {
            return emptyMap()
        }
        val validPkg = validatePackageNameOrThrow(cleanPkg)
        val boundedMax = maxDocs.coerceIn(1, MAX_READ_PLAYBOOKS_PER_CALL)
        val targetDocIds = docIds.map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(boundedMax)
            .map { validateDocIdOrThrow(it) }
        if (targetDocIds.isEmpty()) return emptyMap()

        return lockFor(validPkg).withLock {
            val appDir = resolveAppDirSafely(validPkg)
            val meta = readMetaLocked(appDir, validPkg)
            if (!meta.memoryEnabled) return@withLock emptyMap()
            val result = linkedMapOf<String, String>()
            for (docId in targetDocIds) {
                val file = resolvePlaybookFileSafely(appDir, docId)
                if (file.isFile) {
                    val content = file.readText(Charsets.UTF_8).trim().take(MAX_PLAYBOOK_CHARS)
                    if (content.isNotEmpty()) {
                        result[docId] = content
                    }
                }
            }
            result
        }
    }

    fun readFullIndexEntries(
        packageName: String,
        blacklistRules: List<String> = SensitiveAppBlacklist.DEFAULT_RULES,
        activityName: String = ""
    ): List<PlaybookIndexEntry> {
        val cleanPkg = packageName.trim()
        if (cleanPkg.isEmpty()) return emptyList()
        if (SensitiveAppBlacklist.isSensitive(cleanPkg, activityName, blacklistRules)) {
            return emptyList()
        }
        val validPkg = validatePackageNameOrThrow(cleanPkg)
        return lockFor(validPkg).withLock {
            val appDir = resolveAppDirSafely(validPkg)
            readIndexLocked(appDir).entries
        }
    }

    fun readTips(packageName: String): List<String> {
        val cleanPkg = packageName.trim()
        if (cleanPkg.isEmpty()) return emptyList()
        val validPkg = validatePackageNameOrThrow(cleanPkg)
        return lockFor(validPkg).withLock {
            val appDir = resolveAppDirSafely(validPkg)
            readTipsLocked(appDir)
        }
    }

    fun readOverview(packageName: String): String {
        val cleanPkg = packageName.trim()
        if (cleanPkg.isEmpty()) return ""
        val validPkg = validatePackageNameOrThrow(cleanPkg)
        return lockFor(validPkg).withLock {
            val appDir = resolveAppDirSafely(validPkg)
            readOverviewLocked(appDir)
        }
    }

    fun isMemoryEnabled(packageName: String): Boolean {
        val cleanPkg = packageName.trim()
        if (cleanPkg.isEmpty()) return false
        val validPkg = validatePackageNameOrThrow(cleanPkg)
        return lockFor(validPkg).withLock {
            val appDir = resolveAppDirSafely(validPkg)
            readMetaLocked(appDir, validPkg).memoryEnabled
        }
    }

    /**
     * 原子增量回写：
     * 加锁后重新从磁盘读取全量库，仅针对目标 docId/tips/overview 执行 Upsert 合并、隐私脱敏、
     * 配额校验与 LRU+低命中淘汰，所有文件先写 .tmp 再原子替换。
     */
    fun upsert(
        packageName: String,
        request: AppMemoryUpsertRequest,
        blacklistRules: List<String> = SensitiveAppBlacklist.DEFAULT_RULES,
        activityName: String = ""
    ): AppMemoryUpsertResult {
        val cleanPkg = packageName.trim()
        if (cleanPkg.isEmpty()) {
            return AppMemoryUpsertResult(skipped = true, skipReason = "包名为空，跳过记忆写入")
        }
        if (SensitiveAppBlacklist.isSensitive(cleanPkg, activityName, blacklistRules)) {
            return AppMemoryUpsertResult(skipped = true, skipReason = "命中敏感应用黑名单，跳过记忆写入")
        }
        val validPkg = validatePackageNameOrThrow(cleanPkg)

        return lockFor(validPkg).withLock {
            val appDir = resolveAppDirSafely(validPkg)
            // 先于任何磁盘写操作完成全部 docId 与目标路径合法性预校验，杜绝中途抛错导致半写入
            val validatedDeleteDocIds = request.deletePlaybookDocIds.map { rawId ->
                val validId = validateDocIdOrThrow(rawId.trim())
                resolvePlaybookFileSafely(appDir, validId)
                validId
            }
            val validatedUpserts = request.playbookUpserts.map { item ->
                val validId = validateDocIdOrThrow(item.docId.trim())
                resolvePlaybookFileSafely(appDir, validId)
                validId to item
            }

            val currentMeta = readMetaLocked(appDir, validPkg, request.appDisplayName.orEmpty())
            if (!currentMeta.memoryEnabled) {
                return@withLock AppMemoryUpsertResult(skipped = true, skipReason = "单应用记忆开关已关闭")
            }

            if (!appDir.exists()) {
                appDir.mkdirs()
            }

            val warnings = mutableListOf<PrivacySanitizer.PrivacyFinding>()
            val rejectedItems = mutableListOf<String>()
            val updatedDocIds = mutableListOf<String>()
            val evictedDocIds = mutableListOf<String>()

            // 1. 更新 meta.json
            val updatedMeta = currentMeta.copy(
                appDisplayName = request.appDisplayName?.trim()?.takeIf { it.isNotEmpty() }
                    ?: currentMeta.appDisplayName,
                renderMode = request.renderMode?.trim()?.takeIf { it.isNotEmpty() }
                    ?: currentMeta.renderMode,
                lastActiveAt = maxOf(currentMeta.lastActiveAt, request.timestampMs)
            )
            writeMetaLocked(appDir, updatedMeta)

            // 2. 更新 overview.md（<= 400 字）
            val rawOverview = request.overviewUpdate?.trim()
            if (rawOverview != null) {
                val sanitized = PrivacySanitizer.sanitizeForMemory(rawOverview, "overview.md")
                warnings += sanitized.findings
                if (sanitized.rejected) {
                    rejectedItems += "overview.md: ${sanitized.rejectReason}"
                } else {
                    val boundedOverview = sanitized.sanitizedText.take(MAX_OVERVIEW_CHARS).trim()
                    writeOverviewLocked(appDir, boundedOverview)
                }
            }

            // 3. 更新 tips.md（<= 15 条 且 总长 <= 800 字）
            if (request.replaceTips != null || request.addOrUpdateTips.isNotEmpty()) {
                val existingTips = readTipsLocked(appDir)
                val mergedRawTips = if (request.replaceTips != null) {
                    request.replaceTips
                } else {
                    // 新条目置于前端，同文案去重后优先保留最新条，超出限额时从末尾裁剪最旧条
                    request.addOrUpdateTips + existingTips
                }
                val cleanTips = sanitizeAndBoundTips(mergedRawTips, warnings, rejectedItems)
                writeTipsLocked(appDir, cleanTips)
            }

            // 4. 增量 Upsert playbooks/*.md 与 index.json（<= 50 篇，单篇 <= 500 字）
            if (validatedUpserts.isNotEmpty() || validatedDeleteDocIds.isNotEmpty()) {
                val currentIndex = readIndexLocked(appDir)
                val entriesById = linkedMapOf<String, PlaybookIndexEntry>()
                currentIndex.entries.forEach { entry ->
                    entriesById[entry.docId] = entry
                }

                for (delId in validatedDeleteDocIds) {
                    entriesById.remove(delId)
                    val targetFile = resolvePlaybookFileSafely(appDir, delId)
                    if (targetFile.exists()) {
                        targetFile.delete()
                    }
                }

                val protectedIds = mutableSetOf<String>()
                for ((docId, item) in validatedUpserts) {
                    val sanitizedTitle = PrivacySanitizer.sanitizeForMemory(item.title.trim(), "index.json")
                    val sanitizedSummary = PrivacySanitizer.sanitizeForMemory(item.summary.trim(), "index.json")
                    val sanitizedContent = PrivacySanitizer.sanitizeForMemory(item.content.trim(), "playbooks/$docId.md")
                    warnings += sanitizedTitle.findings + sanitizedSummary.findings + sanitizedContent.findings

                    if (sanitizedTitle.rejected || sanitizedSummary.rejected || sanitizedContent.rejected) {
                        val reason = sanitizedContent.rejectReason
                            ?: sanitizedTitle.rejectReason
                            ?: sanitizedSummary.rejectReason
                            ?: "命中敏感凭据"
                        rejectedItems += "playbook:$docId ($reason)"
                        continue
                    }

                    val cleanTitle = sanitizedTitle.sanitizedText.replace('\n', ' ').trim()
                    val cleanSummary = sanitizedSummary.sanitizedText.replace('\n', ' ').trim()
                        .take(MAX_INDEX_SUMMARY_CHARS)
                    val cleanContent = sanitizedContent.sanitizedText.trim().take(MAX_PLAYBOOK_CHARS)
                    if (cleanTitle.isEmpty() || cleanContent.isEmpty()) {
                        rejectedItems += "playbook:$docId (标题或正文为空)"
                        continue
                    }

                    val existing = entriesById[docId]
                    val nextEntry = PlaybookIndexEntry(
                        docId = docId,
                        title = cleanTitle,
                        summary = cleanSummary.ifEmpty { cleanTitle.take(MAX_INDEX_SUMMARY_CHARS) },
                        keywords = item.keywords.map { it.trim() }.filter { it.isNotEmpty() }.distinct(),
                        updatedAt = request.timestampMs,
                        lastUsedAt = request.timestampMs,
                        hitCount = (existing?.hitCount ?: 0) + if (existing?.needsRevision == true) 1 else 0,
                        failCount = 0,
                        needsRevision = false
                    )
                    entriesById[docId] = nextEntry
                    protectedIds += docId
                    updatedDocIds += docId
                    writePlaybookLocked(appDir, docId, cleanContent)
                }

                // 执行硬配额淘汰（<= 50 篇，按 LRU + 低命中率淘汰）
                while (entriesById.size > MAX_PLAYBOOKS_PER_APP) {
                    val evictCandidate = entriesById.values
                        .filter { it.docId !in protectedIds }
                        .minByOrNull { evictionPriorityScore(it) }
                        ?: entriesById.values.minByOrNull { evictionPriorityScore(it) }
                        ?: break
                    entriesById.remove(evictCandidate.docId)
                    evictedDocIds += evictCandidate.docId
                    val evictedFile = resolvePlaybookFileSafely(appDir, evictCandidate.docId)
                    if (evictedFile.exists()) {
                        evictedFile.delete()
                    }
                }

                writeIndexLocked(appDir, currentIndex.copy(entries = entriesById.values.toList()))
            }

            AppMemoryUpsertResult(
                skipped = false,
                updatedDocIds = updatedDocIds,
                evictedDocIds = evictedDocIds,
                rejectedItems = rejectedItems,
                privacyWarnings = warnings
            )
        }
    }

    /**
     * 记录按文档执行后的成功/失败反馈：
     * - 成功：递增命中计数，清零连续失败计数与待修订标记；
     * - 失败或人工纠偏：递增连续失败计数，达到 >= 3 次时标记为 needsRevision = true，待下次成功原地修订。
     */
    fun recordPlaybookOutcome(
        packageName: String,
        docIds: List<String>,
        success: Boolean,
        timestampMs: Long = System.currentTimeMillis(),
        blacklistRules: List<String> = SensitiveAppBlacklist.DEFAULT_RULES,
        activityName: String = ""
    ) {
        val cleanPkg = packageName.trim()
        if (cleanPkg.isEmpty() || docIds.isEmpty()) return
        if (SensitiveAppBlacklist.isSensitive(cleanPkg, activityName, blacklistRules)) return
        val validPkg = validatePackageNameOrThrow(cleanPkg)
        val validIds = docIds.mapNotNull { raw ->
            val t = raw.trim()
            if (t.isEmpty()) null else validateDocIdOrThrow(t)
        }.toSet()
        if (validIds.isEmpty()) return

        lockFor(validPkg).withLock {
            val appDir = resolveAppDirSafely(validPkg)
            val meta = readMetaLocked(appDir, validPkg)
            if (!meta.memoryEnabled) return@withLock
            val index = readIndexLocked(appDir)
            if (index.entries.isEmpty()) return@withLock
            var changed = false
            val updatedEntries = index.entries.map { entry ->
                if (entry.docId !in validIds) {
                    entry
                } else {
                    changed = true
                    if (success) {
                        entry.copy(
                            hitCount = entry.hitCount + 1,
                            failCount = 0,
                            needsRevision = false,
                            lastUsedAt = timestampMs
                        )
                    } else {
                        val nextFail = entry.failCount + 1
                        entry.copy(
                            failCount = nextFail,
                            needsRevision = nextFail >= CONSECUTIVE_FAIL_REVISION_THRESHOLD,
                            lastUsedAt = timestampMs
                        )
                    }
                }
            }
            if (changed) {
                writeIndexLocked(appDir, index.copy(entries = updatedEntries))
            }
        }
    }

    fun listAppMemorySummaries(): List<AppMemoryUiSummary> {
        if (!rootDir.exists()) return emptyList()
        val dirs = rootDir.listFiles { file -> file.isDirectory }?.toList().orEmpty()
        return dirs.mapNotNull { dir ->
            val pkg = dir.name
            val safePkg = runCatching { validatePackageNameOrThrow(pkg) }.getOrNull() ?: return@mapNotNull null
            lockFor(safePkg).withLock {
                val appDir = resolveAppDirSafely(safePkg)
                if (!appDir.exists()) return@withLock null
                val meta = readMetaLocked(appDir, safePkg)
                val overview = readOverviewLocked(appDir)
                val tips = readTipsLocked(appDir)
                val index = readIndexLocked(appDir)
                val playbooks = index.entries.map { entry ->
                    val file = resolvePlaybookFileSafely(appDir, entry.docId)
                    val content = if (file.isFile) {
                        file.readText(Charsets.UTF_8).trim().take(MAX_PLAYBOOK_CHARS)
                    } else {
                        ""
                    }
                    PlaybookUiItem(
                        docId = entry.docId,
                        title = entry.title,
                        summary = entry.summary,
                        content = content,
                        needsRevision = entry.needsRevision
                    )
                }
                AppMemoryUiSummary(
                    packageName = safePkg,
                    displayName = meta.appDisplayName.ifBlank { safePkg },
                    memoryEnabled = meta.memoryEnabled,
                    overview = overview,
                    tips = tips,
                    playbooks = playbooks,
                    lastActiveAt = meta.lastActiveAt
                )
            }
        }.sortedByDescending { it.lastActiveAt }
    }

    fun setMemoryEnabled(packageName: String, enabled: Boolean, displayName: String? = null) {
        val validPkg = validatePackageNameOrThrow(packageName.trim())
        lockFor(validPkg).withLock {
            val appDir = resolveAppDirSafely(validPkg)
            if (!appDir.exists()) appDir.mkdirs()
            val meta = readMetaLocked(appDir, validPkg, displayName.orEmpty())
            writeMetaLocked(
                appDir,
                meta.copy(
                    memoryEnabled = enabled,
                    appDisplayName = displayName?.trim()?.takeIf { it.isNotEmpty() } ?: meta.appDisplayName
                )
            )
        }
    }

    fun updateOverview(packageName: String, newOverview: String): PrivacySanitizer.MemorySanitizeResult {
        val validPkg = validatePackageNameOrThrow(packageName.trim())
        val sanitized = PrivacySanitizer.sanitizeForMemory(newOverview.trim(), "overview.md")
        if (sanitized.rejected) return sanitized
        lockFor(validPkg).withLock {
            val appDir = resolveAppDirSafely(validPkg)
            if (!appDir.exists()) appDir.mkdirs()
            writeOverviewLocked(appDir, sanitized.sanitizedText.take(MAX_OVERVIEW_CHARS).trim())
        }
        return sanitized
    }

    fun updateTip(packageName: String, index: Int, newTip: String): PrivacySanitizer.MemorySanitizeResult {
        val validPkg = validatePackageNameOrThrow(packageName.trim())
        val sanitized = PrivacySanitizer.sanitizeForMemory(newTip.trim(), "tips.md")
        if (sanitized.rejected) return sanitized
        val cleanedLine = sanitized.sanitizedText.replace('\n', ' ').trim()
        require(cleanedLine.isNotEmpty()) { "避坑提示内容不能为空" }
        lockFor(validPkg).withLock {
            val appDir = resolveAppDirSafely(validPkg)
            val current = readTipsLocked(appDir).toMutableList()
            require(index in current.indices) { "避坑提示索引越界: $index" }
            current[index] = cleanedLine
            val warnings = mutableListOf<PrivacySanitizer.PrivacyFinding>()
            val rejected = mutableListOf<String>()
            val bounded = sanitizeAndBoundTips(current, warnings, rejected)
            writeTipsLocked(appDir, bounded)
        }
        return sanitized
    }

    fun addTip(packageName: String, newTip: String): PrivacySanitizer.MemorySanitizeResult {
        val validPkg = validatePackageNameOrThrow(packageName.trim())
        val sanitized = PrivacySanitizer.sanitizeForMemory(newTip.trim(), "tips.md")
        if (sanitized.rejected) return sanitized
        val cleanedLine = sanitized.sanitizedText.replace('\n', ' ').trim()
        require(cleanedLine.isNotEmpty()) { "避坑提示内容不能为空" }
        lockFor(validPkg).withLock {
            val appDir = resolveAppDirSafely(validPkg)
            if (!appDir.exists()) appDir.mkdirs()
            val current = readTipsLocked(appDir)
            val warnings = mutableListOf<PrivacySanitizer.PrivacyFinding>()
            val rejected = mutableListOf<String>()
            val bounded = sanitizeAndBoundTips(listOf(cleanedLine) + current, warnings, rejected)
            writeTipsLocked(appDir, bounded)
        }
        return sanitized
    }

    fun deleteTip(packageName: String, index: Int) {
        val validPkg = validatePackageNameOrThrow(packageName.trim())
        lockFor(validPkg).withLock {
            val appDir = resolveAppDirSafely(validPkg)
            val current = readTipsLocked(appDir).toMutableList()
            if (index in current.indices) {
                current.removeAt(index)
                writeTipsLocked(appDir, current)
            }
        }
    }

    fun updatePlaybook(
        packageName: String,
        docId: String,
        title: String,
        summary: String,
        content: String
    ): PrivacySanitizer.MemorySanitizeResult {
        val validPkg = validatePackageNameOrThrow(packageName.trim())
        val validDocId = validateDocIdOrThrow(docId.trim())
        val combined = "$title\n$summary\n$content"
        val check = PrivacySanitizer.sanitizeForMemory(combined, "playbooks/$validDocId.md")
        if (check.rejected) return check

        val cleanTitle = PrivacySanitizer.sanitizeForMemory(title.trim(), "index.json")
            .sanitizedText.replace('\n', ' ').trim()
        val cleanSummary = PrivacySanitizer.sanitizeForMemory(summary.trim(), "index.json")
            .sanitizedText.replace('\n', ' ').trim().take(MAX_INDEX_SUMMARY_CHARS)
        val cleanContent = PrivacySanitizer.sanitizeForMemory(content.trim(), "playbooks/$validDocId.md")
            .sanitizedText.trim().take(MAX_PLAYBOOK_CHARS)

        require(cleanTitle.isNotEmpty() && cleanContent.isNotEmpty()) { "攻略标题和正文均不能为空" }

        lockFor(validPkg).withLock {
            val appDir = resolveAppDirSafely(validPkg)
            if (!appDir.exists()) appDir.mkdirs()
            val now = System.currentTimeMillis()
            val index = readIndexLocked(appDir)
            val mutableEntries = index.entries.toMutableList()
            val existingIdx = mutableEntries.indexOfFirst { it.docId == validDocId }
            val resolvedSummary = cleanSummary.ifEmpty { cleanTitle.take(MAX_INDEX_SUMMARY_CHARS) }
            if (existingIdx >= 0) {
                val old = mutableEntries[existingIdx]
                mutableEntries[existingIdx] = old.copy(
                    title = cleanTitle,
                    summary = resolvedSummary,
                    updatedAt = now,
                    failCount = 0,
                    needsRevision = false
                )
            } else {
                mutableEntries += PlaybookIndexEntry(
                    docId = validDocId,
                    title = cleanTitle,
                    summary = resolvedSummary,
                    updatedAt = now,
                    lastUsedAt = now
                )
            }
            writePlaybookLocked(appDir, validDocId, cleanContent)
            writeIndexLocked(appDir, index.copy(entries = mutableEntries))
        }
        return check
    }

    fun deletePlaybook(packageName: String, docId: String) {
        val validPkg = validatePackageNameOrThrow(packageName.trim())
        val validDocId = validateDocIdOrThrow(docId.trim())
        lockFor(validPkg).withLock {
            val appDir = resolveAppDirSafely(validPkg)
            val index = readIndexLocked(appDir)
            val filtered = index.entries.filterNot { it.docId == validDocId }
            writeIndexLocked(appDir, index.copy(entries = filtered))
            val file = resolvePlaybookFileSafely(appDir, validDocId)
            if (file.exists()) {
                file.delete()
            }
        }
    }

    fun clearAppMemory(packageName: String) {
        val validPkg = validatePackageNameOrThrow(packageName.trim())
        lockFor(validPkg).withLock {
            val appDir = resolveAppDirSafely(validPkg)
            if (appDir.exists()) {
                val utgFile = File(appDir, "utg.json")
                if (utgFile.exists()) utgFile.delete()
                val utgTmpFile = File(appDir, "utg.json.tmp")
                if (utgTmpFile.exists()) utgTmpFile.delete()
                val shortcutsFile = File(appDir, "shortcuts.json")
                if (shortcutsFile.exists()) shortcutsFile.delete()
                val shortcutsTmpFile = File(appDir, "shortcuts.json.tmp")
                if (shortcutsTmpFile.exists()) shortcutsTmpFile.delete()
                appDir.deleteRecursively()
            }
        }
        onPackageCleared?.invoke(validPkg)
    }

    /**
     * 外部攻略包导入覆盖/合并后同步刷新目标包锁内状态与索引读取。
     */
    fun refreshPackage(packageName: String) {
        val cleanPkg = packageName.trim()
        if (cleanPkg.isEmpty()) return
        val validPkg = validatePackageNameOrThrow(cleanPkg)
        lockFor(validPkg).withLock {
            val appDir = resolveAppDirSafely(validPkg)
            if (appDir.exists()) {
                readMetaLocked(appDir, validPkg)
                readIndexLocked(appDir)
            }
        }
    }

    private fun readMetaLocked(appDir: File, packageName: String, fallbackDisplayName: String = ""): AppMemoryMeta {
        val file = File(appDir, FILE_META)
        if (!file.isFile) {
            return AppMemoryMeta(
                packageName = packageName,
                appDisplayName = fallbackDisplayName.ifBlank { packageName }
            )
        }
        val raw = file.readText(Charsets.UTF_8)
        return json.decodeFromString(AppMemoryMeta.serializer(), raw)
    }

    private fun writeMetaLocked(appDir: File, meta: AppMemoryMeta) {
        writeTextAtomically(File(appDir, FILE_META), json.encodeToString(AppMemoryMeta.serializer(), meta))
    }

    private fun readIndexLocked(appDir: File): AppMemoryIndex {
        val file = File(appDir, FILE_INDEX)
        if (!file.isFile) return AppMemoryIndex()
        val raw = file.readText(Charsets.UTF_8)
        return json.decodeFromString(AppMemoryIndex.serializer(), raw)
    }

    private fun writeIndexLocked(appDir: File, index: AppMemoryIndex) {
        writeTextAtomically(File(appDir, FILE_INDEX), json.encodeToString(AppMemoryIndex.serializer(), index))
    }

    private fun readOverviewLocked(appDir: File): String {
        val file = File(appDir, FILE_OVERVIEW)
        if (!file.isFile) return ""
        return file.readText(Charsets.UTF_8).trim().take(MAX_OVERVIEW_CHARS)
    }

    private fun writeOverviewLocked(appDir: File, overview: String) {
        writeTextAtomically(File(appDir, FILE_OVERVIEW), overview.take(MAX_OVERVIEW_CHARS))
    }

    private fun readTipsLocked(appDir: File): List<String> {
        val file = File(appDir, FILE_TIPS)
        if (!file.isFile) return emptyList()
        return file.readLines(Charsets.UTF_8)
            .map { line ->
                val trimmed = line.trim()
                when {
                    trimmed.startsWith("- ") -> trimmed.substring(2).trim()
                    trimmed.startsWith("* ") -> trimmed.substring(2).trim()
                    else -> trimmed
                }
            }
            .filter { it.isNotEmpty() }
            .take(MAX_TIPS_COUNT)
    }

    private fun writeTipsLocked(appDir: File, tips: List<String>) {
        val formatted = formatTipsMarkdown(tips)
        writeTextAtomically(File(appDir, FILE_TIPS), formatted)
    }

    private fun writePlaybookLocked(appDir: File, docId: String, content: String) {
        val file = resolvePlaybookFileSafely(appDir, docId)
        file.parentFile?.mkdirs()
        writeTextAtomically(file, content.take(MAX_PLAYBOOK_CHARS))
    }

    private fun sanitizeAndBoundTips(
        rawTips: List<String>,
        warningsOut: MutableList<PrivacySanitizer.PrivacyFinding>,
        rejectedOut: MutableList<String>
    ): List<String> {
        val deduped = LinkedHashSet<String>()
        for (raw in rawTips) {
            val singleLine = raw.replace('\n', ' ').trim()
            if (singleLine.isEmpty()) continue
            val sanitized = PrivacySanitizer.sanitizeForMemory(singleLine, FILE_TIPS)
            warningsOut += sanitized.findings
            if (sanitized.rejected) {
                rejectedOut += "tip (${sanitized.rejectReason})"
                continue
            }
            val clean = sanitized.sanitizedText.replace('\n', ' ').trim()
            if (clean.isNotEmpty()) {
                deduped += clean
            }
        }
        val selected = mutableListOf<String>()
        for (tip in deduped) {
            if (selected.size >= MAX_TIPS_COUNT) break
            val candidateList = selected + tip
            if (formatTipsMarkdown(candidateList).length <= MAX_TIPS_TOTAL_CHARS) {
                selected += tip
            } else if (selected.isEmpty()) {
                // 单条过长时裁剪至预算内
                val maxSingle = (MAX_TIPS_TOTAL_CHARS - 2).coerceAtLeast(1)
                selected += tip.take(maxSingle)
                break
            }
        }
        return selected
    }

    private fun formatTipsMarkdown(tips: List<String>): String {
        if (tips.isEmpty()) return ""
        return tips.joinToString("\n") { "- $it" }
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

    private fun resolveAppDirSafely(validPkg: String): File {
        val rootCanonical = rootDir.canonicalFile
        val target = File(rootCanonical, validPkg).canonicalFile
        require(target.path.startsWith(rootCanonical.path + File.separator)) {
            "非法应用记忆目录路径: $validPkg"
        }
        return target
    }

    private fun resolvePlaybookFileSafely(appDir: File, validDocId: String): File {
        val playbooksDir = File(appDir, DIR_PLAYBOOKS).canonicalFile
        val target = File(playbooksDir, "$validDocId.md").canonicalFile
        require(target.path.startsWith(playbooksDir.path + File.separator)) {
            "非法攻略文档路径: $validDocId"
        }
        return target
    }

    private fun evictionPriorityScore(entry: PlaybookIndexEntry): Long {
        val recency = maxOf(entry.lastUsedAt, entry.updatedAt)
        val hitBonus = (entry.hitCount.toLong() - entry.failCount.toLong() * 2L) * EVICTION_HIT_WEIGHT_MS
        val revisionPenalty = if (entry.needsRevision) -EVICTION_HIT_WEIGHT_MS * 3L else 0L
        return recency + hitBonus + revisionPenalty
    }

    internal fun selectTopEntries(
        entries: List<PlaybookIndexEntry>,
        userIntent: String,
        limit: Int
    ): List<PlaybookIndexEntry> {
        if (entries.isEmpty() || limit <= 0) return emptyList()
        val intentTokens = expandIntentTokens(userIntent)
        val scored = entries.map { entry ->
            val corpus = buildString {
                append(entry.docId).append(' ')
                append(entry.title).append(' ')
                append(entry.summary).append(' ')
                append(entry.keywords.joinToString(" "))
            }.lowercase()

            var keywordScore = 0
            for (token in intentTokens) {
                if (corpus.contains(token)) {
                    keywordScore += if (token.length >= 2) 10 else 3
                }
            }
            val usageBonus = entry.hitCount.coerceAtMost(20) * 2 -
                entry.failCount.coerceAtMost(10) * 3 -
                (if (entry.needsRevision) 6 else 0)
            val totalScore = keywordScore * 100 + usageBonus
            Triple(entry, totalScore, maxOf(entry.lastUsedAt, entry.updatedAt))
        }
        return scored.sortedWith(
            compareByDescending<Triple<PlaybookIndexEntry, Int, Long>> { it.second }
                .thenByDescending { it.third }
        ).take(limit).map { it.first }
    }

    private fun expandIntentTokens(intent: String): Set<String> {
        val normalized = intent.trim().lowercase()
        if (normalized.isEmpty()) return emptySet()
        val tokens = LinkedHashSet<String>()

        // 英文/数字词元
        Regex("[a-z0-9_]{2,}").findAll(normalized).forEach { tokens += it.value }

        // 中文连续片段 + 二元切词
        Regex("[\\u4e00-\\u9fa5]+").findAll(normalized).forEach { m ->
            val seg = m.value
            if (seg.length >= 2) {
                tokens += seg
                for (i in 0 until seg.length - 1) {
                    tokens += seg.substring(i, i + 2)
                }
            } else {
                tokens += seg
            }
        }

        // 同义词扩展
        for (group in SYNONYM_GROUPS) {
            if (group.any { normalized.contains(it) }) {
                tokens += group
            }
        }
        return tokens
    }

    companion object {
        const val MAX_PLAYBOOKS_PER_APP = 50
        const val MAX_PLAYBOOK_CHARS = 500
        const val MAX_INDEX_INJECT_COUNT = 20
        const val MAX_INDEX_SUMMARY_CHARS = 30
        const val MAX_TIPS_COUNT = 15
        const val MAX_TIPS_TOTAL_CHARS = 800
        const val MAX_OVERVIEW_CHARS = 400
        const val MAX_READ_PLAYBOOKS_PER_CALL = 2
        const val CONSECUTIVE_FAIL_REVISION_THRESHOLD = 3

        private const val FILE_META = "meta.json"
        private const val FILE_INDEX = "index.json"
        private const val FILE_TIPS = "tips.md"
        private const val FILE_OVERVIEW = "overview.md"
        private const val DIR_PLAYBOOKS = "playbooks"
        private const val EVICTION_HIT_WEIGHT_MS = 86_400_000L

        private val PACKAGE_NAME_REGEX = Regex("^[A-Za-z0-9_.-]{1,128}$")
        private val DOC_ID_REGEX = Regex("^[A-Za-z0-9_-]{1,64}$")

        private val SYNONYM_GROUPS = listOf(
            listOf("邮箱", "邮件", "信箱", "收件箱", "领邮件", "mail", "inbox"),
            listOf("背包", "包裹", "仓库", "道具", "物品", "bag", "inventory"),
            listOf("设置", "设定", "选项", "偏好", "settings", "config"),
            listOf("签到", "打卡", "领奖", "福利", "每日", "checkin", "daily", "reward"),
            listOf("商城", "商店", "购买", "礼包", "兑换", "shop", "store"),
            listOf("副本", "关卡", "挑战", "刷图", "冒险", "stage", "dungeon"),
            listOf("任务", "日常", "周常", "委托", "quest", "mission")
        )

        fun validatePackageNameOrThrow(raw: String): String {
            val trimmed = raw.trim()
            require(
                trimmed.isNotEmpty() &&
                    !trimmed.contains("..") &&
                    !trimmed.contains('/') &&
                    !trimmed.contains('\\') &&
                    !trimmed.startsWith('.') &&
                    !trimmed.endsWith('.') &&
                    PACKAGE_NAME_REGEX.matches(trimmed)
            ) {
                "非法应用包名: '$raw'"
            }
            return trimmed
        }

        fun isValidDocId(raw: String): Boolean = DOC_ID_REGEX.matches(raw.trim())

        fun validateDocIdOrThrow(raw: String): String {
            val trimmed = raw.trim()
            require(DOC_ID_REGEX.matches(trimmed)) {
                "非法攻略文档 ID: '$raw'（仅允许字母、数字、下划线或连字符，长度 1~64）"
            }
            return trimmed
        }
    }
}
