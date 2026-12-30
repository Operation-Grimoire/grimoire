package io.grimoire.app.data.download

import io.grimoire.app.data.local.entity.ChapterEntity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class DownloadDrainTest {
    @Test fun storageFullLogsTheFailureWithoutChapterAddresses() = runBlocking {
        val logger = java.util.logging.Logger.getLogger("DownloadQueue")
        val records = mutableListOf<java.util.logging.LogRecord>()
        val handler = object : java.util.logging.Handler() {
            override fun publish(record: java.util.logging.LogRecord) { records += record }
            override fun flush() = Unit
            override fun close() = Unit
        }
        logger.addHandler(handler)
        try {
            val cause = java.io.IOException("ENOSPC https://example.org/private?key=secret")
            withDownloadSpace<Unit>({}) { throw IllegalStateException("/private", cause) }
            val record = records.single()
            val details = record.message + record.thrown.stackTraceToString()
            assertTrue(details.contains("IOException"))
            assertTrue(details.contains("DownloadDrainTest"))
            assertFalse(details.contains("private"))
            assertFalse(details.contains("secret"))
        } finally {
            logger.removeHandler(handler)
        }
    }

    @Test fun cancellationAfterPartialReplaySurvivesAnotherFullDisk() = runBlocking {
        val writes = DownloadQueueWrites(this)
        val queued = mutableSetOf<Long>()
        var roomFor = 0L
        for (id in 1L..2L) writes.request(listOf(row(id))) {
            if (id > roomFor) throw java.io.IOException("ENOSPC")
            queued.add(id)
        }.join()
        roomFor = 1
        writes.resume { fail("Second write should still be out of space") }.join()
        assertEquals(setOf(1L), queued)
        writes.cancel({ listOf(row(1, status = ChapterDownloadStatus.QUEUED)) }) { selected ->
            if (roomFor == 1L) throw java.io.IOException("ENOSPC")
            queued.removeAll(selected.map { it.id }.toSet())
        }.join()
        roomFor = 2
        var started = emptySet<Long>()
        writes.resume { started = queued.toSet() }.join()
        assertEquals(setOf(2L), started)
    }

    @Test fun aLaterRequestWinsAfterCancellationAndResumeBothRunOutOfSpace() = runBlocking {
        val writes = DownloadQueueWrites(this)
        val queued = mutableSetOf(1L, 2L)
        var full = true
        writes.cancel({ listOf(row(1), row(2)) }) { selected ->
            if (full) throw java.io.IOException("ENOSPC")
            queued.removeAll(selected.map { it.id }.toSet())
        }.join()
        writes.resume { fail("Cancellation still needs space") }.join()
        full = false
        writes.request(listOf(row(1, status = ChapterDownloadStatus.QUEUED))) {
            // The request still sees a queued row, so the writer need not insert it again.
            assertTrue(1L in queued)
        }.join()
        var started = emptySet<Long>()
        writes.resume { started = queued.toSet() }.join()
        assertEquals(setOf(1L), started)
    }

    @Test fun cancellationReplayRechecksAccessAndNeverRepeatsADeletion() = runBlocking {
        val writes = DownloadQueueWrites(this)
        var full = true
        val cancelled = mutableListOf<Long>()
        writes.cancel({ if (full) listOf(row(1), row(2)) else listOf(row(2), row(3)) }) { chapters ->
            if (full) throw java.io.IOException("ENOSPC")
            cancelled.addAll(chapters.map { it.id })
        }
        writes.cancelAll(4, visible = { full }) {
            if (full) throw java.io.IOException("ENOSPC")
            fail("A relocked book is no longer editable")
        }
        writes.cancel({ listOf(row(5)) }, retryOnFull = false) {
            if (full) throw java.io.IOException("ENOSPC")
            fail("Deletion must never be replayed")
        }.join()
        full = false
        writes.resume {}.join()
        assertEquals(listOf(2L), cancelled)
    }

    private fun row(id: Long, book: Long = 1, status: ChapterDownloadStatus = ChapterDownloadStatus.NONE) =
        ChapterEntity(id = id, novelId = book, url = "/$id", name = "Chapter $id", downloadStatus = status.ordinal)

    @Test fun cancellingWhileFullTrimsOnlyEarlierRequests() = runBlocking {
        val writes = DownloadQueueWrites(this)
        val saved = mutableListOf<Long>()
        var full = true
        fun ask(vararg chapters: ChapterEntity) = writes.request(chapters.toList()) { remaining ->
            if (full) throw java.io.IOException("ENOSPC")
            saved.addAll(remaining.map { it.id })
        }
        ask(row(1), row(2), row(3, 2), row(4, 3))
        ask(row(1))
        writes.cancel({ listOf(row(1)) }) { throw java.io.IOException("ENOSPC") }
        writes.cancelAll(2) {}
        writes.cancelAll(3, visible = { false }) { fail("A relocked book cannot be edited") }
        // A new request after the cancellation must still be honored.
        ask(row(1)).join()
        full = false
        writes.resume {}.join()
        writes.resume {}.join()
        assertEquals(listOf(2L, 4L, 1L), saved)
    }

    @Test fun cancelAllDuringASecondPauseDropsBothRequestsAndRetries() = runBlocking {
        val writes = DownloadQueueWrites(this)
        var attempts = 0
        fun full(): Nothing {
            attempts++
            throw java.io.IOException("ENOSPC")
        }
        writes.request(listOf(row(1))) { full() }
        writes.retryBook(1) { full() }
        writes.resume { fail("Still full") }.join()
        assertEquals(3, attempts)
        writes.cancelAll {}
        var resumed = false
        writes.resume { resumed = true }.join()
        assertTrue(resumed)
        assertEquals(3, attempts)
    }

    @Test fun cancellingFailuresKeepsFreshRequestsAndFiltersBookRetries() = runBlocking {
        val writes = DownloadQueueWrites(this)
        var full = true
        val saved = mutableListOf<Long>()
        writes.request(listOf(row(1), row(2, status = ChapterDownloadStatus.REDOWNLOAD_ERROR))) { remaining ->
            if (full) throw java.io.IOException("ENOSPC")
            saved.addAll(remaining.map { it.id })
        }
        for (book in 1L..3L) writes.retryBook(book) { excluded ->
            if (full) throw java.io.IOException("ENOSPC")
            saved.addAll(listOf(10 * book, 10 * book + 1).filterNot { it in excluded })
        }
        writes.cancelAll(1, failedOnly = true) {}
        writes.cancel({ listOf(row(20, 2)) }) {}
        writes.cancelAll(3) {}.join()
        full = false
        writes.resume {}.join()
        assertEquals(listOf(1L, 21L), saved)
    }

    @Test
    fun noSpaceDuringCleanupDoesNotLoseCancellationOrLoop() = runBlocking {
        var pauses = 0
        val drain = DownloadDrain()
        val full = java.io.IOException("ENOSPC")
        val worker = launch(start = CoroutineStart.UNDISPATCHED) {
            drain.run(false, onExit = {
                withDownloadSpace({ pauses++ }) { throw full }
            }) { CompletableDeferred<Unit>().await() }
        }
        worker.cancelAndJoin()
        assertTrue(worker.isCancelled)
        assertEquals(1, pauses)
        assertEquals("ready", drain.run(false) { "ready" })
        assertFalse(java.io.IOException("network disconnected").storageFull())
        assertTrue(IllegalStateException("failed", full).storageFull())
    }

    @Test
    fun aFullDiskDoesNotEscapeTheQueueWriter() = runBlocking {
        var pauses = 0
        var calls = 0
        val writes = DownloadQueueWrites(this) { pauses++ }
        writes.request(listOf(row(1))) {
            if (++calls == 1) throw java.io.IOException("ENOSPC")
        }.join()
        writes.await()
        assertEquals(1, pauses)
        assertEquals(1, calls)
        writes.resume { }.join()
        writes.resume { }.join()
        assertEquals(2, calls)
    }

    @Test
    fun cancellationDuringInitializationReleasesDrain() = runBlocking {
        val drain = DownloadDrain()
        val entered = CompletableDeferred<Unit>()
        val initialization = CompletableDeferred<Unit>()
        val worker = launch(start = CoroutineStart.UNDISPATCHED) {
            drain.run(false) {
                entered.complete(Unit)
                initialization.await()
            }
        }
        entered.await()
        assertNull(drain.run(false) { "overlap" })
        worker.cancelAndJoin()
        assertEquals("recovered", drain.run(false) { "recovered" })
    }

    @Test
    fun serviceWaitsForInlineDrainThenProcessesNewWork() = runBlocking {
        val drain = DownloadDrain()
        val release = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val worker = launch(start = CoroutineStart.UNDISPATCHED) {
            drain.run(false) { release.await(); events += "worker" }
        }
        val service = launch(start = CoroutineStart.UNDISPATCHED) {
            drain.run(true) { events += "service" }
        }
        assertTrue(events.isEmpty())
        release.complete(Unit)
        worker.join()
        service.join()
        assertEquals(listOf("worker", "service"), events)
    }

    @Test
    fun cancellingWaitingServiceDoesNotReleaseWorkersDrain() = runBlocking {
        val drain = DownloadDrain()
        val release = CompletableDeferred<Unit>()
        val worker = launch(start = CoroutineStart.UNDISPATCHED) {
            drain.run(false) { release.await() }
        }
        val service = launch(start = CoroutineStart.UNDISPATCHED) { drain.run(true) {} }
        service.cancelAndJoin()
        assertNull(drain.run(false) { "overlap" })
        release.complete(Unit)
        worker.join()
        assertEquals("ready", drain.run(false) { "ready" })
    }

    @Test
    fun cancellationCleansUpBeforeAnotherDrainCanStart() = runBlocking {
        val drain = DownloadDrain()
        val entered = CompletableDeferred<Unit>()
        var cleaned = false
        val worker = launch(start = CoroutineStart.UNDISPATCHED) {
            drain.run(false, onExit = {
                assertNull(drain.run(false) { "overlap" })
                cleaned = true
            }) {
                entered.complete(Unit)
                CompletableDeferred<Unit>().await()
            }
        }
        entered.await()
        worker.cancelAndJoin()
        assertTrue(cleaned)
        assertEquals("ready", drain.run(false) { "ready" })
    }

    @Test
    fun immediateServiceDrainWaitsForRegisteredQueueWrites() = runBlocking {
        val writes = DownloadQueueWrites(this)
        val allowWrite = CompletableDeferred<Unit>()
        val persisted = CompletableDeferred<Unit>()
        val callerThread = Thread.currentThread()
        val writer = writes.submit {
            assertNotSame(callerThread, Thread.currentThread())
            allowWrite.await()
            persisted.complete(Unit)
        }
        val service = launch(start = CoroutineStart.UNDISPATCHED) {
            writes.await()
            assertTrue(persisted.isCompleted)
        }
        assertFalse(service.isCompleted)
        allowWrite.complete(Unit)
        writer.join()
        service.join()
    }

    @Test
    fun acceptedRequestWaitsForWritesAndIsConsumedOnlyOnce() = runBlocking {
        val requests = DownloadServiceRequests()
        val writes = DownloadQueueWrites(this)
        val allowWrite = CompletableDeferred<Unit>()
        writes.submit { allowWrite.await(); requests.allow() }
        var drains = 0
        val service = launch(start = CoroutineStart.UNDISPATCHED) {
            requests.run(writes::await) { drains++; "accepted" }
        }
        assertEquals(0, drains)
        allowWrite.complete(Unit)
        service.join()
        assertEquals(1, drains)
        assertNull(requests.run(writes::await) { drains++; "replayed" })
        assertEquals(1, drains)
    }

    @Test
    fun explicitPauseRevokesPendingServiceWork() = runBlocking {
        val requests = DownloadServiceRequests()
        requests.allow()
        requests.clear()
        assertNull(requests.run({}) { "unexpected" })
    }

    @Test
    fun progressReportsImmediatelyThenAtMostOncePerSecond() {
        var time = 0L
        val throttle = DownloadProgressThrottle { time }
        assertTrue(throttle.shouldReport())
        repeat(100) { assertFalse(throttle.shouldReport()) }
        time = 999_999_999L
        assertFalse(throttle.shouldReport())
        time = 1_000_000_000L
        assertTrue(throttle.shouldReport())
    }
}
