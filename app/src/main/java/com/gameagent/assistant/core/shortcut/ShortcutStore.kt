package com.gameagent.assistant.core.shortcut

import com.gameagent.assistant.core.memory.AppMemoryMeta
import com.gameagent.assistant.core.memory.AppMemoryStore
import com.gameagent.assistant.core.memory.PrivacySanitizer
import com.gameagent.assistant.core.memory.SensitiveAppBlacklist
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Per-package isolated parameterized shortcut repository at
 * `filesDir/app_memory/<packageName>/shortcuts.json`.
 *
 * Enforces:
 * - Physical package isolation & path traversal prevention
 * - [SensitiveAppBlacklist] & per-app `memoryEnabled` switch
 * - [PrivacySanitizer] credential rejection & redaction
 * - Atomic `.tmp` writes
 * - Hard quotas: <= 30 shortcuts/app (evict highest failure rate / LRU), <= 12 steps/shortcut
 */
class ShortcutStore(
    private val rootDir: File,
    private val blacklistProvider: () -> List<String> = { SensitiveAppBlacklist.DEFAULT_RULES }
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

    fun loadLibrary(
        packageName: String,
        activityName: String = ""
    ): ShortcutLibrary {
        val cleanPkg = packageName.trim()
        if (cleanPkg.isEmpty()) return ShortcutLibrary()
        if (SensitiveAppBlacklist.isSensitive(cleanPkg, activityName, blacklistProvider())) {
            return ShortcutLibrary(packageName = cleanPkg)
        }
        val validPkg = AppMemoryStore.validatePackageNameOrThrow(cleanPkg)
        return lockFor(validPkg).withLock {
            val appDir = resolveAppDirSafely(validPkg)
            if (!isMemoryEnabledLocked(appDir)) {
                return@withLock ShortcutLibrary(packageName = validPkg)
            }
            readLibraryLocked(appDir, validPkg)
        }
    }

    fun listShortcuts(
        packageName: String,
        activityName: String = ""
    ): List<ShortcutDefinition> = loadLibrary(packageName, activityName).shortcuts

    fun getShortcut(
        packageName: String,
        shortcutId: String,
        activityName: String = ""
    ): ShortcutDefinition? {
        val cleanId = shortcutId.trim()
        if (cleanId.isEmpty()) return null
        return listShortcuts(packageName, activityName).firstOrNull { it.id == cleanId }
    }

    fun listTaskShortcutSummaries(
        packageName: String,
        userIntent: String,
        activityName: String = "",
        limit: Int = MAX_PROMPT_INJECT_COUNT
    ): List<ShortcutSummary> {
        val shortcuts = listShortcuts(packageName, activityName)
        if (shortcuts.isEmpty() || limit <= 0) return emptyList()
        val normalizedIntent = userIntent.trim().lowercase()
        val intentTokens = tokenizeIntent(normalizedIntent)

        return shortcuts
            .map { sc ->
                val corpus = buildString {
                    append(sc.id).append(' ')
                    append(sc.name).append(' ')
                    append(sc.precondition).append(' ')
                    append(sc.intentKeywords.joinToString(" "))
                }.lowercase()
                var keywordScore = 0
                for (tok in intentTokens) {
                    if (corpus.contains(tok)) {
                        keywordScore += if (tok.length >= 2) 10 else 3
                    }
                }
                val reliabilityScore = ((1.0 - sc.failureRate) * 20.0).toInt() +
                    sc.successCount.coerceAtMost(15) * 2 -
                    sc.failCount.coerceAtMost(10) * 3
                val totalScore = keywordScore * 100 + reliabilityScore
                Triple(sc, totalScore, maxOf(sc.lastUsedAt, sc.updatedAt))
            }
            .sortedWith(
                compareByDescending<Triple<ShortcutDefinition, Int, Long>> { it.second }
                    .thenByDescending { it.third }
            )
            .take(limit)
            .map { (sc, _, _) ->
                ShortcutSummary(
                    id = sc.id,
                    name = sc.name,
                    precondition = sc.precondition,
                    arguments = sc.arguments,
                    intentKeywords = sc.intentKeywords,
                    entryNodeIds = sc.entryNodeIds,
                    stepCount = sc.steps.size
                )
            }
    }

    fun upsertShortcut(
        packageName: String,
        shortcut: ShortcutDefinition,
        timestampMs: Long = System.currentTimeMillis(),
        activityName: String = ""
    ): ShortcutUpsertResult {
        val cleanPkg = packageName.trim()
        if (cleanPkg.isEmpty()) {
            return ShortcutUpsertResult(saved = false, skippedReason = "应用包名为空")
        }
        if (SensitiveAppBlacklist.isSensitive(cleanPkg, activityName, blacklistProvider())) {
            return ShortcutUpsertResult(saved = false, skippedReason = "命中敏感应用黑名单，禁止读写 shortcuts.json")
        }
        val validPkg = AppMemoryStore.validatePackageNameOrThrow(cleanPkg)
        val validId = AppMemoryStore.validateDocIdOrThrow(shortcut.id.trim())

        if (shortcut.steps.isEmpty()) {
            return ShortcutUpsertResult(saved = false, skippedReason = "子技能步骤不能为空")
        }
        if (shortcut.steps.size > MAX_STEPS_PER_SHORTCUT) {
            return ShortcutUpsertResult(
                saved = false,
                skippedReason = "子技能步数 (${shortcut.steps.size}) 超过硬上限 $MAX_STEPS_PER_SHORTCUT 步"
            )
        }

        val sanitizedShortcut = sanitizeShortcut(shortcut.copy(id = validId), timestampMs)
            ?: return ShortcutUpsertResult(
                saved = false,
                skippedReason = "命中高敏凭据（密码/银行卡/验证码/密钥），已拒绝写入 shortcuts.json",
                rejectedByPrivacy = true
            )

        return lockFor(validPkg).withLock {
            val appDir = resolveAppDirSafely(validPkg)
            if (!isMemoryEnabledLocked(appDir)) {
                return@withLock ShortcutUpsertResult(saved = false, skippedReason = "单应用记忆开关已关闭")
            }

            val current = readLibraryLocked(appDir, validPkg)
            val list = current.shortcuts.toMutableList()
            val existingIdx = list.indexOfFirst {
                it.id == validId || hasSameStepChain(it, sanitizedShortcut)
            }

            val mergedShortcut = if (existingIdx >= 0) {
                val old = list[existingIdx]
                val merged = sanitizedShortcut.copy(
                    id = old.id,
                    successCount = old.successCount,
                    failCount = old.failCount,
                    lastUsedAt = maxOf(old.lastUsedAt, timestampMs),
                    updatedAt = timestampMs
                )
                list[existingIdx] = merged
                merged
            } else {
                list += sanitizedShortcut
                sanitizedShortcut
            }

            val evictedIds = enforceShortcutQuota(list, protectedId = mergedShortcut.id)
            writeLibraryLocked(appDir, current.copy(packageName = validPkg, shortcuts = list))
            ShortcutUpsertResult(
                saved = true,
                shortcutId = mergedShortcut.id,
                evictedIds = evictedIds
            )
        }
    }

    fun recordRouteSuccess(
        packageName: String,
        startNodeId: String,
        endNodeId: String,
        intentSample: String = "",
        timestampMs: Long = System.currentTimeMillis(),
        activityName: String = ""
    ): ShortcutRouteStat? {
        val cleanPkg = packageName.trim()
        val cleanStart = startNodeId.trim()
        val cleanEnd = endNodeId.trim()
        if (cleanPkg.isEmpty() || cleanStart.isEmpty() || cleanEnd.isEmpty() || cleanStart == cleanEnd) {
            return null
        }
        if (SensitiveAppBlacklist.isSensitive(cleanPkg, activityName, blacklistProvider())) {
            return null
        }
        val validPkg = AppMemoryStore.validatePackageNameOrThrow(cleanPkg)
        val cleanIntent = sanitizeSingleText(intentSample, maxChars = 60)

        return lockFor(validPkg).withLock {
            val appDir = resolveAppDirSafely(validPkg)
            if (!isMemoryEnabledLocked(appDir)) {
                return@withLock null
            }
            val current = readLibraryLocked(appDir, validPkg)
            val stats = current.routeStats.toMutableList()
            val idx = stats.indexOfFirst { it.startNodeId == cleanStart && it.endNodeId == cleanEnd }
            val updated = if (idx >= 0) {
                val old = stats[idx]
                val samples = (old.intentSamples + listOfNotNull(cleanIntent.takeIf { it.isNotEmpty() }))
                    .distinct()
                    .takeLast(MAX_INTENT_SAMPLES_PER_ROUTE)
                val next = old.copy(
                    occurrenceCount = old.occurrenceCount + 1,
                    intentSamples = samples,
                    lastSeenAt = maxOf(old.lastSeenAt, timestampMs)
                )
                stats[idx] = next
                next
            } else {
                val created = ShortcutRouteStat(
                    startNodeId = cleanStart,
                    endNodeId = cleanEnd,
                    occurrenceCount = 1,
                    intentSamples = listOfNotNull(cleanIntent.takeIf { it.isNotEmpty() }),
                    lastSeenAt = timestampMs
                )
                stats += created
                created
            }
            while (stats.size > MAX_ROUTE_STATS_PER_APP) {
                val victimIdx = stats.indices
                    .filter { stats[it].startNodeId != cleanStart || stats[it].endNodeId != cleanEnd }
                    .minByOrNull { stats[it].lastSeenAt }
                    ?: break
                stats.removeAt(victimIdx)
            }
            writeLibraryLocked(appDir, current.copy(packageName = validPkg, routeStats = stats))
            updated
        }
    }

    fun getRouteStat(
        packageName: String,
        startNodeId: String,
        endNodeId: String,
        activityName: String = ""
    ): ShortcutRouteStat? {
        val cleanStart = startNodeId.trim()
        val cleanEnd = endNodeId.trim()
        if (cleanStart.isEmpty() || cleanEnd.isEmpty()) return null
        return loadLibrary(packageName, activityName).routeStats.firstOrNull {
            it.startNodeId == cleanStart && it.endNodeId == cleanEnd
        }
    }

    fun recordOutcome(
        packageName: String,
        shortcutId: String,
        success: Boolean,
        failedStepOrder: Int? = null,
        timestampMs: Long = System.currentTimeMillis(),
        activityName: String = ""
    ): Boolean {
        val cleanPkg = packageName.trim()
        val cleanId = shortcutId.trim()
        if (cleanPkg.isEmpty() || cleanId.isEmpty()) return false
        if (SensitiveAppBlacklist.isSensitive(cleanPkg, activityName, blacklistProvider())) {
            return false
        }
        val validPkg = AppMemoryStore.validatePackageNameOrThrow(cleanPkg)
        return lockFor(validPkg).withLock {
            val appDir = resolveAppDirSafely(validPkg)
            if (!isMemoryEnabledLocked(appDir)) return@withLock false
            val current = readLibraryLocked(appDir, validPkg)
            val list = current.shortcuts.toMutableList()
            val idx = list.indexOfFirst { it.id == cleanId }
            if (idx < 0) return@withLock false
            val old = list[idx]
            val updatedSteps = old.steps.map { step ->
                when {
                    success -> step.copy(successCount = step.successCount + 1)
                    failedStepOrder != null && step.order == failedStepOrder ->
                        step.copy(failCount = step.failCount + 1)
                    else -> step
                }
            }
            list[idx] = old.copy(
                steps = updatedSteps,
                successCount = old.successCount + if (success) 1 else 0,
                failCount = old.failCount + if (success) 0 else 1,
                lastUsedAt = maxOf(old.lastUsedAt, timestampMs)
            )
            writeLibraryLocked(appDir, current.copy(packageName = validPkg, shortcuts = list))
            true
        }
    }

    fun deleteShortcut(packageName: String, shortcutId: String): Boolean {
        val cleanPkg = packageName.trim()
        val cleanId = shortcutId.trim()
        if (cleanPkg.isEmpty() || cleanId.isEmpty()) return false
        val validPkg = AppMemoryStore.validatePackageNameOrThrow(cleanPkg)
        return lockFor(validPkg).withLock {
            val appDir = resolveAppDirSafely(validPkg)
            val current = readLibraryLocked(appDir, validPkg)
            val filtered = current.shortcuts.filterNot { it.id == cleanId }
            if (filtered.size == current.shortcuts.size) return@withLock false
            writeLibraryLocked(appDir, current.copy(packageName = validPkg, shortcuts = filtered))
            true
        }
    }

    fun clearAppShortcuts(packageName: String) {
        val cleanPkg = packageName.trim()
        if (cleanPkg.isEmpty()) return
        val validPkg = AppMemoryStore.validatePackageNameOrThrow(cleanPkg)
        lockFor(validPkg).withLock {
            val appDir = resolveAppDirSafely(validPkg)
            val file = resolveShortcutsFileSafely(appDir)
            if (file.exists()) file.delete()
            val tmpFile = File(appDir, "$FILE_SHORTCUTS.tmp")
            if (tmpFile.exists()) tmpFile.delete()
        }
    }

    /**
     * 外部攻略包导入后刷新该包的快捷动作库读态。
     */
    fun refreshPackage(packageName: String) {
        val cleanPkg = packageName.trim()
        if (cleanPkg.isEmpty()) return
        val validPkg = AppMemoryStore.validatePackageNameOrThrow(cleanPkg)
        lockFor(validPkg).withLock {
            val appDir = resolveAppDirSafely(validPkg)
            if (appDir.exists()) {
                readLibraryLocked(appDir, validPkg)
            }
        }
    }

    private fun sanitizeShortcut(shortcut: ShortcutDefinition, timestampMs: Long): ShortcutDefinition? {
        val nameRes = PrivacySanitizer.sanitizeForMemory(shortcut.name.trim(), FILE_SHORTCUTS)
        val preRes = PrivacySanitizer.sanitizeForMemory(shortcut.precondition.trim(), FILE_SHORTCUTS)
        if (nameRes.rejected || preRes.rejected) return null

        val cleanName = nameRes.sanitizedText.replace('\n', ' ').trim().take(60)
            .ifBlank { shortcut.id }
        val cleanPre = preRes.sanitizedText.replace('\n', ' ').trim().take(120)

        val cleanKeywords = mutableListOf<String>()
        for (kw in shortcut.intentKeywords) {
            val res = PrivacySanitizer.sanitizeForMemory(kw.trim(), FILE_SHORTCUTS)
            if (res.rejected) return null
            val clean = res.sanitizedText.replace('\n', ' ').trim().take(24)
            if (clean.isNotEmpty()) cleanKeywords += clean
        }

        val cleanArgs = mutableListOf<String>()
        for (arg in shortcut.arguments) {
            val res = PrivacySanitizer.sanitizeForMemory(arg.trim(), FILE_SHORTCUTS)
            if (res.rejected) return null
            val clean = res.sanitizedText.replace('\n', ' ').trim().take(32)
            if (clean.isNotEmpty()) cleanArgs += clean
        }

        val cleanSteps = mutableListOf<ShortcutStep>()
        val ordered = shortcut.steps.sortedBy { it.order }
        for ((idx, step) in ordered.withIndex()) {
            val cleanSelector = step.selector?.let { sel ->
                val textRes = sel.text?.let { PrivacySanitizer.sanitizeForMemory(it.trim(), FILE_SHORTCUTS) }
                val descRes = sel.desc?.let { PrivacySanitizer.sanitizeForMemory(it.trim(), FILE_SHORTCUTS) }
                if (textRes?.rejected == true || descRes?.rejected == true) return null
                sel.copy(
                    resId = sel.resId?.trim()?.takeIf { it.isNotEmpty() },
                    text = textRes?.sanitizedText?.replace('\n', ' ')?.trim()?.take(60)?.takeIf { it.isNotEmpty() },
                    desc = descRes?.sanitizedText?.replace('\n', ' ')?.trim()?.take(60)?.takeIf { it.isNotEmpty() },
                    patchDhash = sel.patchDhash?.trim()?.takeIf { it.isNotEmpty() },
                    className = sel.className?.trim()?.takeIf { it.isNotEmpty() }
                )
            }
            val cleanArgsMap = linkedMapOf<String, String>()
            for ((k, v) in step.argumentsMap) {
                val keyRes = PrivacySanitizer.sanitizeForMemory(k.trim(), FILE_SHORTCUTS)
                val valRes = PrivacySanitizer.sanitizeForMemory(v.trim(), FILE_SHORTCUTS)
                if (keyRes.rejected || valRes.rejected) return null
                val ck = keyRes.sanitizedText.replace('\n', ' ').trim()
                val cv = valRes.sanitizedText.replace('\n', ' ').trim()
                if (ck.isNotEmpty()) {
                    cleanArgsMap[ck] = cv
                }
            }
            cleanSteps += step.copy(
                order = idx + 1,
                expectedNodeId = step.expectedNodeId.trim(),
                actionType = step.actionType.trim().lowercase().ifBlank { "tap" },
                selector = cleanSelector,
                argumentsMap = cleanArgsMap,
                waitMs = step.waitMs.coerceIn(0L, 15_000L),
                expectedNextNodeId = step.expectedNextNodeId.trim()
            )
        }

        val entryIds = shortcut.entryNodeIds
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .ifEmpty { listOfNotNull(cleanSteps.firstOrNull()?.expectedNodeId?.takeIf { it.isNotEmpty() }) }

        return shortcut.copy(
            name = cleanName,
            intentKeywords = cleanKeywords.distinct().take(12),
            precondition = cleanPre,
            entryNodeIds = entryIds,
            arguments = cleanArgs.distinct(),
            steps = cleanSteps,
            updatedAt = maxOf(shortcut.updatedAt, timestampMs),
            lastUsedAt = maxOf(shortcut.lastUsedAt, timestampMs)
        )
    }

    private fun sanitizeSingleText(raw: String, maxChars: Int): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        val res = PrivacySanitizer.sanitizeForMemory(trimmed, FILE_SHORTCUTS)
        return if (res.rejected) "" else res.sanitizedText.replace('\n', ' ').trim().take(maxChars)
    }

    private fun hasSameStepChain(a: ShortcutDefinition, b: ShortcutDefinition): Boolean {
        if (a.steps.size != b.steps.size || a.steps.isEmpty()) return false
        return a.steps.zip(b.steps).all { (sa, sb) ->
            sa.expectedNodeId == sb.expectedNodeId &&
                sa.expectedNextNodeId == sb.expectedNextNodeId &&
                sa.actionType == sb.actionType &&
                sa.selector == sb.selector
        }
    }

    private fun enforceShortcutQuota(
        shortcuts: MutableList<ShortcutDefinition>,
        protectedId: String
    ): List<String> {
        val evicted = mutableListOf<String>()
        while (shortcuts.size > MAX_SHORTCUTS_PER_APP) {
            val victim = shortcuts
                .filter { it.id != protectedId }
                .maxWithOrNull(
                    compareBy<ShortcutDefinition> { it.failureRate }
                        .thenByDescending { it.failCount }
                        .thenBy { it.successCount }
                        .thenBy { maxOf(it.lastUsedAt, it.updatedAt) }
                )
                ?: shortcuts.maxWithOrNull(
                    compareBy<ShortcutDefinition> { it.failureRate }
                        .thenBy { maxOf(it.lastUsedAt, it.updatedAt) }
                )
                ?: break
            shortcuts.removeAll { it.id == victim.id }
            evicted += victim.id
        }
        return evicted
    }

    private fun tokenizeIntent(normalized: String): Set<String> {
        if (normalized.isEmpty()) return emptySet()
        val tokens = LinkedHashSet<String>()
        Regex("[a-z0-9_]{2,}").findAll(normalized).forEach { tokens += it.value }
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
        return tokens
    }

    private fun isMemoryEnabledLocked(appDir: File): Boolean {
        val metaFile = File(appDir, FILE_META)
        if (!metaFile.isFile) return true
        return runCatching {
            val meta = json.decodeFromString(AppMemoryMeta.serializer(), metaFile.readText(Charsets.UTF_8))
            meta.memoryEnabled
        }.getOrDefault(true)
    }

    private fun readLibraryLocked(appDir: File, packageName: String): ShortcutLibrary {
        val file = resolveShortcutsFileSafely(appDir)
        if (!file.isFile) return ShortcutLibrary(packageName = packageName)
        return runCatching {
            val parsed = json.decodeFromString(ShortcutLibrary.serializer(), file.readText(Charsets.UTF_8))
            val bounded = parsed.shortcuts.mapNotNull { sc ->
                if (sc.steps.isEmpty() || sc.steps.size > MAX_STEPS_PER_SHORTCUT) null else sc
            }.take(MAX_SHORTCUTS_PER_APP)
            parsed.copy(
                packageName = parsed.packageName.ifBlank { packageName },
                shortcuts = bounded
            )
        }.getOrElse {
            ShortcutLibrary(packageName = packageName)
        }
    }

    private fun writeLibraryLocked(appDir: File, library: ShortcutLibrary) {
        if (!appDir.exists()) {
            appDir.mkdirs()
        }
        val targetFile = resolveShortcutsFileSafely(appDir)
        val content = json.encodeToString(ShortcutLibrary.serializer(), library)
        writeTextAtomically(targetFile, content)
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
            "非法快捷动作目录路径: $validPkg"
        }
        return target
    }

    private fun resolveShortcutsFileSafely(appDir: File): File {
        val appCanonical = appDir.canonicalFile
        val target = File(appCanonical, FILE_SHORTCUTS).canonicalFile
        require(target.path.startsWith(appCanonical.path + File.separator)) {
            "非法 shortcuts.json 文件路径"
        }
        return target
    }

    companion object {
        const val MAX_SHORTCUTS_PER_APP = 30
        const val MAX_STEPS_PER_SHORTCUT = 12
        const val MAX_PROMPT_INJECT_COUNT = 10
        const val MAX_ROUTE_STATS_PER_APP = 50
        const val MAX_INTENT_SAMPLES_PER_ROUTE = 5
        const val FILE_SHORTCUTS = "shortcuts.json"
        private const val FILE_META = "meta.json"
    }
}
