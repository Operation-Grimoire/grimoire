package io.grimoire.reading.sync

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** What the engine's own tests do not reach in [SqlSyncStore]. */
class SqlSyncStoreTest {
    private val store = SqliteSyncStore()
    private val device = "device"
    private val novel = SyncIds.novelId(7, "/n/1")
    private val stamp = Hlc(1_700_000_000_000, 2, device)

    private fun category(n: Int) = SyncEdit.PutCategory("category$n", "Category $n")

    @Test fun everyFieldOfTheStateIsKept() = runBlocking {
        assertNull(store.state)
        val first = SyncState("owner", device)
        val full = SyncState(
            "owner", device, cursor = "c1.1.9", fullResync = false, generation = 4, floor = stamp, lastQueued = stamp.after(device),
            accepted = Hlc(5, 0, ""), serverTime = 1_700_000_000_500, wallAtServerTime = 1_600_000_000_000,
            features = SyncFeatures(chapterMarks = true, pushCursor = true, blocks = true, actions = true, extensions = true),
            extensionsSeeded = true,
            extensionsSeedInFlight = true,
            extensionsAccepted = Hlc(6, 1, device),
            extensionsSeedSuppressed = true,
            previousCursor = "c1.1.5",
            pullFirst = true,
            scanDirty = true,
            extensionsActive = true,
        )
        for (state in listOf(first, full, first)) {
            store.transaction { saveState(state) }
            assertEquals(state, store.state)
        }
    }

    @Test fun aFailedTransactionKeepsNothing() = runBlocking {
        store.transaction { saveState(SyncState("owner", device)); enqueue(category(1), stamp, null) }
        try {
            store.transaction {
                saveState(SyncState("other", device))
                enqueue(category(2), stamp, null)
                dequeue(listOf(1))
                put(SyncRecord.Category("category1", "Category 1", 0, false, 1, stamp), 1)
                throw IllegalStateException("stop")
            }
            fail("The failure was hidden")
        } catch (expected: IllegalStateException) {
        }
        assertEquals("owner", store.state?.account)
        assertEquals(listOf(category(1)), store.outbox.values.map { it.edit })
        assertTrue(store.records.isEmpty())
    }

    @Test fun aPositionIsNeverUsedTwice() = runBlocking {
        val positions = store.transaction {
            val first = enqueue(category(1), stamp, null)
            val second = enqueue(category(2), stamp, stamp)
            dequeue(listOf(first.position, second.position))
            listOf(first.position, second.position, enqueue(category(3), stamp, null).position)
        }
        assertEquals(listOf(1L, 2L, 3L), positions)
    }

    @Test fun aQueuedEditIsReadAsItWasReplaced() = runBlocking {
        val changed = store.transaction {
            val queued = enqueue(category(1), stamp, null)
            assertEquals(QueuedEdit(queued.position, category(1), stamp, null), queued)
            queued.copy(
                edit = SyncEdit.DeleteCategory("other"), hlc = stamp.after(device), notBefore = Hlc(9, 0, ""),
                batch = "token", rejection = Rejection.QUOTA_EXCEEDED,
            ).also { replace(it) }
        }
        store.transaction {
            assertEquals(listOf(changed), queued(0, 10))
            assertTrue(sendable(10).isEmpty())
            // It moved to the record of its new edit.
            assertEquals(listOf(changed), queuedFor(RecordRef(RecordKind.CATEGORY, "other"), 0))
            assertTrue(queuedFor(category(1).target, 0).isEmpty())
        }
    }

    @Test fun replacingAnEditThatIsGoneFails() = runBlocking {
        try {
            store.transaction { replace(QueuedEdit(5, category(1), stamp, null)) }
            fail("Nothing was replaced")
        } catch (expected: IllegalStateException) {
        }
    }

    @Test fun theQueueIsReadInOrderAndInParts() = runBlocking {
        store.transaction {
            repeat(5) { enqueue(category(it % 2), stamp, null) }
            replace(queued(1, 1).single().copy(rejection = Rejection.INVALID))
            assertEquals(listOf(3L, 4L), queued(2, 2).map { it.position })
            assertEquals(listOf(1L, 3L, 4L), sendable(3).map { it.position })
            assertEquals(listOf(3L, 5L), queuedFor(category(0).target, 1).map { it.position })
        }
    }

