package com.gameagent.assistant.core.utg

import com.gameagent.assistant.core.memory.SensitiveAppBlacklist

sealed class UtgNavigationResult {
    data class Success(
        val completedHops: Int,
        val finalNodeId: String
    ) : UtgNavigationResult()

    data class Mismatch(
        val failedHopIndex: Int,
        val failedEdge: UtgEdge,
        val expectedNodeId: String,
        val actualFingerprint: UtgPageFingerprint?,
        val prunedEdge: Boolean,
        val reason: String
    ) : UtgNavigationResult()

    data class ActionFailed(
        val failedHopIndex: Int,
        val failedEdge: UtgEdge,
        val prunedEdge: Boolean,
        val reason: String
    ) : UtgNavigationResult()

    data class Blocked(
        val reason: String
    ) : UtgNavigationResult()
}

/**
 * Zero-Token in-memory BFS shortest-path router and per-hop verified UTG navigator.
 * Never makes any network calls; aborts immediately on any per-hop state mismatch so L2/L3 can take over.
 */
class UtgNavigator(
    private val utgStore: UtgStore,
    private val blacklistProvider: () -> List<String> = { SensitiveAppBlacklist.DEFAULT_RULES }
) {
    /**
     * Unweighted BFS shortest path on an in-memory adjacency list (`< 1ms`, zero network).
     * Automatically filters self-loops, zombie edges, and low-success-rate edges.
     */
    fun findShortestPath(
        graph: UtgGraph,
        currNodeId: String,
        targetNodeId: String,
        minSuccessRate: Double = DEFAULT_MIN_SUCCESS_RATE
    ): List<UtgEdge>? {
        val cleanStart = currNodeId.trim()
        val cleanTarget = targetNodeId.trim()
        if (cleanStart.isEmpty() || cleanTarget.isEmpty()) return null
        if (cleanStart == cleanTarget) return emptyList()

        val nodeIds = graph.nodes.mapTo(HashSet()) { it.nodeId }
        if (cleanStart !in nodeIds || cleanTarget !in nodeIds) return null

        val adjacency = HashMap<String, MutableList<UtgEdge>>()
        for (edge in graph.edges) {
            if (edge.fromId == edge.toId) continue
            if (edge.fromId !in nodeIds || edge.toId !in nodeIds) continue
            if (!isEdgeEligible(edge, minSuccessRate)) continue
            adjacency.getOrPut(edge.fromId) { mutableListOf() }.add(edge)
        }

        adjacency.values.forEach { list ->
            if (list.size > 1) {
                list.sortWith(
                    compareByDescending<UtgEdge> { it.successRate }
                        .thenByDescending { it.successCount }
                        .thenByDescending { it.lastUsedAt }
                )
            }
        }

        val queue = ArrayDeque<String>()
        val visited = HashSet<String>()
        val parentEdgeByNode = HashMap<String, UtgEdge>()

        queue.addLast(cleanStart)
        visited.add(cleanStart)

        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            val outgoing = adjacency[current] ?: continue
            for (edge in outgoing) {
                val next = edge.toId
                if (!visited.add(next)) continue
                parentEdgeByNode[next] = edge
                if (next == cleanTarget) {
                    return reconstructPath(cleanStart, cleanTarget, parentEdgeByNode)
                }
                queue.addLast(next)
            }
        }
        return null
    }

    fun findShortestPath(
        packageName: String,
        currNodeId: String,
        targetNodeId: String,
        activityName: String = "",
        minSuccessRate: Double = DEFAULT_MIN_SUCCESS_RATE
    ): List<UtgEdge>? {
        val cleanPkg = packageName.trim()
        if (cleanPkg.isEmpty()) return null
        if (SensitiveAppBlacklist.isSensitive(cleanPkg, activityName, blacklistProvider())) {
            return null
        }
        val graph = utgStore.loadGraph(cleanPkg, activityName)
        return findShortestPath(graph, currNodeId, targetNodeId, minSuccessRate)
    }

    /**
     * Executes [path] hop by hop, capturing and verifying the resulting screen state after every hop.
     * Any state mismatch immediately aborts navigation, records edge failure (triggering zombie pruning
     * if applicable), and returns [UtgNavigationResult.Mismatch] for L2/L3 takeover.
     */
    suspend fun navigateAlongPath(
        packageName: String,
        path: List<UtgEdge>,
        graph: UtgGraph? = null,
        activityName: String = "",
        executeEdge: suspend (UtgEdge) -> Boolean,
        captureCurrentFingerprint: suspend () -> UtgPageFingerprint?
    ): UtgNavigationResult {
        val cleanPkg = packageName.trim()
        if (cleanPkg.isEmpty()) {
            return UtgNavigationResult.Blocked("应用包名为空")
        }
        if (SensitiveAppBlacklist.isSensitive(cleanPkg, activityName, blacklistProvider())) {
            return UtgNavigationResult.Blocked("命中敏感应用黑名单，跳过导航")
        }
        if (path.isEmpty()) {
            return UtgNavigationResult.Success(completedHops = 0, finalNodeId = "")
        }

        val resolvedGraph = graph ?: utgStore.loadGraph(cleanPkg, activityName)
        val nodesById = resolvedGraph.nodes.associateBy { it.nodeId }

        for ((index, edge) in path.withIndex()) {
            val expectedNode = nodesById[edge.toId]
            if (expectedNode == null) {
                val pruned = utgStore.recordEdgeFailure(cleanPkg, edge, activityName = activityName)
                return UtgNavigationResult.Mismatch(
                    failedHopIndex = index,
                    failedEdge = edge,
                    expectedNodeId = edge.toId,
                    actualFingerprint = null,
                    prunedEdge = pruned,
                    reason = "目标节点 ${edge.toId} 不存在"
                )
            }

            val dispatched = executeEdge(edge)
            if (!dispatched) {
                val pruned = utgStore.recordEdgeFailure(cleanPkg, edge, activityName = activityName)
                return UtgNavigationResult.ActionFailed(
                    failedHopIndex = index,
                    failedEdge = edge,
                    prunedEdge = pruned,
                    reason = "第 ${index + 1} 跳手势执行失败"
                )
            }

            val actualFp = captureCurrentFingerprint()
            if (actualFp == null || !UtgFingerprintEngine.matchesExpectedNode(actualFp, expectedNode)) {
                val pruned = utgStore.recordEdgeFailure(cleanPkg, edge, activityName = activityName)
                return UtgNavigationResult.Mismatch(
                    failedHopIndex = index,
                    failedEdge = edge,
                    expectedNodeId = expectedNode.nodeId,
                    actualFingerprint = actualFp,
                    prunedEdge = pruned,
                    reason = "第 ${index + 1} 跳页面状态失配，已中止导航并交回决策层"
                )
            }

            utgStore.recordEdgeSuccess(cleanPkg, edge, activityName = activityName)
        }

        return UtgNavigationResult.Success(
            completedHops = path.size,
            finalNodeId = path.last().toId
        )
    }

    private fun isEdgeEligible(edge: UtgEdge, minSuccessRate: Double): Boolean {
        if (edge.shouldPruneZombie()) return false
        if (edge.failCount <= 0) return true
        return edge.successRate >= minSuccessRate
    }

    private fun reconstructPath(
        startId: String,
        targetId: String,
        parentEdgeByNode: Map<String, UtgEdge>
    ): List<UtgEdge> {
        val reversed = ArrayList<UtgEdge>()
        var cursor = targetId
        while (cursor != startId) {
            val edge = parentEdgeByNode[cursor] ?: break
            reversed.add(edge)
            cursor = edge.fromId
        }
        reversed.reverse()
        return reversed
    }

    companion object {
        const val DEFAULT_MIN_SUCCESS_RATE = 0.5
    }
}
