package io.grimoire.reading.sync

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Random

/** When [SqlSyncStore] calls its mirror, and what the mirror can see then. */
class SyncMirrorTest {
    private class Recorder : SyncMirror {
        val calls = ArrayList<String>()

        /** Local changes not yet queued: each edit and the wall clock when it was made. */
        val changes = ArrayDeque<Pair<SyncEdit, Long>>()
        var onStored: suspend (SyncSql, SyncTransaction, SyncRecord) -> Unit = { _, _, _ -> }
        var onRemoved: (SyncSql, SyncRecord) -> Unit = { _, _ -> }

        override suspend fun collect(sql: SyncSql, sync: SyncTransaction) {
            calls += "collect"
            if (sync.state() == null) return
            while (changes.isNotEmpty()) changes.removeFirst().let { (edit, at) -> sync.queue(edit, at) }
        }

        override suspend fun stored(sql: SyncSql, sync: SyncTransaction, record: SyncRecord) {
            calls += "stored ${record.ref.id}"
            onStored(sql, sync, record)
        }

        override suspend fun removed(sql: SyncSql, sync: SyncTransaction, record: SyncRecord) {
            calls += "removed ${record.ref.id}"
            onRemoved(sql, record)
        }

        override suspend fun accountReset(sql: SyncSql, sync: SyncTransaction) {
            calls += "reset"
        }

        override suspend fun settle(sql: SyncSql) {
            calls += "settle"
        }
    }

    private val mirror = Recorder()
    private val store = SqliteSyncStore(mirror = mirror)
    private val stamp = Hlc(START, 0, "dev_other")
    private val novelId = SyncIds.novelId(7, "/n/1")
    private val chapterId = SyncIds.chapterId(novelId, "/c/1")

    private fun novel(generation: Long = 1) = SyncRecord.Novel(novelId, 7, "/n/1", true, 1, seq = generation, hlc = stamp)
    private fun category(n: Int) = SyncRecord.Category("category$n", "Category $n", n, false, n.toLong(), stamp)
    private fun chapter() = SyncRecord.ChapterState(chapterId, novelId, "/c/1", true, seq = 9, hlc = stamp)

    /** What the mirror was called with during [block], and nothing from before it. */
    private suspend fun calls(block: suspend SyncTransaction.() -> Unit): List<String> {
        mirror.calls.clear()
        store.transaction(block)
        return mirror.calls.toList()
    }

    @Test fun aPagedMirrorSettlesEachCommitAndCallsTheConsumerOnceEvenWhenItReturnsNull() = runBlocking {
        val paged = object : SyncMirror by mirror {
            override fun collection(): SyncCollection {
                var page = 0
                return SyncCollection { _, _, limit ->
                    assertEquals(DEFAULT_SEED_CHUNK_SIZE, limit)
                    mirror.calls += "page ${++page}"
                    page < 3
                }
            }
        }
        val result = SqliteSyncStore(mirror = paged).transaction<String?> {
            mirror.calls += "consumer"
            null
        }
        assertNull(result)
        assertEquals(listOf("page 1", "settle", "page 2", "settle", "page 3", "consumer", "settle"), mirror.calls)
    }

    @Test fun aTransactionCollectsFirstAndSettlesLast() = runBlocking {
        assertEquals(listOf("collect", "settle"), calls { state() })
        assertEquals(
            listOf("collect", "stored category1", "removed category1", "stored $novelId", "settle"),
            calls {
                put(category(1), 1)
                remove(category(1).ref)
                // Nothing was stored for this one: there is nothing to take back.
                remove(category(2).ref)
                remove(RecordRef(RecordKind.RESUME, "resume"))
                put(novel(), 1)
            },
        )
    }