    @Test fun editsForARecordAreFoundByKindAndId() = runBlocking {
        store.transaction {
            val category = enqueue(SyncEdit.PutCategory("same", "Category"), stamp, null)
            val chapter = enqueue(SyncEdit.PutChapterState("same", novel, "/c/1"), stamp, null)
            assertEquals(listOf(category), queuedFor(RecordRef(RecordKind.CATEGORY, "same"), 0))
            assertEquals(listOf(chapter), queuedFor(RecordRef(RecordKind.CHAPTER_STATE, "same"), 0))
            assertTrue(queuedFor(RecordRef(RecordKind.NOVEL, "same"), 0).isEmpty())
        }
    }

    @Test fun moreEditsLeaveTheQueueThanOneStatementTakes() = runBlocking {
        store.transaction {
            val positions = List(1_200) { enqueue(category(it), stamp, null).position }
            dequeue(positions.drop(1))
            assertEquals(listOf(1L), queued(0, 10).map { it.position })
        }
    }

    @Test fun aReasonThisVersionDoesNotKnowReadsAsOther() = runBlocking {
        store.transaction { enqueue(category(1), stamp, null) }
        store.database.transaction { it.execute("UPDATE sync_outbox SET rejection = 'FROM_A_NEWER_VERSION'") }
        assertEquals(Rejection.OTHER, store.outbox.values.single().rejection)
    }

    @Test fun everyFieldOfARecordIsKept() = runBlocking {
        val bare = listOf(
            SyncRecord.Novel(novel, 7, "/n/1", inLibrary = false, membershipRevision = 0, seq = 1, hlc = stamp),
            SyncRecord.Category("category", "", 0, hidden = false, seq = 2, hlc = stamp),
            SyncRecord.ChapterState("chapter", novel, "/c/1", read = false, seq = 3, hlc = stamp),
            SyncRecord.Resume(novel, "chapter", seq = 4, hlc = stamp),
            SyncRecord.Repo("rep_bowt24kcltoivpdkqkxubj5ho3", added = false, seq = 5, hlc = stamp),
            SyncRecord.Source("1274264049194160859", "io.grimoire.extension.en.royalroad", installed = false, seq = 6, hlc = stamp),
        )
        val full = listOf(
            SyncRecord.Novel(
                novel, 7, "/n/1", inLibrary = true, membershipRevision = 5, NovelSnapshot("Title", "Author", "https://cover", "Source"),
                NovelOverrides(null, "Me"), "category", 10, seq = 4, hlc = stamp.after(device),
            ),
            SyncRecord.Category("category", "Fantasy", 10_000, hidden = true, seq = 5, hlc = stamp),
            SyncRecord.ChapterState("chapter", novel, "/c/1", read = true, 1_600_000_000_000, ChapterProgress(0.25, "p2"), 6, stamp, "One", 1.5),
            SyncRecord.Resume(novel, "chapter", "p2", 7, stamp, "One", 1.5),
            SyncRecord.Repo(
                "rep_bowt24kcltoivpdkqkxubj5ho3",
                added = true,
                name = "Alice",
                android = AndroidRepoTarget("https://github.com/alice/my-exts/releases/download/latest/index.json"),
                desktop = DesktopRepoTarget(
                    "https://github.com/alice/my-exts/releases/download/latest/jar-index.json",
                    "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
                ),
                seq = 8,
                hlc = stamp,
            ),
            SyncRecord.Source(
                "1274264049194160859",
                "io.grimoire.extension.en.royalroad",
                installed = true,
                seq = 9,
                hlc = stamp,
                repoId = "official",
                name = "Royal Road",
                lang = "en",
            ),
        )
        // An empty group of overrides is not the same as none, and a snapshot may hold only a title.
        val between = listOf(
            SyncRecord.Novel(novel, 7, "/n/1", true, 6, NovelSnapshot("Title"), NovelOverrides(), seq = 7, hlc = stamp),
            SyncRecord.ChapterState("chapter", novel, "/c/1", read = true, progress = ChapterProgress(1.0), seq = 8, hlc = stamp, chapterNumber = 0.0),
            SyncRecord.Resume(novel, "other", seq = 9, hlc = stamp, chapterTitle = "Two"),
            SyncRecord.Repo(
                "rep_bowt24kcltoivpdkqkxubj5ho3",
                added = true,
                desktop = DesktopRepoTarget("https://github.com/alice/my-exts/releases/download/latest/jar-index.json"),
                seq = 10,
                hlc = stamp,
            ),
            SyncRecord.Source("1274264049194160859", "io.grimoire.extension.en.royalroad", installed = true, seq = 11, hlc = stamp, repoId = "official"),
        )
        val kept = HashMap<RecordRef, SyncRecord>()
        for (records in listOf(bare, full, between, bare)) {
            store.transaction { records.forEach { put(it, 1) } }
            kept += records.associateBy { it.ref }
            assertEquals(kept, store.records)
        }
        assertEquals(6, kept.size)
    }

