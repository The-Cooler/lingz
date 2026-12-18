package com.gameagent.assistant.core.shortcut

import com.gameagent.assistant.core.memory.AppMemoryStore
import com.gameagent.assistant.core.memory.SensitiveAppBlacklist
import com.gameagent.assistant.core.memory.TaskMemoryView
import com.gameagent.assistant.core.network.GroundingBox
import com.gameagent.assistant.core.utg.PixelBuffer
import com.gameagent.assistant.core.utg.UtgEdge
import com.gameagent.assistant.core.utg.UtgFingerprintEngine
import com.gameagent.assistant.core.utg.UtgGraph
import com.gameagent.assistant.core.utg.UtgNavigationResult
import com.gameagent.assistant.core.utg.UtgNavigator
import com.gameagent.assistant.core.utg.UtgNode
import com.gameagent.assistant.core.utg.UtgPageFingerprint
import com.gameagent.assistant.core.utg.UtgStore
import com.gameagent.assistant.service.accessibility.A11ySnapshot
import com.gameagent.assistant.service.accessibility.NormalizedPoint

data class ScreenStateSnapshot(
    val packageName: String,
    val activityName: String = "",
    val a11ySnapshot: A11ySnapshot? = null,
    val pixelBuffer: PixelBuffer? = null,
    val fingerprint: UtgPageFingerprint? = UtgFingerprintEngine.fromSnapshotAndPixels(
        snapshot = a11ySnapshot,
        pixelBuffer = pixelBuffer,
        fallbackPackageName = packageName,
        fallbackActivityName = activityName
    )
)

interface ShortcutActionDriver {
    suspend fun captureScreenState(): ScreenStateSnapshot?
    suspend fun executeStepAction(
        actionType: String,
        targetPoint: NormalizedPoint?,
        targetBox: GroundingBox?,
        endPoint: NormalizedPoint?,
        resolvedArgs: Map<String, String>,
        waitMs: Long
    ): Boolean

    suspend fun executeUtgEdge(edge: UtgEdge): Boolean
}

enum class ExecutionTier {
    L1_SHORTCUT,
    L2_MEMORY_VLM,
    L3_RAW_VLM
}

data class PageTierAssessment(
    val tier: ExecutionTier,
    val currentNodeId: String? = null,
    val matchedShortcut: ShortcutDefinition? = null,
    val l2Context: L2FallbackContext? = null,
    val reason: String = ""
)

data class L2FallbackContext(
    val failureReason: String,
    val failedShortcutId: String? = null,
    val failedStepOrder: Int? = null,
    val currentNodeId: String? = null,
    val currentNodeSummary: String = "",
    val utgOutgoingHints: List<UtgOutgoingEdgeHint> = emptyList(),
    val tips: List<String> = emptyList(),
    val playbookHints: List<String> = emptyList()
) {
    fun toPromptBlock(): String = buildString {
        append("[L2 记忆增强降级上下文]")
        if (failureReason.isNotBlank()) {
            append("\n失配/降级原因: ").append(failureReason)
        }
        if (!currentNodeId.isNullOrBlank()) {
            append("\n当前所在 UTG 页面节点: ").append(currentNodeId)
            if (currentNodeSummary.isNotBlank()) {
                append(" (").append(currentNodeSummary).append(")")
            }
        }
        if (utgOutgoingHints.isNotEmpty()) {
            append("\n当前页 UTG 已知可用跳转出边:")
            utgOutgoingHints.forEach { hint ->
                append("\n- action=").append(hint.actionType)
                    .append(" -> ").append(hint.toNodeId)
                if (hint.targetSummary.isNotBlank()) {
                    append(" (").append(hint.targetSummary).append(")")
                }
                if (hint.targetText.isNotBlank()) {
                    append(" text=\"").append(hint.targetText).append("\"")
                }
                if (hint.targetViewId.isNotBlank()) {
                    append(" id=").append(hint.targetViewId)
                }
                append(" center=").append(hint.normCenter)
                append(" rate=").append("%.2f".format(hint.successRate))
            }
        }
        if (tips.isNotEmpty()) {
            append("\n[应用避坑提示]")
            tips.forEach { append("\n- ").append(it) }
        }
        if (playbookHints.isNotEmpty()) {
            append("\n[命中操作攻略参考]")
            playbookHints.forEach { append("\n- ").append(it) }
        }
    }
}