    @Test fun aRecordIsStoredBeforeTheMirrorHearsOfIt() = runBlocking {
        val seen = ArrayList<SyncRecord?>()
        mirror.onStored = { sql, _, record -> seen += SyncRecords(sql).category(record.ref.id) }
        mirror.onRemoved = { sql, record -> seen += listOf(record, SyncRecords(sql).record(record.ref)) }
        store.transaction {
            put(category(1), 1)
            remove(category(1).ref)
        }
        // Stored when the mirror hears of it; gone when it hears it was removed, and told what it was.
        assertEquals(listOf(category(1), category(1), null), seen)
    }

    @Test fun recordsLeftOutOfAFullPullAreReportedGone() = runBlocking {
        store.transaction {
            put(category(1), 1)
            put(category(2), 2)
            put(novel(), 1)
            put(chapter(), 1)
        }
        val gone = ArrayList<SyncRecord>()
        val left = ArrayList<SyncRecord>()
        mirror.onRemoved = { sql, record ->
            gone += record
            left += SyncRecords(sql).all()
        }
        assertEquals(
            listOf("collect", "removed $novelId", "removed category1", "removed $chapterId", "settle"),
            calls { removeOlderThan(2) },
        )
        assertEquals(listOf(novel(), category(1), chapter()), gone)
        // All of them were gone from the store by the time the mirror heard of the first.
        assertEquals(listOf(category(2), category(2), category(2)), left)
        assertEquals(mapOf(category(2).ref to category(2)), store.records)
    }

    @Test fun aMirrorThatFailsUndoesTheTransaction() = runBlocking {
        store.transaction { put(category(1), 1) }
        mirror.onStored = { _, _, _ -> throw IllegalStateException("stop") }
        try {
            store.transaction {
                saveState(SyncState("owner", "device"))
                put(category(2), 1)
            }
            fail("The mirror's failure was swallowed")
        } catch (expected: IllegalStateException) {
            assertEquals("stop", expected.message)
        }
        mirror.onStored = { _, _, _ -> }
        assertNull(store.state)
        assertEquals(mapOf(category(1).ref to category(1)), store.records)
    }

    @Test fun theStoredRecordsAreReadByKindAndOwner() = runBlocking {
        val inCategory = novel().copy(categoryId = "category1", rating = 7, overrides = NovelOverrides("Mine"))
        val other = SyncRecord.Novel(SyncIds.novelId(7, "/n/2"), 7, "/n/2", false, 2, NovelSnapshot("Two"), seq = 3, hlc = stamp)
        val elsewhere = chapter().copy(chapterId = "elsewhere", novelId = other.novelId, firstReadAt = 5, progress = ChapterProgress(0.5, "a"))
        store.transaction { for (record in listOf(inCategory, other, category(1), chapter(), elsewhere)) put(record, 1) }
        store.database.transaction { sql ->
            val records = SyncRecords(sql)
            assertEquals(inCategory, records.novel(novelId))
            assertEquals(other, records.novel(other.novelId))
            assertNull(records.novel("category1"))
            assertEquals(listOf(inCategory), records.novelsIn("category1"))
            assertEquals(emptyList<SyncRecord>(), records.novelsIn("category2"))
            assertEquals(category(1), records.category("category1"))
            assertNull(records.category(novelId))
            assertEquals(chapter(), records.chapterState(chapterId))
            assertNull(records.chapterState(novelId))
            assertEquals(setOf(inCategory, other, category(1), chapter(), elsewhere), records.all().toSet())
            for (record in records.all()) assertEquals(record, records.record(record.ref))
            assertNull(records.record(RecordRef(RecordKind.CATEGORY, novelId)))
            assertNull(records.record(RecordRef(RecordKind.SOURCE, novelId)))
        }
    }

    private val server = FakeSyncService { START }
    private val engine = SyncEngine(
        "owner", SyncDevice(SyncDevice.Platform.ANDROID, "1.0"), store, server.remote, { START }, Random(1),
    )

