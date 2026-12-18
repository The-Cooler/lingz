package com.gameagent.assistant.core.utg

import com.gameagent.assistant.core.memory.AppMemoryMeta
import com.gameagent.assistant.core.memory.AppMemoryStore
import com.gameagent.assistant.core.memory.PrivacySanitizer
import com.gameagent.assistant.core.memory.SensitiveAppBlacklist
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.hypot

data class UtgTransitionResult(
    val recorded: Boolean,
    val skippedReason: String? = null,
    val noStateChange: Boolean = false,
    val fromNodeId: String? = null,
    val toNodeId: String? = null,
    val prunedEdge: Boolean = false,
    val evictedNodeCount: Int = 0,
    val evictedEdgeCount: Int = 0
)

/**
 * Per-package isolated UTG store at `filesDir/app_memory/<packageName>/utg.json`.
 * Enforces sensitive app blacklist, per-app memory toggle, atomic `.tmp` replacement writes,
 * self-loop pruning, zombie edge removal (failCount >= 3 && successRate < 0.3),
 * and hard quotas (200 nodes / 500 edges with LRU eviction).
 */
class UtgStore(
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

    fun loadGraph(
        packageName: String,
        activityName: String = ""
    ): UtgGraph {
        val cleanPkg = packageName.trim()
        if (cleanPkg.isEmpty()) return UtgGraph()
        if (SensitiveAppBlacklist.isSensitive(cleanPkg, activityName, blacklistProvider())) {
            return UtgGraph(packageName = cleanPkg)
        }
        val validPkg = AppMemoryStore.validatePackageNameOrThrow(cleanPkg)
        return lockFor(validPkg).withLock {
            val appDir = resolveAppDirSafely(validPkg)
            if (!isMemoryEnabledLocked(appDir, validPkg)) {
                return@withLock UtgGraph(packageName = validPkg)
            }
            readGraphLocked(appDir, validPkg)
        }
    }

    fun matchNode(
        packageName: String,
        fingerprint: UtgPageFingerprint,
        activityName: String = ""
    ): UtgNode? {
        val graph = loadGraph(packageName, activityName.ifBlank { fingerprint.activity })
        return findBestMatchingNode(graph.nodes, fingerprint)
    }

    fun findBestMatchingNode(nodes: List<UtgNode>, fp: UtgPageFingerprint): UtgNode? {
        if (nodes.isEmpty()) return null
        return when (fp.renderMode) {
            UtgRenderMode.A11Y_TREE -> {
                nodes.firstOrNull {
                    it.renderMode == UtgRenderMode.A11Y_TREE && UtgFingerprintEngine.matchesClusterNode(fp, it)
                }
            }
            UtgRenderMode.GAME_CANVAS -> {
                nodes.asSequence()
                    .filter { it.renderMode == UtgRenderMode.GAME_CANVAS }
                    .mapNotNull { node ->
                        if (!UtgFingerprintEngine.matchesExpectedNode(fp, node)) return@mapNotNull null
                        val nodeHash = GameCanvasDHash.parseHex64(node.dhashHex)
                            ?: GameCanvasDHash.parseHex64(node.structureId)
                            ?: return@mapNotNull null
                        val dist = GameCanvasDHash.hammingDistance(fp.dhashBits, nodeHash)
                        node to dist
                    }
                    .minByOrNull { it.second }
                    ?.first
            }
        }
    }

    fun recordTransition(
        packageName: String,
        beforeFp: UtgPageFingerprint,
        actionType: String,
        selector: UtgSelector,
        afterFp: UtgPageFingerprint,
        timestampMs: Long = System.currentTimeMillis(),
        activityName: String = "",
        attemptedEdge: UtgEdge? = null
    ): UtgTransitionResult {
        val cleanPkg = packageName.trim()
        if (cleanPkg.isEmpty()) {
            return UtgTransitionResult(recorded = false, skippedReason = "包名为空")
        }
        val rules = blacklistProvider()
        val effAct = activityName.trim().ifBlank { beforeFp.activity }
        if (SensitiveAppBlacklist.isSensitive(cleanPkg, effAct, rules) ||
            SensitiveAppBlacklist.isSensitive(cleanPkg, beforeFp.activity, rules) ||
            SensitiveAppBlacklist.isSensitive(cleanPkg, afterFp.activity, rules)
        ) {
            return UtgTransitionResult(recorded = false, skippedReason = "命中敏感应用黑名单")
        }
        if ((beforeFp.packageName.isNotBlank() && beforeFp.packageName != cleanPkg) ||
            (afterFp.packageName.isNotBlank() && afterFp.packageName != cleanPkg)
        ) {
            return UtgTransitionResult(recorded = false, skippedReason = "跨应用包名不一致，跳过记录")
        }

        val validPkg = AppMemoryStore.validatePackageNameOrThrow(cleanPkg)
        val cleanAction = actionType.trim().lowercase().ifBlank { "tap" }
        val cleanSelector = sanitizeSelector(selector)

        return lockFor(validPkg).withLock {
            val appDir = resolveAppDirSafely(validPkg)
            if (!isMemoryEnabledLocked(appDir, validPkg)) {
                return@withLock UtgTransitionResult(recorded = false, skippedReason = "单应用记忆开关已关闭")
            }

            val current = readGraphLocked(appDir, validPkg)
            val nodes = current.nodes.toMutableList()
            val edges = current.edges.filter { it.fromId != it.toId }.toMutableList()

            val existingFrom = findBestMatchingNode(nodes, beforeFp)
            val fromNode = upsertNodeInList(nodes, existingFrom, beforeFp, timestampMs)

            if (UtgFingerprintEngine.isSameStateNoChange(beforeFp, afterFp)) {
                var pruned = false
                if (attemptedEdge != null) {
                    pruned = applyEdgeFailureInList(edges, attemptedEdge, timestampMs)
                }
                val (evictedNodes, evictedEdges) = enforceQuotas(
                    nodes = nodes,
                    edges = edges,
                    protectedNodeIds = setOf(fromNode.nodeId),
                    protectedEdge = null
                )
                writeGraphLocked(appDir, current.copy(packageName = validPkg, nodes = nodes, edges = edges))
                return@withLock UtgTransitionResult(
                    recorded = true,
                    noStateChange = true,
                    fromNodeId = fromNode.nodeId,
                    toNodeId = fromNode.nodeId,
                    prunedEdge = pruned,
                    evictedNodeCount = evictedNodes,
                    evictedEdgeCount = evictedEdges
                )
            }

            val existingTo = findBestMatchingNode(nodes, afterFp)
            val toNode = upsertNodeInList(nodes, existingTo, afterFp, timestampMs)

            if (fromNode.nodeId == toNode.nodeId) {
                var pruned = false
                if (attemptedEdge != null) {
                    pruned = applyEdgeFailureInList(edges, attemptedEdge, timestampMs)
                }
                val (evictedNodes, evictedEdges) = enforceQuotas(
                    nodes = nodes,
                    edges = edges,
                    protectedNodeIds = setOf(fromNode.nodeId),
                    protectedEdge = null
                )
                writeGraphLocked(appDir, current.copy(packageName = validPkg, nodes = nodes, edges = edges))
                return@withLock UtgTransitionResult(
                    recorded = true,
                    noStateChange = true,
                    fromNodeId = fromNode.nodeId,
                    toNodeId = toNode.nodeId,
                    prunedEdge = pruned,
                    evictedNodeCount = evictedNodes,
                    evictedEdgeCount = evictedEdges
                )
            }

            val edgeIdx = edges.indexOfFirst {
                it.fromId == fromNode.nodeId &&
                    it.toId == toNode.nodeId &&
                    it.actionType == cleanAction &&
                    selectorsMatch(it.selector, cleanSelector)
            }
            val updatedEdge = if (edgeIdx >= 0) {
                val old = edges[edgeIdx]
                val merged = old.copy(
                    selector = mergeSelector(old.selector, cleanSelector),
                    successCount = old.successCount + 1,
                    lastUsedAt = maxOf(old.lastUsedAt, timestampMs)
                )
                edges[edgeIdx] = merged
                merged
            } else {
                val created = UtgEdge(
                    fromId = fromNode.nodeId,
                    toId = toNode.nodeId,
                    actionType = cleanAction,
                    selector = cleanSelector,
                    successCount = 1,
                    failCount = 0,
                    lastUsedAt = timestampMs
                )
                edges += created
                created
            }

            val (evictedNodes, evictedEdges) = enforceQuotas(
                nodes = nodes,
                edges = edges,
                protectedNodeIds = setOf(fromNode.nodeId, toNode.nodeId),
                protectedEdge = updatedEdge
            )
            writeGraphLocked(appDir, current.copy(packageName = validPkg, nodes = nodes, edges = edges))
            UtgTransitionResult(
                recorded = true,
                noStateChange = false,
                fromNodeId = fromNode.nodeId,
                toNodeId = toNode.nodeId,
                evictedNodeCount = evictedNodes,
                evictedEdgeCount = evictedEdges
            )
        }
    }

    fun recordEdgeSuccess(
        packageName: String,
        edge: UtgEdge,
        timestampMs: Long = System.currentTimeMillis(),
        activityName: String = ""
    ): Boolean {
        val cleanPkg = packageName.trim()
        if (cleanPkg.isEmpty()) return false
        if (SensitiveAppBlacklist.isSensitive(cleanPkg, activityName, blacklistProvider())) {
            return false
        }
        val validPkg = AppMemoryStore.validatePackageNameOrThrow(cleanPkg)
        return lockFor(validPkg).withLock {
            val appDir = resolveAppDirSafely(validPkg)
            if (!isMemoryEnabledLocked(appDir, validPkg)) return@withLock false
            val current = readGraphLocked(appDir, validPkg)
            val nodes = current.nodes.toMutableList()
            val edges = current.edges.toMutableList()
            val idx = findEdgeIndex(edges, edge)
            if (idx < 0) return@withLock false
            val old = edges[idx]
            edges[idx] = old.copy(
                successCount = old.successCount + 1,
                lastUsedAt = maxOf(old.lastUsedAt, timestampMs)
            )
            val targetNodeIdx = nodes.indexOfFirst { it.nodeId == old.toId }
            if (targetNodeIdx >= 0) {
                val targetNode = nodes[targetNodeIdx]
                nodes[targetNodeIdx] = targetNode.copy(
                    visitCount = targetNode.visitCount + 1,
                    lastSeenAt = maxOf(targetNode.lastSeenAt, timestampMs)
                )
            }
            writeGraphLocked(appDir, current.copy(packageName = validPkg, nodes = nodes, edges = edges))
            true
        }
    }

    /**
     * Records a navigation failure on [edge]. Returns `true` if the edge reached zombie threshold
     * (`failCount >= 3` and `successRate < 0.3`) and was pruned from `utg.json`.
     */
    fun recordEdgeFailure(
        packageName: String,
        edge: UtgEdge,
        timestampMs: Long = System.currentTimeMillis(),
        activityName: String = ""
    ): Boolean {
        val cleanPkg = packageName.trim()
        if (cleanPkg.isEmpty()) return false
        if (SensitiveAppBlacklist.isSensitive(cleanPkg, activityName, blacklistProvider())) {
            return false
        }
        val validPkg = AppMemoryStore.validatePackageNameOrThrow(cleanPkg)
        return lockFor(validPkg).withLock {
            val appDir = resolveAppDirSafely(validPkg)
            if (!isMemoryEnabledLocked(appDir, validPkg)) return@withLock false
            val current = readGraphLocked(appDir, validPkg)
            val edges = current.edges.toMutableList()
            val pruned = applyEdgeFailureInList(edges, edge, timestampMs)
            writeGraphLocked(appDir, current.copy(packageName = validPkg, edges = edges))
            pruned
        }
    }

    fun saveGraph(
        packageName: String,
        graph: UtgGraph,
        activityName: String = ""
    ): Boolean {
        val cleanPkg = packageName.trim()
        if (cleanPkg.isEmpty()) return false
        if (SensitiveAppBlacklist.isSensitive(cleanPkg, activityName, blacklistProvider())) {
            return false
        }
        val validPkg = AppMemoryStore.validatePackageNameOrThrow(cleanPkg)
        return lockFor(validPkg).withLock {
            val appDir = resolveAppDirSafely(validPkg)
            if (!isMemoryEnabledLocked(appDir, validPkg)) return@withLock false
            val nodes = graph.nodes.distinctBy { it.nodeId }.toMutableList()
            val nodeIds = nodes.map { it.nodeId }.toHashSet()
            val edges = graph.edges
                .filter { it.fromId != it.toId && it.fromId in nodeIds && it.toId in nodeIds }
                .filterNot { it.shouldPruneZombie() }
                .toMutableList()
            enforceQuotas(nodes, edges, emptySet(), null)
            writeGraphLocked(appDir, graph.copy(packageName = validPkg, nodes = nodes, edges = edges))
            true
        }
    }

    fun clearAppUtg(packageName: String) {
        val cleanPkg = packageName.trim()
        if (cleanPkg.isEmpty()) return
        val validPkg = AppMemoryStore.validatePackageNameOrThrow(cleanPkg)
        lockFor(validPkg).withLock {
            val appDir = resolveAppDirSafely(validPkg)
            val utgFile = resolveUtgFileSafely(appDir)
            if (utgFile.exists()) utgFile.delete()
            val tmpFile = File(appDir, "$FILE_UTG.tmp")
            if (tmpFile.exists()) tmpFile.delete()
        }
    }

    /**
     * 外部攻略包导入后刷新该包的 UTG 图读态，避免旧状态残留。
     */
    fun refreshPackage(packageName: String) {
        val cleanPkg = packageName.trim()
        if (cleanPkg.isEmpty()) return
        val validPkg = AppMemoryStore.validatePackageNameOrThrow(cleanPkg)
        lockFor(validPkg).withLock {
            val appDir = resolveAppDirSafely(validPkg)
            if (appDir.exists()) {
                readGraphLocked(appDir, validPkg)
            }
        }
    }

    private fun upsertNodeInList(
        nodes: MutableList<UtgNode>,
        existing: UtgNode?,
        fp: UtgPageFingerprint,
        timestampMs: Long
    ): UtgNode {
        if (existing != null) {
            val idx = nodes.indexOfFirst { it.nodeId == existing.nodeId }
            val updated = existing.copy(
                activity = fp.activity.ifBlank { existing.activity },
                summary = fp.summary.ifBlank { existing.summary },
                visitCount = existing.visitCount + 1,
                lastSeenAt = maxOf(existing.lastSeenAt, timestampMs)
            )
            if (idx >= 0) {
                nodes[idx] = updated
            } else {
                nodes += updated
            }
            return updated
        }
        val newNodeId = generateUniqueNodeId(nodes, fp)
        val created = UtgNode(
            nodeId = newNodeId,
            structureId = fp.structureId,
            stateId = fp.stateId,
            renderMode = fp.renderMode,
            activity = fp.activity,
            dhashHex = fp.dhashHex,
            gridDhashHex = fp.gridDhashHex,
            summary = fp.summary,
            visitCount = 1,
            lastSeenAt = timestampMs
        )
        nodes += created
        return created
    }

    private fun generateUniqueNodeId(existingNodes: List<UtgNode>, fp: UtgPageFingerprint): String {
        val existingIds = existingNodes.mapTo(HashSet()) { it.nodeId }
        val base = when (fp.renderMode) {
            UtgRenderMode.A11Y_TREE -> "n_a11y_${fp.structureId.take(8)}_${fp.stateId.take(8)}"
            UtgRenderMode.GAME_CANVAS -> "n_game_${fp.dhashHex.take(12)}_${fp.stateId.take(6)}"
        }
        if (base !in existingIds) return base
        var suffix = 2
        while ("${base}_$suffix" in existingIds) {
            suffix++
        }
        return "${base}_$suffix"
    }

    private fun applyEdgeFailureInList(
        edges: MutableList<UtgEdge>,
        edge: UtgEdge,
        timestampMs: Long
    ): Boolean {
        val idx = findEdgeIndex(edges, edge)
        if (idx < 0) return false
        val old = edges[idx]
        val updated = old.copy(
            failCount = old.failCount + 1,
            lastUsedAt = maxOf(old.lastUsedAt, timestampMs)
        )
        return if (updated.shouldPruneZombie()) {
            edges.removeAt(idx)
            true
        } else {
            edges[idx] = updated
            false
        }
    }

    private fun findEdgeIndex(edges: List<UtgEdge>, target: UtgEdge): Int {
        val exact = edges.indexOfFirst {
            it.fromId == target.fromId &&
                it.toId == target.toId &&
                it.actionType == target.actionType &&
                selectorsMatch(it.selector, target.selector)
        }
        if (exact >= 0) return exact
        return edges.indexOfFirst {
            it.fromId == target.fromId &&
                it.toId == target.toId &&
                it.actionType == target.actionType
        }
    }

    private fun selectorsMatch(a: UtgSelector, b: UtgSelector): Boolean {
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

    private fun mergeSelector(old: UtgSelector, newer: UtgSelector): UtgSelector = old.copy(
        normCenter = newer.normCenter,
        endNormCenter = newer.endNormCenter ?: old.endNormCenter,
        patchDhash = newer.patchDhash.ifBlank { old.patchDhash },
        viewId = newer.viewId.ifBlank { old.viewId },
        text = newer.text.ifBlank { old.text },
        className = newer.className.ifBlank { old.className }
    )

    private fun sanitizeSelector(selector: UtgSelector): UtgSelector {
        val cleanText = if (selector.text.isNotBlank()) {
            val res = PrivacySanitizer.sanitizeForMemory(selector.text.trim().take(40), FILE_UTG)
            if (res.rejected) "" else res.sanitizedText.replace('\n', ' ').trim().take(40)
        } else {
            ""
        }
        return selector.copy(text = cleanText)
    }

    private fun enforceQuotas(
        nodes: MutableList<UtgNode>,
        edges: MutableList<UtgEdge>,
        protectedNodeIds: Set<String>,
        protectedEdge: UtgEdge?
    ): Pair<Int, Int> {
        var evictedNodes = 0
        var evictedEdges = 0

        while (nodes.size > MAX_NODES_PER_APP) {
            val victim = nodes
                .filter { it.nodeId !in protectedNodeIds }
                .minWithOrNull(compareBy<UtgNode> { it.lastSeenAt }.thenBy { it.visitCount })
                ?: nodes.minWithOrNull(compareBy<UtgNode> { it.lastSeenAt }.thenBy { it.visitCount })
                ?: break
            nodes.removeAll { it.nodeId == victim.nodeId }
            evictedNodes++
            val beforeEdgeCount = edges.size
            edges.removeAll { it.fromId == victim.nodeId || it.toId == victim.nodeId }
            evictedEdges += (beforeEdgeCount - edges.size)
        }

        val validNodeIds = nodes.mapTo(HashSet()) { it.nodeId }
        val beforeDangling = edges.size
        edges.removeAll { it.fromId !in validNodeIds || it.toId !in validNodeIds || it.fromId == it.toId }
        evictedEdges += (beforeDangling - edges.size)

        while (edges.size > MAX_EDGES_PER_APP) {
            val victimIdx = edges.indices
                .filter { idx ->
                    val e = edges[idx]
                    protectedEdge == null || !(e.fromId == protectedEdge.fromId &&
                        e.toId == protectedEdge.toId &&
                        e.actionType == protectedEdge.actionType &&
                        selectorsMatch(e.selector, protectedEdge.selector))
                }
                .minWithOrNull(
                    compareBy<Int> { edges[it].lastUsedAt }
                        .thenBy { edges[it].successCount - edges[it].failCount }
                )
                ?: edges.indices.minWithOrNull(
                    compareBy<Int> { edges[it].lastUsedAt }
                        .thenBy { edges[it].successCount - edges[it].failCount }
                )
                ?: break
            edges.removeAt(victimIdx)
            evictedEdges++
        }

        return evictedNodes to evictedEdges
    }

    private fun isMemoryEnabledLocked(appDir: File, packageName: String): Boolean {
        val metaFile = File(appDir, FILE_META)
        if (!metaFile.isFile) return true
        return runCatching {
            val meta = json.decodeFromString(AppMemoryMeta.serializer(), metaFile.readText(Charsets.UTF_8))
            meta.memoryEnabled
        }.getOrDefault(true)
    }

    private fun readGraphLocked(appDir: File, packageName: String): UtgGraph {
        val file = resolveUtgFileSafely(appDir)
        if (!file.isFile) return UtgGraph(packageName = packageName)
        return runCatching {
            val parsed = json.decodeFromString(UtgGraph.serializer(), file.readText(Charsets.UTF_8))
            if (parsed.packageName.isBlank()) parsed.copy(packageName = packageName) else parsed
        }.getOrElse {
            UtgGraph(packageName = packageName)
        }
    }

    private fun writeGraphLocked(appDir: File, graph: UtgGraph) {
        if (!appDir.exists()) {
            appDir.mkdirs()
        }
        val targetFile = resolveUtgFileSafely(appDir)
        val content = json.encodeToString(UtgGraph.serializer(), graph)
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
            "非法 UTG 目录路径: $validPkg"
        }
        return target
    }

    private fun resolveUtgFileSafely(appDir: File): File {
        val appCanonical = appDir.canonicalFile
        val target = File(appCanonical, FILE_UTG).canonicalFile
        require(target.path.startsWith(appCanonical.path + File.separator)) {
            "非法 UTG 文件路径"
        }
        return target
    }

    companion object {
        const val MAX_NODES_PER_APP = 200
        const val MAX_EDGES_PER_APP = 500
        const val FILE_UTG = "utg.json"
        private const val FILE_META = "meta.json"
        private const val SELECTOR_CENTER_MATCH_RADIUS = 0.05
        private const val SELECTOR_END_MATCH_RADIUS = 0.08
    }
}