sealed class TieredExecutionResult {
    data class L1Success(
        val shortcutId: String,
        val executedSteps: Int,
        val navigatedHops: Int,
        val finalNodeId: String,
        val executedTraces: List<RecordedTrajectoryStep>,
        val finalState: ScreenStateSnapshot?
    ) : TieredExecutionResult()

    data class MissingArguments(
        val shortcutId: String,
        val missingArgs: List<String>,
        val reason: String
    ) : TieredExecutionResult()

    data class FallbackToL2(
        val context: L2FallbackContext
    ) : TieredExecutionResult()

    data class FallbackToL3(
        val reason: String
    ) : TieredExecutionResult()
}

/**
 * L1 -> L2 -> L3 Tiered Execution Engine:
 * - L1 (Deterministic Shortcut): Navigates via UTG BFS to `entryNodeIds` if needed, then runs
 *   each step with strict pre-check (page + live A11y / 8%x8% patchDhash) AND post-check
 *   (`expectedNextNodeId`). Aborts immediately on any mismatch.
 * - L2 (Memory-Augmented VLM): On L1 mismatch (or known UTG node without shortcut), increments
 *   shortcut `failCount` and constructs [L2FallbackContext] with UTG outgoing edges + `tips.md` +
 *   matching `playbook` hints for VLM recovery.
 * - L3 (Bare VLM Fallback): When the current screen is absent from UTG, falls back to standard
 *   single-step VLM decision and passively records transitions back to `utg.json`.
 */