    @Test fun onlyAChangedFractionStartsANewPlaceStamp() = runBlocking {
        val first = SyncRecord.ChapterState("chapter", novel, "/c/1", false, progress = ChapterProgress(.1), seq = 1, hlc = stamp)
        suspend fun saved(record: SyncRecord.ChapterState, generation: Long = 1): Hlc {
            store.transaction { put(record, generation) }
            return store.database.transaction { sql ->
                sql.query("SELECT COALESCE(progressHlc, hlc) FROM sync_chapter_states") { decodeHlc(it.text(0)!!) }.single()
            }
        }
        assertEquals(stamp, saved(first))
        val mark = first.copy(read = true, seq = 2, hlc = stamp.after(device))
        assertEquals(stamp, saved(mark))
        val title = mark.copy(chapterTitle = "New", seq = 3, hlc = mark.hlc.after(device))
        assertEquals(stamp, saved(title, generation = 2))
        val back = title.copy(progress = ChapterProgress(0.0), seq = 4, hlc = title.hlc.after(device))
        assertEquals(back.hlc, saved(back, generation = 2))
        assertEquals(back.hlc, saved(back.copy(read = false, seq = 5, hlc = back.hlc.after(device)), generation = 2))
    }

    @Test fun recordsLeaveOneByOneOrByGeneration() = runBlocking {
        val records = List(3) { SyncRecord.Category("category$it", "Category $it", it, false, it + 1L, stamp) } +
            SyncRecord.Novel(novel, 7, "/n/1", true, 1, seq = 9, hlc = stamp) +
            SyncRecord.ChapterState("chapter", novel, "/c/1", true, seq = 10, hlc = stamp) +
            SyncRecord.Resume(novel, "chapter", seq = 11, hlc = stamp)
        store.transaction {
            records.forEachIndexed { at, record -> put(record, generation = at + 1L) }
            remove(records[0].ref)
            // Absent, or of a kind not kept: nothing to do.
            remove(records[0].ref)
            remove(RecordRef(RecordKind.RESUME, "resume"))
            remove(RecordRef(RecordKind.SOURCE, "source"))
        }
        assertEquals(records.drop(1).associateBy { it.ref }, store.records)

        // Stored again, a record moves to the new generation. The others, of every kind, go.
        store.transaction {
            put(records[1], 7)
            removeOlderThan(7)
        }
        assertEquals(mapOf(records[1].ref to records[1]), store.records)
    }

    @Test fun whatIsNotARecordToStoreIsRefused() = runBlocking {
        for (record in listOf(SyncRecord.Deleted(RecordRef(RecordKind.NOVEL, novel), 1, stamp), SyncRecord.Other(RecordRef(RecordKind.RESUME, "r"), 1, stamp))) {
            try {
                store.transaction { put(record, 1) }
                fail("Stored ${record.ref}")
            } catch (expected: IllegalArgumentException) {
            }
        }
    }

    @Test fun creatingTheTablesAgainChangesNothing() = runBlocking {
        store.transaction { saveState(SyncState("owner", device)); enqueue(category(1), stamp, null) }
        store.database.transaction { sql -> SyncSchema.statements.forEach { sql.execute(it) } }
        assertEquals("owner", store.state?.account)
        assertEquals(1, store.outbox.size)
    }

