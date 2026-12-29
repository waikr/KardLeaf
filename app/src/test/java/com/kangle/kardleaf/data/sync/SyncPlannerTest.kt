package com.kangle.kardleaf.data.sync

import com.kangle.kardleaf.data.sync.Operation.*
import org.junit.Assert.*
import org.junit.Test

class SyncPlannerTest {
    private val dir = SyncStat(directory = true)
    private val file = SyncStat(1, 123)
    private val remote = SyncStat(1, 456, etag = "r")
    private val directoryRecord = SyncRecord("", "", true)

    @Test fun matchesOriginalDecisionTables() {
        // Generated with the supplied Sync Engine bidirectional.ts and mirror.ts.
        // Each 5x5 table uses missing, unchanged, changed, resized, directory on both axes.
        val tables = listOf(
            "- D D D l U A A C ! U A A C ! U C C A ! r ! ! ! A",
            "X R D D l L - D D Ll U U C C ! U U C C ! r Rr ! ! -",
            "X D D D R U C C C RU U C C C RU U C C C RU L LD LD LD -",
            "- R R R R U A A U RU U A A U RU U U U A RU r Rr Rr Rr A",
            "X R R R R U - U U RU U U U U RU U U U U RU r Rr Rr Rr -",
            "X R R R R U U U U RU U U U U RU U U U U RU r Rr Rr Rr -",
            "- D D D l L A A D Ll L A A D Ll L D D A Ll L LD LD LD A",
            "X D D D l L - D D Ll L D D D Ll L D D D Ll L LD LD LD -",
            "X D D D l L D D D Ll L D D D Ll L D D D Ll L LD LD LD -",
        )
        val codes = mapOf(UPLOAD to "U", DOWNLOAD to "D", CONFLICT to "C", REMOVE_LOCAL to "L", REMOVE_REMOTE to "R",
            CREATE_LOCAL to "l", CREATE_REMOTE to "r", ADD_RECORD to "A", REMOVE_RECORD to "X")
        fun stats(i: Int, uid: String): Stats = when (i) {
            0 -> emptyMap()
            4 -> mapOf("n" to dir)
            else -> mapOf("n" to SyncStat(if (i == 3) 2 else 1, etag = uid + if (i == 1) "" else "new"))
        }
        for ((index, table) in tables.withIndex()) {
            val rules = SyncRules(Strategy.entries[index / 3])
            val records = when (index % 3) {
                0 -> emptyMap()
                1 -> mapOf("n" to SyncRecord("l", "r"))
                else -> mapOf("n" to directoryRecord)
            }
            for ((i, expected) in table.split(" ").withIndex()) {
                val actual = try {
                    SyncPlanner.plan(stats(i / 5, "l"), stats(i % 5, "r"), records, rules)
                        .joinToString("") { codes.getValue(it.op) }.ifEmpty { "-" }
                } catch (e: IllegalStateException) {
                    if (e.message?.contains("文件和目录冲突") != true) throw e
                    "!"
                }
                // The original A cells for unverified files are intentionally stricter here.
                val safe = if (expected == "A" && i / 5 != 4 && i % 5 != 4) listOf("C", "U", "D")[index / 3] else expected
                assertEquals("table $index, local ${i / 5}, remote ${i % 5}", safe, actual)
            }
        }
    }

    @Test fun movementUsesVerifiedBytesAndKeepsNestedMoves() {
        val file = file.copy(verified = "match")
        val remote = remote.copy(verified = "match")
        val l = mapOf("a" to dir, "a/sub" to dir, "a/sub/n" to file)
        val r = mapOf("b" to dir, "b/sub" to dir, "b/sub/n" to remote)
        val b = mapOf("a" to directoryRecord, "a/sub" to directoryRecord, "a/sub/n" to SyncRecord(file, remote))
        assertEquals(listOf(
            SyncTask("b/sub/n", MOVE_LOCAL, oldKey = "a/sub/n"),
            SyncTask("b/sub", MOVE_LOCAL, true, "a/sub"),
            SyncTask("b", MOVE_LOCAL, true, "a"),
        ), SyncPlanner.plan(l, r, b))
        val renamed = SyncPlanner.plan(l, r - "b/sub/n" + ("b/sub/m" to remote), b)
        assertEquals(1, renamed.count { it.oldKey != null })
        assertTrue(renamed.any { it.op == REMOVE_LOCAL && it.directory })
        assertFalse(SyncPlanner.plan(l, r, b, detectMoves = false).any { it.oldKey != null })
    }

    @Test fun folderChangeAndProbeRules() {
        val local = mapOf("work" to dir, "work/a.md" to file, "work/b.txt" to file)
        val rules = SyncRules(expressions = "NONE work/\nBOTH /work/**/?.{md,org}")
        assertEquals(listOf(SyncTask("work", CREATE_REMOTE, true), SyncTask("work/a.md", UPLOAD)),
            SyncPlanner.plan(local, emptyMap(), emptyMap(), rules))
        assertEquals(Strategy.NONE, rules.strategy("work/deep/b.txt", false))
        assertEquals(Strategy.BOTH, rules.strategy("work/deep/a.org", false))
        assertTrue(SyncPlanner.plan(local, emptyMap(), mapOf("work" to directoryRecord)).any { it.op == CREATE_REMOTE })
        assertEquals(Strategy.NONE, SyncRules(expressions = "NONE backup[0-9].sql").strategy("a/backup2.sql", false))
    }