class TieredExecutionEngine(
    private val shortcutStore: ShortcutStore,
    private val utgStore: UtgStore,
    private val utgNavigator: UtgNavigator,
    private val appMemoryStore: AppMemoryStore? = null,
    private val blacklistProvider: () -> List<String> = { SensitiveAppBlacklist.DEFAULT_RULES }
) {

    fun matchShortcutByIntent(
        packageName: String,
        userIntent: String,
        currentNodeId: String? = null,
        activityName: String = ""
    ): ShortcutDefinition? {
        val cleanPkg = packageName.trim()
        val cleanIntent = userIntent.trim().lowercase()
        if (cleanPkg.isEmpty() || cleanIntent.isEmpty()) return null
        if (SensitiveAppBlacklist.isSensitive(cleanPkg, activityName, blacklistProvider())) return null

        val shortcuts = shortcutStore.listShortcuts(cleanPkg, activityName)
        if (shortcuts.isEmpty()) return null
        val graph = utgStore.loadGraph(cleanPkg, activityName)

        return shortcuts
            .mapNotNull { sc ->
                val kwHit = sc.intentKeywords.count { kw ->
                    val k = kw.trim().lowercase()
                    k.isNotEmpty() && cleanIntent.contains(k)
                }
                val nameHit = if (sc.name.isNotBlank() && cleanIntent.contains(sc.name.trim().lowercase())) 2 else 0
                val textScore = kwHit * 10 + nameHit * 15
                if (textScore <= 0) return@mapNotNull null

                val reachBonus = when {
                    currentNodeId.isNullOrBlank() -> 0
                    currentNodeId in sc.entryNodeIds -> 50
                    sc.entryNodeIds.any { entry ->
                        utgNavigator.findShortestPath(graph, currentNodeId, entry) != null
                    } -> 20
                    else -> -100
                }
                if (reachBonus < 0) return@mapNotNull null
                val total = textScore + reachBonus + ((1.0 - sc.failureRate) * 10).toInt()
                sc to total
            }
            .maxByOrNull { it.second }
            ?.first
    }

    fun assessPageTier(
        packageName: String,
        screenState: ScreenStateSnapshot,
        userIntent: String,
        taskMemoryView: TaskMemoryView? = null,
        loadedPlaybooks: Map<String, String> = emptyMap(),
        activityName: String = screenState.activityName
    ): PageTierAssessment {
        val cleanPkg = packageName.trim()
        if (cleanPkg.isEmpty() || SensitiveAppBlacklist.isSensitive(cleanPkg, activityName, blacklistProvider())) {
            return PageTierAssessment(tier = ExecutionTier.L3_RAW_VLM, reason = "敏感或空包名，直接单步决策")
        }
        val fp = screenState.fingerprint
            ?: return PageTierAssessment(tier = ExecutionTier.L3_RAW_VLM, reason = "无有效页面指纹，进入 L3 未知页兜底")
        val graph = utgStore.loadGraph(cleanPkg, activityName)
        val matchedNode = utgStore.findBestMatchingNode(graph.nodes, fp)
            ?: return PageTierAssessment(tier = ExecutionTier.L3_RAW_VLM, reason = "当前页面不在 UTG 中，进入 L3 未知页兜底")

        val matchedShortcut = matchShortcutByIntent(
            packageName = cleanPkg,
            userIntent = userIntent,
            currentNodeId = matchedNode.nodeId,
            activityName = activityName
        )
        if (matchedShortcut != null) {
            return PageTierAssessment(
                tier = ExecutionTier.L1_SHORTCUT,
                currentNodeId = matchedNode.nodeId,
                matchedShortcut = matchedShortcut,
                reason = "命中子技能 ${matchedShortcut.id}"
            )
        }

        val l2 = buildL2FallbackContext(
            packageName = cleanPkg,
            failureReason = "当前页已知但暂无直接匹配子技能，启用 L2 记忆增强决策",
            screenState = screenState,
            taskMemoryView = taskMemoryView,
            loadedPlaybooks = loadedPlaybooks,
            activityName = activityName,
            preloadedGraph = graph,
            prematchedNode = matchedNode
        )
        return PageTierAssessment(
            tier = ExecutionTier.L2_MEMORY_VLM,
            currentNodeId = matchedNode.nodeId,
            l2Context = l2,
            reason = "进入 L2 记忆增强决策"
        )
    }

    suspend fun executeShortcut(
        packageName: String,
        shortcut: ShortcutDefinition,
        providedArgs: Map<String, String> = emptyMap(),
        driver: ShortcutActionDriver,
        initialState: ScreenStateSnapshot? = null,
        taskMemoryView: TaskMemoryView? = null,
        loadedPlaybooks: Map<String, String> = emptyMap(),
        activityName: String = initialState?.activityName.orEmpty()
    ): TieredExecutionResult {
        val cleanPkg = packageName.trim()
        if (cleanPkg.isEmpty()) {
            return TieredExecutionResult.FallbackToL3("应用包名为空")
        }
        if (SensitiveAppBlacklist.isSensitive(cleanPkg, activityName, blacklistProvider())) {
            return TieredExecutionResult.FallbackToL3("命中敏感应用黑名单，禁止 L1 捷径执行")
        }
        if (shortcut.steps.isEmpty()) {
            return TieredExecutionResult.FallbackToL3("子技能 '${shortcut.id}' 无可执行步骤")
        }

        // Pre-flight argument check: fail loudly on missing required dynamic arguments
        val argCheck = ShortcutArgumentResolver.validateRequiredArguments(shortcut, providedArgs)
        if (argCheck is ArgumentResolutionResult.MissingArguments) {
            return TieredExecutionResult.MissingArguments(
                shortcutId = shortcut.id,
                missingArgs = argCheck.missingArgs,
                reason = argCheck.reason
            )
        }

        var currentState = initialState ?: driver.captureScreenState()
        val initialFp = currentState?.fingerprint
            ?: return TieredExecutionResult.FallbackToL3("无法采集当前页面指纹，退回 L3 单步决策")

        val graph = utgStore.loadGraph(cleanPkg, activityName)
        val initialNode = utgStore.findBestMatchingNode(graph.nodes, initialFp)
            ?: return TieredExecutionResult.FallbackToL3("当前页面不在 UTG 中，退回 L3 单步看屏决策")

        val declaredArgs = shortcut.arguments.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        val orderedSteps = shortcut.steps.sortedBy { it.order }
        val entryTargets = shortcut.entryNodeIds.filter { it.isNotBlank() }
            .ifEmpty { listOf(orderedSteps.first().expectedNodeId) }

        var navigatedHops = 0
        if (initialNode.nodeId !in entryTargets) {
            val shortestPath = entryTargets
                .mapNotNull { entryId -> utgNavigator.findShortestPath(graph, initialNode.nodeId, entryId) }
                .minByOrNull { it.size }

            if (shortestPath == null) {
                val l2 = buildL2FallbackContext(
                    packageName = cleanPkg,
                    failureReason = "无法从当前节点 ${initialNode.nodeId} 寻路至子技能 '${shortcut.id}' 入口 ${entryTargets.joinToString("/")}",
                    screenState = currentState,
                    failedShortcutId = shortcut.id,
                    taskMemoryView = taskMemoryView,
                    loadedPlaybooks = loadedPlaybooks,
                    activityName = activityName,
                    preloadedGraph = graph,
                    prematchedNode = initialNode
                )
                return TieredExecutionResult.FallbackToL2(l2)
            }

            if (shortestPath.isNotEmpty()) {
                val navResult = utgNavigator.navigateAlongPath(
                    packageName = cleanPkg,
                    path = shortestPath,
                    graph = graph,
                    activityName = activityName,
                    executeEdge = { edge -> driver.executeUtgEdge(edge) },
                    captureCurrentFingerprint = {
                        val snap = driver.captureScreenState()
                        currentState = snap
                        snap?.fingerprint
                    }
                )
                when (navResult) {
                    is UtgNavigationResult.Success -> {
                        navigatedHops = navResult.completedHops
                        if (currentState == null) {
                            currentState = driver.captureScreenState()
                        }
                    }
                    is UtgNavigationResult.Mismatch -> {
                        shortcutStore.recordOutcome(cleanPkg, shortcut.id, success = false, activityName = activityName)
                        val mismatchState = currentState?.copy(fingerprint = navResult.actualFingerprint ?: currentState?.fingerprint)
                        val l2 = buildL2FallbackContext(
                            packageName = cleanPkg,
                            failureReason = "UTG 入口导航第 ${navResult.failedHopIndex + 1} 跳失配: ${navResult.reason}",
                            screenState = mismatchState,
                            failedShortcutId = shortcut.id,
                            taskMemoryView = taskMemoryView,
                            loadedPlaybooks = loadedPlaybooks,
                            activityName = activityName,
                            preloadedGraph = graph
                        )
                        return TieredExecutionResult.FallbackToL2(l2)
                    }
                    is UtgNavigationResult.ActionFailed -> {
                        shortcutStore.recordOutcome(cleanPkg, shortcut.id, success = false, activityName = activityName)
                        val l2 = buildL2FallbackContext(
                            packageName = cleanPkg,
                            failureReason = "UTG 入口导航动作失败: ${navResult.reason}",
                            screenState = currentState,
                            failedShortcutId = shortcut.id,
                            taskMemoryView = taskMemoryView,
                            loadedPlaybooks = loadedPlaybooks,
                            activityName = activityName,
                            preloadedGraph = graph
                        )
                        return TieredExecutionResult.FallbackToL2(l2)
                    }
                    is UtgNavigationResult.Blocked -> {
                        return TieredExecutionResult.FallbackToL3(navResult.reason)
                    }
                }
            }
        }

        val nodesById = graph.nodes.associateBy { it.nodeId }
        val executedTraces = mutableListOf<RecordedTrajectoryStep>()

        for (step in orderedSteps) {
            val preState = currentState ?: driver.captureScreenState()
            val preFp = preState?.fingerprint
            val expectedNode = nodesById[step.expectedNodeId]

            if (preFp == null || expectedNode == null || !UtgFingerprintEngine.matchesExpectedNode(preFp, expectedNode)) {
                shortcutStore.recordOutcome(
                    packageName = cleanPkg,
                    shortcutId = shortcut.id,
                    success = false,
                    failedStepOrder = step.order,
                    activityName = activityName
                )
                val reason = if (expectedNode == null) {
                    "子技能 '${shortcut.id}' 第 ${step.order} 步预期前置节点 ${step.expectedNodeId} 不在 UTG 中"
                } else {
                    "子技能 '${shortcut.id}' 第 ${step.order} 步前置页面失配（预期 ${step.expectedNodeId}）"
                }
                val l2 = buildL2FallbackContext(
                    packageName = cleanPkg,
                    failureReason = reason,
                    screenState = preState,
                    failedShortcutId = shortcut.id,
                    failedStepOrder = step.order,
                    taskMemoryView = taskMemoryView,
                    loadedPlaybooks = loadedPlaybooks,
                    activityName = activityName,
                    preloadedGraph = graph
                )
                return TieredExecutionResult.FallbackToL2(l2)
            }

            val resolvedRes = ShortcutArgumentResolver.resolveStepArguments(shortcut, step, providedArgs)
            if (resolvedRes is ArgumentResolutionResult.MissingArguments) {
                return TieredExecutionResult.MissingArguments(
                    shortcutId = shortcut.id,
                    missingArgs = resolvedRes.missingArgs,
                    reason = resolvedRes.reason
                )
            }
            val resolvedStepArgs = (resolvedRes as ArgumentResolutionResult.Success).resolvedMap

            val located = ShortcutLocator.locate(
                actionType = step.actionType,
                selector = step.selector,
                declaredArgs = declaredArgs,
                resolvedStepArgs = resolvedStepArgs,
                providedArgs = providedArgs,
                a11ySnapshot = preState.a11ySnapshot,
                pixelBuffer = preState.pixelBuffer
            )
            if (located is LocatorResult.Mismatch) {
                shortcutStore.recordOutcome(
                    packageName = cleanPkg,
                    shortcutId = shortcut.id,
                    success = false,
                    failedStepOrder = step.order,
                    activityName = activityName
                )
                val l2 = buildL2FallbackContext(
                    packageName = cleanPkg,
                    failureReason = "子技能 '${shortcut.id}' 第 ${step.order} 步定位校验失败: ${located.reason}",
                    screenState = preState,
                    failedShortcutId = shortcut.id,
                    failedStepOrder = step.order,
                    taskMemoryView = taskMemoryView,
                    loadedPlaybooks = loadedPlaybooks,
                    activityName = activityName,
                    preloadedGraph = graph,
                    prematchedNode = expectedNode
                )
                return TieredExecutionResult.FallbackToL2(l2)
            }

            val target = located as LocatorResult.Located
            val dispatched = driver.executeStepAction(
                actionType = step.actionType,
                targetPoint = target.point,
                targetBox = target.box,
                endPoint = target.endPoint,
                resolvedArgs = resolvedStepArgs,
                waitMs = step.waitMs
            )
            if (!dispatched) {
                shortcutStore.recordOutcome(
                    packageName = cleanPkg,
                    shortcutId = shortcut.id,
                    success = false,
                    failedStepOrder = step.order,
                    activityName = activityName
                )
                val l2 = buildL2FallbackContext(
                    packageName = cleanPkg,
                    failureReason = "子技能 '${shortcut.id}' 第 ${step.order} 步动作执行失败",
                    screenState = preState,
                    failedShortcutId = shortcut.id,
                    failedStepOrder = step.order,
                    taskMemoryView = taskMemoryView,
                    loadedPlaybooks = loadedPlaybooks,
                    activityName = activityName,
                    preloadedGraph = graph,
                    prematchedNode = expectedNode
                )
                return TieredExecutionResult.FallbackToL2(l2)
            }

            val postState = driver.captureScreenState()
            val postFp = postState?.fingerprint
            val expectedNextNode = nodesById[step.expectedNextNodeId]
            if (postFp == null || expectedNextNode == null || !UtgFingerprintEngine.matchesExpectedNode(postFp, expectedNextNode)) {
                shortcutStore.recordOutcome(
                    packageName = cleanPkg,
                    shortcutId = shortcut.id,
                    success = false,
                    failedStepOrder = step.order,
                    activityName = activityName
                )
                val reason = if (expectedNextNode == null) {
                    "子技能 '${shortcut.id}' 第 ${step.order} 步预期后置节点 ${step.expectedNextNodeId} 不在 UTG 中"
                } else {
                    "子技能 '${shortcut.id}' 第 ${step.order} 步后置跳转校验失配（未到达 ${step.expectedNextNodeId}），已立即中止后续步骤"
                }
                val l2 = buildL2FallbackContext(
                    packageName = cleanPkg,
                    failureReason = reason,
                    screenState = postState,
                    failedShortcutId = shortcut.id,
                    failedStepOrder = step.order,
                    taskMemoryView = taskMemoryView,
                    loadedPlaybooks = loadedPlaybooks,
                    activityName = activityName,
                    preloadedGraph = graph
                )
                return TieredExecutionResult.FallbackToL2(l2)
            }

            executedTraces += RecordedTrajectoryStep(
                stepIndex = executedTraces.size + 1,
                beforeNodeId = step.expectedNodeId,
                afterNodeId = step.expectedNextNodeId,
                actionType = step.actionType,
                selector = step.selector,
                waitMs = step.waitMs
            )
            currentState = postState
        }

        shortcutStore.recordOutcome(
            packageName = cleanPkg,
            shortcutId = shortcut.id,
            success = true,
            activityName = activityName
        )
        return TieredExecutionResult.L1Success(
            shortcutId = shortcut.id,
            executedSteps = orderedSteps.size,
            navigatedHops = navigatedHops,
            finalNodeId = orderedSteps.last().expectedNextNodeId,
            executedTraces = executedTraces,
            finalState = currentState
        )
    }

    fun buildL2FallbackContext(
        packageName: String,
        failureReason: String,
        screenState: ScreenStateSnapshot?,
        failedShortcutId: String? = null,
        failedStepOrder: Int? = null,
        taskMemoryView: TaskMemoryView? = null,
        loadedPlaybooks: Map<String, String> = emptyMap(),
        activityName: String = screenState?.activityName.orEmpty(),
        preloadedGraph: UtgGraph? = null,
        prematchedNode: UtgNode? = null
    ): L2FallbackContext {
        val cleanPkg = packageName.trim()
        val isSensitive = cleanPkg.isEmpty() ||
            SensitiveAppBlacklist.isSensitive(cleanPkg, activityName, blacklistProvider())
        if (isSensitive) {
            return L2FallbackContext(failureReason = failureReason)
        }

        val graph = preloadedGraph ?: utgStore.loadGraph(cleanPkg, activityName)
        val currentNode = prematchedNode ?: screenState?.fingerprint?.let { fp ->
            utgStore.findBestMatchingNode(graph.nodes, fp)
        }
        val nodesById = graph.nodes.associateBy { it.nodeId }
        val outgoingHints = if (currentNode != null) {
            graph.edges
                .filter { it.fromId == currentNode.nodeId && !it.shouldPruneZombie() }
                .sortedByDescending { it.successRate }
                .take(MAX_OUTGOING_EDGE_HINTS)
                .map { edge ->
                    UtgOutgoingEdgeHint.fromEdge(
                        edge = edge,
                        targetSummary = nodesById[edge.toId]?.summary.orEmpty()
                    )
                }
        } else {
            emptyList()
        }

        val tips = taskMemoryView?.tips?.takeIf { it.isNotEmpty() }
            ?: appMemoryStore?.readTips(cleanPkg).orEmpty()

        val playbookHints = buildList {
            loadedPlaybooks.forEach { (docId, content) ->
                add("[$docId] ${content.replace('\n', ' ').take(200)}")
            }
            if (isEmpty() && taskMemoryView != null) {
                taskMemoryView.topEntries.take(3).forEach { entry ->
                    add("[${entry.docId}] ${entry.title}: ${entry.summary}")
                }
            }
            if (isEmpty() && appMemoryStore != null) {
                appMemoryStore.readFullIndexEntries(cleanPkg, blacklistProvider(), activityName)
                    .take(3)
                    .forEach { entry ->
                        add("[${entry.docId}] ${entry.title}: ${entry.summary}")
                    }
            }
        }

        return L2FallbackContext(
            failureReason = failureReason,
            failedShortcutId = failedShortcutId,
            failedStepOrder = failedStepOrder,
            currentNodeId = currentNode?.nodeId,
            currentNodeSummary = currentNode?.summary.orEmpty(),
            utgOutgoingHints = outgoingHints,
            tips = tips,
            playbookHints = playbookHints
        )
    }

    companion object {
        private const val MAX_OUTGOING_EDGE_HINTS = 8
    }
}