    @Test fun theTablesOfAnOlderVersionAreBroughtUpToDateAndKeepTheirRows() = runBlocking {
        store.transaction {
            saveState(SyncState("owner", device, cursor = "c1.1.3"))
            enqueue(SyncEdit.PutChapterState("chapter", novel, "/c/1", ReadIntent(true, ReadCause.BULK)), stamp, null)
        }
        // The tables as the version before labels and resumes made them.
        store.database.transaction { sql ->
            sql.execute("DROP TABLE sync_resumes")
            sql.execute("DROP TABLE sync_chapter_states")
            sql.execute(
                "CREATE TABLE sync_chapter_states (id TEXT PRIMARY KEY NOT NULL, novelId TEXT NOT NULL, chapterUrl TEXT NOT NULL, " +
                    "read INTEGER NOT NULL, firstReadAt INTEGER, progress REAL, anchor TEXT, seq INTEGER NOT NULL, hlc TEXT NOT NULL, " +
                    "generation INTEGER NOT NULL)",
            )
            sql.execute(
                "INSERT INTO sync_chapter_states VALUES ('chapter', ?, '/c/1', 1, 9, 0.5, 'p2', 6, ?, 1)", listOf(novel, encodeHlc(stamp)),
            )
            SyncSchema.upgrade(sql)
        }
        val old = SyncRecord.ChapterState("chapter", novel, "/c/1", true, 9, ChapterProgress(0.5, "p2"), 6, stamp)
        assertEquals(mapOf(old.ref to old), store.records)
        // The resumes the old version passed over, and the labels, come with a full pull.
        // Because the old database already had a cursor and stored chapter records, upgrade conservatively
        // marks it established with pullFirst = true so an interrupted scan still finishes before pushing places.
        assertEquals(
            SyncState(
                "owner", device, null, fullResync = true, generation = 2,
                previousCursor = "c1.1.3", pullFirst = true,
            ),
            store.state,
        )
        assertEquals(1, store.outbox.size)

        val labelled = old.copy(chapterTitle = "One", chapterNumber = 1.0)
        val resume = SyncRecord.Resume(novel, "chapter", seq = 7, hlc = stamp, chapterTitle = "One", chapterNumber = 1.0)
        store.transaction { put(labelled, 1); put(resume, 1) }
        // Again, it finds nothing to do.
        store.database.transaction { SyncSchema.upgrade(it) }
        assertEquals(mapOf(old.ref to labelled, resume.ref to resume), store.records)
    }

    @Test fun theLockAndThePendingLockAreKeptAsWritten() = runBlocking {
        val pin = HiddenPin.hash("2468", ByteArray(16) { it.toByte() })
        assertNull(store.lock)
        assertNull(store.pendingLock)
        for (record in listOf(HiddenLockRecord(true, pin, 4, stamp), HiddenLockRecord(false, null, 9, stamp.after(device)))) {
            store.transaction { saveHiddenLock(record) }
            assertEquals(record, store.lock)
        }
        val pendings = listOf(
            PendingHiddenLock(HiddenLock.enabled(pin), stamp, null),
            PendingHiddenLock(HiddenLock.DISABLED, stamp.after(device), stamp, "token", Rejection.CLOCK_AHEAD),
            PendingHiddenLock(HiddenLock.enabled(pin), stamp, Hlc(5, 0, ""), batch = "other"),
        )
        for (pending in pendings) {
            store.transaction { savePendingHiddenLock(pending) }
            assertEquals(pending, store.pendingLock)
        }
        store.transaction { savePendingHiddenLock(null) }
        assertNull(store.pendingLock)
    }

    @Test fun storingALockTellsTheMirror() = runBlocking {
        val seen = ArrayList<HiddenLockRecord>()
        val mirror = object : SyncMirror {
            override suspend fun collect(sql: SyncSql, sync: SyncTransaction) {}
            override suspend fun stored(sql: SyncSql, sync: SyncTransaction, record: SyncRecord) {}
            override suspend fun removed(sql: SyncSql, sync: SyncTransaction, record: SyncRecord) {}
            override suspend fun settle(sql: SyncSql) {}
            override suspend fun hiddenLockStored(sql: SyncSql, sync: SyncTransaction, record: HiddenLockRecord) { seen += record }
        }
        val record = HiddenLockRecord(false, null, 3, stamp)
        SqliteSyncStore(mirror = mirror).transaction { saveHiddenLock(record) }
        assertEquals(listOf(record), seen)
    }

