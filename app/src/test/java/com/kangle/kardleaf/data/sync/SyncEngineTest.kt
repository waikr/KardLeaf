package com.kangle.kardleaf.data.sync

import com.kangle.kardleaf.data.sync.Operation.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class SyncEngineTest {
    @get:Rule val temp = TemporaryFolder()

    private class Files : SyncFiles {
        val stats = linkedMapOf<String, SyncStat>()
        val text = mutableMapOf<String, String>()
        var failRead = ""
        var failWrite = ""
        var failList = false
        var reset = false
        fun put(key: String, value: String, time: Long): SyncStat {
            text[key] = value
            return SyncStat(value.toByteArray().size.toLong(), time, etag = "\"$key-$time\"").also { stats[key] = it }
        }
        override suspend fun list(): Inventory {
            if (failList) throw IOException("disconnected")
            return Inventory(stats.toMap(), reset)
        }
        override suspend fun stat(key: String, directory: Boolean) = stats[key]
        override suspend fun read(key: String, target: File, expected: SyncStat) {
            verify(key, expected)
            if (failRead == key) throw IOException("partial read")
            target.writeText(text.getValue(key))
        }
        override suspend fun write(key: String, source: File, modified: Long, expected: SyncStat?): SyncStat {
            verify(key, expected)
            if (failWrite == key) throw IOException("write refused")
            return put(key, source.readText(), modified + 10)
        }
        override suspend fun mkdir(key: String) { stats[key] = SyncStat(directory = true) }
        override suspend fun delete(key: String, expected: SyncStat) {
            verify(key, expected)
            check(stats.keys.none { it.startsWith("$key/") })
            stats.remove(key)
            text.remove(key)
        }
        override suspend fun move(old: String, key: String, expected: SyncStat): SyncStat {
            val stat = put(key, text.getValue(old), expected.modifiedMs + 1)
            delete(old, expected)
            return stat
        }
    }
    private val l = Files()
    private val r = Files()
    private val records = linkedMapOf<String, SyncRecord>()
    private var saved: Records = emptyMap()
    private fun engine() = SyncEngine(l, r, records, temp.root) { saved = it.toMap() }

    @Test fun baselineSelectionAndSecondRun() = runBlocking {
        l.put("n", "same", 1)
        r.put("n", "same", 2)
        l.put("a", "upload", 3)
        r.put("b", "download", 4)
        val engine = engine()
        val plan = engine.plan()
        assertEquals(setOf("n"), saved.keys)
        assertEquals(1, engine.execute(plan, setOf(SyncTask("b", DOWNLOAD))))
        assertEquals("download", l.text["b"])
        assertEquals(setOf("n", "b"), saved.keys)
        engine.execute(engine.plan())
        assertEquals("upload", r.text["a"])
        assertTrue(engine.plan().tasks.isEmpty())
        assertEquals("same", l.text["n"])
    }

    @Test fun keepBothPreservesCanonicalAndDoesNotOverwriteOlderConflict() = runBlocking {
        l.put("a.md", "local", 123)
        r.put("a.md", "cloud!", 123)
        l.put("a.conflict.md", "old", 120)
        val engine = engine()
        engine.execute(engine.plan())
        assertEquals(l.text, r.text)
        assertEquals("cloud!", l.text["a.md"])
        assertEquals("local", l.text["a.conflict.conflict.md"])
        assertEquals("old", l.text["a.conflict.md"])
        assertTrue(engine.plan().tasks.isEmpty())
    }

    @Test fun bothChangedToSameBytesOnlyRecords() = runBlocking {
        records["n"] = SyncRecord("1", "2")
        l.put("n", "match", 3)
        r.put("n", "match", 4)
        val engine = engine()
        engine.execute(engine.plan())
        assertEquals(setOf("n"), l.stats.keys)
        assertEquals(setOf("n"), r.stats.keys)
        assertTrue(engine.plan().tasks.isEmpty())
    }

    @Test fun latestLocalRemoteAndTie() = runBlocking {
        for (key in listOf("latest", "local", "remote", "tie")) {
            l.put(key, "a", 10)
            r.put(key, "bb", if (key == "tie") 10 else 9)
        }
        val engine = engine()
        engine.execute(engine.plan(), policy = ConflictPolicy.LATEST,
            choices = mapOf("local" to ConflictPolicy.LOCAL, "remote" to ConflictPolicy.REMOTE))
        assertEquals(mapOf("latest" to "a", "local" to "a", "remote" to "bb", "tie" to "bb"), l.text)
        assertEquals(l.text, r.text)
    }

    @Test fun failedTasksAreNotCommittedAndOtherTasksCanFinish() = runBlocking {
        r.put("a", "bad", 1)
        l.put("b", "good", 2)
        l.put("c", "bad", 3)
        val engine = engine()
        r.failRead = "a"
        r.failWrite = "c"
        try {
            engine.execute(engine.plan())
            fail()
        } catch (e: SyncFailures) {
            assertEquals(2, e.failed)
            assertEquals(1, e.completed)
        }
        assertEquals(setOf("b"), saved.keys)
        assertTrue(temp.root.listFiles()!!.isEmpty())
        assertEquals(2, engine.plan().tasks.size)
    }

    @Test fun staleDeletionAndFailedListingDoNotDiscardChangedFile() = runBlocking {
        val stat = l.put("a", "value", 8)
        records["a"] = SyncRecord(stat.uid, "r")
        val engine = engine()
        val plan = engine.plan()
        assertEquals(REMOVE_LOCAL, plan.tasks.single().op)
        l.put("a", "newer", 9)
        try { engine.execute(plan); fail() } catch (_: SyncFailures) {}
        assertEquals("newer", l.text["a"])
        assertEquals(stat.uid, saved["a"]?.local)
        r.failList = true
        try { engine.plan(); fail() } catch (_: IOException) {}
        assertEquals(stat.uid, records["a"]?.local)
        r.failList = false
        assertEquals(UPLOAD, engine.plan().tasks.single().op)
    }

    @Test fun rootRecreationAndCancellationLeaveResumableState() = runBlocking {
        val a = l.put("a", "a", 1)
        records["a"] = SyncRecord(a.uid, "r")
        l.put("b", "b", 2)
        r.reset = true
        val engine = engine()
        val plan = engine.plan()
        r.reset = false
        assertEquals(listOf(UPLOAD, UPLOAD), plan.tasks.map { it.op })
        try {
            engine.execute(plan) { _, index, _ -> if (index == 2) throw CancellationException() }
            fail()
        } catch (_: CancellationException) {}
        assertEquals(setOf("a"), saved.keys)
        assertEquals("b", engine.plan().tasks.single().key)
    }

    @Test fun movingNestedFoldersUpdatesEveryRecordAndRemovesOnlyEmptyFolders() = runBlocking {
        val dir = SyncRecord("", "", true)
        l.mkdir("a")
        l.mkdir("a/sub")
        r.mkdir("b")
        r.mkdir("b/sub")
        records["a"] = dir
        records["a/sub"] = dir
        records["a/sub/n"] = SyncRecord(l.put("a/sub/n", "text", 1), r.put("b/sub/n", "text", 2))
        val engine = engine()
        val plan = engine.plan(automatic = true)
        assertEquals(3, engine.execute(plan, plan.automaticTasks(false)))
        assertEquals(r.stats.keys, l.stats.keys)
        assertEquals(r.stats.keys, saved.keys)
        assertTrue(engine.plan().tasks.isEmpty())
    }

    @Test fun renamedParentPrecedesNewSubfolderInBothDirections() = runBlocking {
        for (upload in listOf(true, false)) {
            val source = Files()
            val target = Files()
            val e = SyncEngine(if (upload) source else target, if (upload) target else source, linkedMapOf(), temp.root) {}
            source.mkdir("old")
            source.put("old/n", "body", 1)
            e.execute(e.plan())
            source.mkdir("new")
            source.move("old/n", "new/n", source.stats.getValue("old/n"))
            source.delete("old", source.stats.getValue("old"))
            source.mkdir("new/sub")
            val plan = e.plan(automatic = true)
            assertEquals("old", plan.tasks.first().oldKey)
            assertEquals("new", plan.tasks.first().key)
            e.execute(plan, plan.automaticTasks(false))
            assertEquals(source.stats.keys, target.stats.keys)
            assertEquals("body", target.text["new/n"])
            assertTrue(e.plan().tasks.isEmpty())
        }
    }

    @Test fun conflictCopyKeepsItsOwnHistoryIdentityWithoutChangingBody() = runBlocking {
        val header = "---\r\n标题: 示例\r\nkardleaf_id: kl_123456_87654321\r\n---\r\n"
        val body = "你好\r\nkardleaf_id: kl_123456_87654321"
        l.put("n.md", header + body, 1)
        r.put("n.md", header + "new", 2)
        val engine = engine()
        engine.execute(engine.plan())
        val copy = l.text.getValue("n.conflict.md")
        assertTrue(copy.endsWith(body))
        assertFalse(copy.startsWith(header))
        assertEquals(header + "new", l.text["n.md"])
        assertEquals(l.text, r.text)
        assertTrue(engine.plan().tasks.isEmpty())
    }

    @Test fun excludedOrOversizedPathsKeepTheirPreviousRecords() = runBlocking {
        val baseline = SyncRecord("l", "r")
        records["private"] = baseline
        records["large"] = baseline
        l.put("large", "1234", 3)
        val engine = engine()
        assertTrue(engine.plan(maxBytes = 3) { it != "private" }.tasks.isEmpty())
        assertEquals(setOf("private", "large"), records.keys)
    }

    @Test fun staleCacheCannotOverwriteAnotherDeviceOrAuthorizeDeletion() = runBlocking {
        val local = l.put("a", "original", 1)
        val remote = r.put("a", "original", 2)
        records["a"] = SyncRecord(local, remote)
        val engine = engine()
        val cached = engine.plan().remote
        l.put("a", "local", 3)
        r.put("a", "other device", 4)
        r.failList = true
        val fast = engine.plan(cachedRemote = cached)
        assertTrue(engine.cacheHit)
        try { engine.execute(fast); fail() } catch (error: SyncFailures) { assertEquals(0, error.completed) }
        assertEquals("other device", r.text["a"])
        assertEquals(SyncRecord(local, remote), saved["a"])
        r.failList = false
        assertEquals(CONFLICT, engine.plan().tasks.single().op)
        l.delete("a", l.stats.getValue("a"))
        val fresh = engine.plan(cachedRemote = cached)
        assertFalse(engine.cacheHit)
        assertEquals(DOWNLOAD, fresh.tasks.single().op)
    }

    @Test fun propagatesDeletionAndSkipsConflictWhileSavingIndependentFiles() = runBlocking {
        val old = r.put("gone", "unchanged", 1)
        records["gone"] = SyncRecord("old", old.uid)
        l.put("edit", "new-local", 3)
        r.put("edit", "new-remote", 4)
        records["edit"] = SyncRecord("before", "before")
        l.put("send", "here", 5)
        r.put("get", "there", 6)
        val engine = engine()
        val plan = engine.plan()
        assertEquals(3, engine.execute(plan, plan.automaticTasks(false)))
        assertFalse("gone" in r.text)
        assertEquals("new-local", l.text["edit"])
        assertEquals("new-remote", r.text["edit"])
        assertEquals("here", r.text["send"])
        assertEquals("there", l.text["get"])
        assertEquals(CONFLICT, engine.plan().tasks.single().op)
    }

    @Test fun savedEditUsesOneLocalStatAndNoRemoteListing() = runBlocking {
        records["same"] = SyncRecord(l.put("same", "abc", 1), r.put("same", "abc", 2))
        records["n"] = SyncRecord(l.put("n", "old", 1), r.put("n", "old", 2))
        val cached = r.stats.toMap()
        l.put("n", "edited", 3)
        l.failList = true
        r.failList = true
        val engine = engine()
        val fast = engine.plan(cachedRemote = cached, automatic = true, savedPaths = setOf("n"))
        assertTrue(engine.singleEdit)
        assertEquals(1, engine.execute(fast, fast.automaticTasks(true)))
        assertEquals("edited", r.text["n"])
        assertEquals(r.stats, cached + checkNotNull(engine.latestRemote))
        assertEquals(setOf("same", "n"), records.keys)
        Unit
    }

    @Test fun crossFolderRenameDoesNotRenameWithinTheSource() = runBlocking {
        for (dir in listOf("a", "b")) {
            l.mkdir(dir)
            r.mkdir(dir)
            records[dir] = SyncRecord("", "", true)
        }
        records["a/n"] = SyncRecord(l.put("a/n", "data", 1), r.put("b/m", "data", 1))
        val engine = engine()
        val plan = engine.plan()
        assertEquals(MOVE_LOCAL, plan.tasks.single().op)
        engine.execute(plan)
        assertEquals(mapOf("b/m" to "data"), l.text)
        assertTrue(engine.plan().tasks.isEmpty())
    }

    @Test fun directoryFileCollisionBlocksItsChildrenOnlyInAutomaticMode() = runBlocking {
        l.mkdir("folder")
        l.put("folder/n", "inside", 1)
        r.put("folder", "file", 2)
        l.put("outside", "independent", 3)
        val engine = engine()
        val plan = engine.plan(automatic = true)
        assertEquals(setOf(SyncTask("outside", UPLOAD)), plan.automaticTasks(false))
        assertEquals(1, engine.execute(plan, plan.automaticTasks(false)))
        assertEquals("file", r.text["folder"])
        assertEquals("independent", r.text["outside"])
        assertThrows(IllegalStateException::class.java) { runBlocking { engine.plan() } }
        Unit
    }

    @Test fun recordConflictsStillNeedAChoice() = runBlocking {
        val safe = ".KardLeaf/remarks/locked.json"
        l.put(safe, "here", 1)
        r.put(safe, "there", 2)
        val engine = engine()
        val plan = engine.plan { SyncPaths.included(it, true) }
        assertEquals(safe, plan.tasks.single().key)
        assertTrue(plan.automaticTasks(false).isEmpty())
        try { engine.execute(plan); fail() } catch (error: SyncFailures) { assertEquals(0, error.completed) }
        assertTrue(saved.isEmpty())
        assertEquals(1, engine.execute(plan, choices = mapOf(safe to ConflictPolicy.LOCAL)))
        assertEquals("here", r.text[safe])
        assertFalse(r.text.keys.any { ".conflict" in it })
    }

    @Test fun encryptedFolderRoundTripConvergesWithOriginalPairsAndNoRepeatTasks() = runBlocking {
        val engine = SyncEngine(l, r, records, temp.root, concurrency = 1) { saved = it.toMap() }
        val second = Files()
        val receiver = SyncEngine(second, r, linkedMapOf(), temp.root, concurrency = 1) {}
        for (i in 1..404) {
            val key = when (i) {
                1 -> ".KardLeaf/history/id.json"
                2 -> ".KardLeaf/remarks/id.json"
                else -> "keep$i"
            }
            records[key] = SyncRecord(l.put(key, "original", 1), r.put(key, "original", 2))
        }
        suspend fun sync() {
            val plan = engine.plan(automatic = true) { SyncPaths.included(it, true) }
            assertEquals(415, plan.local.size)
            assertEquals(plan.tasks.size, engine.execute(plan, plan.automaticTasks(false)))
            assertEquals(l.stats.keys, r.stats.keys)
            assertEquals(l.text, r.text)
            assertEquals(l.stats.keys, saved.keys)
            assertTrue(engine.plan(automatic = true).tasks.isEmpty())
            val receive = receiver.plan(automatic = true) { SyncPaths.included(it, true) }
            assertEquals(receive.tasks.size, receiver.execute(receive, receive.automaticTasks(false)))
            assertEquals(l.stats.keys, second.stats.keys)
            assertEquals(l.text, second.text)
            assertTrue(receiver.plan(automatic = true).tasks.isEmpty())
        }
        var old = ""
        for ((time, dir) in listOf("工作", ".encrypted-工作", "工作").withIndex()) {
            if (old.isNotEmpty()) {
                l.stats.keys.filter { it.startsWith("$old/") }.forEach { l.delete(it, l.stats.getValue(it)) }
                l.delete(old, l.stats.getValue(old))
            }
            val encrypted = time == 1
            val content = if (encrypted) "opaque\u0000cipher" else "plain"
            l.mkdir(dir)
            for (i in 1..10) l.put("$dir/$i.md" + if (encrypted) ".jenc" else "", content, 10L + time)
            for (kind in listOf("history", "remarks")) l.put(".KardLeaf/$kind/id.json", content, 10L + time)
            sync()
            old = dir
        }
    }

    @Test fun failedScansAndUnexpectedEmptyRootsCannotAuthorizeAutomaticDeletion() = runBlocking {
        records["note"] = SyncRecord(l.put("note", "safe", 1), r.put("note", "safe", 2))
        val engine = engine()
        for (side in listOf(l, r)) {
            side.failList = true
            try { engine.plan(automatic = true); fail() } catch (_: IOException) {}
            side.failList = false
            val original = side.stats.remove("note")!!
            val plan = engine.plan(automatic = true)
            assertTrue(plan.tasks.single().removal)
            assertTrue(plan.automaticTasks(false).isEmpty())
            val other = if (side === l) r else l
            other.put("unpaired", "new", 3)
            assertTrue(engine.plan(automatic = true).automaticTasks(false).isEmpty())
            other.delete("unpaired", other.stats.getValue("unpaired"))
            assertTrue("note" in records)
            side.stats["note"] = original
        }
    }

    @Test fun remoteDeleteAndLocalRenamePropagateOnlyAfterEditing() = runBlocking {
        records["gone"] = SyncRecord(l.put("gone", "a", 1), r.put("gone", "a", 2))
        records["old"] = SyncRecord(l.put("old", "b", 3), r.put("old", "b", 4))
        r.delete("gone", r.stats.getValue("gone"))
        l.stats["new"] = l.stats.remove("old")!!
        l.text["new"] = l.text.remove("old")!!
        val engine = engine()
        val plan = engine.plan(automatic = true)
        assertTrue(plan.automaticTasks(true).isEmpty())
        assertEquals(setOf(REMOVE_LOCAL, MOVE_REMOTE), plan.automaticTasks(false).map { it.op }.toSet())
        engine.execute(plan, plan.automaticTasks(false))
        assertEquals(mapOf("new" to "b"), r.text)
        assertEquals(l.text, r.text)
        assertTrue(engine.plan().tasks.isEmpty())
    }

    @Test fun firstEqualSizeMustCompareBytesAndNeverRecordOnReadFailure() = runBlocking {
        l.put("note", "今天晴天", 1)
        r.put("note", "今天雨天", 2)
        val e = engine()
        r.failRead = "note"
        try { e.plan(); fail() } catch (_: IOException) {}
        assertTrue(records.isEmpty())
        assertTrue(temp.root.listFiles()!!.isEmpty())
        r.failRead = ""
        val preview = e.plan()
        assertEquals(CONFLICT, preview.tasks.single().op)
        assertTrue(preview.automaticTasks(false).isEmpty())
        assertTrue(records.isEmpty())
        assertEquals(UPLOAD, e.plan(SyncRules(Strategy.LOCAL)).tasks.single().op)
        assertEquals(DOWNLOAD, e.plan(SyncRules(Strategy.REMOTE)).tasks.single().op)
        e.execute(preview)
        assertEquals(l.text, r.text)
        assertEquals(setOf("今天晴天", "今天雨天"), l.text.values.toSet())
        assertTrue(records.values.all { it.hash.length == 64 })
    }

    @Test fun idleSamplesRotateWithoutChangingSnapshotsOrSkippingSavedPaths() = runBlocking {
        val e = engine()
        val keys = (0..8).map { "$it.md" }
        for (key in keys) {
            l.put(key, "abc", 1)
            r.put(key, "abc", 2)
        }
        e.plan()
        keys.forEachIndexed { i, key -> records[key] = records.getValue(key).copy(checkedAt = 10L - i) }
        val unchanged = e.plan(automatic = true)
        assertEquals(keys.takeLast(4), keys.filter { records.getValue(it).checkedAt > 10L })
        assertEquals(l.stats, unchanged.local)
        assertEquals(r.stats, e.latestRemote)
        l.text["0.md"] = "xyz"
        val edited = e.plan(automatic = true, savedPaths = setOf("0.md"))
        assertEquals(keys.drop(1), keys.filter { records.getValue(it).checkedAt > 10L })
        assertEquals("0.md", edited.tasks.single().key)
        assertEquals(UPLOAD, edited.tasks.single().op)
        assertEquals(edited, e.plan(automatic = true, savedPaths = setOf("0.md")))
    }

    @Test fun unresolvedConflictsDoNotStarveOtherPairsDuringAutomaticChecks() = runBlocking {
        val e = engine()
        repeat(9) { l.put("$it.md", "first", 1) }
        e.execute(e.plan())
        repeat(4) {
            l.put("$it.md", "local", 2)
            r.put("$it.md", "remote", 9)
        }
        l.text["8.md"] = "later"
        repeat(2) {
            val plan = e.plan(automatic = true)
            assertEquals(4, plan.tasks.count { task -> task.op == CONFLICT })
            e.execute(plan, plan.automaticTasks(false))
        }
        assertEquals("later", r.text["8.md"])
        assertEquals("local", l.text["0.md"])
        assertEquals("remote", r.text["0.md"])
    }

    @Test fun equalTimeAndLengthDetectedOnSaveIdleOrExplicitCheck() = runBlocking {
        val e = engine()
        l.put("n", "abc", 1)
        r.put("n", "abc", 2)
        assertTrue(e.plan().tasks.isEmpty())
        val original = records.getValue("n").hash
        assertEquals(64, original.length)
        l.put("n", "xyz", 1)
        assertEquals(UPLOAD, e.plan(audit = true).tasks.single().op)
        assertEquals(UPLOAD, e.plan(deep = true).tasks.single().op)
        val edited = e.plan(automatic = true, savedPaths = setOf("n"))
        assertEquals(UPLOAD, edited.tasks.single().op)
        e.execute(edited)
        assertEquals("xyz", r.text["n"])
        assertNotEquals(original, records.getValue("n").hash)
        r.text["n"] = "def"
        val deep = e.plan(deep = true, cachedRemote = r.stats)
        assertFalse(e.cacheHit)
        assertEquals(DOWNLOAD, deep.tasks.single().op)
        e.execute(deep)
        assertEquals("def", l.text["n"])
        assertTrue(e.plan(deep = true).tasks.isEmpty())
    }

    @Test fun identicalEditsWithPreservedLocalTimePairWithoutAConflict() = runBlocking {
        val e = engine()
        l.put("n", "abc", 1)
        r.put("n", "abc", 2)
        e.plan()
        val original = records.getValue("n")
        l.text["n"] = "xyz"
        r.put("n", "xyz", 3)
        r.failRead = "n"
        try { e.plan(automatic = true); fail() } catch (_: IOException) {}
        assertEquals(original, records.getValue("n"))
        r.failRead = ""
        assertTrue(e.plan(automatic = true).tasks.isEmpty())
        assertNotEquals(original.hash, records.getValue("n").hash)
        assertTrue(e.plan().tasks.isEmpty())
    }

    @Test fun sameMetadataLocalEditSurvivesRemoteOverwriteAndDeletion() = runBlocking {
        val e = engine()
        l.put("n", "abc", 1)
        r.put("n", "abc", 2)
        e.plan()
        l.text["n"] = "xyz"
        r.put("n", "new", 3)
        assertEquals(CONFLICT, e.plan().tasks.single().op)
        r.delete("n", r.stats.getValue("n"))
        assertEquals(UPLOAD, e.plan().tasks.single().op)
    }

    @Test fun batchRenameUsesContentEvenWithDuplicateVersionIds() = runBlocking {
        val e = engine()
        for (k in listOf("a", "b")) {
            l.put(k, k, 1)
            l.stats[k] = SyncStat(1, 1)
            r.put(k, k, 2)
        }
        e.plan()
        for ((old, new) in listOf("b" to "1", "a" to "2")) {
            l.stats[new] = l.stats.remove(old)!!
            l.text[new] = l.text.remove(old)!!
        }
        val p = e.plan()
        assertEquals(mapOf("1" to "b", "2" to "a"), p.tasks.associate { it.key to it.oldKey })
        e.execute(p)
        assertEquals(l.text, r.text)
        assertTrue(e.plan(deep = true).tasks.isEmpty())
    }

    @Test fun ambiguousDuplicateMovesFallBackAndFailedTransferRetainsOriginals() = runBlocking {
        val e = engine()
        for (k in listOf("a", "b")) {
            l.put(k, "same", 1)
            r.put(k, "same", 2)
        }
        e.plan()
        for (k in listOf("a", "b")) {
            l.delete(k, l.stats.getValue(k))
            l.put("new$k", "same", 1)
        }
        val p = e.plan()
        assertFalse(p.tasks.any { it.oldKey != null })
        r.failWrite = "newa"
        try { e.execute(p); fail() } catch (_: SyncFailures) {}
        assertEquals("same", r.text["a"])
        assertEquals("same", r.text["b"])
        r.failWrite = ""
        e.execute(e.plan())
        assertEquals(l.text, r.text)
    }

    @Test fun editorChecksOnlySavedPathsWhenCacheHasExpired() = runBlocking {
        val e = engine()
        l.put("n", "aa", 1)
        r.put("n", "aa", 2)
        e.plan()
        l.put("n", "bb", 3)
        l.failList = true
        r.failList = true
        val p = e.plan(automatic = true, savedPaths = setOf("n"), editorUpload = true, audit = false)
        assertTrue(e.singleEdit)
        assertFalse(e.cacheHit)
        assertEquals(1, e.execute(p, p.automaticTasks(true)))
        assertEquals("bb", r.text["n"])
        l.failList = false
        r.failList = false
        l.put("n", "cc", 4)
        r.put("n", "dd", 5)
        val conflict = e.plan(automatic = true, savedPaths = setOf("n"), editorUpload = true, audit = false)
        assertFalse(e.singleEdit)
        assertEquals(CONFLICT, conflict.tasks.single().op)
        assertTrue(conflict.automaticTasks(true).isEmpty())
    }

    @Test fun multipleSavedFilesIncludeUnchangedTimestampWithoutListing() = runBlocking {
        val e = engine()
        for (k in listOf("n", "m")) {
            l.put(k, "aa", 1)
            r.put(k, "aa", 2)
        }
        val cache = e.plan().remote
        l.put("n", "bb", 1)
        l.put("m", "cc", 3)
        l.failList = true
        r.failList = true
        val p = e.plan(automatic = true, savedPaths = setOf("n", "m"), cachedRemote = cache)
        assertTrue(e.cacheHit)
        assertEquals(2, e.execute(p, p.automaticTasks(true)))
        assertEquals(l.text, r.text)
    }

    @Test fun savedLegacyFileCannotBeDiscardedByRemoteEditOrDelete() = runBlocking {
        val e = engine()
        records["n"] = SyncRecord(l.put("n", "abc", 1), r.put("n", "abc", 2))
        l.text["n"] = "xyz"
        r.put("n", "def", 3)
        val p = e.plan(automatic = true, savedPaths = setOf("n"))
        assertEquals(CONFLICT, p.tasks.single().op)
        assertTrue(p.automaticTasks(false).isEmpty())
        r.delete("n", r.stats.getValue("n"))
        assertEquals(UPLOAD, e.plan(savedPaths = setOf("n")).tasks.single().op)
    }

    @Test fun legacyPairsAndExcludedPathsAreNotSilentlyRebased() = runBlocking {
        val e = engine()
        records["a"] = SyncRecord(l.put("a", "aaa", 1), r.put("a", "bbb", 2))
        l.put("tmp.part", "123", 1)
        r.put("tmp.part", "456", 2)
        r.failRead = "tmp.part"
        val p = e.plan(deep = true)
        assertEquals(CONFLICT, p.tasks.single().op)
        assertTrue(records.getValue("a").hash.isEmpty())
        assertTrue(e.plan(deep = true, maxBytes = 2).tasks.isEmpty())
    }
}