    @Test fun whatTheMirrorCollectsIsPushedInTheSameSync() = runBlocking {
        val category = SyncEdit.PutCategory("cat_one", "One", 3)
        mirror.changes += category to START - 60_000
        // Nothing can be stamped before the device has a sync state: the change waits.
        store.transaction { }
        assertEquals(1, mirror.changes.size)

        assertEquals(SyncReport(pushed = 1, pulled = 1, fullResync = true, completedPull = true), engine.sync())
        assertTrue(mirror.changes.isEmpty())
        val pushed = server.pushes.single().edits.single()
        assertEquals(category, pushed.edit)
        // Stamped when the change was made, not when it was collected.
        assertEquals(START - 60_000, pushed.hlc.wallMillis)
    }

    @Test fun anAnsweredEditIsNoLongerQueuedWhenItsRecordIsStored() = runBlocking {
        val waiting = ArrayList<List<SyncEdit>>()
        mirror.onStored = { _, sync, record -> waiting += sync.queuedFor(record.ref, 0).map { it.edit } }
        val name = SyncEdit.PutCategory("cat_one", "One")
        val order = SyncEdit.PutCategory("cat_one", order = 4)
        engine.queue(name)
        engine.queue(order)
        engine.sync()
        // Once for each edit of the push, then once for the pull.
        assertEquals(listOf(listOf(order), emptyList(), emptyList()), waiting)
    }

    @Test fun aResetIsToldBeforeTheFirstRecordAndOnlyOnce() = runBlocking {
        engine.queue(SyncEdit.PutCategory("cat_one", name = "One"))
        engine.queue(SyncEdit.PutCategory("cat_two", name = "Two"))
        engine.sync()
        server.pageSize = 1
        server.reset()
        // The connection breaks before the first page: the next sync must still tell.
        server.failPull = server.pulls + 2
        try { engine.sync(); fail("The failure was hidden") } catch (_: SyncRemoteException) {}
        server.failPull = 0
        mirror.calls.clear()
        engine.sync()
        val told = mirror.calls.filter { it == "reset" || it.startsWith("stored") }
        assertEquals("reset", told.first())
        assertEquals(1, told.count { it == "reset" })
        assertEquals(3, told.size)
    }

    @Test fun aCursorThatIsOnlyTooOldIsNoReset() = runBlocking {
        engine.queue(SyncEdit.PutCategory("cat_one", name = "One"))
        engine.sync()
        val other = SyncEngine("owner", SyncDevice(SyncDevice.Platform.DESKTOP_LINUX, "1.0"), SqliteSyncStore(), server.remote, { START }, Random(8))
        other.queue(SyncEdit.PutCategory("cat_two", name = "Two"))
        other.queue(SyncEdit.DeleteCategory("cat_two"))
        other.sync()
        server.prune()
        mirror.calls.clear()
        assertTrue(engine.sync().fullResync)
        assertTrue("reset" !in mirror.calls)
    }

    /** The row showed the device's own edit while that waited: now it has to show what the pull brought, and nothing before it. */
    @Test fun anOldAnswerShowsTheNewerRecordAgain() = runBlocking {
        val shown = ArrayList<String>()
        mirror.onStored = { _, sync, record -> if (sync.queuedFor(record.ref, 0).isEmpty()) shown += (record as SyncRecord.Category).name }
        engine.sync()
        engine.queue(SyncEdit.PutCategory("cat_one", name = "Mine"))
        server.loseNextPushAnswer = true
        try { engine.sync(); fail("The failure was hidden") } catch (_: SyncRemoteException) {}
        val other = SyncEngine("owner", SyncDevice(SyncDevice.Platform.DESKTOP_LINUX, "1.0"), SqliteSyncStore(), server.remote, { START + 1_000 }, Random(8))
        other.queue(SyncEdit.PutCategory("cat_one", name = "Theirs"))
        other.sync()
        store.transaction { queueHiddenLock(HiddenLock.DISABLED, SyncClock.wallOnly { START }) }
        server.capped = true
        try { engine.sync(); fail("The failure was hidden") } catch (_: SyncRemoteException) {}
        assertEquals(emptyList<String>(), shown)
        server.capped = false
        engine.sync()
        assertEquals(listOf("Theirs"), shown)
    }

    private companion object {
        const val START = 1_800_000_000_000L
    }
}