    @Test fun aStoreFromBeforeTheLockGainsItsTablesAndPullsEverythingAgain() = runBlocking {
        val stored = SyncRecord.Category("category1", "Fantasy", 0, true, seq = 2, hlc = stamp)
        store.transaction {
            saveState(SyncState("owner", device, cursor = "c1.1.3", fullResync = false))
            enqueue(category(1), stamp, null)
            put(stored, 1)
        }
        // The tables as the version before the lock made them.
        store.database.transaction { sql ->
            sql.execute("DROP TABLE sync_hidden_lock")
            sql.execute("DROP TABLE sync_hidden_lock_outbox")
            SyncSchema.upgrade(sql)
        }
        // A lock another device set before this one knew of locks is behind the cursor: a full pull brings it.
        // Because the device was settled (fullResync = false), pullFirst is set and previousCursor is retained.
        assertEquals(
            SyncState("owner", device, null, fullResync = true, generation = 2, previousCursor = "c1.1.3", pullFirst = true),
            store.state,
        )
        assertEquals(1, store.outbox.size)
        assertEquals(mapOf(stored.ref to stored), store.records)
        val record = HiddenLockRecord(false, null, 4, stamp)
        store.transaction { saveHiddenLock(record) }
        assertEquals(record, store.lock)
        // Again, it finds nothing to do.
        store.database.transaction { SyncSchema.upgrade(it) }
        assertEquals(2L, store.state?.generation)
        assertEquals(record, store.lock)
    }

    @Test fun aBookLockerFileIsKeptWithItsNovel() = runBlocking {
        val sha = "c".repeat(64)
        val url = "txt:sha256:$sha"
        val id = SyncIds.novelId(-1, url)
        val file = NovelFile(sha, 42, "txt", "text/plain", "Book.txt")
        val record = SyncRecord.Novel(id, -1, url, true, 1, NovelSnapshot("Book"), seq = 3, hlc = stamp, file = file)
        store.transaction { put(record, 1) }
        assertEquals(mapOf(record.ref to record), store.records)
        // Cleared in the cloud: the record has none.
        val cleared = record.copy(file = null, seq = 4)
        store.transaction { put(cleared, 1) }
        assertEquals(mapOf(record.ref to cleared), store.records)
        // Unnamed, and of a format a later version adds.
        val later = record.copy(file = file.copy(format = "pdf", mediaType = "application/pdf", fileName = null), seq = 5)
        store.transaction { put(later, 1) }
        assertEquals(mapOf(record.ref to later), store.records)
        // A row this version cannot take as a file reads as one with none.
        store.database.transaction { it.execute("UPDATE sync_novels SET fileSize = 0") }
        assertEquals(mapOf(record.ref to later.copy(file = null)), store.records)
        // Queued with a file, an edit reads back with it.
        val edit = SyncEdit.PutNovel(id, -1, url, file = file)
        store.transaction { enqueue(edit, stamp, null) }
        assertEquals(edit, store.outbox.values.single().edit)
    }

    @Test fun aStoreFromBeforeFilesGainsTheirColumnsAndPullsEverythingAgain() = runBlocking {
        val stored = SyncRecord.Novel(novel, 7, "/n/1", true, 1, NovelSnapshot("Title"), seq = 2, hlc = stamp)
        store.transaction {
            saveState(SyncState("owner", device, cursor = "c1.1.3", fullResync = false))
            put(stored, 1)
        }
        // The table as the version before files made it.
        store.database.transaction { sql ->
            sql.execute("ALTER TABLE sync_novels RENAME TO sync_novels_new")
            sql.execute(
                "CREATE TABLE sync_novels (id TEXT PRIMARY KEY NOT NULL, sourceId INTEGER NOT NULL, url TEXT NOT NULL, " +
                    "inLibrary INTEGER NOT NULL, membershipRevision INTEGER NOT NULL, title TEXT, author TEXT, coverUrl TEXT, " +
                    "sourceName TEXT, overrides INTEGER NOT NULL, overrideTitle TEXT, overrideAuthor TEXT, categoryId TEXT, " +
                    "rating INTEGER, seq INTEGER NOT NULL, hlc TEXT NOT NULL, generation INTEGER NOT NULL)",
            )
            sql.execute(
                "INSERT INTO sync_novels SELECT id, sourceId, url, inLibrary, membershipRevision, title, author, coverUrl, " +
                    "sourceName, overrides, overrideTitle, overrideAuthor, categoryId, rating, seq, hlc, generation FROM sync_novels_new",
            )
            sql.execute("DROP TABLE sync_novels_new")
            SyncSchema.upgrade(sql)
        }
        // A file another device kept before this one knew of files is behind the cursor: a full pull brings it.
        assertEquals(
            SyncState("owner", device, null, fullResync = true, generation = 2, previousCursor = "c1.1.3", pullFirst = true),
            store.state,
        )
        assertEquals(mapOf(stored.ref to stored), store.records)
        store.database.transaction { sql ->
            assertEquals(
                listOf("fileSha256", "fileSize", "fileFormat", "fileMediaType", "fileName"),
                SyncSchema.columns(sql, "sync_novels").takeLast(5),
            )
        }
        // Again, it finds nothing to do.
        store.database.transaction { SyncSchema.upgrade(it) }
        assertEquals(2L, store.state?.generation)
    }