    @Test fun oversizedFilesAndTheirRecordsAreExcludedOnBothSides() {
        val plan = SyncPlanner.plan(mapOf("n" to file), mapOf("n" to remote.copy(size = 12)),
            mapOf("n" to SyncRecord(file, remote)), maxBytes = 10)
        assertTrue(plan.isEmpty())
    }

    @Test fun identityAndVaultExclusions() {
        assertEquals("123~1", file.uid)
        assertEquals("opaque-2", remote.copy(etag = "W/\"opaque-2\"").uid)
        for (key in listOf(".hidden-private/a", "dir/.Encrypted-secret/n.md.jenc", ".trash/n", ".KardLeaf/n.bak",
            ".KardLeaf/history/n.json", "回收站/照片.jpg", "_assets/p.png", ".obsidian/a", "node_modules/x", ".git/config")) {
            assertTrue(SyncPaths.included(key, true))
            assertEquals(Strategy.BOTH, SyncRules().strategy(key, false))
        }
        assertFalse(SyncPaths.included("dir/_assets/p.png", false))
        for (key in listOf(".kl-abc.tmp", "folder/.kardleaf-rename-123/n", ".KardLeaf/history/.n.kardleaf-record-bak",
            "n.kardleaf-s3-tmp", "n.kardleaf-sync-tmp", ".KardLeaf/records.json")) {
            assertFalse(SyncPaths.included(key, true))
        }
        assertTrue(SyncPaths.included(".KardLeaf/history/n.json", true))
        assertThrows(Exception::class.java) { decodeRecords("""{"n":{"local":"x"}}""") }
        assertThrows(Exception::class.java) { SyncPaths.validate("a/../b") }
    }

    @Test fun unfinishedConversionStopsBeforePublishingPlaintext() {
        for (path in listOf(".encrypted-work/n.md", ".trash/.Encrypted-work/sub/n.TXT", ".KardLeaf/encrypted/n.md", ".trash/.KardLeaf/encrypted/n.txt")) {
            val error = assertThrows(IllegalStateException::class.java) { SyncPaths.checkConversion(path) }
            assertEquals("分类加解密尚未完成，请完成转换后再同步", syncError(error))
        }
        for (path in listOf(".encrypted-work/n.md.jenc", ".KardLeaf/encrypted/n.md.jenc", ".encrypted-work/p.png", ".hidden-work/n.md", "n.md")) {
            SyncPaths.checkConversion(path)
        }
    }

    @Test fun compactLogKeepsEachPhaseAndDetailedLogKeepsRequestsAndProgress() {
        SyncLog.clear()
        SyncLog.emit("扫描", true, false, started = monotonicMs())
        SyncLog.emit("上传 1/3", true, false)
        SyncLog.emit("PUT · HTTP 200", true, false, summary = null)
        SyncLog.emit("上传 2/3", true, false, progress = true)
        SyncLog.emit("下载 3/3", true, false, progress = true)
        assertEquals(listOf("下载 3/3", "上传 2/3", "扫描"), SyncLog.snapshot().map { it.substringAfter("  ") })
        assertEquals(5, SyncLog.snapshot(true).size)
        assertTrue(SyncLog.snapshot(true).last().endsWith("ms"))
        SyncLog.clear()
        assertTrue(SyncLog.snapshot(true).isEmpty())
        assertTrue(SyncLog.snapshot().isEmpty())
    }

    @Test fun noticesAreBoundedAndNeverIncludeUnexpectedExceptionMessages() {
        val secret = "私密笔记和密码"
        val errors = listOf(IllegalStateException(secret), java.io.IOException(secret), S3HttpException(403, secret, secret))
        errors.forEach { assertFalse(syncError(it).contains(secret)) }
        SyncLog.clear()
        repeat(4105) { SyncLog.emit("已完成 $it 项", running = false, snackbar = false) }
        assertEquals(4000, SyncLog.snapshot().size)
        assertTrue(SyncLog.snapshot().first().endsWith("已完成 4104 项"))
        SyncLog.emit("同步完成", running = false, snackbar = true)
        val item = checkNotNull(SyncLog.notice.value)
        assertEquals("同步完成", item.text)
        SyncLog.dismiss(item)
        assertNull(SyncLog.notice.value)
        SyncLog.clear()
    }

    @Test fun recordFormatSurvivesReloadWithOpaqueVersions() {
        val records = mapOf("目录" to directoryRecord, "目录/n.md" to SyncRecord("125~32", "opaque-2"))
        assertEquals(records, decodeRecords(com.google.gson.Gson().toJson(records)))
    }
}
