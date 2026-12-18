package com.gameagent.assistant.core.shortcut

import com.gameagent.assistant.core.memory.AppMemoryStore
import com.gameagent.assistant.core.memory.AppMemoryUpsertRequest
import com.gameagent.assistant.core.memory.PlaybookUpsertItem
import com.gameagent.assistant.core.network.GroundingBox
import com.gameagent.assistant.core.utg.GameCanvasDHash
import com.gameagent.assistant.core.utg.PixelBuffer
import com.gameagent.assistant.core.utg.UtgEdge
import com.gameagent.assistant.core.utg.UtgFingerprintEngine
import com.gameagent.assistant.core.utg.UtgGraph
import com.gameagent.assistant.core.utg.UtgNavigator
import com.gameagent.assistant.core.utg.UtgNode
import com.gameagent.assistant.core.utg.UtgRenderMode
import com.gameagent.assistant.core.utg.UtgSelector
import com.gameagent.assistant.core.utg.UtgStore
import com.gameagent.assistant.service.accessibility.A11ySnapshot
import com.gameagent.assistant.service.accessibility.CompactUiElement
import com.gameagent.assistant.service.accessibility.NormalizedPoint
import com.gameagent.assistant.service.accessibility.PerceptionMode
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TieredExecutionEngineTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `L1 navigates via UTG BFS to entry and executes dynamic A11y shortcut ignoring stale index`() = runBlocking {
        val root = tempFolder.newFolder("tier_l1_a11y")
        val utgStore = UtgStore(root)
        val scStore = ShortcutStore(root)
        val memStore = AppMemoryStore(root)
        val navigator = UtgNavigator(utgStore)
        val engine = TieredExecutionEngine(scStore, utgStore, navigator, memStore)
        val pkg = "com.example.shop"

        val snapStart = a11ySnap(pkg, "HomeActivity", CompactUiElement(0, text = "商城", viewId = "btn_shop", clickable = true, bounds = listOf(100, 100, 300, 200)))
        val snapEntry = a11ySnap(
            pkg, "ShopActivity",
            CompactUiElement(0, text = "活动Banner", bounds = listOf(0, 0, 1000, 200)),
            CompactUiElement(1, text = "第2关", viewId = "item_2", clickable = true, bounds = listOf(100, 300, 400, 400)),
            CompactUiElement(2, text = "第5关", viewId = "item_stage", clickable = true, bounds = listOf(100, 500, 400, 600))
        )
        // Reordered elements at runtime! Index changed from 2 -> 0 and bounds shifted, while page stateId remains identical
        val snapEntryReordered = a11ySnap(
            pkg, "ShopActivity",
            CompactUiElement(0, text = "第5关", viewId = "item_stage", clickable = true, bounds = listOf(600, 700, 900, 800)),
            CompactUiElement(1, text = "活动Banner", bounds = listOf(0, 0, 1000, 200)),
            CompactUiElement(2, text = "第2关", viewId = "item_2", clickable = true, bounds = listOf(100, 300, 400, 400))
        )
        val snapMid = a11ySnap(pkg, "StageDetailActivity", CompactUiElement(0, text = "挑战", viewId = "btn_challenge", clickable = true, bounds = listOf(700, 800, 950, 920)))
        val snapDone = a11ySnap(pkg, "BattleActivity", CompactUiElement(0, text = "战斗中", bounds = listOf(400, 400, 600, 500)))

        val nStart = nodeFromA11y("n_start", snapStart, "首页")
        val nEntry = nodeFromA11y("n_shop", snapEntry, "副本列表")
        val nMid = nodeFromA11y("n_detail", snapMid, "关卡详情")
        val nDone = nodeFromA11y("n_battle", snapDone, "战斗中")

        utgStore.saveGraph(
            pkg,
            UtgGraph(
                packageName = pkg,
                nodes = listOf(nStart, nEntry, nMid, nDone),
                edges = listOf(
                    UtgEdge("n_start", "n_shop", "tap", UtgSelector(listOf(0.2f, 0.15f), viewId = "btn_shop"))
                )
            )
        )

        val shortcut = ShortcutDefinition(
            id = "enter_stage",
            name = "进入指定关卡",
            intentKeywords = listOf("进入", "关卡"),
            entryNodeIds = listOf("n_shop"),
            arguments = listOf("stage_name"),
            steps = listOf(
                ShortcutStep(
                    order = 1,
                    expectedNodeId = "n_shop",
                    actionType = "tap",
                    selector = ShortcutSelector(resId = "item_stage", text = "{{stage_name}}"),
                    argumentsMap = mapOf("stage" to "stage_name", "difficulty" to "普通"),
                    expectedNextNodeId = "n_detail"
                ),
                ShortcutStep(
                    order = 2,
                    expectedNodeId = "n_detail",
                    actionType = "tap",
                    selector = ShortcutSelector(resId = "btn_challenge", text = "挑战"),
                    argumentsMap = mapOf("mode" to "单人"),
                    expectedNextNodeId = "n_battle"
                )
            )
        )
        assertTrue(scStore.upsertShortcut(pkg, shortcut).saved)

        val actionPoints = mutableListOf<NormalizedPoint?>()
        val executedArgsList = mutableListOf<Map<String, String>>()
        var navHopsExecuted = 0
        var phase = 0 // 0=start -> 1=entryReordered -> 2=detail -> 3=battle

        val driver = object : ShortcutActionDriver {
            override suspend fun captureScreenState(): ScreenStateSnapshot = when (phase) {
                0 -> ScreenStateSnapshot(pkg, "HomeActivity", snapStart)
                1 -> ScreenStateSnapshot(pkg, "ShopActivity", snapEntryReordered)
                2 -> ScreenStateSnapshot(pkg, "StageDetailActivity", snapMid)
                else -> ScreenStateSnapshot(pkg, "BattleActivity", snapDone)
            }

            override suspend fun executeStepAction(
                actionType: String,
                targetPoint: NormalizedPoint?,
                targetBox: GroundingBox?,
                endPoint: NormalizedPoint?,
                resolvedArgs: Map<String, String>,
                waitMs: Long
            ): Boolean {
                actionPoints += targetPoint
                executedArgsList += resolvedArgs
                phase++
                return true
            }

            override suspend fun executeUtgEdge(edge: UtgEdge): Boolean {
                navHopsExecuted++
                phase = 1
                return true
            }
        }

        val result = engine.executeShortcut(
            packageName = pkg,
            shortcut = shortcut,
            providedArgs = mapOf("stage_name" to "第5关"),
            driver = driver,
            initialState = ScreenStateSnapshot(pkg, "HomeActivity", snapStart)
        )

        assertTrue("Expected L1Success, got $result", result is TieredExecutionResult.L1Success)
        val ok = result as TieredExecutionResult.L1Success
        assertEquals(1, navHopsExecuted)
        assertEquals(1, ok.navigatedHops)
        assertEquals(2, ok.executedSteps)
        assertEquals("n_battle", ok.finalNodeId)
        // Step 1 clicked moved element center (750, 750), NOT stale old coords (250, 550)
        assertEquals(NormalizedPoint(750, 750), actionPoints[0])
        assertEquals(NormalizedPoint(825, 860), actionPoints[1])
        assertEquals(mapOf("stage" to "第5关", "difficulty" to "普通"), executedArgsList[0])
        assertEquals(1, scStore.getShortcut(pkg, "enter_stage")!!.successCount)
    }

    @Test
    fun `L1 aborts immediately on game patchDhash occlusion without misclicking and builds L2FallbackContext`() = runBlocking {
        val root = tempFolder.newFolder("tier_l2_game")
        val utgStore = UtgStore(root)
        val scStore = ShortcutStore(root)
        val memStore = AppMemoryStore(root)
        val engine = TieredExecutionEngine(scStore, utgStore, UtgNavigator(utgStore), memStore)
        val pkg = "com.example.game"

        memStore.upsert(
            pkg,
            AppMemoryUpsertRequest(
                addOrUpdateTips = listOf("遇到限时礼包弹窗先点右上角叉号"),
                playbookUpserts = listOf(
                    PlaybookUpsertItem("daily_battle", "日常副本", "进副本领奖励", content = "先关闭活动弹窗再点出战")
                )
            )
        )

        val homeBuf = makeGameBuffer(180, 320, seed = 42, patchVariant = 1)
        val occludedBuf = makeGameBuffer(180, 320, seed = 42, patchVariant = 2) // same global background, different icon patch at (0.8, 0.8)!
        val battleBuf = makeGameBuffer(180, 320, seed = 99, patchVariant = 1)

        val fpHome = UtgFingerprintEngine.fromPixelBuffer(homeBuf, pkg, "Game")
        val fpBattle = UtgFingerprintEngine.fromPixelBuffer(battleBuf, pkg, "Game")
        val expectedPatchHex = GameCanvasDHash.patchDhash(homeBuf, 0.8f, 0.8f)

        val nHome = UtgNode("n_home", fpHome.structureId, fpHome.stateId, UtgRenderMode.GAME_CANVAS, "Game", fpHome.dhashHex, fpHome.gridDhashHex, "游戏主城")
        val nBattle = UtgNode("n_battle", fpBattle.structureId, fpBattle.stateId, UtgRenderMode.GAME_CANVAS, "Game", fpBattle.dhashHex, fpBattle.gridDhashHex, "战斗页")
        utgStore.saveGraph(
            pkg,
            UtgGraph(
                packageName = pkg,
                nodes = listOf(nHome, nBattle),
                edges = listOf(UtgEdge("n_home", "n_battle", "tap", UtgSelector(listOf(0.8f, 0.8f), patchDhash = expectedPatchHex)))
            )
        )

        val shortcut = ShortcutDefinition(
            id = "go_battle",
            name = "出战",
            entryNodeIds = listOf("n_home"),
            steps = listOf(
                ShortcutStep(
                    order = 1,
                    expectedNodeId = "n_home",
                    actionType = "tap",
                    selector = ShortcutSelector(normCenter = listOf(0.8f, 0.8f), patchDhash = expectedPatchHex),
                    expectedNextNodeId = "n_battle"
                )
            )
        )
        assertTrue(scStore.upsertShortcut(pkg, shortcut).saved)

        var clickCalls = 0
        val driver = object : ShortcutActionDriver {
            override suspend fun captureScreenState() = ScreenStateSnapshot(pkg, "Game", null, occludedBuf)
            override suspend fun executeStepAction(actionType: String, targetPoint: NormalizedPoint?, targetBox: GroundingBox?, endPoint: NormalizedPoint?, resolvedArgs: Map<String, String>, waitMs: Long): Boolean {
                clickCalls++
                return true
            }
            override suspend fun executeUtgEdge(edge: UtgEdge) = false
        }

        val res = engine.executeShortcut(
            packageName = pkg,
            shortcut = shortcut,
            driver = driver,
            initialState = ScreenStateSnapshot(pkg, "Game", null, occludedBuf)
        )

        assertEquals("Must NEVER click occluded coordinates", 0, clickCalls)
        assertTrue("Expected FallbackToL2, got $res", res is TieredExecutionResult.FallbackToL2)
        val l2 = (res as TieredExecutionResult.FallbackToL2).context
        assertTrue(l2.failureReason.contains("patchDhash"))
        assertEquals(1, l2.utgOutgoingHints.size)
        assertEquals("n_battle", l2.utgOutgoingHints.first().toNodeId)
        assertTrue(l2.tips.any { it.contains("限时礼包") })
        assertTrue(l2.playbookHints.any { it.contains("daily_battle") })
        assertEquals(1, scStore.getShortcut(pkg, "go_battle")!!.failCount)
    }

    @Test
    fun `L1 aborts immediately when expectedNextNodeId mismatches and falls back to L3 on unknown page`() = runBlocking {
        val root = tempFolder.newFolder("tier_post_and_l3")
        val utgStore = UtgStore(root)
        val scStore = ShortcutStore(root)
        val engine = TieredExecutionEngine(scStore, utgStore, UtgNavigator(utgStore))
        val pkg = "com.example.postcheck"

        val snapA = a11ySnap(pkg, "A", CompactUiElement(0, text = "下一步", clickable = true, bounds = listOf(100, 100, 300, 200)))
        val snapB = a11ySnap(pkg, "B", CompactUiElement(0, text = "确认", clickable = true, bounds = listOf(100, 100, 300, 200)))
        val snapC = a11ySnap(pkg, "C", CompactUiElement(0, text = "完成", clickable = true, bounds = listOf(100, 100, 300, 200)))
        val snapUnexpected = a11ySnap(pkg, "Error", CompactUiElement(0, text = "网络异常提示", clickable = true, bounds = listOf(100, 100, 300, 200)))

        utgStore.saveGraph(
            pkg,
            UtgGraph(
                packageName = pkg,
                nodes = listOf(
                    nodeFromA11y("n_a", snapA, "A"),
                    nodeFromA11y("n_b", snapB, "B"),
                    nodeFromA11y("n_c", snapC, "C")
                )
            )
        )

        val shortcut = ShortcutDefinition(
            id = "two_steps",
            name = "两步流程",
            entryNodeIds = listOf("n_a"),
            steps = listOf(
                ShortcutStep(1, "n_a", "tap", ShortcutSelector(text = "下一步"), expectedNextNodeId = "n_b"),
                ShortcutStep(2, "n_b", "tap", ShortcutSelector(text = "确认"), expectedNextNodeId = "n_c")
            )
        )
        assertTrue(scStore.upsertShortcut(pkg, shortcut).saved)

        var stepExecutions = 0
        val driver = object : ShortcutActionDriver {
            override suspend fun captureScreenState() = ScreenStateSnapshot(pkg, "Error", snapUnexpected)
            override suspend fun executeStepAction(actionType: String, targetPoint: NormalizedPoint?, targetBox: GroundingBox?, endPoint: NormalizedPoint?, resolvedArgs: Map<String, String>, waitMs: Long): Boolean {
                stepExecutions++
                return true
            }
            override suspend fun executeUtgEdge(edge: UtgEdge) = false
        }

        val postFailRes = engine.executeShortcut(
            packageName = pkg,
            shortcut = shortcut,
            driver = driver,
            initialState = ScreenStateSnapshot(pkg, "A", snapA)
        )
        assertEquals("Step 2 must NOT run after Step 1 expectedNextNodeId mismatch", 1, stepExecutions)
        assertTrue(postFailRes is TieredExecutionResult.FallbackToL2)
        assertEquals(1, (postFailRes as TieredExecutionResult.FallbackToL2).context.failedStepOrder)

        // Unknown page -> L3 raw VLM fallback
        val unknownSnap = a11ySnap(pkg, "BrandNewScreen", CompactUiElement(0, text = "未知页", bounds = listOf(0, 0, 100, 100)))
        val l3Res = engine.executeShortcut(
            packageName = pkg,
            shortcut = shortcut,
            driver = driver,
            initialState = ScreenStateSnapshot(pkg, "BrandNewScreen", unknownSnap)
        )
        assertTrue(l3Res is TieredExecutionResult.FallbackToL3)
    }

    private fun a11ySnap(pkg: String, act: String, vararg elements: CompactUiElement) = A11ySnapshot(
        packageName = pkg,
        activityName = "$pkg.$act",
        perceptionMode = PerceptionMode.HYBRID_A11Y_AND_VISION,
        degraded = false,
        windowCount = 1,
        elements = elements.toList()
    )

    private fun nodeFromA11y(id: String, snap: A11ySnapshot, summary: String): UtgNode {
        val fp = UtgFingerprintEngine.fromA11ySnapshot(snap)
        return UtgNode(
            nodeId = id,
            structureId = fp.structureId,
            stateId = fp.stateId,
            renderMode = UtgRenderMode.A11Y_TREE,
            activity = fp.activity,
            summary = summary
        )
    }

    private fun makeGameBuffer(w: Int, h: Int, seed: Int, patchVariant: Int): PixelBuffer {
        val pixels = IntArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val base = ((x * 7 + y * 13 + seed * 41) and 0xFF)
                val inPatch = x in (w * 72 / 100)..(w * 88 / 100) && y in (h * 72 / 100)..(h * 88 / 100)
                val v = if (inPatch) {
                    val cellX = (x * 11) / w
                    val cellY = (y * 11) / h
                    if (patchVariant == 1) {
                        if ((cellX + cellY) % 2 == 0) 240 else 20
                    } else {
                        if ((cellX + cellY) % 2 == 0) 20 else 240
                    }
                } else {
                    base
                }
                pixels[y * w + x] = (0xFF shl 24) or (v shl 16) or (((v + 50) and 0xFF) shl 8) or ((255 - v) and 0xFF)
            }
        }
        return PixelBuffer(w, h, pixels)
    }
}