    @Test fun resetTableListCoversTheEntireSyncSchema() = runBlocking {
        val tables = store.database.transaction { sql ->
            sql.query("SELECT name FROM sqlite_master WHERE type = 'table' AND name GLOB 'sync_*'") { it.text(0)!! }
        }
        assertEquals(tables.sorted(), SyncSchema.TABLES.sorted())
    }

    @Test fun clearEmptiesAllSyncTablesAtomicallyWithoutInvokingMirror() = runBlocking {
        var mirrorCalls = 0
        val mirror = object : SyncMirror {
            override suspend fun collect(sql: SyncSql, sync: SyncTransaction) { mirrorCalls++ }
            override suspend fun stored(sql: SyncSql, sync: SyncTransaction, record: SyncRecord) { mirrorCalls++ }
            override suspend fun removed(sql: SyncSql, sync: SyncTransaction, record: SyncRecord) { mirrorCalls++ }
            override suspend fun settle(sql: SyncSql) { mirrorCalls++ }
        }
        val mirrored = SqliteSyncStore(mirror = mirror)
        mirrored.transaction {
            saveState(SyncState("owner", device, cursor = "c1.1.3", floor = stamp))
            enqueue(category(1), stamp, null)
            put(SyncRecord.Novel(novel, 7, "/n/1", true, 1, seq = 1, hlc = stamp), 1)
            put(SyncRecord.Category("category1", "Fantasy", 0, false, seq = 2, hlc = stamp), 1)
            put(SyncRecord.ChapterState("chapter1", novel, "/c/1", true, seq = 3, hlc = stamp), 1)
        }
        val callsBefore = mirrorCalls
        mirrored.clear()
        assertEquals("clear() must not invoke mirror hooks", callsBefore, mirrorCalls)
        assertNull(mirrored.state)
        assertTrue(mirrored.outbox.isEmpty())
        assertTrue(mirrored.records.isEmpty())

        mirrored.transaction {
            saveState(SyncState("owner", device))
            saveHiddenLock(HiddenLockRecord(false, null, 1, stamp))
            savePendingHiddenLock(PendingHiddenLock(HiddenLock.DISABLED, stamp, null))
        }
        mirrored.clear()
        assertNull(mirrored.lock)
        assertNull(mirrored.pendingLock)
    }

    @Test fun largeLibrarySeedsAcrossBoundedTransactions() = runBlocking {
        var transactions = 0
        val baseDb = SqliteDatabase()
        val countingDb = object : SyncSqlDatabase {
            override suspend fun <T> transaction(block: suspend (SyncSql) -> T): T {
                transactions++
                return baseDb.transaction(block)
            }
        }
        val sqlStore = SqlSyncStore(countingDb)
        sqlStore.transaction { saveState(SyncState("owner", device)) }
        transactions = 0

        val edits = List(1_250) { i ->
            SyncEdit.PutChapterState(
                SyncIds.chapterId(novel, "/c/$i"),
                novel,
                "/c/$i",
                ReadIntent(true, ReadCause.BULK),
            )
        }
        val fixedClock = object : SyncClock {
            override fun wallMillis(): Long = 1_700_000_000_000L
            override fun monotonicMillis(): Long = 10_000L
        }
        val queued = sqlStore.queueChunked(edits, chunkSize = 200, clock = fixedClock)
        assertEquals(1_250, queued)
        assertEquals(7, transactions) // ceil(1250 / 200) = 7 bounded transactions

        val allOutbox = sqlStore.transaction { queued(0, 2_000) }
        assertEquals(1_250, allOutbox.size)
        assertEquals(edits, allOutbox.map { it.edit })
        // Stamps are strictly increasing across chunk boundaries.
        for (i in 1 until allOutbox.size) {
            assertTrue("Stamp at $i must exceed ${i - 1}", allOutbox[i].hlc > allOutbox[i - 1].hlc)
        }

        // SqlSyncStore.seedInChunks gives direct (sql, sync, limit) per bounded transaction.
        sqlStore.clear()
        sqlStore.transaction { saveState(SyncState("owner", device)) }
        transactions = 0
        var offset = 0
        val chunksRun = sqlStore.seedInChunks(chunkSize = 250) { _, sync, limit ->
            val end = minOf(offset + limit, edits.size)
            for (i in offset until end) {
                sync.queue(edits[i], fixedClock)
            }
            offset = end
            offset < edits.size
        }
        assertEquals(5, chunksRun) // 1250 / 250 = 5
        assertEquals(5, transactions)
        assertEquals(1_250, sqlStore.transaction { queued(0, 2_000) }.size)
    }

