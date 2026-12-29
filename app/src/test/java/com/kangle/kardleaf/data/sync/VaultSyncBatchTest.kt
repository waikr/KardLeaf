package com.kangle.kardleaf.data.sync

import com.kangle.kardleaf.data.repository.VaultInfo
import com.kangle.kardleaf.data.repository.prefs.Backend
import com.kangle.kardleaf.data.repository.prefs.SyncOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class VaultSyncBatchTest {
    @get:Rule val temp = TemporaryFolder()
    private val registered = listOf("A", "B", "C", "D").map { VaultInfo(it, it, "db-$it") }
    private val options = SyncOptions(realtime = true, startup = true, startupSec = 1)
    private fun selected(active: String) = selectedVaults(active, registered, Backend.S3) { it != "D" }

    @Test fun oneBackendAppliesToAllPairedVaults() {
        assertTrue(selected("A").all { it.backend == Backend.S3 })
        assertTrue(selectedVaults("A", registered, null) { true }.isEmpty())
        assertEquals(listOf("A", "B"), uniqueVaultNames(listOf("B", "A")))
        for (names in listOf(listOf("A", "a"), listOf("A/B"), listOf(".."), listOf("A/")))
            assertTrue(runCatching { uniqueVaultNames(names) }.isFailure)
    }

    @Test fun importRespectsExclusionsWithoutApplyingMirrors() {
        val rules = SyncRules(Strategy.LOCAL, "NONE skip.md\nREMOTE download.md", importing = true)
        assertEquals(Strategy.NONE, rules.strategy("skip.md", false))
        assertEquals(Strategy.BOTH, rules.strategy("download.md", false))
        assertEquals(Strategy.BOTH, rules.strategy("new.md", false))
    }

    @Test fun activeFirstWithIndependentDiskPairs() = runBlocking {
        val pairs = registered.associate { v ->
            val local = Folder(temp.newFolder(v.uri))
            val remote = Folder(temp.newFolder("cloud-" + v.uri))
            val engine = SyncEngine(local, remote, linkedMapOf(), temp.newFolder("temp-" + v.uri)) {}
            local.dir.resolve("note.md").writeText(v.uri)
            engine.execute(engine.plan())
            v.uri to engine
        }
        fun file(folder: String, name: String = "note.md") = temp.root.resolve(folder).resolve(name)
        file("A").writeText("A edited")
        file("B").writeText("B edited")
        file("B", "two.md").writeText("two")
        file("B", "three.md").writeText("three")
        file("D").writeText("excluded")
        suspend fun pass(active: String) = runVaultBatch(selected(active)) {
            val engine = pairs.getValue(it.root)
            val plan = engine.plan(automatic = true)
            val tasks = plan.automaticTasks(false)
            val count = if (tasks.isEmpty()) 0 else engine.execute(plan, tasks)
            it.root + count
        }
        assertEquals(listOf("C0", "A1", "B3"), pass("C"))
        assertEquals("A edited", file("cloud-A").readText())
        assertEquals("B edited", file("cloud-B").readText())
        assertEquals("three", file("cloud-B", "three.md").readText())
        assertEquals("D", file("cloud-D").readText())
        file("cloud-C").writeText("C edited elsewhere")
        assertEquals(listOf("C1", "A0", "B0"), pass("C"))
        assertEquals("C edited elsewhere", file("C").readText())
        assertEquals(listOf("B0", "A0", "C0"), pass("B"))
        assertEquals(listOf("A0", "B0", "C0"), pass("D"))
    }

    @Test fun failedVaultDoesNotBlockNextButCancellationStopsAll() = runBlocking {
        val visited = mutableListOf<String>()
        val results = runVaultBatch(selected("C")) {
            visited += it.root
            if (it.root == "A") error("secret")
            it.root
        }
        assertEquals(listOf("C", "A", "B"), visited)
        assertFalse(results[1].contains("secret"))
        assertEquals("B", results.last())
        visited.clear()
        try {
            runVaultBatch(selected("C")) {
                visited += it.root
                throw CancellationException()
            }
            fail()
        } catch (_: CancellationException) {
            assertEquals(listOf("C"), visited)
        }
    }

    @Test fun automaticPassUsesIndependentSaveAndRetryTimes() {
        val schedule = VaultBatchSchedule()
        val dirty = mutableMapOf<String, Long>()
        fun due(now: Long, editing: Boolean = false) =
            schedule.due(now, "C", selected("C"), editing, now == 0L, false, options) { dirty[it] ?: 0L }
        fun List<VaultTurn>.roots() = map { it.target.root }
        assertTrue(due(0).isEmpty())
        val started = due(1000)
        assertEquals(listOf("C", "A", "B"), started.roots())
        started.forEach { schedule.success(it, 1000, false, SyncResult("")) }
        dirty["A"] = 1100
        assertTrue(due(2100, true).isEmpty())
        val turns = due(2100)
        assertEquals(listOf("C", "A", "B"), turns.roots())
        turns.forEach {
            if (it.target.root == "A") schedule.failure(it, 2100, false, 10000)
            else schedule.success(it, 2100, false, SyncResult(""))
        }
        dirty["B"] = 2200
        val retry = due(3200)
        assertEquals(listOf("C", "B"), retry.roots())
        retry.forEach { schedule.success(it, 3200, false, SyncResult("")) }
        assertTrue(due(3300).isEmpty())
        assertEquals(listOf("C", "A", "B"), due(10000).roots())
    }

    @Test fun planUpdatesPreserveTimerAndStartup() {
        val scheduler = VaultBatchSchedule()
        val target = selected("C").take(1)
        val single = SyncOptions(startup = true, startupSec = 2, scheduled = true, interval = 30)
        fun due(now: Long, options: SyncOptions) =
            scheduler.due(now, "C", target, false, false, false, options) { 0 }
        assertTrue(due(0, single).isEmpty())
        assertTrue(due(1000, single).isEmpty())
        val startup = due(2000, single).single()
        assertEquals(Trigger.START, startup.trigger)
        scheduler.success(startup, 2000, false, SyncResult(""))
        assertTrue(due(31000, single).isEmpty())
        assertEquals(Trigger.TIMER, due(32000, single).single().trigger)
        assertTrue(due(33000, options).isEmpty())
        assertTrue(due(34000, options).isEmpty())
        assertTrue(due(35000, single).isEmpty())
        assertTrue(due(37000, single).isEmpty())
        assertEquals(Trigger.TIMER, due(65000, single).single().trigger)
    }

    @Test fun editingDefersOtherVaultsAndRescansOnExit() {
        val schedule = VaultBatchSchedule()
        fun due(now: Long, editing: Boolean) = schedule.due(now, "C", selected("C"), editing, now == 0L, false, options) { 0 }
        assertTrue(due(0, true).isEmpty())
        val active = due(1000, true).single()
        assertEquals("C", active.target.root)
        schedule.success(active, 1000, true, SyncResult(""))
        assertTrue(due(1500, true).isEmpty())
        val afterEdit = due(2000, false)
        assertEquals(listOf("C", "A", "B"), afterEdit.map { it.target.root })
        assertEquals(Trigger.RESCAN, afterEdit.first().trigger)
        afterEdit.forEach { schedule.success(it, 2000, false, SyncResult("")) }
        assertTrue(due(2500, false).isEmpty())
    }

    @Test fun sharedOrNestedRootsCannotBeCombined() {
        fun local(id: String) = SyncLocation.document("provider", "primary:" + id)
        assertTrue(local("notes").contains(local("notes/work")))
        assertFalse(local("notes/work").contains(local("notes")))
        assertTrue(local("notes").overlaps(local("notes/work")))
        assertFalse(local("notes").overlaps(local("notes2")))
    }

    private class Folder(val dir: File) : SyncFiles {
        private fun info(f: File) = SyncStat(f.length(), f.lastModified())
        override suspend fun list() = Inventory(dir.listFiles()!!.associate { it.name to info(it) })
        override suspend fun stat(key: String, directory: Boolean) = dir.resolve(key).takeIf { it.exists() }?.let(::info)
        override suspend fun read(key: String, target: File, expected: SyncStat) {
            verify(key, expected)
            dir.resolve(key).copyTo(target, true)
        }
        override suspend fun write(key: String, source: File, modified: Long, expected: SyncStat?): SyncStat {
            verify(key, expected)
            return info(source.copyTo(dir.resolve(key), true))
        }
        override suspend fun mkdir(key: String) = error("unexpected mkdir")
        override suspend fun delete(key: String, expected: SyncStat) = error("unexpected delete")
        override suspend fun move(old: String, key: String, expected: SyncStat) = error("unexpected move")
    }
}
