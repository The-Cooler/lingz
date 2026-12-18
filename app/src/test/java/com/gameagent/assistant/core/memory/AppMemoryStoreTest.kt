package com.gameagent.assistant.core.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AppMemoryStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun perAppIsolation_top20PrefilterAndTwoStepReadPlaybookMax2() {
        val rootDir = tempFolder.newFolder("app_memory")
        val store = AppMemoryStore(rootDir)
        val pkgA = "com.example.gamea"
        val pkgB = "com.example.gameb"

        // 为应用 A 写入 25 篇攻略（其中包含邮箱/领奖相关攻略）
        val gameAPlaybooks = (1..25).map { idx ->
            val isMail = idx == 23 || idx == 24
            PlaybookUpsertItem(
                docId = if (isMail) "mail_reward_$idx" else "stage_guide_$idx",
                title = if (isMail) "领取每日邮件奖励$idx" else "普通关卡攻略$idx",
                summary = if (isMail) "进入信箱一键领取每日奖励的详细操作步骤超长截断测试文本一二三" else "第${idx}关常规操作摘要",
                keywords = if (isMail) listOf("邮箱", "领奖") else listOf("关卡", "挑战"),
                content = if (isMail) "邮件攻略正文第${idx}篇：1. 点击信封 2. 点击一键领取" else "关卡正文$idx"
            )
        }
        store.upsert(
            packageName = pkgA,
            request = AppMemoryUpsertRequest(
                appDisplayName = "测试手游A",
                overviewUpdate = "主界面右上角有信封和设置按钮",
                addOrUpdateTips = listOf("进入邮箱前先关闭活动弹窗"),
                playbookUpserts = gameAPlaybooks,
                timestampMs = 10_000L
            )
        )

        // 为应用 B 写入独立记忆
        store.upsert(
            packageName = pkgB,
            request = AppMemoryUpsertRequest(
                appDisplayName = "测试应用B",
                overviewUpdate = "应用B专属布局",
                addOrUpdateTips = listOf("应用B专属避坑提示"),
                playbookUpserts = listOf(
                    PlaybookUpsertItem(
                        docId = "appb_secret_doc",
                        title = "应用B专属攻略",
                        summary = "应用B专属摘要",
                        content = "应用B专属步骤"
                    )
                ),
                timestampMs = 20_000L
            )
        )

        // 1. 进入应用 A 时跨应用 0 泄露 + Top-20 截断 + 单条摘要 <= 30 字 + 不提前加载 playbooks 正文
        val viewA = store.buildTaskMemoryView(pkgA, "帮我去领邮件奖励")
        assertNotNull(viewA)
        viewA!!
        assertEquals(20, viewA.topEntries.size)
        assertTrue(viewA.topEntries.any { it.docId == "mail_reward_23" })
        assertTrue(viewA.topEntries.any { it.docId == "mail_reward_24" })
        viewA.topEntries.forEach { entry ->
            assertTrue("Summary must be <= 30 chars, got ${entry.summary.length}", entry.summary.length <= 30)
        }
        val initialPrompt = viewA.toPromptContext()
        assertFalse(initialPrompt.contains("应用B专属"))
        assertFalse(initialPrompt.contains("appb_secret_doc"))
        assertFalse(initialPrompt.contains("邮件攻略正文第23篇"))

        // 2. 第 2 步 read_playbook 按需加载最多 2 篇，且无法读取跨应用文档
        val loaded = store.readPlaybooks(pkgA, listOf("mail_reward_23", "mail_reward_24", "stage_guide_1", "appb_secret_doc"))
        assertEquals(2, loaded.size)
        assertTrue(loaded.containsKey("mail_reward_23"))
        assertTrue(loaded.containsKey("mail_reward_24"))
        assertFalse(loaded.containsKey("appb_secret_doc"))

        // 3. 物理目录按 packageName 隔离
        assertTrue(File(rootDir, "$pkgA/index.json").isFile)
        assertTrue(File(rootDir, "$pkgB/index.json").isFile)
    }

    @Test
    fun subsetViewIsolation_upsertNeverOverwritesUnselectedPlaybooksOnDisk() {
        val rootDir = tempFolder.newFolder("app_memory_isolation")
        val store = AppMemoryStore(rootDir)
        val pkg = "com.example.isolation"

        val initialDocs = (1..28).map { i ->
            PlaybookUpsertItem(
                docId = "doc_$i",
                title = "攻略$i",
                summary = "摘要$i",
                keywords = listOf("任务$i"),
                content = "原始内容_$i"
            )
        }
        store.upsert(
            packageName = pkg,
            request = AppMemoryUpsertRequest(
                addOrUpdateTips = listOf("原有提示1", "原有提示2"),
                playbookUpserts = initialDocs,
                timestampMs = 1000L
            )
        )

        // 任务开始获取筛选后的 Top-20 只读视图（未选中其余 8 篇）
        val taskView = store.buildTaskMemoryView(pkg, "任务1")!!
        assertEquals(20, taskView.topEntries.size)

        // 任务结束仅对 doc_1 执行增量 Upsert，必须保留磁盘上其余 27 篇未选中记忆！
        store.upsert(
            packageName = pkg,
            request = AppMemoryUpsertRequest(
                addOrUpdateTips = listOf("新增提示3"),
                playbookUpserts = listOf(
                    PlaybookUpsertItem(
                        docId = "doc_1",
                        title = "攻略1新版",
                        summary = "摘要1新版",
                        content = "更新后内容_1"
                    )
                ),
                timestampMs = 2000L
            )
        )

        val fullAfter = store.readFullIndexEntries(pkg)
        assertEquals(28, fullAfter.size)
        for (i in 2..28) {
            assertTrue("Unselected doc_$i must survive upsert", fullAfter.any { it.docId == "doc_$i" })
            val fileContent = File(rootDir, "$pkg/playbooks/doc_$i.md").readText(Charsets.UTF_8)
            assertEquals("原始内容_$i", fileContent)
        }
        assertEquals("更新后内容_1", File(rootDir, "$pkg/playbooks/doc_1.md").readText(Charsets.UTF_8))
        assertEquals(3, store.readTips(pkg).size)
    }

    @Test
    fun hardQuotasAndLruLowHitEviction_enforcesBoundsAndDeletesEvictedFiles() {
        val rootDir = tempFolder.newFolder("app_memory_quota")
        val store = AppMemoryStore(rootDir)
        val pkg = "com.example.quota"

        // 先写入 50 篇（验证单篇 <= 500 字、overview <= 400 字、tips <= 15 条且总长 <= 800 字）
        val fiftyDocs = (1..50).map { i ->
            PlaybookUpsertItem(
                docId = "p_$i",
                title = "流程$i",
                summary = "摘要$i",
                content = "步".repeat(650) + "_$i"
            )
        }
        val manyTips = (1..20).map { i -> "避坑规则编号${i}_" + "长".repeat(55) }
        store.upsert(
            packageName = pkg,
            request = AppMemoryUpsertRequest(
                overviewUpdate = "界面".repeat(260),
                addOrUpdateTips = manyTips,
                playbookUpserts = fiftyDocs,
                timestampMs = 10_000L
            )
        )

        assertEquals(400, store.readOverview(pkg).length)
        val savedTips = store.readTips(pkg)
        assertTrue(savedTips.size <= 15)
        assertTrue(File(rootDir, "$pkg/tips.md").readText(Charsets.UTF_8).length <= 800)
        assertEquals(50, store.readFullIndexEntries(pkg).size)
        assertEquals(500, File(rootDir, "$pkg/playbooks/p_1.md").readText(Charsets.UTF_8).length)

        // 让 p_2..p_50 拥有命中记录或更新时间戳，使 p_1 成为最旧且最低命中的条目
        store.recordPlaybookOutcome(
            packageName = pkg,
            docIds = (2..50).map { "p_$it" },
            success = true,
            timestampMs = 20_000L
        )

        // 插入第 51 篇时应触发 LRU + 低命中率淘汰 p_1，总篇数保持 50 且磁盘文件同步删除
        val upsertResult = store.upsert(
            packageName = pkg,
            request = AppMemoryUpsertRequest(
                playbookUpserts = listOf(
                    PlaybookUpsertItem(
                        docId = "p_51",
                        title = "最新攻略51",
                        summary = "最新摘要51",
                        content = "最新步骤51"
                    )
                ),
                timestampMs = 30_000L
            )
        )
        assertEquals(listOf("p_1"), upsertResult.evictedDocIds)
        val afterEntries = store.readFullIndexEntries(pkg)
        assertEquals(50, afterEntries.size)
        assertFalse(afterEntries.any { it.docId == "p_1" })
        assertTrue(afterEntries.any { it.docId == "p_51" })
        assertFalse(File(rootDir, "$pkg/playbooks/p_1.md").exists())
        assertTrue(File(rootDir, "$pkg/playbooks/p_51.md").isFile)
    }

    @Test
    fun consecutiveFailures_marksNeedsRevisionAndHealsInPlaceOnSuccess() {
        val rootDir = tempFolder.newFolder("app_memory_revision")
        val store = AppMemoryStore(rootDir)
        val pkg = "com.example.revision"

        store.upsert(
            packageName = pkg,
            request = AppMemoryUpsertRequest(
                playbookUpserts = listOf(
                    PlaybookUpsertItem(
                        docId = "claim_daily",
                        title = "领取日常奖励",
                        summary = "点活动再点领取",
                        content = "旧版失效步骤"
                    )
                ),
                timestampMs = 1000L
            )
        )

        repeat(2) { idx ->
            store.recordPlaybookOutcome(pkg, listOf("claim_daily"), success = false, timestampMs = 2000L + idx)
            val entry = store.readFullIndexEntries(pkg).single()
            assertFalse("2 failures must not mark needsRevision yet", entry.needsRevision)
        }

        store.recordPlaybookOutcome(pkg, listOf("claim_daily"), success = false, timestampMs = 3000L)
        val marked = store.readFullIndexEntries(pkg).single()
        assertEquals(3, marked.failCount)
        assertTrue(marked.needsRevision)

        // 下次成功原地覆写清洗，failCount 清零且 needsRevision 恢复 false
        store.upsert(
            packageName = pkg,
            request = AppMemoryUpsertRequest(
                playbookUpserts = listOf(
                    PlaybookUpsertItem(
                        docId = "claim_daily",
                        title = "领取日常奖励",
                        summary = "新版：先点福利再领",
                        content = "新版可靠步骤"
                    )
                ),
                timestampMs = 4000L
            )
        )
        val healed = store.readFullIndexEntries(pkg).single()
        assertEquals(0, healed.failCount)
        assertFalse(healed.needsRevision)
        assertEquals("新版可靠步骤", File(rootDir, "$pkg/playbooks/claim_daily.md").readText(Charsets.UTF_8))
    }

    @Test
    fun blacklistAndSingleAppToggleAndPathTraversal_areStrictlyEnforced() {
        val rootDir = tempFolder.newFolder("app_memory_security")
        val store = AppMemoryStore(rootDir)

        // 1. 敏感黑名单拦截读写
        val blockedUpsert = store.upsert(
            packageName = "com.eg.android.AlipayGphone",
            request = AppMemoryUpsertRequest(
                overviewUpdate = "支付宝布局",
                addOrUpdateTips = listOf("不要记录"),
                playbookUpserts = listOf(PlaybookUpsertItem("pay", "支付", "摘要", content = "步骤"))
            )
        )
        assertTrue(blockedUpsert.skipped)
        assertNull(store.buildTaskMemoryView("com.eg.android.AlipayGphone", "付款"))
        assertFalse(File(rootDir, "com.eg.android.AlipayGphone").exists())

        // 2. 单应用开关关闭后停止读写
        val pkg = "com.example.toggle"
        store.upsert(
            packageName = pkg,
            request = AppMemoryUpsertRequest(
                playbookUpserts = listOf(PlaybookUpsertItem("guide", "攻略", "摘要", content = "正文"))
            )
        )
        store.setMemoryEnabled(pkg, enabled = false)
        assertNull(store.buildTaskMemoryView(pkg, "攻略"))
        assertTrue(store.readPlaybooks(pkg, listOf("guide")).isEmpty())
        val disabledUpsert = store.upsert(
            packageName = pkg,
            request = AppMemoryUpsertRequest(addOrUpdateTips = listOf("不应写入"))
        )
        assertTrue(disabledUpsert.skipped)

        // 3. 路径穿越拦截
        assertThrows(IllegalArgumentException::class.java) {
            store.buildTaskMemoryView("../outside", "test")
        }
        assertThrows(IllegalArgumentException::class.java) {
            store.readPlaybooks(pkg, listOf("../../secret"))
        }

        // 4. upsert 前置全量 docId 校验：若任一 docId 非法，必须零写入（不得半写入 meta/overview/tips/前序 playbook）
        val atomicPkg = "com.example.atomic_precheck"
        assertThrows(IllegalArgumentException::class.java) {
            store.upsert(
                packageName = atomicPkg,
                request = AppMemoryUpsertRequest(
                    appDisplayName = "原子预检测试",
                    overviewUpdate = "不应落盘的概览",
                    addOrUpdateTips = listOf("不应落盘的提示"),
                    playbookUpserts = listOf(
                        PlaybookUpsertItem("valid_first", "合法条目", "摘要", content = "不应落盘的正文"),
                        PlaybookUpsertItem("../evil_second", "非法条目", "摘要", content = "恶意内容")
                    )
                )
            )
        }
        assertFalse(
            "Pre-validation failure must leave zero partial files on disk",
            File(rootDir, atomicPkg).exists()
        )
    }
}
