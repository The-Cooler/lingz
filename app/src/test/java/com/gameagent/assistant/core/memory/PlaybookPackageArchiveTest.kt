package com.gameagent.assistant.core.memory

import com.gameagent.assistant.core.memory.PrivacySanitizer.PrivacyCategory
import com.gameagent.assistant.core.shortcut.ShortcutDefinition
import com.gameagent.assistant.core.shortcut.ShortcutLibrary
import com.gameagent.assistant.core.shortcut.ShortcutSelector
import com.gameagent.assistant.core.shortcut.ShortcutStep
import com.gameagent.assistant.core.shortcut.ShortcutStore
import com.gameagent.assistant.core.utg.UtgEdge
import com.gameagent.assistant.core.utg.UtgGraph
import com.gameagent.assistant.core.utg.UtgNode
import com.gameagent.assistant.core.utg.UtgRenderMode
import com.gameagent.assistant.core.utg.UtgSelector
import com.gameagent.assistant.core.utg.UtgStore
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class PlaybookPackageArchiveTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    @Test
    fun export_blocksAllSensitiveCategoriesWithExactFileNameAndLineNumber_andWritesZeroBytes() {
        val rootDir = tempFolder.newFolder("memory_export_blocked")
        val pkg = "com.example.game"
        val appDir = File(rootDir, pkg).apply { mkdirs() }
        val playbooksDir = File(appDir, "playbooks").apply { mkdirs() }

        File(appDir, "meta.json").writeText(
            json.encodeToString(AppMemoryMeta(packageName = pkg, appDisplayName = "测试游戏")),
            Charsets.UTF_8
        )
        File(appDir, "overview.md").writeText(
            "第一行正常布局说明\n第二行包含邮箱 player.vip@example.com\n第三行包含身份证 11010119900307123X",
            Charsets.UTF_8
        )
        File(appDir, "tips.md").writeText(
            "- 正常避坑提示：先关闭弹窗\n- 联系电话 13812345678 不要泄露\n- 银行卡号 6222021234567890128 需核对",
            Charsets.UTF_8
        )
        File(appDir, "index.json").writeText(
            json.encodeToString(
                AppMemoryIndex(
                    entries = listOf(
                        PlaybookIndexEntry(
                            docId = "login_flow",
                            title = "登录流程",
                            summary = "按步骤完成登录",
                            updatedAt = 1000L
                        )
                    )
                )
            ),
            Charsets.UTF_8
        )
        File(playbooksDir, "login_flow.md").writeText(
            "1. 打开登录页\n2. 填入密钥 ${"sk-"}AbCdEfGhIjKlMnOpQrStUvWxYz123456\n3. 输入短信验证码 492817 并点击确认",
            Charsets.UTF_8
        )

        val archive = PlaybookPackageArchive(rootDir)
        val outputZip = File(tempFolder.root, "blocked_should_not_exist.zip")
        val baos = ByteArrayOutputStream()
        val result = archive.exportToZip(pkg, baos)

        assertTrue(result is PlaybookExportResult.PrivacyBlocked)
        assertEquals(0, baos.size())
        assertFalse(outputZip.exists())

        val findings = (result as PlaybookExportResult.PrivacyBlocked).findings
        assertTrue(findings.any { it.fileName == "overview.md" && it.lineNumber == 2 && it.category == PrivacyCategory.EMAIL })
        assertTrue(findings.any { it.fileName == "overview.md" && it.lineNumber == 3 && it.category == PrivacyCategory.ID_CARD })
        assertTrue(findings.any { it.fileName == "tips.md" && it.lineNumber == 2 && it.category == PrivacyCategory.PHONE_NUMBER })
        assertTrue(findings.any { it.fileName == "tips.md" && it.lineNumber == 3 && it.category == PrivacyCategory.BANK_CARD })
        assertTrue(findings.any { it.fileName == "playbooks/login_flow.md" && it.lineNumber == 2 && it.category == PrivacyCategory.API_KEY })
        assertTrue(findings.any { it.fileName == "playbooks/login_flow.md" && it.lineNumber == 3 && it.category == PrivacyCategory.VERIFICATION_CODE })
    }

    @Test
    fun exportAndColdStartImport_roundTripsFullMemoryWithoutSnapshotsAndNotifiesStores() {
        val sourceRoot = tempFolder.newFolder("source_mem")
        val targetRoot = tempFolder.newFolder("target_mem")
        val pkg = "com.miHoYo.GenshinImpact"

        populateSampleMemory(
            rootDir = sourceRoot,
            packageName = pkg,
            displayName = "原神",
            overview = "主界面右上角为活动与邮件入口，底部为角色与背包。",
            tips = listOf("切图后先等待 1 秒加载动画结束", "弹出公告先点右上角关闭"),
            playbooks = listOf(
                Triple("daily_mail", "领取每日邮件", "点击邮箱并一键领取") to "1. 点击右上角信封图标\n2. 点击左下角全部领取",
                Triple("claim_reward", "领取委托奖励", "找凯瑟琳领每日委托") to "1. 传送到冒险家协会\n2. 点击领取每日委托奖励"
            ),
            includeSnapshot = true
        )

        val sourceArchive = PlaybookPackageArchive(sourceRoot)
        val suggested = sourceArchive.suggestedExportFileName(pkg, "原神 / 国服")
        assertTrue(suggested.startsWith("lingzhi-playbook-"))
        assertTrue(suggested.endsWith(".zip"))
        assertFalse(suggested.contains("/"))

        val zipBytesOut = ByteArrayOutputStream()
        val exportRes = sourceArchive.exportToZip(pkg, zipBytesOut)
        assertTrue("Expected clean export without false positive on UTG hex hashes, got $exportRes", exportRes is PlaybookExportResult.Success)
        val exportedZipBytes = zipBytesOut.toByteArray()
        assertTrue(exportedZipBytes.isNotEmpty())

        // 验证压缩包内绝不包含 snapshots/ 目录
        val entryNames = readZipEntryNames(exportedZipBytes)
        assertTrue(entryNames.none { it.startsWith("snapshots") })
        assertTrue("meta.json" in entryNames)
        assertTrue("index.json" in entryNames)
        assertTrue("tips.md" in entryNames)
        assertTrue("overview.md" in entryNames)
        assertTrue("utg.json" in entryNames)
        assertTrue("shortcuts.json" in entryNames)
        assertTrue("playbooks/daily_mail.md" in entryNames)
        assertTrue("playbooks/claim_reward.md" in entryNames)

        // 冷启动导入到干净目录并校验回调通知
        val targetAppStore = AppMemoryStore(targetRoot)
        val targetUtgStore = UtgStore(targetRoot)
        val targetShortcutStore = ShortcutStore(targetRoot)
        val importedCallbacks = mutableListOf<String>()
        val targetArchive = PlaybookPackageArchive(
            appMemoryRootDir = targetRoot,
            appMemoryStore = targetAppStore,
            utgStore = targetUtgStore,
            shortcutStore = targetShortcutStore,
            onPackageImported = { importedCallbacks += it }
        )

        val inspection = targetArchive.inspectZip(ByteArrayInputStream(exportedZipBytes))
        assertFalse(inspection.hasLocalConflict)
        assertEquals(pkg, inspection.packageName)
        assertEquals("原神", inspection.appDisplayName)
        assertEquals(2, inspection.playbookCount)
        assertEquals(2, inspection.tipCount)
        assertEquals(2, inspection.pageNodeCount)
        assertEquals(1, inspection.shortcutCount)

        val importRes = targetArchive.importZip(ByteArrayInputStream(exportedZipBytes))
        assertTrue(importRes is PlaybookImportResult.Imported)
        assertEquals(listOf(pkg), importedCallbacks)

        // 逐项校验落盘内容完全一致
        assertEquals(
            "主界面右上角为活动与邮件入口，底部为角色与背包。",
            targetAppStore.readOverview(pkg)
        )
        assertEquals(
            listOf("切图后先等待 1 秒加载动画结束", "弹出公告先点右上角关闭"),
            targetAppStore.readTips(pkg)
        )
        val loadedDocs = targetAppStore.readPlaybooks(pkg, listOf("daily_mail", "claim_reward"))
        assertEquals("1. 点击右上角信封图标\n2. 点击左下角全部领取", loadedDocs["daily_mail"])
        assertEquals("1. 传送到冒险家协会\n2. 点击领取每日委托奖励", loadedDocs["claim_reward"])
        assertEquals(2, targetUtgStore.loadGraph(pkg).nodes.size)
        assertEquals(1, targetShortcutStore.listShortcuts(pkg).size)
    }

    @Test
    fun import_blocksZipSlipWhitelistBombAndSchemaQuotaViolations_withPlainErrorsAndCleanStaging() {
        val rootDir = tempFolder.newFolder("security_mem")
        val archive = PlaybookPackageArchive(rootDir)

        // 1. Zip Slip 路径穿越包
        val zipSlipBytes = buildRawZip(
            "../evil.txt" to "pwned",
            "meta.json" to json.encodeToString(AppMemoryMeta(packageName = "com.example.safe"))
        )
        assertRejectedCleanly(archive, rootDir, zipSlipBytes, "Zip Slip")

        // 2. 绝对路径 / 反斜杠路径穿越包
        val absZipBytes = buildRawZip(
            "/etc/passwd" to "root",
            "meta.json" to json.encodeToString(AppMemoryMeta(packageName = "com.example.safe"))
        )
        assertRejectedCleanly(archive, rootDir, absZipBytes, "absolute path")

        // 3. 非法文件白名单违规包（图片 / 可执行文件 / 隐藏文件）
        val imageViolationZip = buildRawZip(
            "meta.json" to json.encodeToString(AppMemoryMeta(packageName = "com.example.safe")),
            "playbooks/icon.png" to "not-an-image"
        )
        assertRejectedCleanly(archive, rootDir, imageViolationZip, "image whitelist")

        val scriptViolationZip = buildRawZip(
            "meta.json" to json.encodeToString(AppMemoryMeta(packageName = "com.example.safe")),
            "install.sh" to "#!/bin/sh"
        )
        assertRejectedCleanly(archive, rootDir, scriptViolationZip, "executable whitelist")

        // 4. 超 2 MB 解压体积炸弹包
        val hugePayload = "A".repeat(2_200_000)
        val bombZip = buildRawZip(
            "meta.json" to json.encodeToString(AppMemoryMeta(packageName = "com.example.safe")),
            "playbooks/big.md" to hugePayload
        )
        assertRejectedCleanly(archive, rootDir, bombZip, "zip bomb > 2MB")

        // 5. 损坏 JSON 包
        val brokenJsonZip = buildRawZip(
            "meta.json" to "{ invalid json !!!"
        )
        assertRejectedCleanly(archive, rootDir, brokenJsonZip, "broken json")

        // 6. 超配额包（> 50 篇攻略）
        val overQuotaEntries = (1..51).map { i ->
            PlaybookIndexEntry(docId = "doc_$i", title = "标题$i", summary = "摘要$i")
        }
        val overQuotaFiles = mutableListOf(
            "meta.json" to json.encodeToString(AppMemoryMeta(packageName = "com.example.safe")),
            "index.json" to json.encodeToString(AppMemoryIndex(entries = overQuotaEntries))
        )
        (1..51).forEach { i ->
            overQuotaFiles += "playbooks/doc_$i.md" to "第 $i 篇操作步骤"
        }
        val overQuotaZip = buildRawZip(*overQuotaFiles.toTypedArray())
        assertRejectedCleanly(archive, rootDir, overQuotaZip, "over 50 playbooks")
    }

    @Test
    fun importConflict_supportsSmartMergeOverwriteWithSnapshotAndCancel() {
        val pkg = "com.example.rpg"

        // 先构建待导入的新攻略包字节流
        val incomingRoot = tempFolder.newFolder("incoming_src")
        populateSampleMemory(
            rootDir = incomingRoot,
            packageName = pkg,
            displayName = "冒险岛",
            overview = "新版界面常识（来自攻略包）",
            tips = listOf("共同避坑提示", "导入方独有提示"),
            playbooks = listOf(
                Triple("shared_newer_remote", "共同任务（导入较新）", "导入版摘要") to "导入版更新步骤",
                Triple("shared_newer_local", "共同任务（本地较新）", "旧导入摘要") to "旧导入步骤",
                Triple("remote_only", "导入独有攻略", "导入独有摘要") to "导入独有详细步骤"
            ),
            playbookTimestamps = mapOf(
                "shared_newer_remote" to 5000L,
                "shared_newer_local" to 1000L,
                "remote_only" to 3000L
            ),
            metaLastActiveAt = 5000L,
            shortcutUpdatedAt = 5000L,
            shortcutStepText = "导入版快捷文字"
        )
        val incomingZipBytes = ByteArrayOutputStream().also { out ->
            val res = PlaybookPackageArchive(incomingRoot).exportToZip(pkg, out)
            assertTrue(res is PlaybookExportResult.Success)
        }.toByteArray()

        // 场景 A：SMART_MERGE
        val mergeRoot = tempFolder.newFolder("merge_target")
        populateSampleMemory(
            rootDir = mergeRoot,
            packageName = pkg,
            displayName = "冒险岛本地",
            overview = "本地界面常识",
            tips = listOf("本地独有提示", "共同避坑提示"),
            playbooks = listOf(
                Triple("shared_newer_remote", "共同任务（本地较旧）", "本地旧摘要") to "本地旧步骤",
                Triple("shared_newer_local", "共同任务（本地较新）", "本地最新摘要") to "本地最新步骤",
                Triple("local_only", "本地独有攻略", "本地独有摘要") to "本地独有详细步骤"
            ),
            playbookTimestamps = mapOf(
                "shared_newer_remote" to 1000L,
                "shared_newer_local" to 9000L,
                "local_only" to 2000L
            ),
            metaLastActiveAt = 2000L,
            shortcutUpdatedAt = 1000L,
            shortcutStepText = "本地旧快捷文字"
        )
        val mergeStore = AppMemoryStore(mergeRoot)
        val mergeShortcutStore = ShortcutStore(mergeRoot)
        val mergeArchive = PlaybookPackageArchive(mergeRoot, mergeStore, UtgStore(mergeRoot), mergeShortcutStore)
        assertTrue(mergeArchive.inspectZip(ByteArrayInputStream(incomingZipBytes)).hasLocalConflict)

        val mergeRes = mergeArchive.importZip(
            ByteArrayInputStream(incomingZipBytes),
            PlaybookImportConflictStrategy.SMART_MERGE
        )
        assertTrue(mergeRes is PlaybookImportResult.Imported)
        val mergedDocs = mergeStore.readPlaybooks(
            pkg,
            listOf("shared_newer_remote", "shared_newer_local"),
            maxDocs = 2
        )
        assertEquals("导入版更新步骤", mergedDocs["shared_newer_remote"])
        assertEquals("本地最新步骤", mergedDocs["shared_newer_local"])
        val otherDocs = mergeStore.readPlaybooks(pkg, listOf("local_only", "remote_only"), maxDocs = 2)
        assertEquals("本地独有详细步骤", otherDocs["local_only"])
        assertEquals("导入独有详细步骤", otherDocs["remote_only"])
        assertEquals(listOf("本地独有提示", "共同避坑提示", "导入方独有提示"), mergeStore.readTips(pkg))
        assertEquals("导入版快捷文字", mergeShortcutStore.listShortcuts(pkg).first().steps.first().selector?.text)

        // 场景 B：OVERWRITE_WITH_SNAPSHOT（覆盖前强制快照备份且逐字节一致）
        val overwriteRoot = tempFolder.newFolder("overwrite_target")
        populateSampleMemory(
            rootDir = overwriteRoot,
            packageName = pkg,
            displayName = "冒险岛旧版",
            overview = "旧版界面常识",
            tips = listOf("旧版提示A"),
            playbooks = listOf(
                Triple("old_only", "旧版独有攻略", "旧版摘要") to "旧版步骤正文"
            ),
            playbookTimestamps = mapOf("old_only" to 9000L),
            includeSnapshot = true
        )
        val appDir = File(overwriteRoot, pkg)
        val originalBytesByRelPath = mapOf(
            "meta.json" to File(appDir, "meta.json").readBytes(),
            "index.json" to File(appDir, "index.json").readBytes(),
            "tips.md" to File(appDir, "tips.md").readBytes(),
            "overview.md" to File(appDir, "overview.md").readBytes(),
            "utg.json" to File(appDir, "utg.json").readBytes(),
            "shortcuts.json" to File(appDir, "shortcuts.json").readBytes(),
            "playbooks/old_only.md" to File(appDir, "playbooks/old_only.md").readBytes()
        )

        val overwriteStore = AppMemoryStore(overwriteRoot)
        val overwriteArchive = PlaybookPackageArchive(overwriteRoot, overwriteStore)
        val overwriteRes = overwriteArchive.importZip(
            ByteArrayInputStream(incomingZipBytes),
            PlaybookImportConflictStrategy.OVERWRITE_WITH_SNAPSHOT
        ) as PlaybookImportResult.Imported

        val snapshotDir = overwriteRes.snapshotDir
        assertNotNull(snapshotDir)
        assertTrue(snapshotDir!!.isDirectory)
        assertTrue(snapshotDir.name.startsWith("v"))
        assertFalse(File(snapshotDir, "snapshots").exists())
        originalBytesByRelPath.forEach { (relPath, expectedBytes) ->
            val snapFile = File(snapshotDir, relPath)
            assertTrue("Snapshot missing $relPath", snapFile.isFile)
            assertTrue("Snapshot byte mismatch for $relPath", expectedBytes.contentEquals(snapFile.readBytes()))
        }
        // 新包已生效且旧独有文件已清理
        assertFalse(File(appDir, "playbooks/old_only.md").exists())
        assertEquals("新版界面常识（来自攻略包）", overwriteStore.readOverview(pkg))
        assertEquals(listOf("共同避坑提示", "导入方独有提示"), overwriteStore.readTips(pkg))

        // 场景 C：CANCEL（本机数据原样不变）
        val cancelRoot = tempFolder.newFolder("cancel_target")
        populateSampleMemory(
            rootDir = cancelRoot,
            packageName = pkg,
            displayName = "不可改动",
            overview = "保持不变",
            tips = listOf("保持不变提示"),
            playbooks = listOf(Triple("keep_doc", "保留攻略", "保留摘要") to "保留正文")
        )
        val cancelBefore = File(cancelRoot, "$pkg/overview.md").readBytes()
        val cancelArchive = PlaybookPackageArchive(cancelRoot)
        val cancelRes = cancelArchive.importZip(
            ByteArrayInputStream(incomingZipBytes),
            PlaybookImportConflictStrategy.CANCEL
        )
        assertTrue(cancelRes is PlaybookImportResult.Cancelled)
        assertTrue(cancelBefore.contentEquals(File(cancelRoot, "$pkg/overview.md").readBytes()))
        assertFalse(File(cancelRoot, "$pkg/playbooks/remote_only.md").exists())
    }

    private fun assertRejectedCleanly(
        archive: PlaybookPackageArchive,
        rootDir: File,
        zipBytes: ByteArray,
        label: String
    ) {
        val thrown = try {
            archive.importZip(ByteArrayInputStream(zipBytes), PlaybookImportConflictStrategy.SMART_MERGE)
            null
        } catch (err: PlaybookArchiveException) {
            err
        }
        assertNotNull("Expected rejection for $label", thrown)
        val msg = thrown!!.message.orEmpty()
        assertFalse("Technical jargon leaked in '$msg'", BANNED_JARGON.any { msg.contains(it, ignoreCase = true) })
        val stagingLeftovers = rootDir.listFiles { f -> f.name.startsWith(".import_staging_") }.orEmpty()
        assertTrue("Staging dir not cleaned up for $label", stagingLeftovers.isEmpty())
    }

    private fun buildRawZip(vararg entries: Pair<String, String>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            entries.forEach { (name, content) ->
                zos.putNextEntry(ZipEntry(name))
                zos.write(content.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun readZipEntryNames(zipBytes: ByteArray): List<String> {
        val names = mutableListOf<String>()
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                names += entry.name
                zis.closeEntry()
            }
        }
        return names
    }

    private fun populateSampleMemory(
        rootDir: File,
        packageName: String,
        displayName: String,
        overview: String,
        tips: List<String>,
        playbooks: List<Pair<Triple<String, String, String>, String>>,
        playbookTimestamps: Map<String, Long> = emptyMap(),
        metaLastActiveAt: Long = 2000L,
        shortcutUpdatedAt: Long = 2000L,
        shortcutStepText: String = "领取",
        includeSnapshot: Boolean = false
    ) {
        val appDir = File(rootDir, packageName).apply { mkdirs() }
        val playbooksDir = File(appDir, "playbooks").apply { mkdirs() }
        File(appDir, "meta.json").writeText(
            json.encodeToString(
                AppMemoryMeta(
                    packageName = packageName,
                    appDisplayName = displayName,
                    renderMode = "GAME_CANVAS",
                    lastActiveAt = metaLastActiveAt,
                    memoryEnabled = true
                )
            ),
            Charsets.UTF_8
        )
        File(appDir, "overview.md").writeText(overview, Charsets.UTF_8)
        File(appDir, "tips.md").writeText(tips.joinToString("\n") { "- $it" }, Charsets.UTF_8)
        val entries = playbooks.map { (metaTriple, content) ->
            val (docId, title, summary) = metaTriple
            File(playbooksDir, "$docId.md").writeText(content, Charsets.UTF_8)
            PlaybookIndexEntry(
                docId = docId,
                title = title,
                summary = summary,
                keywords = listOf(title),
                updatedAt = playbookTimestamps[docId] ?: 1000L,
                lastUsedAt = playbookTimestamps[docId] ?: 1000L
            )
        }
        File(appDir, "index.json").writeText(
            json.encodeToString(AppMemoryIndex(entries = entries)),
            Charsets.UTF_8
        )
        // 包含真实 64 位十六进制 SHA-256 structureId/stateId 验证不会误报 API Key
        val utgGraph = UtgGraph(
            packageName = packageName,
            nodes = listOf(
                UtgNode(
                    nodeId = "n_home",
                    structureId = "9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08",
                    stateId = "4a7d1ed414474e4033ac29ccb8653d9b1234567890abcdef1234567890abcdef",
                    renderMode = UtgRenderMode.A11Y_TREE,
                    summary = "主界面"
                ),
                UtgNode(
                    nodeId = "n_mail",
                    structureId = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
                    stateId = "8c6976e5b5410415bde908bd4dee15dfb167a9c873fc4bb8a81f6f2ab448a918",
                    renderMode = UtgRenderMode.A11Y_TREE,
                    summary = "邮箱界面"
                )
            ),
            edges = listOf(
                UtgEdge(
                    fromId = "n_home",
                    toId = "n_mail",
                    actionType = "tap",
                    selector = UtgSelector(normCenter = listOf(0.85f, 0.12f), text = "邮箱")
                )
            )
        )
        File(appDir, "utg.json").writeText(json.encodeToString(utgGraph), Charsets.UTF_8)

        val shortcutLib = ShortcutLibrary(
            packageName = packageName,
            shortcuts = listOf(
                ShortcutDefinition(
                    id = "sc_claim",
                    name = "一键领取",
                    steps = listOf(
                        ShortcutStep(
                            order = 1,
                            expectedNodeId = "n_mail",
                            actionType = "tap",
                            selector = ShortcutSelector(
                                normCenter = listOf(0.2f, 0.85f),
                                text = shortcutStepText
                            ),
                            expectedNextNodeId = "n_home"
                        )
                    ),
                    updatedAt = shortcutUpdatedAt,
                    lastUsedAt = shortcutUpdatedAt
                )
            )
        )
        File(appDir, "shortcuts.json").writeText(json.encodeToString(shortcutLib), Charsets.UTF_8)

        if (includeSnapshot) {
            val snapDir = File(appDir, "snapshots/v100").apply { mkdirs() }
            File(snapDir, "legacy.txt").writeText("should-never-be-exported", Charsets.UTF_8)
        }
    }

    companion object {
        private val BANNED_JARGON = listOf(
            "Zip Slip",
            "JSON Schema",
            "UTG",
            "dHash",
            "BFS",
            "Working Notes",
            "hitCount",
            "failCount",
            "\u81ea\u52a8\u7cbe\u7075"
        )
    }
}