    @Test fun chapterMarksEntriesPersistWithFallbackMetadataAndQueryByNovel() = runBlocking {
        val otherNovel = SyncIds.novelId(7, "/n/2")
        val marks = SyncEdit.PutChapterMarks(
            novel, read = true, cause = ReadCause.BULK, firstReadAt = 1_700_000_000_000,
            chapters = listOf(ChapterMark("/c/1", "One", 1.0), ChapterMark("/c/2", "Two", 2.0)),
        )
        val otherMarks = SyncEdit.PutChapterMarks(otherNovel, read = false, cause = ReadCause.EXPLICIT, chapters = listOf(ChapterMark("/c/9")))
        val single = SyncEdit.PutChapterState(SyncIds.chapterId(novel, "/c/1"), novel, "/c/1", ReadIntent(false, ReadCause.EXPLICIT))
        val updated = store.transaction {
            val first = enqueue(marks, stamp, null)
            enqueue(otherMarks, stamp, null)
            enqueue(single, stamp, null)
            first.copy(
                batch = "tok-1", fallback = true, batchStart = 1, batchSize = 1,
                rejection = Rejection.QUOTA_EXCEEDED, rejectionDetail = "chapter_states", rejectionQuotaCode = "chapter_states",
            ).also { replace(it) }
        }
        store.transaction {
            assertEquals(listOf(updated), queuedChapterMarks(novel))
            assertEquals(listOf(otherMarks), queuedChapterMarks(otherNovel).map { it.edit })
            assertEquals(listOf(single), queuedFor(single.target, 0).map { it.edit })
            assertTrue(queuedFor(RecordRef(RecordKind.NOVEL, novel), 0).isEmpty())
        }
    }

