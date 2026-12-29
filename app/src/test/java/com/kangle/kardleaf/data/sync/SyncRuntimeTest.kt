package com.kangle.kardleaf.data.sync

import com.kangle.kardleaf.data.repository.prefs.SyncOptions
import com.kangle.kardleaf.data.sync.Operation.*
import kotlinx.coroutines.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class SyncRuntimeTest {
    @Test fun priorityDebounceRetryAndEditorCatchup() {
        val queue = SyncSchedule()
        val options = SyncOptions(startup = true, startupSec = 5, scheduled = true, interval = 5,
            focus = true, focusSec = 10, realtime = true, debounceSec = 2)
        queue.resume(100)
        assertNull(queue.due(4000, options, 3000, false))
        assertEquals(Trigger.START, queue.due(5100, options, 3000, false))
        queue.success(5200, 3000, false, false)
        queue.resume(6000)
        assertNull(queue.due(6100, options, 5000, false))
        assertEquals(Trigger.EDIT, queue.due(7000, options, 5000, true))
        queue.success(7400, 5000, true, true)
        assertNull(queue.due(8200, options, 7100, true))
        assertEquals(Trigger.EDIT, queue.due(9100, options, 7100, true))
        queue.success(9200, 7100, true, true)
        assertEquals(Trigger.RESCAN, queue.due(9500, options, 7100, false))
        queue.failure(9600, false)
        assertNull(queue.due(9700, options, 7100, false))
        assertEquals(Trigger.RESCAN, queue.due(11600, options, 7100, false))
        queue.success(12000, 7100, false, false)
        assertEquals(Trigger.TIMER, queue.due(17000, options, 7100, false))
        queue.resume(23000)
        assertEquals(Trigger.FOCUS, queue.due(23000, options, 7100, false))
    }

    @Test fun expandedScopeNeedsOneApprovalAndPerformanceSettingsDoNotInvalidateIt() {
        val options = SyncOptions()
        val legacy = "SyncOptions(strategy=BOTH, policy=BOTH, patterns=, maxMiB=0, detectMoves=true, interval=0, realtime=false, snackbar=false, nextcloud=false)"
        assertNotEquals(s3Hash("test/$legacy"), options.stamp("test"))
        assertEquals(options.stamp("test"), options.copy(concurrency = 50, realtime = true, fast = true).stamp("test"))
        assertNotEquals(options.stamp("test"), options.copy(patterns = "NONE temp").stamp("test"))
        assertEquals(8, options.concurrency)
        for (c in listOf(1, 50)) options.copy(concurrency = c).validate()
        for (c in listOf(0, 51)) assertThrows(IllegalArgumentException::class.java) { options.copy(concurrency = c).validate() }
    }

    @Test fun independentTransfersContinueWithDeletionAndConflicts() {
        val safe = SyncTask("good.md", UPLOAD)
        val receive = SyncTask("from-remote.md", DOWNLOAD)
        val tasks = listOf(safe, receive, SyncTask("changed", CONFLICT), SyncTask("old", REMOVE_REMOTE),
            SyncTask("old", CREATE_REMOTE, true), SyncTask("old/new", UPLOAD),
            SyncTask("previous/n", REMOVE_LOCAL), SyncTask("next", MOVE_LOCAL, true, "previous"),
            SyncTask("next/m", MOVE_LOCAL, oldKey = "previous/m"))
        val plan = SyncPlan(mapOf("old" to SyncStat(directory = true)), mapOf("previous/n" to SyncStat(directory = true)), tasks)
        assertEquals(setOf(safe, receive), plan.automaticTasks(false))
        assertEquals(setOf(safe), plan.automaticTasks(true))
    }

    @Test fun migrationPreservesOpaquePairsAndTracksOnlyChanges() {
        val rows = decodeRecords("""{"a":{"local":"1~2","remote":"opaque","isDir":false},"d":{"local":"","remote":"","isDir":true}}""")
        val pending = PendingRecords(rows)
        pending["a"] = SyncRecord("1~2", "opaque")
        assertTrue(pending.dirty.isEmpty())
        pending["a"] = SyncRecord("2~2", "version2")
        pending.remove("missing")
        assertEquals(setOf("a"), pending.dirty)
        pending.clear()
        assertEquals(setOf("a", "d"), pending.dirty)
        assertThrows(Exception::class.java) { decodeRecords("""{"a":{"local":"1~2","remote":""}}""") }
    }

    @Test fun excludedDirectoriesCanStillHaveExplicitDescendants() {
        val rules = SyncRules(expressions = "NONE node_modules/\nNONE backup/\nBOTH /backup/work/**")
        assertFalse(rules.descend("node_modules"))
        assertTrue(rules.descend("backup"))
        assertFalse(rules.descend("backup/unused"))
        assertTrue(rules.descend("backup/work"))
        for (suffix in listOf(".tmp", ".part")) assertEquals(Strategy.NONE, rules.strategy("folder/n$suffix", false))
        assertEquals(Strategy.BOTH, rules.strategy("folder/n.bak", false))
    }

    @Test fun workersRefillWithoutWaitingForTheFirstFile() = runBlocking {
        val done = CompletableDeferred<Unit>()
        val active = AtomicInteger()
        val peak = AtomicInteger()
        withTimeout(3000) {
            parallelFor(12, 3) { index ->
                peak.updateAndGet { maxOf(it, active.incrementAndGet()) }
                if (index == 0) done.await() else delay(5)
                if (index == 10) done.complete(Unit)
                active.decrementAndGet()
            }
        }
        assertEquals(3, peak.get())
    }

    @Test fun negativeWriteProbeGuardsAgainstIgnoredConditions() = runBlocking {
        val support = PutSupport()
        var calls = 0
        var clean = 0
        val stat = SyncStat(3, etag = "\"v1\"")
        suspend fun permits(expected: SyncStat?) = support.permits(expected, { name, header, _ ->
            assertFalse(SyncPaths.included(name, true))
            calls++
            if (header == "If-Match") throw DavException(412)
        }, { clean++ })
        assertTrue(permits(stat))
        assertFalse(permits(null))
        assertFalse(permits(stat.copy(etag = "W/\"v1\"")))
        assertEquals(3, calls)
        assertEquals(1, clean)
    }

    @Test fun retryLimitedReadsButNeverReplayAmbiguousWrites() = runBlocking {
        MockWebServer().use { server ->
            val lines = mutableListOf<String>()
            val network = SyncNetwork(intervalMs = 15, detail = { lines += it })
            val client = WebDavFiles(server.url("/").toString(), "user", "secret", "notes", network = network)
            server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "0"))
            server.enqueue(MockResponse().setResponseCode(404))
            assertNull(client.stat("private"))
            assertEquals(2, server.requestCount)
            assertTrue(network.summary().contains("重试 1"))
            assertTrue(network.summary().contains("429"))
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
            server.enqueue(MockResponse().setResponseCode(201))
            assertThrows(java.io.IOException::class.java) { runBlocking { client.mkdir("private") } }
            assertEquals(3, server.requestCount)
            assertTrue(lines.none { "secret" in it || "private" in it || "Authorization" in it })
        }
    }

    @Test fun requestSaveInterruptsCurrentScanOnly() {
        val first = SyncGate.checkpoint()
        first()
        SyncGate.requestNoteSave()
        assertThrows(SavePending::class.java) { first() }
        SyncGate.checkpoint()()
    }

    @Test fun longRateLimitDefersQueueWithoutHoldingTheCloudLock() = runBlocking {
        val network = SyncNetwork()
        MockWebServer().use { server ->
            val client = WebDavFiles(server.url("/").toString(), "user", "secret", "notes", network = network)
            server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "60"))
            val now = monotonicMs()
            assertThrows(DavException::class.java) { runBlocking { client.stat("n") } }
            assertTrue(network.retryAt >= now + 60_000)
            assertEquals(1, server.requestCount)
            val queue = SyncSchedule()
            queue.resume(now)
            queue.failure(now, false, network.retryAt)
            assertNull(queue.due(now + 10_000, SyncOptions(), 0, false))
            assertEquals(Trigger.RESCAN, queue.due(network.retryAt, SyncOptions(), 0, false))
        }
    }

    @Test fun idleReceiverBacksOffAndResumesAfterActivity() {
        val queue = SyncSchedule().apply { resume(0) }
        val opts = SyncOptions(realtime = true)
        assertNull(queue.due(5000, opts.copy(receiveChanges = false), 0, false))
        assertNull(queue.due(5000, opts, 0, true))
        assertEquals(Trigger.RECEIVE, queue.due(5000, opts, 0, false))
        queue.success(5100, 0, false, false)
        assertNull(queue.due(15000, opts, 0, false))
        assertEquals(Trigger.RECEIVE, queue.due(15100, opts, 0, false))
        queue.success(15200, 0, false, false, changed = true)
        assertEquals(Trigger.RECEIVE, queue.due(20200, opts, 0, false))
    }

    @Test fun reconnectionTriggersReceiveButRespectsServerBackoff() {
        val q = SyncSchedule().apply { resume(0) }
        val options = SyncOptions(realtime = true)
        q.reconnected(100, options)
        assertEquals(Trigger.RECEIVE, q.due(100, options, 0, false))
        q.failure(200, false, 8000)
        q.reconnected(300, options)
        assertNull(q.due(7999, options, 0, false))
        assertEquals(Trigger.RESCAN, q.due(8000, options, 0, false))
        q.failure(8100, false)
        q.reconnected(8200, options)
        assertEquals(Trigger.RESCAN, q.due(8200, options, 0, false))
    }

    @Test fun pendingSavesSurviveObserversConcurrentEditsAndVaultSwitches() {
        val q = com.kangle.kardleaf.data.repository.prefs.SavedChanges()
        q.mark("r", "a", 1)
        q.mark("r", "b", 1)
        q.mark("r", null, 1)
        val at = q.time("r")
        assertEquals(setOf("a", "b"), q.paths("r", at))
        q.mark("r", "a", 1)
        q.mark("other", "c", 2)
        q.handled("r", at)
        assertEquals(setOf("a"), q.paths("r", q.time("r")))
        assertEquals(setOf("c"), q.paths("other", q.time("other")))
    }

    @Test fun massRemovalRequiresPreviewEvenWhenBothSidesHaveFiles() {
        val files = (1..30).associate { "n$it" to SyncStat(1, 1) }
        val p = SyncPlan(files, files.filterKeys { it == "n30" }, (1..29).map { SyncTask("n$it", REMOVE_LOCAL) })
        assertTrue(p.bulkRemoval)
        assertTrue(p.automaticTasks(false).isEmpty())
    }
}