    @Test fun aStoreFrom080UpgradesAndKeepsOldOutboxEntriesWorking() = runBlocking {
        val single = SyncEdit.PutChapterState(SyncIds.chapterId(novel, "/c/1"), novel, "/c/1", ReadIntent(true, ReadCause.EXPLICIT))
        store.transaction {
            saveState(SyncState("owner", device, cursor = "c1.1.5", fullResync = false))
            enqueue(single, stamp, null)
        }
        // Recreate sync_state, sync_outbox, and drop sync_repos/sync_sources as 0.8.0 had them.
        store.database.transaction { sql ->
            sql.execute("DROP TABLE sync_repos")
            sql.execute("DROP TABLE sync_sources")
            sql.execute("ALTER TABLE sync_state RENAME TO sync_state_old")
            sql.execute(
                "CREATE TABLE sync_state (id INTEGER PRIMARY KEY NOT NULL CHECK (id = 1), account TEXT NOT NULL, " +
                    "deviceId TEXT NOT NULL, cursor TEXT, fullResync INTEGER NOT NULL, generation INTEGER NOT NULL, " +
                    "floor TEXT, lastQueued TEXT, accepted TEXT, serverTime INTEGER, wallAtServerTime INTEGER)",
            )
            sql.execute(
                "INSERT INTO sync_state SELECT id, account, deviceId, cursor, fullResync, generation, " +
                    "floor, lastQueued, accepted, serverTime, wallAtServerTime FROM sync_state_old",
            )
            sql.execute("DROP TABLE sync_state_old")
            sql.execute("ALTER TABLE sync_outbox RENAME TO sync_outbox_old")
            sql.execute(
                "CREATE TABLE sync_outbox (position INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, kind TEXT NOT NULL, " +
                    "record TEXT NOT NULL, edit TEXT NOT NULL, hlc TEXT NOT NULL, notBefore TEXT, batch TEXT, rejection TEXT)",
            )
            sql.execute(
                "INSERT INTO sync_outbox SELECT position, kind, record, edit, hlc, notBefore, batch, rejection FROM sync_outbox_old",
            )
            sql.execute("DROP TABLE sync_outbox_old")
            SyncSchema.upgrade(sql)
        }
        assertEquals(
            SyncState("owner", device, cursor = null, fullResync = true, generation = 2, previousCursor = "c1.1.5", pullFirst = true),
            store.state,
        )
        assertEquals(listOf(single), store.outbox.values.map { it.edit })
        store.database.transaction { sql ->
            assertTrue(SyncSchema.columns(sql, "sync_repos").isNotEmpty())
            assertTrue(SyncSchema.columns(sql, "sync_sources").isNotEmpty())
            assertTrue(SyncSchema.columns(sql, "sync_pending_reconcile").isNotEmpty())
        }
        // Idempotent second call: does not trigger another full pull or bump generation again.
        store.database.transaction { SyncSchema.upgrade(it) }
        assertEquals(
            SyncState("owner", device, cursor = null, fullResync = true, generation = 2, previousCursor = "c1.1.5", pullFirst = true),
            store.state,
        )

        // Brand-new v0.8.0 install with no cursor and no baseline stays unestablished (pullFirst = false).
        val freshStore = SqliteSyncStore()
        freshStore.transaction { saveState(SyncState("owner", device, cursor = null, fullResync = true)) }
        freshStore.database.transaction { sql ->
            sql.execute("DROP TABLE sync_pending_reconcile")
            SyncSchema.upgrade(sql)
        }
        assertFalse(freshStore.state!!.pullFirst)
    }

    @Test fun libraryAndExtensionQueriesAndDropExtensionEditsWorkSeparately() = runBlocking {
        val repoId = "rep_bowt24kcltoivpdkqkxubj5ho3"
        val sourceId = "1274264049194160859"
        val autoRepo = SyncEdit.PutRepo(repoId, added = true, android = AndroidRepoTarget("https://github.com/alice/my-exts/releases/download/latest/index.json"), onlyIfMissing = true)
        val readerSource = SyncEdit.PutSource(sourceId, "io.grimoire.extension.en.royalroad", installed = true, repoId = "official", onlyIfMissing = false)
        val autoSource = SyncEdit.PutSource("8079458636447419378", "io.grimoire.extension.en.novelfull", installed = true, repoId = "official", onlyIfMissing = true)
        store.transaction {
            val e1 = enqueue(autoRepo, stamp, null, queuedWallMillis = 10_000L)
            val e2 = enqueue(readerSource, stamp.after(device), null, queuedWallMillis = 11_000L)
            val e3 = enqueue(autoSource, stamp.after(device).after(device), null, queuedWallMillis = 12_000L)
            val lib = enqueue(category(1), stamp, null, queuedWallMillis = 13_000L)
            replace(e3.copy(batch = "in-flight"))
            assertEquals(10_000L, e1.queuedWallMillis)
            assertEquals(listOf(lib.position), sendableLibrary(10).map { it.position })
            assertEquals(listOf(e1.position, e2.position, e3.position), sendableExtensions(10).map { it.position })
            assertEquals(listOf(e3.position), unansweredExtensions().map { it.position })
            assertTrue(unansweredLibrary().isEmpty())

            // automaticOnly drops ONLY never-sent automatic writes (e1), preserving reader (e2), in-flight (e3), and library (lib).
            assertEquals(1, dropExtensionEdits(automaticOnly = true))
            assertEquals(listOf(e2.position, e3.position), sendableExtensions(10).map { it.position })
            assertEquals(listOf(lib.position), sendableLibrary(10).map { it.position })

            // automaticOnly = false drops ALL extension edits, leaving library untouched.
            assertEquals(2, dropExtensionEdits(automaticOnly = false))
            assertTrue(sendableExtensions(10).isEmpty())
            assertEquals(listOf(lib.position), sendableLibrary(10).map { it.position })
        }
    }
}
