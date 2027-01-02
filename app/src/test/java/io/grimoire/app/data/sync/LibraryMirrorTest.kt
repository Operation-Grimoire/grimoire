package io.grimoire.app.data.sync

import io.grimoire.reading.sync.SourceFileConsent
import io.grimoire.reading.sync.SyncEngine
import io.grimoire.app.data.book.LOCAL_SOURCE_ID
import io.grimoire.app.data.local.entity.CategoryEntity
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.reading.ActiveReaderTracker
import io.grimoire.app.data.reading.DeferredChapterRelease
import io.grimoire.app.data.reading.resolveResume
import io.grimoire.app.data.reading.selectContinueChapter
import io.grimoire.reading.sync.ChapterProgress
import io.grimoire.reading.sync.Choice
import io.grimoire.reading.sync.EditResult
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.Membership
import io.grimoire.reading.sync.NovelOverrides
import io.grimoire.reading.sync.NovelSnapshot
import io.grimoire.reading.sync.PullResponse
import io.grimoire.reading.sync.PushResponse
import io.grimoire.reading.sync.QueuedEdit
import io.grimoire.reading.sync.ReadCause
import io.grimoire.reading.sync.ReadIntent
import io.grimoire.reading.sync.RecordKind
import io.grimoire.reading.sync.RecordRef
import io.grimoire.reading.sync.Rejection
import io.grimoire.reading.sync.SqlSyncStore
import io.grimoire.reading.sync.StampedEdit
import io.grimoire.reading.sync.SyncDevice
import io.grimoire.reading.sync.SyncEdit
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.SyncRecords
import io.grimoire.reading.sync.SyncRemote
import io.grimoire.reading.sync.SyncReport
import io.grimoire.reading.sync.SyncSql
import io.grimoire.reading.sync.SyncSqlDatabase
import io.grimoire.reading.sync.SyncState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Random

/**
 * [LibraryMirror] on the app's own tables, written the way Room writes them: what
 * it queues for a change in the library, and what it writes for a record.
 */
class LibraryMirrorTest {
    private var seq = 0L
    private var seed = 0L

    /** Stands in for the service where a test needs its answer: the last writer of each field wins. */
    private val service = HashMap<RecordRef, SyncRecord>()

    private val stamps = HashMap<Pair<RecordRef, String>, Hlc>()

    /** Whether what [edit] says of this [field] is later than what the account has, as the service weighs it. */
    private fun isLater(edit: SyncEdit, field: String, hlc: Hlc): Boolean {
        val old = stamps[edit.target to field]?.takeIf { edit.target in service }
        return (old == null || hlc >= old).also { if (it) stamps[edit.target to field] = hlc }
    }

    private fun answer(entry: QueuedEdit): SyncRecord = answer(entry.edit, entry.hlc)

    private fun answer(edit: SyncEdit, hlc: Hlc): SyncRecord {
        val record = when (edit) {
            is SyncEdit.PutNovel -> {
                val old = service[edit.target] as? SyncRecord.Novel
                    ?: SyncRecord.Novel(edit.novelId, edit.sourceId, edit.novelUrl, false, 0, seq = 0, hlc = hlc)
                val moved = edit.membership != null && edit.membership!!.inLibrary != old.inLibrary
                val category = edit.category?.takeIf { isLater(edit, "category", hlc) }
                val rating = edit.rating?.takeIf { isLater(edit, "rating", hlc) }
                old.copy(
                    inLibrary = edit.membership?.inLibrary ?: old.inLibrary,
                    membershipRevision = old.membershipRevision + if (moved) 1 else 0,
                    snapshot = edit.snapshot?.takeIf { isLater(edit, "snapshot", hlc) } ?: old.snapshot,
                    overrides = edit.overrides?.takeIf { isLater(edit, "overrides", hlc) } ?: old.overrides,
                    categoryId = if (category == null) old.categoryId else (category as? Choice.Set)?.value,
                    rating = if (rating == null) old.rating else (rating as? Choice.Set)?.value,
                    seq = ++seq, hlc = maxOf(old.hlc, hlc),
                )
            }
            is SyncEdit.PutCategory -> {
                // A delete is final: the answer to a later edit is the deletion.
                (service[edit.target] as? SyncRecord.Deleted)?.let { return it }
                val old = service[edit.target] as? SyncRecord.Category
                SyncRecord.Category(
                    edit.categoryId,
                    edit.name?.takeIf { isLater(edit, "name", hlc) } ?: old!!.name,
                    edit.order?.takeIf { isLater(edit, "order", hlc) } ?: old?.order ?: 0,
                    edit.hidden?.takeIf { isLater(edit, "hidden", hlc) } ?: old?.hidden ?: false,
                    ++seq, maxOf(hlc, old?.hlc ?: hlc),
                )
            }
            is SyncEdit.DeleteCategory -> SyncRecord.Deleted(edit.target, ++seq, hlc)
            is SyncEdit.PutChapterState -> {
                val old = service[edit.target] as? SyncRecord.ChapterState
                val label = edit.hasLabel() && isLater(edit, "label", hlc)
                val read = edit.read?.takeIf { isLater(edit, "read", hlc) }
                val progress = edit.progress?.takeIf { isLater(edit, "progress", hlc) }
                SyncRecord.ChapterState(
                    edit.chapterId, edit.novelId, edit.chapterUrl, read?.read ?: old?.read ?: false,
                    listOfNotNull(old?.firstReadAt, edit.firstReadAt).minOrNull(), progress ?: old?.progress, ++seq, listOfNotNull(old?.hlc, hlc).max(),
                    if (label) edit.chapterTitle else old?.chapterTitle,
                    if (label) edit.chapterNumber else old?.chapterNumber,
                )
            }
            is SyncEdit.PutResume -> {
                (service[edit.target] as? SyncRecord.Resume)?.takeIf { it.hlc > hlc }?.let { return it }
                SyncRecord.Resume(edit.novelId, edit.chapterId, edit.anchor, ++seq, hlc, edit.chapterTitle, edit.chapterNumber)
            }
            is SyncEdit.PutRepo -> SyncRecord.Repo(
                edit.repoId, edit.added != false, edit.name, edit.android, edit.desktop, ++seq, hlc,
            )
            is SyncEdit.PutSource -> SyncRecord.Source(
                edit.sourceId, edit.packageName, edit.installed, ++seq, hlc, edit.repoId, edit.name, edit.lang,
            )
            is SyncEdit.PutChapterMarks -> error("PutChapterMarks is sent as chapterMarks, not a single edit")
        }
        service[record.ref] = record
        return record
    }

    private fun SyncEdit.PutChapterState.hasLabel() = chapterTitle != null || chapterNumber != null

    /** The same stand-in, as the engine reaches the service. */
    private val remote = object : SyncRemote {
        override suspend fun register(deviceId: String, device: SyncDevice) = Unit

        override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>): PushResponse {
            edits.forEach { answer(it.edit, it.hlc) }
            val results = edits.map { EditResult.Accepted(EditResult.Outcome.APPLIED, service.getValue(it.edit.target)) }
            return PushResponse(results, System.currentTimeMillis())
        }

        override suspend fun pull(deviceId: String, cursor: String?, limit: Int): PullResponse {
            val after = cursor?.toLong() ?: 0
            val changes = service.values.filter { it.seq > after }.sortedBy { it.seq }
            return PullResponse(changes, (changes.lastOrNull()?.seq ?: after).toString(), true, System.currentTimeMillis())
        }
    }

    private inner class Device(
        install: Boolean = true,
        state: Boolean = true,
        sourcePackageFor: (Long) -> String? = { if (it == LOCAL_SOURCE_ID) "local" else "source" },
        sourceNameFor: (Long) -> String? = { null },
        deferIfChapterActive: (Long, Boolean) -> Boolean = { _, _ -> false },
        fallbackChapterName: (Double?) -> String = LibraryMirror::defaultFallbackChapterName,
        deviceId: String = DEVICE,
    ) : LibraryInstall(remote, Random(++seed), Random(++seed), sourcePackageFor, sourceNameFor, deferIfChapterActive, fallbackChapterName) {
        init {
            if (install) install()
            if (state) runBlocking { store.transaction { saveState(SyncState("owner", deviceId)) } }
        }

        /** Collects, and settles what is queued the way the engine does when the service answers. */
        fun sent(): List<SyncEdit> = sync {
            val all = queued(0, 10_000)
            for (entry in all) {
                dequeue(listOf(entry.position))
                when (val record = answer(entry)) {
                    is SyncRecord.Deleted -> remove(record.ref)
                    else -> put(record, 1)
                }
            }
            all
        }.map { it.edit }

        /** A full pull has ended: sync holds all the account has. */
        fun pulledAll() = sync { saveState(state()!!.copy(cursor = "c", fullResync = false)) }

        /** Records another device changed arrive from the service. */
        fun pull(vararg records: SyncRecord) = sync {
            for (record in records) {
                service[record.ref] = record
                put(record, 1)
            }
        }
    }

    private fun novel(n: Int, favorite: Boolean = true, sourceId: Long = SOURCE) = NovelEntity(
        sourceId = sourceId, url = "/n/$n", title = "Novel $n", author = "Author $n", thumbnailUrl = "https://covers.test/$n",
        favorite = favorite,
    )

    private fun chapter(novel: Long, c: Int, read: Boolean = false, firstReadAt: Long? = null) =
        ChapterEntity(novelId = novel, url = "/c/$c", name = "Chapter $c", read = read, firstReadAt = firstReadAt)

    private fun novelId(n: Int) = SyncIds.novelId(SOURCE, "/n/$n")
    private fun chapterId(n: Int, c: Int) = SyncIds.chapterId(novelId(n), "/c/$c")
    private fun put(n: Int) = SyncEdit.PutNovel(novelId(n), SOURCE, "/n/$n")
    private fun snapshot(n: Int) = NovelSnapshot("Novel $n", "Author $n", "https://covers.test/$n")
    private fun entered(n: Int, base: Long = 0) = put(n).copy(membership = Membership(true, base), snapshot = snapshot(n))
    private fun state(n: Int, c: Int) = SyncEdit.PutChapterState(chapterId(n, c), novelId(n), "/c/$c", chapterTitle = "Chapter $c")
    private fun read(cause: ReadCause = ReadCause.EXPLICIT) = ReadIntent(true, cause)

    private fun novelRecord(
        n: Int, inLibrary: Boolean = true, revision: Long = 1, category: String? = null, rating: Int? = null,
        overrides: NovelOverrides? = null,
    ) = SyncRecord.Novel(novelId(n), SOURCE, "/n/$n", inLibrary, revision, snapshot(n), overrides, category, rating, ++seq, STAMP)

    private fun chapterRecord(n: Int, c: Int, read: Boolean = true, firstReadAt: Long? = null) =
        SyncRecord.ChapterState(chapterId(n, c), novelId(n), "/c/$c", read, firstReadAt, seq = ++seq, hlc = STAMP, chapterTitle = "Chapter $c")

    private fun categoryRecord(id: String, name: String, order: Int = 0, hidden: Boolean = false) =
        SyncRecord.Category(id, name, order, hidden, ++seq, STAMP)

    // ---- Setting up ----

    @Test fun nothingIsNotedUntilSyncIsInstalledAndNothingAfterItIsTakenOut() {
        val a = Device(install = false)
        val schema = a.database.schema()
        fun change() {
            val novel = a.save(novel(1))
            a.save(chapter(novel, 1, read = true))
            a.save(CategoryEntity(name = "Fantasy"))
            a.exec("DELETE FROM novels WHERE id = ?", novel)
        }
        change()
        assertEquals(emptyList<String>(), a.notes())
        assertEquals(emptyList<SyncEdit>(), a.edits())

        a.install()
        assertEquals(
            LibraryMirror.TRIGGERS.keys + LibraryMirror.PRIVATE_TRIGGERS.keys + "sync_known_read_noted" + "sync_known_read_gone" + "sync_known_read_over" + "table ${LibraryMirror.INCOGNITO}" + "table ${LibraryMirror.INCOGNITO_PROGRESS}" +
                "table ${LibraryMirror.MIRRORED_RESUMES}" + "table sync_openings" + "table sync_signed_out" + "table sync_open_moves" + "table sync_known_read" + "table sync_places_outside" + "table sync_unread_here" + "table sync_taken_back" + "index sqlite_autoindex_sync_taken_back_1" + "table sync_devices" + "index index_sync_changes_row",
            (a.database.schema().keys - schema.keys).map { it.removePrefix("trigger ") }.toSet(),
        )
        change()
        assertTrue(a.notes().isNotEmpty())
        a.edits()
        val original = checkNotNull(a.categoryId(3))
        a.exec("UPDATE categories SET name = 'Renamed' WHERE id = 3")
        assertEquals(listOf("category 3 changed"), a.notes())

        a.uninstall()
        // Whether incognito is on, and what notes what is made in it, outlasts a sign-out.
        assertEquals(
            schema.keys + LibraryMirror.PRIVATE_TRIGGERS.keys.map { "trigger $it" } + "table ${LibraryMirror.INCOGNITO}" + "table ${LibraryMirror.INCOGNITO_PROGRESS}" +
                "table ${LibraryMirror.MIRRORED_RESUMES}" + "table sync_openings" + "table sync_signed_out" + "table sync_known_read" + "table sync_places_outside" + "table sync_unread_here" + "table sync_taken_back" + "index sqlite_autoindex_sync_taken_back_1" +
                "trigger sync_known_read_noted" + "trigger sync_known_read_gone" + "trigger sync_known_read_over",
            a.database.schema().keys,
        )
        assertEquals(emptyList<String>(), a.notes())
        assertEquals(original, a.categoryId(3))
        change()
        a.exec("DELETE FROM categories WHERE id = 3")
        assertEquals(emptyList<String>(), a.notes())
        a.install()
        assertNull(a.categoryId(3))
    }

    @Test fun theLibraryAsItIsGoesOutWithTheFirstSync() {
        val a = Device(install = false)
        val fantasy = a.save(CategoryEntity(name = "Fantasy", order = 2))
        val later = a.save(CategoryEntity(name = "Later", order = 20_000, isHidden = true))
        val one = a.save(novel(1).copy(categoryId = fantasy, userRating = 8, overrideTitle = "Mine", lastReadAt = 5))
        val two = a.save(novel(2).copy(categoryId = 1, userRating = 0))
        val browsed = a.save(novel(3, favorite = false).copy(userRating = 9))
        val book = a.save(novel(4, sourceId = LOCAL_SOURCE_ID))
        a.save(chapter(one, 1, read = true, firstReadAt = T))
        a.save(chapter(one, 2))
        a.save(chapter(one, 3, firstReadAt = T + 1))
        a.save(chapter(two, 1, read = true, firstReadAt = EARLY))
        a.save(chapter(browsed, 1, read = true, firstReadAt = T))
        a.save(chapter(book, 1, read = true, firstReadAt = T))

        a.install()
        assertEquals(listOf("category 2 changed", "category 3 changed", "novel 1 entered", "novel 2 entered"), a.notes())
        val edits = a.edits()
        val fantasyId = a.categoryId(fantasy)!!
        val laterId = a.categoryId(later)!!
        assertEquals(
            listOf(
                SyncEdit.PutCategory(fantasyId, "Fantasy", 2, false),
                // The service takes an order up to 10000.
                SyncEdit.PutCategory(laterId, "Later", 10_000, true),
                entered(1).copy(overrides = NovelOverrides("Mine"), rating = Choice.Set(8)),
                put(1).copy(category = Choice.Set(fantasyId)),
                state(1, 1).copy(read = read(ReadCause.BULK), firstReadAt = T),
                // Read once and marked unread since: the first read still counts.
                state(1, 3).copy(firstReadAt = T + 1),
                // In the default category, and 0 is not a rating: neither is sent.
                entered(2),
                // A first read from before the app existed is not one the service takes.
                state(2, 1).copy(read = read(ReadCause.BULK)),
            ),
            edits,
        )
        assertTrue(fantasyId.startsWith("cat_") && laterId.startsWith("cat_") && fantasyId != laterId)

        // Installing again, as at every start, notes nothing more and leaves the schema alone.
        val version = a.long("PRAGMA schema_version")
        a.install()
        assertEquals(version, a.long("PRAGMA schema_version"))
        assertEquals(emptyList<String>(), a.notes())
        assertEquals(edits, a.edits())
    }

    @Test fun aPullBeforeInstallingTheNewMirrorNeedsNoOpenMovesTable() = runBlocking {
        val a = Device()
        try {
            // As on beta 428, the mirror is installed but has no table for signed-out open moves.
            a.exec("DROP TABLE sync_open_moves")
            val book = novelRecord(1)
            service[book.ref] = book
            assertEquals(SyncReport(pulled = 1, fullResync = true, completedPull = true), a.engine.sync())
            assertEquals(1L, a.long("SELECT favorite FROM novels WHERE url = '/n/1'"))
            assertFalse("table sync_open_moves" in a.database.schema())
            a.install()
            assertEquals(0L, a.long("SELECT COUNT(*) FROM sync_open_moves"))
        } finally {
            a.database.close()
        }
    }

    @Test fun installReplacesTheTriggersOfAnotherVersion() {
        val a = Device()
        val wanted = a.database.schema()
        a.exec("DROP TRIGGER ${LibraryMirror.PREFIX}novel_rating")
        a.exec("CREATE TRIGGER ${LibraryMirror.PREFIX}old AFTER DELETE ON repos BEGIN DELETE FROM sync_changes; END")
        a.save(chapter(a.save(novel(1)), 1, read = true, firstReadAt = T))
        a.sent()

        a.install()
        assertEquals(wanted, a.database.schema())
        // That version sent what was read, so nothing is noted again: in a large library that is a lot.
        assertEquals(emptyList<String>(), a.notes())
        // Only the first install sends the library.
        a.assertQuiet()
    }

    @Test fun notesWaitUntilTheDeviceHasASyncState() {
        val a = Device(state = false)
        a.save(novel(1))
        assertEquals(emptyList<SyncEdit>(), a.edits())
        assertEquals(listOf("novel 1 membership"), a.notes())

        a.sync { saveState(SyncState("owner", DEVICE)) }
        assertEquals(listOf(entered(1)), a.edits())
        assertEquals(emptyList<String>(), a.notes())
    }

    // ---- From the app to sync ----

    @Test fun anEditCarriesTheTimeOfTheChangeNotOfTheSync() {
        val a = Device()
        val before = System.currentTimeMillis()
        val novel = a.save(novel(1))
        a.save(chapter(novel, 1))
        val after = System.currentTimeMillis()
        val noted = a.long("SELECT at FROM sync_changes")!!
        assertTrue("$before <= $noted <= $after", noted in before..after)

        a.exec("UPDATE sync_changes SET at = ?", T)
        a.exec("UPDATE chapters SET read = 1, firstReadAt = ? WHERE id = 1", T + 500)
        a.exec("UPDATE sync_changes SET at = ? WHERE kind = 'chapter' AND field = 'read'", T + 1_000)
        assertEquals(
            listOf(entered(1) to Hlc(T, 0, DEVICE), state(1, 1).copy(read = read(), firstReadAt = T + 500) to Hlc(T + 1_000, 0, DEVICE)),
            a.queue().map { it.edit to it.hlc },
        )
    }

    @Test fun editsAreQueuedInTheOrderOfTheLastChangeToEachRow() {
        val a = Device()
        a.save(novel(1))
        a.save(novel(2))
        a.exec("UPDATE novels SET userRating = 4 WHERE id = 1")
        assertEquals(listOf("novel 1 membership", "novel 2 membership", "novel 1 rating"), a.notes())
        for ((id, at) in listOf(1 to T, 2 to T + 10, 3 to T + 20)) a.exec("UPDATE sync_changes SET at = ? WHERE id = ?", at, id)
        // Novel 1 changed last, so it goes last, and no stamp has to move.
        assertEquals(
            listOf(entered(2) to Hlc(T + 10, 0, DEVICE), entered(1).copy(rating = Choice.Set(4)) to Hlc(T + 20, 0, DEVICE)),
            a.queue().map { it.edit to it.hlc },
        )
    }

    @Test fun aNovelSyncDoesNotHoldInTheLibraryIsSentAsInIt() {
        val a = Device()
        a.save(novel(1))
        // The edit that said so is gone from the queue without an answer.
        a.sync { dequeue(queued(0, 10).map { it.position }) }
        a.exec("UPDATE novels SET userRating = 4 WHERE id = 1")
        assertEquals(listOf("novel 1 rating"), a.notes())
        assertEquals(listOf(entered(1).copy(rating = Choice.Set(4))), a.edits())
    }

    @Test fun aWriteOfTheWholeRowQueuesOnlyWhatChanged() {
        val a = Device()
        val row = novel(1).copy(id = 1, userRating = 4)
        a.save(row)
        a.sent()

        // What a refresh from the source does: every column is written, and none that sync carries changes.
        a.save(row.copy(title = "Renamed", author = null, thumbnailUrl = "https://covers.test/new", lastUpdated = 9, description = "New"))
        assertEquals(emptyList<String>(), a.notes())

        a.save(row.copy(userRating = 6, lastUpdated = 10))
        assertEquals(listOf("novel 1 rating"), a.notes())
        assertEquals(listOf(put(1).copy(rating = Choice.Set(6))), a.edits())
    }

    @Test fun eachFieldOfANovelIsQueuedByItself() {
        val a = Device()
        val fantasy = a.save(CategoryEntity(name = "Fantasy"))
        a.save(novel(1))
        a.sent()
        val id = a.categoryId(fantasy)!!

        a.exec("UPDATE novels SET categoryId = ? WHERE id = 1", fantasy)
        assertEquals(listOf(put(1).copy(category = Choice.Set(id))), a.sent())
        a.exec("UPDATE novels SET categoryId = NULL WHERE categoryId = ?", fantasy)
        assertEquals(listOf(put(1).copy(category = Choice.Clear)), a.sent())
        a.exec("UPDATE novels SET userRating = 10 WHERE id = 1")
        assertEquals(listOf(put(1).copy(rating = Choice.Set(10))), a.sent())
        a.exec("UPDATE novels SET userRating = NULL WHERE id = 1")
        assertEquals(listOf(put(1).copy(rating = Choice.Clear)), a.sent())
        a.exec("UPDATE novels SET overrideTitle = 'Mine', overrideAuthor = 'Me', overrideDescription = 'Not synced' WHERE id = 1")
        assertEquals(listOf(put(1).copy(overrides = NovelOverrides("Mine", "Me"))), a.sent())
        a.exec("UPDATE novels SET overrideTitle = NULL WHERE id = 1")
        assertEquals(listOf(put(1).copy(overrides = NovelOverrides(author = "Me"))), a.sent())
        // Several fields changed between two syncs go in one edit.
        a.exec("UPDATE novels SET overrideAuthor = NULL, userRating = 3 WHERE id = 1")
        a.exec("UPDATE novels SET categoryId = ? WHERE id = 1", fantasy)
        assertEquals(
            listOf(put(1).copy(overrides = NovelOverrides(), category = Choice.Set(id), rating = Choice.Set(3))),
            a.sent(),
        )
    }

    @Test fun whatIsKnownComesFromTheRecordAndTheQueueOnTopOfIt() {
        val a = Device()
        a.save(novel(1))
        a.sent()
        a.pull(novelRecord(1, revision = 3, rating = 7))
        assertEquals(listOf("1|1|null|7|null|null"), a.novels())

        // Back to the stored value: nothing to send.
        a.exec("UPDATE novels SET userRating = 2 WHERE id = 1")
        a.exec("UPDATE novels SET userRating = 7 WHERE id = 1")
        assertEquals(emptyList<SyncEdit>(), a.edits())

        a.exec("UPDATE novels SET userRating = 2 WHERE id = 1")
        assertEquals(listOf(put(1).copy(rating = Choice.Set(2))), a.edits())
        // Back to the stored value while the edit to 2 still waits: the queue must say so.
        a.exec("UPDATE novels SET userRating = 7 WHERE id = 1")
        assertEquals(listOf(put(1).copy(rating = Choice.Set(2)), put(1).copy(rating = Choice.Set(7))), a.edits())
        // To the queued value again: nothing more.
        a.exec("UPDATE novels SET userRating = 1 WHERE id = 1")
        a.exec("UPDATE novels SET userRating = 7 WHERE id = 1")
        assertEquals(2, a.sent().size)

        // The base of a membership choice is the revision this device has seen.
        a.exec("UPDATE novels SET favorite = 0 WHERE sourceId = ? AND url = ?", SOURCE, "/n/1")
        assertEquals(listOf(put(1).copy(membership = Membership(false, 3))), a.sent())
    }

    @Test fun anEditStillQueuedIsWhatSyncKnowsOfEachField() {
        val a = Device()
        val fantasy = a.save(CategoryEntity(name = "Fantasy"))
        val novel = a.save(novel(1))
        a.save(chapter(novel, 1))
        val first = a.edits()
        assertEquals(entered(1), first.last())
        val id = a.categoryId(fantasy)!!

        // In the library by an edit that still waits: it is not said again.
        a.exec("UPDATE novels SET categoryId = ?, overrideTitle = 'Mine' WHERE id = 1", fantasy)
        val set = put(1).copy(category = Choice.Set(id), overrides = NovelOverrides("Mine"))
        assertEquals(first + set, a.edits())
        // Back to what the service would say, while those edits wait: the queue must say so.
        a.exec("UPDATE novels SET categoryId = NULL, overrideTitle = NULL WHERE id = 1")
        val unset = put(1).copy(category = Choice.Clear, overrides = NovelOverrides())
        assertEquals(first + set + unset, a.edits())

        // A first read that waits, and an earlier one from the service: the earlier is the one to beat.
        a.exec("UPDATE chapters SET read = 1, firstReadAt = ? WHERE id = 1", T + 50)
        val read = state(1, 1).copy(read = read(), firstReadAt = T + 50)
        a.pull(chapterRecord(1, 1, firstReadAt = T + 10))
        assertEquals(listOf("1|1|${T + 50}"), a.chapters())
        a.exec("UPDATE chapters SET firstReadAt = ? WHERE id = 1", T + 30)
        assertEquals(first + set + unset + read, a.edits())

        // Leaving is a change from the queued choice, based on the revision the device has seen.
        a.exec("UPDATE novels SET favorite = 0 WHERE id = 1")
        assertEquals(first + set + unset + read + put(1).copy(membership = Membership(false, 0)), a.edits())
    }

    @Test fun anEditTheServiceRefusedHoldsNothingBackAndGoesWhenItsRowChanges() {
        val a = Device()
        val fantasy = a.save(CategoryEntity(name = "Fantasy"))
        for (n in 1..2) a.save(novel(n))
        a.sent()
        val id = a.categoryId(fantasy)!!

        a.exec("UPDATE novels SET userRating = 5 WHERE id = 1")
        a.exec("UPDATE novels SET userRating = 6 WHERE id = 2")
        a.save(CategoryEntity(id = fantasy, name = "Refused"))
        a.save(novel(3))
        a.sync { for (entry in queued(0, 100)) replace(entry.copy(rejection = Rejection.QUOTA_EXCEEDED)) }
        val refused = a.edits()
        assertEquals(
            listOf(
                put(1).copy(rating = Choice.Set(5)), put(2).copy(rating = Choice.Set(6)),
                SyncEdit.PutCategory(id, name = "Refused"), entered(3),
            ),
            refused,
        )

        // The service's record is the row when it next arrives. The refused edits stay, for a retry.
        a.pull(novelRecord(1, rating = 8), categoryRecord(id, "Theirs"))
        assertEquals("1|1|null|8|null|null", a.novels()[0])
        assertEquals(listOf("2|Theirs|0|0"), a.categories())
        assertEquals(refused, a.edits())

        // A row that changes is asked again about what was refused: the old edit goes, and
        // what the row says now is queued.
        a.exec("UPDATE novels SET overrideTitle = 'Mine' WHERE id = 2")
        val again = put(2).copy(rating = Choice.Set(6), overrides = NovelOverrides("Mine"))
        assertEquals(listOf(refused[0], refused[2], refused[3], again), a.edits())

        // Taken out again: the service never had it, and a retry of the refused add cannot bring it back.
        a.exec("UPDATE novels SET favorite = 0 WHERE id = 3")
        assertEquals(listOf(refused[0], refused[2], again), a.edits())

        // A category deleted here: the delete is queued, the refused rename is not.
        a.exec("DELETE FROM categories WHERE id = ?", fantasy)
        assertEquals(listOf(refused[0], again, SyncEdit.DeleteCategory(id)), a.edits())
        assertEquals(emptyList<String>(), a.notes())
    }

    @Test fun aChangeMadeAndUndoneQueuesNothing() {
        val a = Device()
        a.save(novel(1, favorite = false))
        a.exec("UPDATE novels SET favorite = 1 WHERE id = 1")
        a.exec("UPDATE novels SET favorite = 0 WHERE id = 1")
        val category = a.save(CategoryEntity(name = "Brief"))
        a.exec("DELETE FROM categories WHERE id = ?", category)
        // Added to the library and its row deleted: sync never knew it.
        a.save(novel(2))
        a.exec("DELETE FROM novels WHERE id = 2")
        assertEquals(
            listOf(
                "novel 1 membership", "novel 1 membership", "category 2 changed", "category 2 changed",
                "novel 2 membership", "novel 2 left",
            ),
            a.notes(),
        )
        a.assertQuiet()
        assertNull(a.categoryId(category))
    }

    @Test fun aNovelOutsideTheLibraryIsNotSynced() {
        val a = Device()
        val browsed = a.save(novel(1, favorite = false))
        val book = a.save(novel(2, sourceId = LOCAL_SOURCE_ID))
        for (novel in listOf(browsed, book)) {
            a.save(chapter(novel, 1))
            a.exec("UPDATE chapters SET read = 1, firstReadAt = ? WHERE novelId = ?", T, novel)
            a.exec("UPDATE novels SET userRating = 5, categoryId = NULL, overrideTitle = 'Mine' WHERE id = ?", novel)
        }
        a.exec("UPDATE novels SET favorite = 0 WHERE id = ?", book)
        a.exec("UPDATE novels SET favorite = 1 WHERE id = ?", book)
        a.exec("DELETE FROM novels WHERE id = ?", book)
        assertEquals(emptyList<String>(), a.notes())
        a.assertQuiet()

        // No trigger notes a local book. If something did, it would still not be sent.
        val kept = a.save(novel(3, sourceId = LOCAL_SOURCE_ID))
        a.exec("INSERT INTO sync_changes (kind, localId, field, at) VALUES ('novel', ?, 'entered', ?)", kept, T)
        a.assertQuiet()
    }

    // ---- Imported books ----

    private fun bookUrl(format: String, n: Int) = "$format:sha256:${n.toString(16).repeat(64)}"
    private fun book(format: String, n: Int, favorite: Boolean = true) = NovelEntity(
        sourceId = LOCAL_SOURCE_ID, url = bookUrl(format, n), title = "Book $n", author = "Writer $n",
        thumbnailUrl = "file:///data/covers/$n.jpg", favorite = favorite,
    )
    private fun bookId(format: String, n: Int) = SyncIds.novelId(-1, bookUrl(format, n))

    @Test fun anImportedBookKeyedByItsFileSyncsUnderTheLocalSourceOfTheService() {
        val a = Device(install = false)
        val epub = a.save(book("epub", 1))
        val txt = a.save(book("txt", 2))
        // From before books were keyed by their file: they stay here.
        val legacyEpub = a.save(NovelEntity(sourceId = LOCAL_SOURCE_ID, url = "epub:0123", title = "Old", favorite = true))
        val legacyTxt = a.save(NovelEntity(sourceId = LOCAL_SOURCE_ID, url = "txt:8d2c-uuid", title = "Old txt", favorite = true))
        val epubChapter = "${bookUrl("epub", 1)}/OEBPS/ch1.xhtml"
        a.save(ChapterEntity(novelId = epub, url = epubChapter, name = "One", chapterNumber = 1f, read = true, firstReadAt = T))
        a.save(ChapterEntity(novelId = txt, url = "${bookUrl("txt", 2)}/1", name = "First", chapterNumber = 1f, readProgress = 0.5f))
        for (legacy in listOf(legacyEpub, legacyTxt)) a.save(chapter(legacy, 1, read = true, firstReadAt = T))

        a.install()
        assertEquals(listOf("novel $epub entered", "novel $txt entered"), a.notes())
        a.pulledAll()
        val edits = a.edits()
        assertEquals(
            listOf(
                // The cover is a file of this device: another could not show it.
                SyncEdit.PutNovel(bookId("epub", 1), -1, bookUrl("epub", 1), Membership(true, 0), NovelSnapshot("Book 1", "Writer 1")),
                SyncEdit.PutChapterState(
                    SyncIds.chapterId(bookId("epub", 1), epubChapter), bookId("epub", 1), epubChapter, read(ReadCause.BULK), T,
                    chapterTitle = "One", chapterNumber = 1.0,
                ),
                SyncEdit.PutNovel(bookId("txt", 2), -1, bookUrl("txt", 2), Membership(true, 0), NovelSnapshot("Book 2", "Writer 2")),
                SyncEdit.PutChapterState(
                    SyncIds.chapterId(bookId("txt", 2), "${bookUrl("txt", 2)}/1"), bookId("txt", 2), "${bookUrl("txt", 2)}/1",
                    progress = ChapterProgress(0.5), chapterTitle = "First", chapterNumber = 1.0,
                ),
            ),
            edits.filter { it !is SyncEdit.PutResume },
        )
        assertTrue(edits.none { it is SyncEdit.PutNovel && it.file != null })
        a.sent()

        // Rated and left the library here: the service hears it under its own source.
        a.exec("UPDATE novels SET userRating = 7 WHERE id = ?", epub)
        a.exec("UPDATE novels SET favorite = 0 WHERE id = ?", txt)
        assertEquals(
            listOf(
                SyncEdit.PutNovel(bookId("epub", 1), -1, bookUrl("epub", 1), rating = Choice.Set(7)),
                SyncEdit.PutNovel(bookId("txt", 2), -1, bookUrl("txt", 2), Membership(false, 1)),
            ),
            a.sent(),
        )
        // Nothing of the books from before keys went out.
        assertTrue(service.values.none { it is SyncRecord.Novel && it.novelUrl.let { url -> url == "epub:0123" || url == "txt:8d2c-uuid" } })
        a.assertQuiet()
    }

    @Test fun aLegacyBookThatTakesItsKeyEntersSync() {
        val a = Device()
        val old = a.save(NovelEntity(sourceId = LOCAL_SOURCE_ID, url = "epub:0123", title = "Book 1", favorite = true))
        a.assertQuiet()
        // Imported again: the row takes the file's key.
        a.exec("UPDATE novels SET url = ? WHERE id = ?", bookUrl("epub", 1), old)
        assertEquals(listOf("novel $old membership"), a.notes())
        assertEquals(
            listOf(SyncEdit.PutNovel(bookId("epub", 1), -1, bookUrl("epub", 1), Membership(true, 0), NovelSnapshot("Book 1"))),
            a.sent().filterIsInstance<SyncEdit.PutNovel>(),
        )
    }

    @Test fun anOlderVersionsImportedBooksEnterSyncOnce() {
        val a = Device()
        val epub = a.save(book("epub", 1))
        a.sent()
        // As an older version left it: its triggers passed over imported books, and nothing of them went.
        service.clear()
        a.exec("DELETE FROM sync_outbox")
        a.exec("DELETE FROM sync_novels")
        a.exec("DROP TRIGGER ${LibraryMirror.PREFIX}novel_added")
        a.install()
        assertTrue("novel $epub entered" in a.notes())
        assertEquals(
            SyncEdit.PutNovel(bookId("epub", 1), -1, bookUrl("epub", 1), Membership(true, 0), NovelSnapshot("Book 1", "Writer 1")),
            a.sent().filterIsInstance<SyncEdit.PutNovel>().single(),
        )
        // Installed again as it is, nothing more.
        a.install()
        assertEquals(emptyList<String>(), a.notes())
    }

    @Test fun anImportedBookFromAnotherDeviceComesWithoutItsFileAndKeepsTheCopyHereWhenTheCloudsGoes() {
        val a = Device()
        val sha = "1".repeat(64)
        val url = "epub:sha256:$sha"
        val file = io.grimoire.reading.sync.NovelFile(sha, 1234, "epub", "application/epub+zip", "Book 1.epub")
        val record = SyncRecord.Novel(
            SyncIds.novelId(-1, url), -1, url, true, 1, NovelSnapshot("Book 1", "Writer 1", "file:///elsewhere.jpg"),
            seq = ++seq, hlc = STAMP, file = file,
        )
        val chapterUrl = "$url/OEBPS/ch1.xhtml"
        val read = SyncRecord.ChapterState(
            SyncIds.chapterId(record.novelId, chapterUrl), record.novelId, chapterUrl, true, T, seq = ++seq, hlc = STAMP,
        )
        a.pull(record, read)
        a.pulledAll()
        // A row in the library under the local source, with no chapters until its file is here, and no cover of another device's.
        assertEquals(
            listOf("$LOCAL_SOURCE_ID|$url|Book 1|null|1"),
            a.database.sql.query("SELECT sourceId, url, title, thumbnailUrl, favorite FROM novels") {
                "${it.long(0)}|${it.text(1)}|${it.text(2)}|${it.text(3)}|${it.long(4)}"
            },
        )
        val row = a.long("SELECT id FROM novels WHERE url = ?", url)!!
        assertEquals(0L, a.long("SELECT COUNT(*) FROM chapters"))
        a.edits()
        a.assertQuiet()

        // The file came down and was read: its chapters take what was read elsewhere.
        a.save(ChapterEntity(novelId = row, url = chapterUrl, name = "One", chapterNumber = 1f))
        // Its label goes to sync, which had none.
        assertEquals(
            listOf(SyncEdit.PutChapterState(read.chapterId, record.novelId, chapterUrl, chapterTitle = "One", chapterNumber = 1.0)),
            a.sent(),
        )
        assertEquals(listOf("1|1|$T"), a.chapters())

        // Deleted from the cloud: the novel and the copy here stay as they are.
        a.pull(record.copy(file = null, seq = ++seq))
        assertEquals(listOf("$row|1|null|null|null|null"), a.novels())
        assertEquals(listOf("1|1|$T"), a.chapters())
        a.assertQuiet()

        // A record of the local source this version cannot key is passed over.
        a.pull(SyncRecord.Novel(SyncIds.novelId(-1, "pdf:sha256:$sha"), -1, "pdf:sha256:$sha", true, 1, seq = ++seq, hlc = STAMP))
        assertEquals(1L, a.long("SELECT COUNT(*) FROM novels"))
    }

    @Test fun severalBooksLeaveWithTheirChoicesAtTheTimeEachWasMade() {
        val a = Device()
        val hidden = a.save(CategoryEntity(name = "Private", isHidden = true))
        a.save(novel(1).copy(categoryId = hidden, userRating = 8, overrideTitle = "Old"))
        a.save(novel(2))
        a.exec("UPDATE sync_changes SET at = ?", System.currentTimeMillis() - 5_000)
        a.sent()
        val normal = a.save(CategoryEntity(name = "Later"))
        a.exec("UPDATE novels SET categoryId = ?, userRating = NULL, overrideTitle = NULL WHERE id = 1", normal)
        a.exec("UPDATE novels SET categoryId = ? WHERE id = 2", hidden)
        a.exec("UPDATE novels SET favorite = 0")
        val at = System.currentTimeMillis()
        a.exec("UPDATE sync_changes SET at = ? WHERE field = ?", at - 2000, "rating")
        a.exec("UPDATE sync_changes SET at = ? WHERE field = ?", at - 1000, "category")
        a.install()
        val queue = a.queue()
        val first = queue.filter { it.edit.target == put(1).target }
        assertEquals(listOf(
            put(1).copy(rating = Choice.Clear),
            put(1).copy(category = Choice.Set(a.categoryId(normal)!!)),
            put(1).copy(overrides = NovelOverrides()),
            put(1).copy(membership = Membership(false, 1)),
        ), first.map { it.edit })
        assertEquals(listOf(at - 2000, at - 1000), first.take(2).map { it.hlc.wallMillis })
        assertTrue(first.zipWithNext().all { (earlier, later) -> earlier.hlc < later.hlc })
        assertEquals(listOf(
            put(2).copy(category = Choice.Set(a.categoryId(hidden)!!)),
            put(2).copy(membership = Membership(false, 1)),
        ), queue.map { it.edit }.filter { it.target == put(2).target })
        a.sent()
        a.exec("UPDATE novels SET favorite = 1")
        a.sent()
        assertEquals(listOf("1|1|$normal|null|null|null", "2|1|$hidden|null|null|null"), a.novels())
        a.assertQuiet()
    }

    @Test fun aPrivateMoveBeatsAnOpenChoiceAlreadyQueuedInTheSameMillisecond() {
        val a = LibraryInstall(remote, Random(++seed), Random(++seed), clock = TestClock())
        a.install()
        a.sync { saveState(SyncState("owner", DEVICE)) }
        val open = a.save(CategoryEntity(name = "Open"))
        val hidden = a.save(CategoryEntity(name = "Private", isHidden = true))
        a.save(novel(1).copy(categoryId = open))
        val first = a.queue().last().hlc
        a.exec("UPDATE novels SET categoryId = ?", hidden)
        a.exec("UPDATE novels SET favorite = 0")
        val (move, removal) = a.queue().takeLast(2)
        assertEquals(put(1).copy(category = Choice.Set(a.categoryId(hidden)!!)), move.edit)
        assertEquals(first.wallMillis, move.hlc.wallMillis)
        assertTrue(first < move.hlc && move.hlc < removal.hlc)
        a.database.close()
    }

    @Test fun undoBeforeSyncKeepsTheMoveWithOrWithoutCollectingTheRemoval() {
        for (collect in listOf(false, true)) {
            service.clear()
            val a = Device()
            a.save(novel(1))
            a.save(novel(2))
            a.sent()
            val hidden = a.save(CategoryEntity(name = "Private", isHidden = true))
            a.exec("UPDATE novels SET categoryId = ?", hidden)
            a.exec("UPDATE novels SET favorite = 0")
            if (collect) a.queue()
            a.install()
            a.exec("UPDATE novels SET favorite = 1")
            a.sent()
            for (n in 1..2) {
                assertEquals(hidden, a.long("SELECT categoryId FROM novels WHERE id = ?", n.toLong()))
                val stored = service[put(n).target] as SyncRecord.Novel
                assertTrue(stored.inLibrary)
                assertEquals(a.categoryId(hidden), stored.categoryId)
            }
            a.assertQuiet()
            a.database.close()
        }
    }

    @Test fun aLongHiddenBookStaysHiddenAcrossOfflineRemovalAndSignIn() = runBlocking {
        val a = Device()
        val hidden = a.save(CategoryEntity(name = "Private", isHidden = true))
        a.save(novel(1).copy(categoryId = hidden))
        a.syncs()
        for (signedOut in listOf(false, true)) {
            if (signedOut) a.signOut()
            a.exec("UPDATE novels SET favorite = 0")
            a.exec("UPDATE novels SET favorite = 1")
            assertEquals(hidden, a.long("SELECT categoryId FROM novels"))
            if (signedOut) a.signIn() else a.syncs()
            assertEquals(hidden, a.long("SELECT categoryId FROM novels"))
            assertEquals(a.categoryId(hidden), (service[put(1).target] as SyncRecord.Novel).categoryId)
        }
    }

    @Test fun aHiddenBookOnTheFirstPullDoesNotWaitForAnOpenChoiceToBeAnswered() {
        val a = Device(install = false)
        val open = a.save(CategoryEntity(name = "Open"))
        a.save(novel(1).copy(categoryId = open))
        a.install()
        val pending = a.queue()
        a.pull(categoryRecord("cat_private", "Private", hidden = true), novelRecord(1, category = "cat_private"))
        assertEquals(3L, a.long("SELECT categoryId FROM novels"))
        a.install()
        assertEquals(pending, a.queue())
        assertEquals(3L, a.long("SELECT categoryId FROM novels"))
        a.database.close()
    }

    @Test fun aBookAddedBackInPrivateWhileSignedOutKeepsItsCategory() {
        val a = Device()
        a.pull(novelRecord(1))
        a.pull(novelRecord(1, inLibrary = false, revision = 2))
        a.pulledAll()
        a.uninstall()
        val hidden = a.save(CategoryEntity(name = "Private", isHidden = true))
        a.exec("UPDATE novels SET favorite = 1, categoryId = ?", hidden)
        LibraryMirror.rememberRemovedNovels(a.database.sql)
        a.install()
        val edit = a.edits().filterIsInstance<SyncEdit.PutNovel>().single()
        assertEquals(Choice.Set(a.categoryId(hidden)!!), edit.category)
        assertEquals(Membership(true, 2), edit.membership)
        assertEquals(hidden, a.long("SELECT categoryId FROM novels"))
        a.database.close()
    }

    @Test fun aCategoryHiddenOnTheLastPageStopsASignedOutClearButKeepsTheRating() {
        val a = Device()
        try {
            a.pull(categoryRecord("cat_one", "One"), novelRecord(1, category = "cat_one"))
            a.pulledAll()
            a.uninstall()
            a.exec("UPDATE novels SET categoryId = NULL, userRating = 9")
            a.sync { saveState(SyncState("owner", DEVICE, pullFirst = true)) }
            a.install()
            a.exec("DROP TABLE sync_open_moves") // Collecting the first move must also work without it.
            assertTrue(put(1).copy(category = Choice.Clear) in a.edits())
            a.pull(novelRecord(1, category = "cat_one"))
            a.install() // Restart before the category arrives.
            a.pull(categoryRecord("cat_one", "One", hidden = true))
            a.sync { pulled() }
            assertEquals(listOf(put(1).copy(rating = Choice.Set(9))), a.edits())
            assertEquals(1L, a.long("SELECT isHidden FROM categories WHERE id = (SELECT categoryId FROM novels)"))
            assertEquals(0L, a.long("SELECT COUNT(*) FROM sync_open_moves"))
        } finally {
            a.database.close()
        }
    }

    @Test fun aRemovedRowTakesItsHiddenCategoryBeforeItCanBeAddedLocally() {
        val a = Device()
        a.pull(novelRecord(1))
        a.pull(novelRecord(1, inLibrary = false, revision = 2, category = "cat_private"))
        a.install()
        a.pull(categoryRecord("cat_private", "Private", hidden = true))
        assertEquals(listOf("1|0|2|null|null|null"), a.novels())
        a.exec("UPDATE novels SET favorite = 1")
        assertEquals(listOf("1|1|2|null|null|null"), a.novels())
        assertEquals(listOf(entered(1, 2)), a.sent())
    }

    @Test fun browseAndImportKnowARemovedBooksHiddenCategoryEvenWhenThereIsNoLocalBook() {
        val a = Device()
        try {
            fun lookup(n: Int) = LibraryMirror.returningCategory(a.database.sql, SOURCE, "/n/$n")
            a.pull(
                novelRecord(1, inLibrary = false, revision = 2, category = "cat_private"),
                novelRecord(2, inLibrary = false, revision = 2, category = "cat_open"),
                novelRecord(3, inLibrary = false, revision = 2, category = "cat_missing"),
            )
            assertTrue(a.novels().isEmpty())
            assertTrue(lookup(1).waiting)
            assertFalse(lookup(4).waiting)
            assertNull(lookup(4).hiddenId)
            a.pull(categoryRecord("cat_private", "Private", hidden = true), categoryRecord("cat_open", "Open"))
            assertFalse(lookup(1).waiting)
            assertEquals(2L, lookup(1).hiddenId)
            assertFalse(lookup(2).waiting)
            assertNull(lookup(2).hiddenId)
            a.pulledAll()
            assertFalse(lookup(3).waiting)
            assertNull(lookup(3).hiddenId)
            a.exec("UPDATE sync_state SET scanDirty = 1")
            assertTrue(lookup(3).waiting)
            a.exec("UPDATE sync_state SET scanDirty = 0")
            for (format in listOf("epub", "txt")) {
                val url = "$format:sha256:" + "a".repeat(64)
                val wire = io.grimoire.reading.sync.LocalBooks.SOURCE_ID
                a.pull(SyncRecord.Novel(SyncIds.novelId(wire, url), wire, url, false, 2,
                    categoryId = "cat_private", seq = ++seq, hlc = STAMP))
                assertEquals(2L, LibraryMirror.returningCategory(a.database.sql, LOCAL_SOURCE_ID, url).hiddenId)
            }
            assertTrue(a.novels().isEmpty())
            // The reader then returns it, deliberately takes it out of hiding and removes it again.
            a.save(novel(1).copy(categoryId = 2))
            a.exec("UPDATE novels SET categoryId = NULL")
            a.exec("UPDATE novels SET favorite = 0")
            assertNull(lookup(1).hiddenId)
        } finally {
            a.database.close()
        }
    }

    @Test fun aReturnWaitsForTheCategoryOrTheEndOfThePull() {
        val a = Device()
        for (n in 1..2) {
            a.pull(novelRecord(n))
            a.pull(novelRecord(n, inLibrary = false, revision = 2))
            a.pull(novelRecord(n, revision = 3, category = "cat_$n"))
            assertEquals(0L, a.long("SELECT favorite FROM novels WHERE id = ?", n.toLong()))
        }
        a.install()
        a.pull(categoryRecord("cat_1", "Private", hidden = true))
        assertEquals(listOf("1|1|2|null|null|null", "2|0|null|null|null|null"), a.novels())
        a.sync { pulled() }
        assertEquals(listOf("1|1|2|null|null|null", "2|1|null|null|null|null"), a.novels())
        a.assertQuiet()
    }

    @Test fun aRefusedCategoryLockProtectsItsBooksAndAnIncomingLockAppliesAtOnce() {
        val a = Device()
        a.pull(categoryRecord("cat_one", "One"), novelRecord(1, category = "cat_one"))
        a.exec("UPDATE categories SET isHidden = 1 WHERE name = 'One'")
        a.sync {
            replace(queued(0, 10).single().copy(rejection = Rejection.OTHER))
        }
        a.pull(categoryRecord("cat_one", "Renamed"))
        assertEquals(1L, a.long("SELECT isHidden FROM categories WHERE name = 'Renamed'"))
        a.exec("UPDATE categories SET isHidden = 0 WHERE name = 'Renamed'")
        a.pull(categoryRecord("cat_one", "Renamed", hidden = true))
        assertEquals(1L, a.long("SELECT isHidden FROM categories WHERE name = 'Renamed'"))
        a.database.close()
    }

    @Test fun aPendingLocalCategoryDeletionCannotHideAReturnForever() {
        val a = Device()
        a.pull(categoryRecord("cat_gone", "Gone", hidden = true))
        a.exec("DELETE FROM categories WHERE name = 'Gone'")
        assertEquals(listOf(SyncEdit.DeleteCategory("cat_gone")), a.edits())
        a.pull(novelRecord(1, category = "cat_gone"))
        assertTrue(a.novels().isEmpty())
        a.sync { pulled() }
        assertEquals(listOf("1|1|null|null|null|null"), a.novels())
        a.database.close()
    }

    @Test fun aRefusedMoveStaysPrivateUntilRetryEvenAfterTheRemovalCounts() = runBlocking {
        for (retryFirst in listOf(true, false)) {
            service.clear()
            val a = Device()
            val hidden = a.save(CategoryEntity(name = "Private", isHidden = true))
            a.save(novel(1))
            a.sent()
            a.exec("UPDATE novels SET categoryId = ?", hidden)
            a.exec("UPDATE novels SET favorite = 0")
            val (move, removal) = a.queue()
            a.sync {
                replace(move.copy(rejection = Rejection.QUOTA_EXCEEDED))
                dequeue(listOf(removal.position))
                put(answer(removal), 1)
            }
            assertEquals(hidden, a.long("SELECT categoryId FROM novels"))
            if (retryFirst) {
                assertEquals(1, a.engine.retryRejected())
                assertEquals(listOf(move), a.queue())
            }
            a.exec("UPDATE novels SET favorite = 1")
            assertEquals(hidden, a.long("SELECT categoryId FROM novels"))
            assertTrue(a.queue().all { it.rejection == null })
            a.sent()
            assertEquals(a.categoryId(hidden), (service[put(1).target] as SyncRecord.Novel).categoryId)
            assertEquals(hidden, a.long("SELECT categoryId FROM novels"))
            a.assertQuiet()
            a.database.close()
        }
    }

    @Test fun leavingTheLibraryQueuesOnlyTheRemoval() {
        val a = Device()
        val novel = a.save(novel(1).copy(userRating = 5))
        a.save(chapter(novel, 1, read = true, firstReadAt = T))
        a.save(chapter(novel, 2))
        a.sent()

        // A chapter read just before the novel left is noted, and goes nowhere.
        a.exec("UPDATE chapters SET read = 1, firstReadAt = ? WHERE id = 2", T)
        assertEquals(listOf("chapter 2 read"), a.notes())
        a.exec("UPDATE novels SET favorite = 0, userRating = 9 WHERE id = 1")
        a.exec("UPDATE chapters SET read = 0 WHERE id = 1")
        assertEquals(listOf(put(1).copy(membership = Membership(false, 1))), a.sent())
        assertEquals(listOf("1|0|null|9|null|null"), a.novels())
        assertEquals(listOf("1|0|$T", "2|1|$T"), a.chapters())
        a.assertQuiet()
    }

    @Test fun aNovelThatEntersKeepsWhatTheUserSetAndTakesTheRest() {
        val a = Device()
        val fantasy = "cat_fantasy"
        a.pull(
            categoryRecord(fantasy, "Fantasy", 4),
            novelRecord(1, inLibrary = false, revision = 2, category = fantasy, rating = 7, overrides = NovelOverrides("Theirs", "Them"))
                .copy(snapshot = snapshot(1).copy(sourceName = "Source")),
            novelRecord(2, inLibrary = false, revision = 2, category = fantasy, rating = 7, overrides = NovelOverrides("Theirs")),
            chapterRecord(1, 1, firstReadAt = T), chapterRecord(1, 2, read = false, firstReadAt = T),
            chapterRecord(1, 3), chapterRecord(1, 4, firstReadAt = T), chapterRecord(1, 5, read = false),
        )
        // Not in the library: sync wrote nothing but the category.
        assertEquals(listOf("2|Fantasy|4|0"), a.categories())
        assertEquals(emptyList<String>(), a.novels())
        val mine = a.save(CategoryEntity(name = "Mine"))
        val one = a.save(novel(1, favorite = false).copy(userRating = 3))
        val two = a.save(novel(2, favorite = false).copy(categoryId = mine, overrideAuthor = "Me"))
        a.save(chapter(one, 1))
        a.save(chapter(one, 2))
        a.save(chapter(one, 3, read = true, firstReadAt = T + 5))
        a.save(chapter(one, 4, firstReadAt = T - 5))
        a.save(chapter(one, 5))
        a.save(chapter(one, 6, read = true))
        a.sent()

        a.exec("UPDATE novels SET favorite = 1 WHERE sourceId = ? AND url = ?", SOURCE, "/n/1")
        a.save(novel(2).copy(id = two, categoryId = mine, overrideAuthor = "Me"))
        assertEquals(
            listOf(
                // The rating set here stays; category and overrides were unset here. The app
                // does not keep the source's name: it goes back as the service had it.
                entered(1, base = 2).copy(rating = Choice.Set(3), snapshot = snapshot(1).copy(sourceName = "Source")),
                // Chapter 3 is read on both sides, and only this device knows when.
                state(1, 3).copy(firstReadAt = T + 5),
                // Chapter 4: read there. Nobody knows when it was marked unread here, so only its earlier first read goes.
                state(1, 4).copy(firstReadAt = T - 5),
                state(1, 6).copy(read = read(ReadCause.BULK)),
                entered(2, base = 2).copy(overrides = NovelOverrides(author = "Me")),
                put(2).copy(category = Choice.Set(a.categoryId(mine)!!)),
            ),
            a.sent().filterNot { it is SyncEdit.PutCategory },
        )
        assertEquals(listOf("1|1|2|3|Theirs|Them", "2|1|$mine|7|null|Me"), a.novels())
        assertEquals(listOf("1|1|$T", "2|0|$T", "3|1|${T + 5}", "4|1|${T - 5}", "5|0|null", "6|1|null"), a.chapters())
        a.assertQuiet()
    }

    @Test fun aFieldChangedOnTheWayInIsTheUsersChoice() {
        val a = Device()
        a.pull(novelRecord(1, inLibrary = false, rating = 7, overrides = NovelOverrides("Theirs")))
        a.save(novel(1, favorite = false))
        a.exec("UPDATE novels SET favorite = 1, userRating = 5, overrideTitle = 'Mine' WHERE id = 1")
        a.exec("UPDATE novels SET userRating = NULL, overrideTitle = NULL WHERE id = 1")
        // Unset here, but by the user: it is not taken from the service.
        assertEquals(listOf(entered(1, base = 1).copy(rating = Choice.Clear, overrides = NovelOverrides())), a.sent())
        assertEquals(listOf("1|1|null|null|null|null"), a.novels())
    }

    @Test fun aCategoryIsQueuedBeforeTheNovelThatNeedsIt() {
        val a = Device()
        a.save(novel(1))
        a.sent()
        val made = a.save(CategoryEntity(name = "New"))
        a.exec("UPDATE novels SET categoryId = ? WHERE id = 1", made)
        a.save(CategoryEntity(id = made, name = "Renamed", order = 3))
        // The novel's turn comes before the category's, whose last change is the later one.
        assertEquals(listOf("category 2 changed", "novel 1 category", "category 2 changed"), a.notes())
        val queue = a.queue()
        val id = a.categoryId(made)!!
        assertEquals(
            listOf(SyncEdit.PutCategory(id, "Renamed", 3, false), put(1).copy(category = Choice.Set(id))),
            queue.map { it.edit },
        )
        assertTrue(queue[0].hlc < queue[1].hlc)
    }

    @Test fun aCategoryIsRenamedMovedHiddenAndDeleted() {
        val a = Device()
        val row = a.save(CategoryEntity(name = "Fantasy", order = 1))
        a.save(novel(1).copy(categoryId = row))
        val id = (a.sent().first() as SyncEdit.PutCategory).categoryId
        a.pull(categoryRecord(id, "Fantasy", 1))

        a.save(CategoryEntity(id = row, name = "Fantastic", order = 1))
        assertEquals(listOf(SyncEdit.PutCategory(id, name = "Fantastic")), a.sent())
        a.save(CategoryEntity(id = row, name = "Fantastic", order = 6, isHidden = true))
        assertEquals(listOf(SyncEdit.PutCategory(id, order = 6, hidden = true)), a.sent())
        // The same row written again changes nothing.
        a.save(CategoryEntity(id = row, name = "Fantastic", order = 6, isHidden = true))
        assertEquals(emptyList<String>(), a.notes())

        // As the app deletes a category. On the service a novel that names a deleted
        // category is in none, so nothing is queued for the novel.
        a.exec("UPDATE novels SET categoryId = NULL WHERE categoryId = ?", row)
        a.exec("DELETE FROM categories WHERE id = ?", row)
        assertEquals(listOf(SyncEdit.DeleteCategory(id)), a.edits())
        assertNull(a.categoryId(row))
        assertEquals(listOf(SyncEdit.DeleteCategory(id)), a.sent())
        assertEquals(listOf("1|1|null|null|null|null"), a.novels())
        a.assertQuiet()

        // A category whose edit left the queue without an answer: sync has nothing to delete.
        val lost = a.save(CategoryEntity(name = "Lost"))
        a.sync { dequeue(queued(0, 10).map { it.position }) }
        assertTrue(a.categoryId(lost) != null)
        a.exec("DELETE FROM categories WHERE id = ?", lost)
        a.assertQuiet()
        assertNull(a.categoryId(lost))
    }

    @Test fun theDefaultCategoryStaysOnTheDevice() {
        val a = Device()
        val fantasy = a.save(CategoryEntity(name = "Fantasy"))
        a.save(novel(1).copy(categoryId = fantasy))
        a.sent()

        a.save(CategoryEntity(id = 1, name = "Reading", order = 4, isDefault = true, isHidden = true))
        assertEquals(emptyList<String>(), a.notes())
        // In the default category by its row: the same as in no category.
        a.exec("UPDATE novels SET categoryId = 1 WHERE id = 1")
        assertEquals(listOf(put(1).copy(category = Choice.Clear)), a.sent())
        a.exec("UPDATE novels SET categoryId = NULL WHERE id = 1")
        a.exec("UPDATE novels SET categoryId = 99 WHERE id = 1")
        a.assertQuiet()

        // A category made the default one leaves sync. When it is one no more, it is new to sync.
        val id = a.categoryId(fantasy)!!
        a.save(CategoryEntity(id = fantasy, name = "Fantasy", isDefault = true))
        assertEquals(listOf(SyncEdit.DeleteCategory(id)), a.sent())
        assertNull(a.categoryId(fantasy))
        a.save(CategoryEntity(id = fantasy, name = "Fantasy"))
        val joined = a.sent().single() as SyncEdit.PutCategory
        assertEquals(SyncEdit.PutCategory(a.categoryId(fantasy)!!, "Fantasy", 0, false), joined)
        assertTrue(joined.categoryId != id)
    }

    @Test fun aChaptersReadStateIsQueuedWhenItChanges() {
        val a = Device()
        val novel = a.save(novel(1))
        for (c in 1..4) a.save(chapter(novel, c))
        a.sent()

        a.exec("UPDATE chapters SET read = 1, firstReadAt = ? WHERE id = 1", T)
        assertEquals(listOf(state(1, 1).copy(read = read(), firstReadAt = T)), a.edits())
        // Unread again while that edit waits: the first read is already on its way.
        a.exec("UPDATE chapters SET read = 0 WHERE id = 1")
        assertEquals(state(1, 1).copy(read = ReadIntent(false, ReadCause.EXPLICIT)), a.sent().last())

        // The app marks a range read in one statement, and every column of a chapter in another.
        a.save(chapter(novel, 4).copy(id = 4, wordCount = 900, locked = true))
        assertEquals(emptyList<String>(), a.notes())
        a.exec("UPDATE chapters SET read = 1, firstReadAt = COALESCE(firstReadAt, ?) WHERE novelId = ? AND id <= 3", T + 9, novel)
        assertEquals(listOf("chapter 1 read", "chapter 2 read", "chapter 3 read"), a.notes())
        assertEquals(
            listOf(
                state(1, 1).copy(read = read()),
                state(1, 2).copy(read = read(), firstReadAt = T + 9),
                state(1, 3).copy(read = read(), firstReadAt = T + 9),
            ),
            a.sent(),
        )
        a.pull(chapterRecord(1, 2, firstReadAt = T + 9))

        // The service keeps the earliest first read: a later one is not news, an earlier one is.
        a.exec("UPDATE chapters SET firstReadAt = ? WHERE id = 2", T + 20)
        assertEquals(emptyList<SyncEdit>(), a.sent())
        a.exec("UPDATE chapters SET firstReadAt = ? WHERE id = 2", T + 3)
        assertEquals(listOf(state(1, 2).copy(firstReadAt = T + 3)), a.sent())
        a.exec("UPDATE chapters SET firstReadAt = ? WHERE id = 2", EARLY)
        a.assertQuiet()

        // Marked read and unread again between two syncs, on a chapter the service holds as read:
        // the row looks untouched, but the user chose.
        a.pull(chapterRecord(1, 4))
        a.exec("UPDATE chapters SET read = 0 WHERE id = 4")
        a.exec("UPDATE chapters SET read = 1 WHERE id = 4")
        a.exec("UPDATE chapters SET read = 0 WHERE id = 4")
        assertEquals(listOf(state(1, 4).copy(read = ReadIntent(false, ReadCause.EXPLICIT))), a.sent())
        assertEquals("4|0|null", a.chapters().last())
    }

    @Test fun aChapterUnderAnotherUrlIsAnotherChapter() {
        val a = Device()
        val novel = a.save(novel(1))
        a.save(chapter(novel, 1, read = true, firstReadAt = T))
        a.save(chapter(novel, 8))
        a.sent()
        a.pull(chapterRecord(1, 2, firstReadAt = T - 1))

        a.exec("UPDATE chapters SET url = '/c/9', name = 'Moved' WHERE id = 1")
        assertEquals(listOf(state(1, 9).copy(read = read(ReadCause.BULK), firstReadAt = T, chapterTitle = "Moved")), a.sent())
        // Unread, and now on the URL of a chapter the service holds as read: it takes that state.
        a.exec("UPDATE chapters SET url = '/c/2' WHERE id = 2")
        a.assertQuiet()
        assertEquals(listOf("1|1|$T", "2|1|${T - 1}"), a.chapters())
    }

    @Test fun aChapterReadUnderItsNewAddressOnAnotherDeviceIsReadHereToo() {
        val a = Device()
        val novel = a.save(novel(1))
        // Read once, and marked unread since.
        a.save(chapter(novel, 1, read = false, firstReadAt = T))
        a.sent()
        a.pull(chapterRecord(1, 9, firstReadAt = T + 5))

        a.exec("UPDATE chapters SET url = '/c/9' WHERE id = 1")
        // The earlier first read is news, and the mark stays.
        assertEquals(listOf(state(1, 9).copy(firstReadAt = T, chapterTitle = "Chapter 1")), a.sent())
        assertEquals(listOf("1|1|$T"), a.chapters())
        a.assertQuiet()

        // Marked unread here after the move is what the user wants now.
        a.exec("UPDATE chapters SET read = 0 WHERE id = 1")
        assertEquals(listOf(state(1, 9).copy(read = ReadIntent(false, ReadCause.EXPLICIT), chapterTitle = "Chapter 1")), a.sent())
        assertEquals(listOf("1|0|$T"), a.chapters())
    }

    @Test fun aChapterThatMovedTakesTheFurtherPlaceOfThisDeviceAndTheService() {
        val a = Device()
        val novel = a.save(novel(1))
        for (c in 1..3) a.save(chapter(novel, c).copy(readProgress = 0.5f, readAnchorItemIndex = 7))
        a.sent()
        fun at(c: Int, progress: Double) = chapterRecord(1, c, read = false).copy(progress = ChapterProgress(progress))
        a.pull(at(11, 0.8), at(12, 0.2), at(13, 0.8))

        a.exec("UPDATE chapters SET readProgress = 0.25 WHERE id = 3")
        a.exec("UPDATE chapters SET url = '/c/1' || id")
        assertEquals(
            // Further here, and chosen here just now.
            setOf(
                state(1, 12).copy(progress = ChapterProgress(0.5), chapterTitle = "Chapter 2"),
                state(1, 13).copy(progress = ChapterProgress(0.25), chapterTitle = "Chapter 3"),
            ),
            a.sent().toSet(),
        )
        assertEquals(listOf("0.8|0", "0.5|7", "0.25|7"), a.database.sql.query(
            "SELECT readProgress, readAnchorItemIndex FROM chapters ORDER BY id",
        ) { "${it.double(0)?.toFloat()}|${it.long(1)}" })
        assertEquals(emptyList<SyncEdit>(), a.edits())
    }

    @Test fun aPlaceFromIncognitoIsNotSentWhenItsChapterMoves() {
        val a = Device()
        val novel = a.save(novel(1))
        for (c in 1..3) a.save(chapter(novel, c))
        a.sent()
        val incognito = IncognitoSwitch(a.database)
        runBlocking { incognito.set(true) }
        a.exec("UPDATE chapters SET readProgress = 0.5")
        runBlocking { incognito.set(false) }
        fun at(c: Int, progress: Double) = chapterRecord(1, c, read = false).copy(progress = ChapterProgress(progress))
        // The service has less for one new address, more for another, and nothing for the third.
        a.pull(at(11, 0.2), at(12, 0.8))
        a.pulledAll()

        a.exec("UPDATE chapters SET url = '/c/1' || id")
        assertEquals(emptyList<ChapterProgress>(), a.sent().filterIsInstance<SyncEdit.PutChapterState>().mapNotNull { it.progress })
        // Even the further public place cannot replace a legacy private one.
        assertEquals(listOf(0.5, 0.5, 0.5), a.database.sql.query("SELECT readProgress FROM chapters ORDER BY id") { it.double(0)!! })
        fun privateChapters() = a.database.sql.query("SELECT chapterId FROM sync_incognito_progress ORDER BY chapterId") { it.long(0)!! }
        assertEquals(listOf(1L, 2L, 3L), privateChapters())
        a.assertQuiet()

        // Normal reading releases only this chapter at its new address.
        a.exec("UPDATE chapters SET readProgress = 0.9 WHERE id = 2")
        val sent = a.sent().filterIsInstance<SyncEdit.PutChapterState>().single { it.progress != null }
        assertEquals("/c/12", sent.chapterUrl)
        assertEquals(0.9, sent.progress!!.fraction, 1e-5)
        assertEquals(listOf(1L, 3L), privateChapters())
        a.assertQuiet()
    }

    @Test fun theServiceTakesThePlaceToResumeOfAChapterThatMoved() = runBlocking {
        val a = Device()
        val b = Device()
        val novel = a.save(novel(1))
        b.save(novel(1))
        for (device in listOf(a, b)) for (c in 1..3) device.save(chapter(novel, c))
        a.open(novel, "/c/2", System.currentTimeMillis())
        a.engine.sync()
        b.engine.sync()
        // The place came from the other device, and nothing newer was made on this one.
        b.exec("UPDATE chapters SET url = '/new/' || id")
        b.exec("UPDATE reading_history SET chapterUrl = '/new/2'")
        val before = service.getValue(RecordRef(RecordKind.RESUME, novelId(1))).hlc
        val queued = b.queue().single { it.edit is SyncEdit.PutResume }
        assertTrue(queued.hlc > before)
        b.engine.sync()
        val resume = service.getValue(RecordRef(RecordKind.RESUME, novelId(1))) as SyncRecord.Resume
        assertEquals(SyncIds.chapterId(novelId(1), "/new/2"), resume.chapterId)
    }

    private fun resumeAt(c: String, title: String) =
        SyncEdit.PutResume(novelId(1), SyncIds.chapterId(novelId(1), c), chapterTitle = title)

    @Test fun historyAndContinueUseTheAddressAfterRenumbering() {
        val a = Device()
        val novel = a.save(novel(1))
        for (c in 1..3) a.save(chapter(novel, c).copy(chapterNumber = c + 1f))
        a.sent()
        a.pull(SyncRecord.Resume(novelId(1), chapterId(1, 2), "", ++seq, STAMP, "Old title", 2.0))
        assertEquals("/c/2", a.text("SELECT chapterUrl FROM reading_history"))
        assertEquals(3L, a.long("SELECT chapterNumber FROM reading_history"))
        a.exec("UPDATE chapters SET url = '/new/2' WHERE id = 2")
        a.exec("UPDATE reading_history SET chapterUrl = '/new/2'")
        val sent = a.sent().filterIsInstance<SyncEdit.PutResume>().single()
        assertEquals(SyncIds.chapterId(novelId(1), "/new/2"), sent.chapterId)
    }

    @Test fun thePlaceToResumeFollowsItsChapterWithItsOwnTime() {
        val a = Device()
        val novel = a.save(novel(1))
        for (c in 1..3) a.save(chapter(novel, c))
        a.sent()
        a.pull(SyncRecord.Resume(novelId(1), chapterId(1, 2), "", ++seq, STAMP, "Chapter 2", null))
        val last = a.sync { state()!!.lastQueued!!.wallMillis }
        Thread.sleep(20)

        a.exec("UPDATE chapters SET url = '/new/' || id")
        a.exec("UPDATE reading_history SET chapterUrl = '/new/2'")
        val queued = a.queue()
        assertEquals(listOf(resumeAt("/new/2", "Chapter 2")), queued.map { it.edit })
        // As old as this device's stamps allow: a chapter opened since on another device still wins.
        assertEquals(last, queued.single().hlc.wallMillis)
        a.sent()
        a.assertQuiet()
        // In History the chapter keeps the time it was opened.
        assertEquals(listOf("/new/2|${STAMP.wallMillis}"), a.database.sql.query("SELECT chapterUrl, openedAt FROM reading_history") {
            "${it.text(0)}|${it.long(1)}"
        })
    }

    @Test fun thePlaceToResumeKeepsTheServicesTimeWhenTheClockIsOff() {
        val a = Device()
        val novel = a.save(novel(1))
        for (c in 1..3) a.save(chapter(novel, c))
        a.sent()
        // This device's clock is an hour slow.
        val opened = System.currentTimeMillis() + HOUR
        val state = SyncState("owner", DEVICE, serverTime = opened + 1, wallAtServerTime = opened + 1 - HOUR)
        a.sync { saveState(state.copy(floor = Hlc(opened, 0, "dev_other"))) }
        a.pull(SyncRecord.Resume(novelId(1), chapterId(1, 2), "", ++seq, Hlc(opened, 0, "dev_other"), "Chapter 2", null))

        a.exec("UPDATE chapters SET url = '/new/' || id")
        a.exec("UPDATE reading_history SET chapterUrl = '/new/2'")
        val queued = a.queue().single()
        assertEquals(resumeAt("/new/2", "Chapter 2"), queued.edit)
        assertEquals(opened, queued.hlc.wallMillis)
        assertTrue(queued.hlc > Hlc(opened, 0, "dev_other"))
    }

    @Test fun aChapterOpenedJustBeforeItMovedIsStillWhereToResume() {
        val a = Device()
        val novel = a.save(novel(1))
        for (c in 1..3) a.save(chapter(novel, c))
        a.sent()
        a.open(novel, "/c/2", T)
        a.exec("UPDATE chapters SET url = '/new/' || id")
        a.exec("UPDATE chapters SET url = '/newer/' || id")
        assertEquals(listOf(resumeAt("/newer/2", "Chapter 2")), a.sent())
        a.assertQuiet()
        // Another chapter's address now: the address alone does not say which one was opened.
        a.open(novel, "/newer/3", T + 1)
        a.exec("UPDATE chapters SET url = '/last/3' WHERE id = 3")
        a.exec("UPDATE chapters SET url = '/newer/3' WHERE id = 1")
        assertEquals(listOf(resumeAt("/newer/3", "Chapter 1")), a.sent())
    }

    @Test fun aSeedTakesTheMovedPlaceToResumeOnce() = runBlocking {
        val a = Device()
        val novel = a.save(novel(1))
        for (c in 1..5) a.save(chapter(novel, c, read = true, firstReadAt = T))
        a.sent()
        a.open(novel, "/c/4", T)
        a.sent()
        a.exec("UPDATE chapters SET url = '/new/' || id")
        a.mirror.seed(a.store, chunkSize = 1)
        val edits = a.edits()
        assertEquals(listOf(resumeAt("/new/4", "Chapter 4")), edits.filterIsInstance<SyncEdit.PutResume>())
        assertEquals((1..5).map { "/new/$it" }.toSet(), edits.filterIsInstance<SyncEdit.PutChapterState>().map { it.chapterUrl }.toSet())
        assertTrue(edits.filterIsInstance<SyncEdit.PutChapterState>().all { it.read == read(ReadCause.BULK) && it.firstReadAt == T })
    }

    @Test fun aResumeSyncBroughtFollowsAChapterThatMoved() {
        val a = Device()
        val novel = a.save(novel(1))
        for (c in 1..2) a.save(chapter(novel, c))
        a.sent()
        val resume = SyncRecord.Resume(novelId(1), chapterId(1, 2), "", ++seq, STAMP, "Chapter 2", null)
        a.pull(resume)
        a.exec("UPDATE chapters SET url = '/new/' || id")
        a.exec("UPDATE reading_history SET chapterUrl = '/new/2'")
        assertEquals("/new/2", a.text("SELECT chapterUrl FROM sync_mirrored_resumes"))
        a.sent()
        // Taken back by the service: its entry in History goes, under the new address too.
        a.sync { remove(resume.ref) }
        assertEquals(0L, a.long("SELECT COUNT(*) FROM reading_history"))
    }

    @Test fun aLongNovelMovesQuickly() {
        val a = Device()
        val novel = a.save(novel(1))
        for (c in 1..3_000) a.save(chapter(novel, c, read = c <= 2_900, firstReadAt = T.takeIf { c <= 2_900 }))
        a.open(novel, "/c/2900", T)
        a.sent()
        val start = System.nanoTime()
        runBlocking { a.database.transaction { it.execute("UPDATE chapters SET url = '/new/' || id") } }
        val edits = a.sent()
        val took = (System.nanoTime() - start) / 1_000_000
        assertEquals(2_901, edits.size)
        assertEquals("/new/2900", edits.filterIsInstance<SyncEdit.PutChapterState>().single { it.chapterTitle == "Chapter 2900" }.chapterUrl)
        assertTrue("Took $took ms", took < 15_000)
    }

    @Test fun aFirstReadClearedHereComesBackFromTheService() {
        val a = Device()
        val novel = a.save(novel(1))
        a.save(chapter(novel, 1, read = true, firstReadAt = T))
        a.sent()

        a.exec("UPDATE chapters SET read = 0, firstReadAt = NULL WHERE id = 1")
        assertEquals(listOf(state(1, 1).copy(read = ReadIntent(false, ReadCause.EXPLICIT))), a.sent())
        // The service never clears a first read, and its record is the row.
        assertEquals(listOf("1|0|$T"), a.chapters())
        a.assertQuiet()
    }

    @Test fun aNovelWhoseRowIsGoneOrRenamedLeavesTheLibrary() {
        val a = Device()
        val one = a.save(novel(1))
        a.save(chapter(one, 1, read = true, firstReadAt = T))
        a.save(novel(2))
        a.save(novel(3))
        a.sent()
        a.pull(novelRecord(1, revision = 4), novelRecord(2, revision = 5), novelRecord(3))

        // The source's id changed, as when an old install is re-keyed.
        a.exec("UPDATE novels SET sourceId = ? WHERE id = ?", SOURCE + 1, one)
        a.exec("DELETE FROM novels WHERE id = 2")
        // Deleted and made again before the sync: it never left.
        a.exec("DELETE FROM novels WHERE id = 3")
        a.save(novel(3))
        val moved = SyncIds.novelId(SOURCE + 1, "/n/1")
        assertEquals(
            listOf(
                put(1).copy(membership = Membership(false, 4)),
                SyncEdit.PutNovel(moved, SOURCE + 1, "/n/1", Membership(true, 0), snapshot(1)),
                SyncEdit.PutChapterState(SyncIds.chapterId(moved, "/c/1"), moved, "/c/1", read(ReadCause.BULK), T, chapterTitle = "Chapter 1"),
                put(2).copy(membership = Membership(false, 5)),
            ),
            a.sent(),
        )
        a.assertQuiet()
    }

    // ---- What a chapter is called, how far it is read, and where to resume ----

    @Test fun aChapterGoesWithItsTitleAndNumber() {
        val a = Device()
        val novel = a.save(novel(1))
        fun row(c: Int, name: String, number: Float) = a.save(chapter(novel, c).copy(name = name, chapterNumber = number))
        row(1, "  The  start ", 0f)
        // The app's "no number". One below zero would cost the whole push.
        row(2, "Interlude", -1f)
        row(3, " ", 12.1f)
        row(4, "\uD835\uDD0A".repeat(600), 1e9f)
        row(5, "", -1f)
        row(6, "Too far", 2e9f)
        row(7, "Half", 12.5f)
        a.sent()

        a.exec("UPDATE chapters SET read = 1")
        fun label(c: Int, title: String?, number: Double?) =
            state(1, c).copy(read = read(), chapterTitle = title, chapterNumber = number)
        assertEquals(
            listOf(
                label(1, "The  start", 0.0), label(2, "Interlude", null), label(3, null, 12.1),
                label(4, "\uD835\uDD0A".repeat(500), 1e9), label(5, null, null), label(6, "Too far", null), label(7, "Half", 12.5),
            ),
            a.sent(),
        )
        a.assertQuiet()
    }

    @Test fun aRenamedChapterIsSentOnlyIfSomebodyReadIt() {
        val a = Device()
        val novel = a.save(novel(1))
        a.save(chapter(novel, 1, read = true))
        a.save(chapter(novel, 2))
        a.sent()

        a.exec("UPDATE chapters SET name = 'Chapter ' || id || ': Renamed', chapterNumber = id")
        assertEquals(listOf("chapter 1 label"), a.notes())
        assertEquals(listOf(state(1, 1).copy(chapterTitle = "Chapter 1: Renamed", chapterNumber = 1.0)), a.sent())
        // What the service would read the same is not news.
        a.exec("UPDATE chapters SET name = name || ' '")
        a.assertQuiet()
        // Nor does a chapter that lost its name take it from the others.
        a.exec("UPDATE chapters SET name = '', chapterNumber = -1")
        a.assertQuiet()
    }

    @Test fun progressIsQueuedAsItStandsWhenTheSyncComes() {
        val a = Device()
        val novel = a.save(novel(1))
        a.save(chapter(novel, 1))
        a.sent()

        for (progress in listOf(0.1, 0.2, 0.35)) a.exec("UPDATE chapters SET readProgress = ? WHERE id = 1", progress)
        // However often the reader saves its place, one note waits.
        assertEquals(listOf("chapter 1 progress"), a.notes())
        assertEquals(listOf(state(1, 1).copy(progress = ChapterProgress(0.35))), a.sent())
        a.exec("UPDATE chapters SET readProgress = 0.35 WHERE id = 1")
        a.assertQuiet()

        // Back at the start is progress too, and what is no fraction is not.
        a.exec("UPDATE chapters SET readProgress = 0 WHERE id = 1")
        assertEquals(listOf(state(1, 1).copy(progress = ChapterProgress(0.0))), a.sent())
        a.exec("UPDATE chapters SET readProgress = 1.5 WHERE id = 1")
        a.assertQuiet()

        // Finished: one edit says all of it.
        a.exec("UPDATE chapters SET readProgress = 1 WHERE id = 1")
        a.exec("UPDATE chapters SET read = 1, firstReadAt = ? WHERE id = 1", T)
        assertEquals(listOf(state(1, 1).copy(read = read(), firstReadAt = T, progress = ChapterProgress(1.0))), a.sent())
    }

    @Test fun theChapterOpenedLastIsWhereToResume() {
        val a = Device()
        val novel = a.save(novel(1))
        for (c in 1..2) a.save(chapter(novel, c).copy(chapterNumber = c.toFloat()))
        val browsed = a.save(novel(2, favorite = false))
        a.save(chapter(browsed, 1))
        a.sent()
        fun resume(c: Int) = SyncEdit.PutResume(novelId(1), chapterId(1, c), chapterTitle = "Chapter $c", chapterNumber = c.toDouble())

        a.open(novel, "/c/2", T)
        a.open(novel, "/c/1", T + 1)
        a.open(browsed, "/c/1", T + 2)
        assertEquals(listOf(resume(1)), a.sent())
        // The same chapter again is no news; one the source lists no more cannot be named.
        a.open(novel, "/c/1", T + 3)
        a.open(novel, "/c/99", T + 4)
        a.assertQuiet()
        a.open(novel, "/c/2", T + 5)
        assertEquals(listOf(resume(2)), a.sent())
    }

    @Test fun aNovelThatEntersBringsItsPlaceUnlessSyncHasOne() {
        val a = Device()
        a.pulledAll()
        val one = a.save(novel(1, favorite = false))
        val two = a.save(novel(2, favorite = false))
        for (novel in listOf(one, two)) {
            a.save(chapter(novel, 1).copy(readProgress = 0.5f))
            a.open(novel, "/c/1", T)
        }
        a.assertQuiet()
        a.pull(SyncRecord.Resume(novelId(2), chapterId(2, 7), "anchor", ++seq, STAMP, "Chapter 7", 7.0))

        a.exec("UPDATE novels SET favorite = 1")
        assertEquals(
            setOf(
                entered(1), state(1, 1).copy(progress = ChapterProgress(0.5)),
                SyncEdit.PutResume(novelId(1), chapterId(1, 1), chapterTitle = "Chapter 1"),
                entered(2), state(2, 1).copy(progress = ChapterProgress(0.5)),
            ),
            a.sent().toSet(),
        )
        a.assertQuiet()
    }

    @Test fun aBookEnteringLaterAdoptsOnlyPlacesNewerThanItsKeptItems() {
        val a = Device()
        try {
            a.pulledAll()
            val id = a.save(novel(1, favorite = false))
            for (c in 1..2) {
                a.save(chapter(id, c).copy(readAnchorItemOffset = 37))
                a.open(id, "/c/$c", T)
            }
            a.assertQuiet()
            fun there(c: Int, at: Long) = chapterRecord(1, c, read = false)
                .copy(progress = ChapterProgress(.25), hlc = Hlc(at, 0, "dev_other"))
            a.pull(there(1, T - 1000), there(2, T + 1000))
            assertEquals(2L, a.long("SELECT COUNT(*) FROM chapters WHERE readAnchorItemOffset = 37"))
            a.exec("UPDATE novels SET favorite = 1")
            assertTrue(a.edits().filterIsInstance<SyncEdit.PutChapterState>().none { it.progress != null })
            assertEquals(1L, a.long("SELECT COUNT(*) FROM chapters WHERE url='/c/1' AND readProgress=0 AND readAnchorItemOffset=37"))
            assertEquals(1L, a.long("SELECT COUNT(*) FROM chapters WHERE url='/c/2' AND readProgress=0.25 AND readAnchorItemOffset=0"))
            assertEquals(1L, a.long("SELECT COUNT(*) FROM kept_places p JOIN chapters c ON c.id=p.chapterId " +
                "WHERE c.url='/c/1' AND p.fraction=0.25"))
        } finally {
            a.database.close()
        }
    }

    @Test fun openingAnAnchoredFirstParagraphOfflineDoesNotBlockAFurtherAccountPlace() {
        val a = Device()
        try {
            a.pulledAll()
            val book = a.save(novel(1))
            val chapter = a.save(chapter(book, 1).copy(readAnchorItemIndex = 1))
            a.checkpoint(chapter)
            a.sent()
            a.open(book, "/c/1", T)
            a.pull(chapterRecord(1, 1, read = false).copy(progress = ChapterProgress(.6), hlc = Hlc(T - 1000, 0, "dev_other")))
            assertEquals(.6, a.placeIn(1), 1e-6)
            assertEquals(0L, a.long("SELECT readAnchorItemIndex FROM chapters WHERE id=?", chapter))
            assertNull(a.long("SELECT 1 FROM reading_checkpoints WHERE chapterId=?", chapter))
        } finally {
            a.database.close()
        }
    }

    @Test fun returningToAnAnchoredFirstParagraphWhileSignedOutSendsZeroOnSignIn() {
        val a = Device()
        try {
            a.pulledAll()
            val book = a.save(novel(1))
            val id = a.save(chapter(book, 1).copy(readProgress = .6f))
            a.sent()
            assertEquals(.6, accountPlace(1), 1e-6)

            // Leave the same account baseline in place, as the runner restores it on return.
            a.uninstall()
            val since = a.long("SELECT since FROM sync_signed_out")!!
            a.open(book, "/c/1", since + 1)
            a.exec("UPDATE chapters SET readProgress=0, readAnchorItemIndex=1 WHERE id=?", id)
            a.checkpoint(id)
            a.exec("UPDATE sync_state SET fullResync=1")
            a.install()
            val sent = a.edits().filterIsInstance<SyncEdit.PutChapterState>()
            assertTrue(sent.any { it.chapterUrl == "/c/1" && it.progress?.fraction == 0.0 })
        } finally {
            a.database.close()
        }
    }

    @Test fun aNewMoveToTheFirstParagraphStillSendsZero() {
        val a = Device()
        try {
            a.pulledAll()
            val id = a.save(novel(1))
            a.save(chapter(id, 1).copy(readProgress = .5f))
            a.sent()
            a.exec("UPDATE chapters SET readProgress=0, readAnchorItemIndex=1")
            assertEquals(listOf(state(1, 1).copy(progress = ChapterProgress(0.0))), a.edits())
        } finally {
            a.database.close()
        }
    }

    @Test fun incomingProgressAndResumesAreAppliedWhileLabelsStayLocal() {
        val a = Device()
        val novel = a.save(novel(1))
        a.save(chapter(novel, 1).copy(readAnchorItemIndex = 4, readAnchorItemOffset = 22))
        a.exec("INSERT INTO reading_checkpoints (chapterId, state) VALUES (1, 'stale-checkpoint')")
        a.sent()
        val record = chapterRecord(1, 1, read = false)
            .copy(progress = ChapterProgress(0.8), chapterTitle = "Their name", chapterNumber = 4.0)
        val resume = SyncRecord.Resume(novelId(1), chapterId(1, 1), "anchor", ++seq, STAMP, "Their name", 4.0)
        a.pull(record, resume)

        // Progress is applied and stale local anchors/checkpoints are cleared; source labels stay local.
        assertEquals("0.8|0|0|Chapter 1|-1.0", a.database.sql.query(
            "SELECT readProgress, readAnchorItemIndex, readAnchorItemOffset, name, chapterNumber FROM chapters WHERE id = 1",
        ) { "${it.double(0)}|${it.long(1)}|${it.long(2)}|${it.text(3)}|${it.double(4)}" }.single())
        assertEquals(0L, a.long("SELECT COUNT(*) FROM reading_checkpoints"))
        // Resume updates reading_history and novels.lastReadAt without echoing back to sync.
        assertEquals(listOf("source|/c/1|$T"), a.database.sql.query(
            "SELECT sourcePackage, chapterUrl, openedAt FROM reading_history WHERE novelId = ?", listOf(novel),
        ) { "${it.text(0)}|${it.text(1)}|${it.long(2)}" })
        assertEquals(T, a.long("SELECT lastReadAt FROM novels WHERE id = ?", novel))
        assertEquals("Their name", a.text("SELECT chapterTitle FROM sync_chapter_states"))
        assertEquals("Their name", a.text("SELECT chapterTitle FROM sync_resumes"))
        a.assertQuiet()

        // Reading on here sends this device's place.
        a.exec("UPDATE chapters SET readProgress = 0.1 WHERE id = 1")
        assertEquals(listOf(state(1, 1).copy(progress = ChapterProgress(0.1))), a.sent())
        a.sync { remove(resume.ref) }
        assertEquals(0L, a.long("SELECT COUNT(*) FROM sync_resumes"))
    }

    @Test fun incomingProgressPreservesCheckpointWhenUnchangedAndHandlesDoublePrecisionWithoutEcho() {
        val a = Device()
        a.pulledAll()
        val novel = a.save(novel(1))
        a.save(chapter(novel, 1).copy(readProgress = 0.5f, readAnchorItemIndex = 9, readAnchorItemOffset = 15))
        a.exec("INSERT INTO reading_checkpoints (chapterId, state) VALUES (1, 'local-checkpoint')")
        a.sent()

        // The same fraction keeps the fine-grained local checkpoint and offsets intact.
        a.pull(chapterRecord(1, 1, read = false).copy(progress = ChapterProgress(0.5)))
        a.pull(chapterRecord(1, 1, read = true, firstReadAt = T).copy(progress = ChapterProgress(0.5)))
        assertEquals(1L, a.long("SELECT COUNT(*) FROM reading_checkpoints WHERE chapterId = 1"))
        assertEquals("9|15", a.database.sql.query(
            "SELECT readAnchorItemIndex, readAnchorItemOffset FROM chapters WHERE id = 1",
        ) { "${it.long(0)}|${it.long(1)}" }.single())
        a.assertQuiet()

        // High-precision Double from another platform (1/3) clears stale checkpoint, stores Float-normalized value, and never echoes.
        a.pull(chapterRecord(1, 1, read = true, firstReadAt = T).copy(progress = ChapterProgress(1.0 / 3.0)))
        assertEquals(0L, a.long("SELECT COUNT(*) FROM reading_checkpoints WHERE chapterId = 1"))
        assertEquals("0|0", a.database.sql.query(
            "SELECT readAnchorItemIndex, readAnchorItemOffset FROM chapters WHERE id = 1",
        ) { "${it.long(0)}|${it.long(1)}" }.single())
        // Pulling the same Double again preserves a newly recorded local checkpoint (no spurious Float-rounding mismatch).
        a.exec("INSERT INTO reading_checkpoints (chapterId, state) VALUES (1, 'fresh-local')")
        a.pull(chapterRecord(1, 1, read = true, firstReadAt = T).copy(progress = ChapterProgress(1.0 / 3.0)))
        assertEquals(1L, a.long("SELECT COUNT(*) FROM reading_checkpoints WHERE chapterId = 1"))
        a.assertQuiet()
    }

    @Test fun lateFetchedChaptersReconcileStoredProgressAndResumeWithoutEcho() {
        val a = Device()
        val resumeAt = T + 5_000
        a.pull(
            novelRecord(1),
            chapterRecord(1, 2, read = false).copy(progress = ChapterProgress(0.65)),
            SyncRecord.Resume(novelId(1), chapterId(1, 2), null, ++seq, Hlc(resumeAt, 0, "dev_other"), "Chapter 2", 2.0),
        )
        // Before chapters are fetched, the resume stays stored in sync_resumes without touching reading_history.
        assertEquals(0L, a.long("SELECT COUNT(*) FROM reading_history"))
        assertEquals(0L, a.long("SELECT lastReadAt FROM novels WHERE id = 1"))

        // Chapter list arrives later: chapter_added reconciles both stored progress and stored resume.
        for (c in 1..3) a.save(chapter(1, c).copy(chapterNumber = c.toFloat()))
        a.assertQuiet()
        assertEquals(0.65, a.database.sql.query("SELECT readProgress FROM chapters WHERE url = '/c/2'") { it.double(0)!! }.single(), 1e-6)
        assertEquals(listOf("source|/c/2|$resumeAt"), a.database.sql.query(
            "SELECT sourcePackage, chapterUrl, openedAt FROM reading_history WHERE novelId = 1",
        ) { "${it.text(0)}|${it.text(1)}|${it.long(2)}" })
        assertEquals(resumeAt, a.long("SELECT lastReadAt FROM novels WHERE id = 1"))
    }

    /** That its file came is no news for History or the order of the library. Reading it is. */
    @Test fun aBookThatCameByItselfStaysWhereItIsUntilItIsReadAgain() {
        val a = Device()
        fun resume(at: Long) = SyncRecord.Resume(novelId(1), chapterId(1, 2), null, ++seq, Hlc(at, 0, "dev_other"), "Chapter 2", 2.0)
        a.pull(novelRecord(1), chapterRecord(1, 2, read = false).copy(progress = ChapterProgress(0.65)), resume(T + 5_000))
        LockerMarks.arrived(a.database.sql, novelId(1))
        for (c in 1..3) a.save(chapter(1, c).copy(chapterNumber = c.toFloat()))
        a.assertQuiet()
        assertEquals(0.65, a.database.sql.query("SELECT readProgress FROM chapters WHERE url = '/c/2'") { it.double(0)!! }.single(), 1e-6)
        assertEquals(0L, a.long("SELECT COUNT(*) FROM reading_history"))
        assertEquals(0L, a.long("SELECT lastReadAt FROM novels WHERE id = 1"))

        a.pull(resume(T + 9_000))
        assertEquals(T + 9_000, a.long("SELECT openedAt FROM reading_history"))
        assertEquals(T + 9_000, a.long("SELECT lastReadAt FROM novels WHERE id = 1"))
    }

    /** Two devices with different files of one source EPUB: number 2 is "Two" here and "One" there. */
    @Test fun aMarkOfAnotherEditionsChapterStaysThere() {
        val a = Device()
        a.pulledAll()
        val novel = a.save(novel(1))
        for (c in 1..3) a.save(chapter(novel, c))
        for (c in 1..3) a.identify(c.toLong(), "Chapter $c", "Earlier $c")
        a.sent()
        fun row(c: Int) = a.database.sql.query("SELECT read, readProgress, firstReadAt FROM chapters WHERE id = ?", listOf(c)) { "${it.long(0)}|${it.double(1)}|${it.long(2)}" }.single()
        val theirs = chapterRecord(1, 2, firstReadAt = T).copy(progress = ChapterProgress(0.8), chapterTitle = "Another chapter")
        a.pull(theirs, SyncRecord.Resume(novelId(1), chapterId(1, 2), null, ++seq, STAMP, "Another chapter", 2.0))
        assertEquals("0|0.0|null", row(2))
        assertEquals(0L, a.long("SELECT COUNT(*) FROM reading_history"))
        a.assertQuiet()

        // By a title it had before, and without one, it is this chapter.
        a.pull(chapterRecord(1, 3, firstReadAt = T).copy(chapterTitle = "Earlier 3"), chapterRecord(1, 1, firstReadAt = T).copy(chapterTitle = null))
        assertEquals(listOf("1|0.0|$T", "1|0.0|$T"), listOf(row(1), row(3)))
        a.sent()

        // Reading here says all there is about this chapter, so that nothing of theirs stays under its title.
        a.exec("UPDATE chapters SET readProgress = 0.25 WHERE id = 2")
        assertEquals(listOf(state(1, 2).copy(read = ReadIntent(false, ReadCause.EXPLICIT), progress = ChapterProgress(0.25))), a.sent())
        assertEquals("0|0.25", row(2).substringBeforeLast('|'))
        a.assertQuiet()

        // The same for a mark, when theirs came in between.
        a.pull(theirs.copy(seq = ++seq))
        assertEquals("0|0.25", row(2).substringBeforeLast('|'))
        a.exec("UPDATE chapters SET read = 1, firstReadAt = ? WHERE id = 2", T + 5)
        val mark = a.sent().single() as SyncEdit.PutChapterState
        assertEquals(true to 0.25, mark.read?.read to mark.progress?.fraction)
        assertEquals("Chapter 2", mark.chapterTitle)
        assertEquals("1|0.25", row(2).substringBeforeLast('|'))
    }

    /** A chapter that comes with the file does not take what was read of another at its address. */
    @Test fun aNewChapterTakesOnlyItsOwnMark() {
        val a = Device()
        a.pull(
            novelRecord(1), chapterRecord(1, 1, firstReadAt = T), chapterRecord(1, 2, firstReadAt = T).copy(chapterTitle = "Another chapter"),
            SyncRecord.Resume(novelId(1), chapterId(1, 2), null, ++seq, STAMP, "Another chapter", 2.0),
        )
        for (c in 1..2) {
            val id = a.save(chapter(1, c))
            a.identify(id, "Chapter $c")
        }
        a.assertQuiet()
        assertEquals(listOf(1L, 0L), a.database.sql.query("SELECT read FROM chapters ORDER BY id", emptyList()) { it.long(0)!! })
        assertEquals(0L, a.long("SELECT COUNT(*) FROM reading_history"))
    }

    @Test fun anOfflinePlaceMustNotTakeAnotherChaptersReadFlagOnPush() {
        val a = Device()
        a.pulledAll()
        val novel = a.save(novel(1))
        val url = "/n/1/0"
        val id = SyncIds.chapterId(novelId(1), url)
        val row = a.save(chapter(novel, 1).copy(url = url, name = "Forest", chapterNumber = 1f))
        a.identify(row, "Forest")
        a.sent()
        a.exec("UPDATE chapters SET readProgress = 0.25 WHERE id = ?", row)
        assertEquals("Forest", a.edits().filterIsInstance<SyncEdit.PutChapterState>().single().chapterTitle)
        // The other device finishes a new preface before A can send the place it saved offline.
        val preface = SyncRecord.ChapterState(id, novelId(1), url, true, T, ChapterProgress(1.0), ++seq, STAMP, "Preface", 1.0)
        a.pull(preface)
        a.sync { pulled() }
        assertEquals(0L, a.long("SELECT read FROM chapters WHERE id=?", row))
        a.sent()
        val shown = service.getValue(preface.ref) as SyncRecord.ChapterState
        assertEquals("Forest", shown.chapterTitle)
        assertEquals(0.25, shown.progress?.fraction)
        // The service keeps the first date it was given for an address.
        assertFalse("Forest inherited the preface's read flag", shown.read)
    }

    @Test fun aFasterSecondResponseStillMovesContinue() = changedSample(1_500, 50)

    @Test fun correctingAFastClockStillMovesContinue() = changedSample(300_000, 0)

    @Test fun anOpeningUnderTheMirrorStillBeatsAnOlderRemoteOpening() = changedSample(1_500, 50, local = 1)

    @Test fun anOpeningBehindTheMirrorStillBeatsAnOlderRemoteOpening() = changedSample(1_500, 50, local = 3)

    private fun changedSample(firstOffset: Long, secondOffset: Long, local: Int? = null) {
        val a = Device()
        a.pulledAll()
        val id = a.save(novel(1))
        val chapters = (1..3).map { chapter(id, it).copy(chapterNumber = it.toFloat()) }
        for (chapter in chapters) a.save(chapter)
        val localAt = T + 1_200
        if (local != null) {
            a.open(id, "/c/$local", localAt)
            a.exec("UPDATE novels SET lastReadAt = ? WHERE id = ?", localAt, id)
        }
        a.sent()
        fun sample(offset: Long) = a.sync { saveState(state()!!.copy(serverTime = T, wallAtServerTime = T + offset)) }
        sample(firstOffset)
        val first = SyncRecord.Resume(novelId(1), chapterId(1, 1), null, ++seq, Hlc(T, 0, "other"))
        a.pull(first)
        assertEquals(T + firstOffset, a.long("SELECT MAX(openedAt) FROM reading_history"))
        val second = SyncRecord.Resume(novelId(1), chapterId(1, 2), null, ++seq, Hlc(T + 1_000, 0, "another"))
        sample(secondOffset)
        a.pull(second)
        fun checkWinner() {
            val url = a.text("SELECT chapterUrl FROM reading_history ORDER BY openedAt DESC, id DESC LIMIT 1")
            val opened = a.long("SELECT MAX(openedAt) FROM reading_history")
            val expected = "/c/${local ?: 2}"
            assertEquals(expected, url)
            assertEquals(if (local == null) T + 1_000 + secondOffset else localAt, opened)
            assertEquals(opened, a.long("SELECT lastReadAt FROM novels WHERE id = ?", id))
            val stored = SyncRecords(a.database.sql).resume(novelId(1))
            assertEquals(second, stored)
            val resume = resolveResume(SOURCE, "/n/1", chapters, url, opened, stored)
            assertEquals(expected, selectContinueChapter(chapters, resume)?.url)
        }
        checkWinner()
        sample(firstOffset)
        a.pull(first)
        checkWinner()
    }

    @Test fun aSlowPhoneKeepsRemoteHistoryOnItsOwnClockAfterSignOut() {
        val a = Device()
        a.sync { saveState(state()!!.copy(serverTime = T + 300_000, wallAtServerTime = T)) }
        val id = a.save(novel(1))
        for (c in 1..4) a.save(chapter(id, c))
        a.sent()
        a.pull(SyncRecord.Resume(novelId(1), chapterId(1, 4), null, ++seq, Hlc(T + 301_000, 0, "other")))
        a.uninstall()
        a.exec("DELETE FROM sync_state")
        assertEquals(T + 1_000, a.long("SELECT openedAt FROM reading_history WHERE novelId=?", id))
    }

    @Test fun resumeReusesHistoryAfterTheSoleChapterWasReinserted() {
        val a = Device()
        val id = a.save(novel(1))
        a.save(chapter(id, 1))
        a.open(id, "/c/1", T)
        a.exec("UPDATE reading_history SET chapterId=98765")
        a.sent()
        a.pull(SyncRecord.Resume(novelId(1), chapterId(1, 1), null, ++seq, Hlc(T + 1000, 0, "other")))
        assertEquals(1L, a.long("SELECT COUNT(*) FROM reading_history"))
        assertEquals(T + 1000, a.long("SELECT openedAt FROM reading_history"))
        assertEquals(a.long("SELECT id FROM chapters"), a.long("SELECT chapterId FROM reading_history"))
    }

    @Test fun aFastPhoneComparesAndRevertsRemoteOpeningsOnItsOwnClock() {
        val a = Device()
        a.sync { saveState(state()!!.copy(serverTime = T - 300_000, wallAtServerTime = T)) }
        val id = a.save(novel(1))
        for (c in 1..2) a.save(chapter(id, c))
        a.open(id, "/c/1", T)
        a.exec("UPDATE novels SET lastReadAt = ? WHERE id = ?", T, id)
        a.sent()
        fun resume(offset: Long) = SyncRecord.Resume(
            novelId(1), chapterId(1, 2), null, ++seq, Hlc(T - 300_000 + offset, 0, "other"),
        )
        a.pull(resume(-1_000))
        assertEquals(1L, a.long("SELECT COUNT(*) FROM reading_history WHERE novelId = ?", id))
        val newer = resume(1_000)
        a.pull(newer)
        assertEquals(T + 1_000, a.long("SELECT openedAt FROM reading_history WHERE chapterUrl = '/c/2'"))
        assertEquals(T + 1_000, a.long("SELECT lastReadAt FROM novels WHERE id = ?", id))
        a.sync { remove(newer.ref) }
        assertEquals(T, a.long("SELECT lastReadAt FROM novels WHERE id = ?", id))
        assertEquals(T, a.long("SELECT openedAt FROM reading_history WHERE novelId = ?", id))
    }

    @Test fun incomingResumeDoesNotRegressNewerLocalReadOrOverwriteQueuedEdit() {
        val a = Device()
        val novel = a.save(novel(1))
        for (c in 1..3) a.save(chapter(novel, c).copy(chapterNumber = c.toFloat()))
        a.sent()

        // Local device opens chapter 2 and pushes it; server stamps it with its current HLC time.
        a.open(novel, "/c/2", T + 10_000)
        a.sent()
        val base = a.long("SELECT openedAt FROM reading_history WHERE novelId = ? ORDER BY openedAt DESC, id DESC LIMIT 1", novel)!!
        // An older remote resume must NOT regress reading_history or novels.lastReadAt.
        a.pull(SyncRecord.Resume(novelId(1), chapterId(1, 1), null, ++seq, Hlc(base - 10_000, 0, "dev_other")))
        assertEquals("/c/2", a.text("SELECT chapterUrl FROM reading_history WHERE novelId = ? ORDER BY openedAt DESC, id DESC LIMIT 1", novel))
        a.assertQuiet()

        // Newer remote resume applies cleanly.
        a.pull(SyncRecord.Resume(novelId(1), chapterId(1, 3), null, ++seq, Hlc(base + 10_000, 0, "dev_other")))
        assertEquals("/c/3", a.text("SELECT chapterUrl FROM reading_history WHERE novelId = ? ORDER BY openedAt DESC, id DESC LIMIT 1", novel))
        assertEquals(base + 10_000, a.long("SELECT lastReadAt FROM novels WHERE id = ?", novel))
        a.assertQuiet()

        // Same-millisecond tie with an already-existing older history row (/c/2) promotes the incoming resume chapter.
        a.pull(SyncRecord.Resume(novelId(1), chapterId(1, 2), null, ++seq, Hlc(base + 10_000, 1, "dev_other")))
        assertEquals("/c/2", a.text("SELECT chapterUrl FROM reading_history WHERE novelId = ? ORDER BY openedAt DESC, id DESC LIMIT 1", novel))
        a.assertQuiet()

        // A local queued PutResume is NOT overwritten while still waiting in the outbox.
        a.open(novel, "/c/1", base + 15_000)
        assertEquals(1, a.edits().size)
        a.pull(SyncRecord.Resume(novelId(1), chapterId(1, 3), null, ++seq, Hlc(base + 20_000, 0, "dev_other")))
        assertEquals("/c/1", a.text("SELECT chapterUrl FROM reading_history WHERE novelId = ? ORDER BY openedAt DESC, id DESC LIMIT 1", novel))
        // Once settled, a newer remote resume applies.
        a.sent()
        val afterSent = a.long("SELECT openedAt FROM reading_history WHERE novelId = ? ORDER BY openedAt DESC, id DESC LIMIT 1", novel)!!
        a.pull(SyncRecord.Resume(novelId(1), chapterId(1, 3), null, ++seq, Hlc(afterSent + 10_000, 0, "dev_other")))
        assertEquals("/c/3", a.text("SELECT chapterUrl FROM reading_history WHERE novelId = ? ORDER BY openedAt DESC, id DESC LIMIT 1", novel))
        a.assertQuiet()
    }

    @Test fun queuedLocalProgressAndActiveReaderAreNotOverwrittenByRemotePull() {
        var activeId: Long? = null
        val a = Device(deferIfChapterActive = { id, _ -> id == activeId })
        a.pulledAll()
        val novel = a.save(novel(1))
        a.save(chapter(novel, 1).copy(readAnchorItemIndex = 5, readAnchorItemOffset = 10))
        a.save(chapter(novel, 2).copy(readProgress = 0.2f, readAnchorItemIndex = 3, readAnchorItemOffset = 7))
        a.exec("INSERT INTO reading_checkpoints (chapterId, state) VALUES (1, 'cp1'), (2, 'cp2')")
        a.sent()

        // Chapter 1 has a local queued progress edit -> pull must not overwrite it or delete its checkpoint.
        a.exec("UPDATE chapters SET readProgress = 0.4 WHERE id = 1")
        assertEquals(1, a.edits().size)
        a.pull(chapterRecord(1, 1, read = false).copy(progress = ChapterProgress(0.9)))
        assertEquals(0.4, a.database.sql.query("SELECT readProgress FROM chapters WHERE id = 1") { it.double(0)!! }.single(), 1e-6)
        assertEquals(1L, a.long("SELECT COUNT(*) FROM reading_checkpoints WHERE chapterId = 1"))
        a.sent()

        // Chapter 2 is actively open in the reader -> background pull must not clobber progress or revoke checkpoint.
        activeId = 2L
        a.pull(chapterRecord(1, 2, read = false).copy(progress = ChapterProgress(0.85)))
        assertEquals(0.2, a.database.sql.query("SELECT readProgress FROM chapters WHERE id = 2") { it.double(0)!! }.single(), 1e-6)
        assertEquals(1L, a.long("SELECT COUNT(*) FROM reading_checkpoints WHERE chapterId = 2"))
        assertEquals("3|7", a.database.sql.query("SELECT readAnchorItemIndex, readAnchorItemOffset FROM chapters WHERE id = 2") { "${it.long(0)}|${it.long(1)}" }.single())
        a.assertQuiet()

        // Once the reader closes, a remote pull applies cleanly.
        activeId = null
        a.pull(chapterRecord(1, 2, read = false).copy(progress = ChapterProgress(0.85)))
        assertEquals(0.85, a.database.sql.query("SELECT readProgress FROM chapters WHERE id = 2") { it.double(0)!! }.single(), 1e-6)
        assertEquals(0L, a.long("SELECT COUNT(*) FROM reading_checkpoints WHERE chapterId = 2"))
        a.assertQuiet()
    }

    @Test fun incognitoSessionProtectsLocalProgressAndDoesNotLeakOrMutateHistory() {
        val a = Device()
        val novel = a.save(novel(1))
        a.save(chapter(novel, 1))
        a.save(chapter(novel, 2))
        a.sent()
        val incognito = IncognitoSwitch(a.database)
        runBlocking { incognito.set(true) }

        // User reads chapter 1 in incognito.
        a.exec("UPDATE chapters SET readProgress = 0.4 WHERE id = 1")
        a.assertQuiet()

        // Remote pull arrives while incognito is on:
        // - chapter 1 (read in incognito) is NOT clobbered.
        // - chapter 2 (not read in incognito) takes synced 0.5 without being marked as incognito progress.
        // - remote resume does not mutate reading_history during incognito (stays in sync_resumes).
        a.pull(
            chapterRecord(1, 1, read = false).copy(progress = ChapterProgress(0.8)),
            chapterRecord(1, 2, read = false).copy(progress = ChapterProgress(0.5)),
            SyncRecord.Resume(novelId(1), chapterId(1, 2), null, ++seq, STAMP),
        )
        assertEquals(0.4, a.database.sql.query("SELECT readProgress FROM chapters WHERE id = 1") { it.double(0)!! }.single(), 1e-6)
        assertEquals(0.5, a.database.sql.query("SELECT readProgress FROM chapters WHERE id = 2") { it.double(0)!! }.single(), 1e-6)
        assertEquals(1L, a.long("SELECT COUNT(*) FROM ${LibraryMirror.INCOGNITO_PROGRESS} WHERE chapterId = 1"))
        assertEquals(0L, a.long("SELECT COUNT(*) FROM ${LibraryMirror.INCOGNITO_PROGRESS} WHERE chapterId = 2"))
        assertEquals(0L, a.long("SELECT COUNT(*) FROM reading_history"))
        assertEquals(chapterId(1, 2), a.text("SELECT chapterId FROM sync_resumes WHERE id = ?", novelId(1)))
        a.assertQuiet()
    }

    @Test fun twoDevicesConvergeOnProgressAndResumeWithoutEcho() = runBlocking {
        val a = Device(install = false, state = false)
        val b = Device(install = false, state = false)
        val novelA = a.save(novel(1))
        for (c in 1..3) a.save(chapter(novelA, c).copy(chapterNumber = c.toFloat()))
        a.install()
        b.install()
        a.engine.sync()
        b.engine.sync()
        for (c in 1..3) b.save(chapter(1, c).copy(chapterNumber = c.toFloat()))
        b.engine.sync()

        // Device A reads chapter 2 to 65%.
        a.open(novelA, "/c/2", T)
        a.exec("UPDATE chapters SET readProgress = 0.65 WHERE id = 2")
        a.engine.sync()

        // Device B pulls and converges on chapter 2 at 65%.
        b.engine.sync()
        assertEquals(0.65, b.database.sql.query("SELECT readProgress FROM chapters WHERE url = '/c/2'") { it.double(0)!! }.single(), 1e-6)
        assertEquals("/c/2", b.text("SELECT chapterUrl FROM reading_history WHERE novelId = 1 ORDER BY openedAt DESC, id DESC LIMIT 1"))
        assertTrue((b.long("SELECT lastReadAt FROM novels WHERE id = 1") ?: 0L) > 0L)
        // Neither device echoes back.
        assertEquals(SyncReport(completedPull = true), b.engine.sync())
        assertEquals(SyncReport(completedPull = true), a.engine.sync())
        a.assertQuiet()
        b.assertQuiet()

        // Device B advances to chapter 3 at 40%.
        val latestB = b.long("SELECT openedAt FROM reading_history WHERE novelId = 1 ORDER BY openedAt DESC LIMIT 1")!!
        b.open(1, "/c/3", latestB + 5_000)
        b.exec("UPDATE chapters SET readProgress = 0.4 WHERE url = '/c/3'")
        b.engine.sync()

        a.engine.sync()
        assertEquals(0.4, a.database.sql.query("SELECT readProgress FROM chapters WHERE url = '/c/3'") { it.double(0)!! }.single(), 1e-6)
        assertEquals("/c/3", a.text("SELECT chapterUrl FROM reading_history WHERE novelId = ? ORDER BY openedAt DESC, id DESC LIMIT 1", novelA))
        assertEquals(SyncReport(completedPull = true), a.engine.sync())
        a.assertQuiet()
    }

    /** What the Continue button of [novel] opens on this device. */
    private suspend fun Device.continues(novel: Long): String? {
        val scope = CoroutineScope(Job())
        val runner = SyncRunner(database, scope, SyncDevice(SyncDevice.Platform.ANDROID, "1.0"), { remote })
        val target = runner.resumeTargetFor(SOURCE, "/n/1").also { scope.cancel() }
        val chapters = database.sql.query(
            "SELECT id, url, chapterNumber, read, readProgress, firstReadAt FROM chapters WHERE novelId = ?", listOf(novel),
        ) {
            ChapterEntity(
                id = it.long(0)!!, novelId = novel, url = it.text(1)!!, name = "", chapterNumber = it.double(2)!!.toFloat(),
                read = it.long(3) != 0L, readProgress = it.double(4)!!.toFloat(), firstReadAt = it.long(5),
            )
        }
        val last = database.sql.query(
            "SELECT chapterUrl, openedAt FROM reading_history WHERE novelId = ? ORDER BY openedAt DESC, id DESC LIMIT 1", listOf(novel),
        ) { it.text(0)!! to it.long(1)!! }.firstOrNull()
        val resume = resolveResume(
            SOURCE, "/n/1", chapters, last?.first, last?.second, target?.resume,
            preferSyncedResume = target?.preferOverHistory == true,
            fallbackSyncedChapterUrl = target?.fallbackChapterUrl, fallbackSyncedOpenedAt = target?.fallbackOpenedAt,
        )
        return selectContinueChapter(chapters, resume)?.url
    }

    /** A computer and a phone that hold the same book of ten chapters, and have synced. */
    private suspend fun bookOnTwoDevices(): Pair<Pair<Device, Long>, Pair<Device, Long>> {
        val computer = Device(deviceId = "dev_computer")
        val phone = Device(deviceId = "dev_phone")
        val here = computer.save(novel(1))
        for (c in 1..10) computer.save(chapter(here, c).copy(chapterNumber = c.toFloat()))
        computer.engine.sync()
        phone.engine.sync()
        val there = phone.long("SELECT id FROM novels WHERE url = '/n/1'")!!
        for (c in 1..10) phone.save(chapter(there, c).copy(chapterNumber = c.toFloat()))
        phone.engine.sync()
        return (computer to here) to (phone to there)
    }

    /** Opens [c] now, later than every opening before, and collects it for sending without sending. */
    private suspend fun Device.opens(novel: Long, c: Int) {
        delay(5)
        open(novel, "/c/$c", System.currentTimeMillis())
        store.transaction { }
    }

    private fun accountChapter() = accountResume().chapterId.let { id -> (1..10).first { chapterId(1, it) == id } }

    private suspend fun Device.finishes(novel: Long, vararg chapters: Int) {
        for (c in chapters) {
            exec(
                "UPDATE chapters SET read = 1, readProgress = 1, firstReadAt = ? WHERE novelId = ? AND url = '/c/$c'",
                System.currentTimeMillis(), novel,
            )
        }
        store.transaction { }
    }

    /** Round four: one device reopens 8 before it hears that the other finished 8 and 9 and opened 10. */
    private suspend fun reopenedBehind(off: Pair<Device, Long>, on: Pair<Device, Long>) {
        on.first.opens(on.second, 8)
        on.first.engine.sync()
        off.first.engine.sync()
        off.first.finishes(off.second, 8, 9)
        off.first.opens(off.second, 10)
        on.first.opens(on.second, 8)
        // The account's place as far as this device knows: nothing is sent yet.
        on.first.engine.sync()
        off.first.engine.sync()
        on.first.engine.sync()
    }

    @Test fun continueFollowsTheAccountAfterReopeningItsPlaceUntilAnotherChapterIsOpened() = runBlocking {
        // Either device can be the one that stays online: both are this app.
        for (whoStaysOnline in 0..1) {
            service.clear()
            val (computer, phone) = bookOnTwoDevices()
            val (online, offline) = if (whoStaysOnline == 0) computer to phone else phone to computer
            val (on, onBook) = online
            val (off, offBook) = offline
            reopenedBehind(offline, online)
            assertEquals(10, accountChapter())
            assertEquals("/c/10", off.continues(offBook))
            assertEquals("/c/10", on.continues(onBook))
            // History still says what was opened here.
            assertEquals("/c/8", on.text("SELECT chapterUrl FROM reading_history WHERE novelId = ? ORDER BY openedAt DESC, id DESC LIMIT 1", onBook))

            on.opens(onBook, 7)
            assertEquals("/c/7", on.continues(onBook))
            on.engine.sync()
            off.engine.sync()
            assertEquals("/c/7", on.continues(onBook))
            assertEquals("/c/7", off.continues(offBook))
        }
    }

    @Test fun aReopeningIsSentWhenAPlaceMadeBeforeItArrivesAndLoses() = runBlocking {
        val (computer, phone) = bookOnTwoDevices()
        val (on, onBook) = phone
        val (other, otherBook) = computer
        on.opens(onBook, 8)
        on.engine.sync()
        other.engine.sync()
        other.opens(otherBook, 3)
        other.engine.sync()
        // Not synced here yet: 8 is still the account's place to this device.
        on.opens(onBook, 8)
        on.engine.sync()
        other.engine.sync()
        assertEquals(8, accountChapter())
        assertEquals("/c/8", on.continues(onBook))
        assertEquals("/c/8", other.continues(otherBook))
    }

    @Test fun aPlaceMadeAfterAReopeningWinsAsUsual() = runBlocking {
        val (computer, phone) = bookOnTwoDevices()
        val (on, onBook) = phone
        val (other, otherBook) = computer
        on.opens(onBook, 8)
        on.engine.sync()
        other.engine.sync()
        on.opens(onBook, 8)
        other.opens(otherBook, 3)
        other.engine.sync()
        on.engine.sync()
        assertEquals(3, accountChapter())
        assertEquals("/c/3", on.continues(onBook))
    }

    @Test fun aReopeningThatLostStaysDoneThroughRemoveAndSigningInAgain() = runBlocking {
        val (computer, phone) = bookOnTwoDevices()
        val (on, onBook) = computer
        val (off, offBook) = phone
        reopenedBehind(phone, computer)
        assertEquals(10, accountChapter())

        on.exec("UPDATE novels SET favorite = 0 WHERE id = ?", onBook)
        on.store.transaction { }
        on.exec("UPDATE novels SET favorite = 1 WHERE id = ?", onBook)
        on.engine.sync()
        on.engine.sync()
        assertEquals(10, accountChapter())
        assertEquals("/c/10", on.continues(onBook))

        on.signOut()
        on.signIn()
        off.engine.sync()
        assertEquals(10, accountChapter())
        assertEquals("/c/10", on.continues(onBook))
        assertEquals("/c/10", off.continues(offBook))
    }

    @Test fun signingOutAndInSendsOnlyWhatWasOpenedWhileSignedOut() = runBlocking {
        val (computer, phone) = bookOnTwoDevices()
        val (on, onBook) = computer
        val (other, otherBook) = phone
        on.opens(onBook, 3)
        on.engine.sync()
        other.engine.sync()
        other.opens(otherBook, 8)
        other.engine.sync()
        on.engine.sync()
        // History here says 3, the account 8. Nothing is read while signed out.
        on.signOut()
        on.signIn()
        assertEquals(8, accountChapter())

        on.signOut()
        delay(5)
        on.open(onBook, "/c/5", System.currentTimeMillis())
        delay(5)
        on.signIn()
        other.engine.sync()
        assertEquals(5, accountChapter())
        assertEquals("/c/5", on.continues(onBook))
        assertEquals("/c/5", other.continues(otherBook))
    }

    @Test fun anImportedBookOpenedJustBeforeSigningOutHasItsSayAtSignIn() = runBlocking {
        val computer = Device(deviceId = "dev_computer")
        val phone = Device(deviceId = "dev_phone")
        fun url(c: Int) = "${bookUrl("epub", 1)}/$c"
        fun Device.fill(novel: Long) {
            for (c in 1..10) save(ChapterEntity(novelId = novel, url = url(c), name = "Chapter $c", chapterNumber = c.toFloat()))
        }
        val here = computer.save(book("epub", 1))
        computer.fill(here)
        computer.engine.sync()
        phone.engine.sync()
        val there = phone.long("SELECT id FROM novels WHERE url = '${bookUrl("epub", 1)}'")!!
        phone.fill(there)
        phone.engine.sync()
        delay(5)
        computer.open(here, url(3), System.currentTimeMillis())
        computer.engine.sync()
        phone.engine.sync()
        delay(5)
        phone.open(there, url(8), System.currentTimeMillis())
        phone.signOut()
        phone.signIn()
        val sent = (service.getValue(RecordRef(RecordKind.RESUME, bookId("epub", 1))) as SyncRecord.Resume).chapterId
        assertEquals(8, (1..10).first { SyncIds.chapterId(bookId("epub", 1), url(it)) == sent })
    }

    /** The account is on 3, and the phone has the book out of its library. */
    private suspend fun outsideOnThePhone(): Pair<Pair<Device, Long>, Pair<Device, Long>> {
        val (computer, phone) = bookOnTwoDevices()
        computer.first.opens(computer.second, 3)
        computer.first.engine.sync()
        phone.first.engine.sync()
        phone.first.exec("UPDATE novels SET favorite = 0 WHERE id = ?", phone.second)
        phone.first.engine.sync()
        return computer to phone
    }

    private suspend fun Device.comesIn(novel: Long) {
        exec("UPDATE novels SET favorite = 1 WHERE id = ?", novel)
        syncs()
        syncs()
    }

    @Test fun whatWasReadBeforeTheBookCameIntoTheLibraryIsKept() = runBlocking {
        val (computer, phone) = outsideOnThePhone()
        val (off, offBook) = phone
        off.opens(offBook, 8)
        off.engine.sync()
        off.comesIn(offBook)
        computer.first.engine.sync()
        assertEquals(8, accountChapter())
        assertEquals("/c/8", off.continues(offBook))
        assertEquals("/c/8", computer.first.continues(computer.second))
    }

    @Test fun thatIsSoAlsoWhereTheOtherDeviceHadFinishedTheChapter() = runBlocking {
        val (computer, phone) = outsideOnThePhone()
        val (on, onBook) = computer
        val (off, offBook) = phone
        on.finishes(onBook, 1, 2, 3, 4, 5)
        on.engine.sync()
        off.engine.sync()
        off.opens(offBook, 4)
        off.comesIn(offBook)
        on.engine.sync()
        assertEquals(4, accountChapter())
        // The place is sent, and as the chapter is finished both continue after the finished ones.
        assertEquals("/c/6", off.continues(offBook))
        assertEquals("/c/6", on.continues(onBook))
    }

    @Test fun whatWasReadOutsideTheLibraryIsKeptThroughSigningOutAndIn() = runBlocking {
        val (_, phone) = outsideOnThePhone()
        val (off, offBook) = phone
        off.opens(offBook, 8)
        off.signOut()
        off.signIn()
        off.comesIn(offBook)
        assertEquals(8, accountChapter())
        assertEquals("/c/8", off.continues(offBook))
    }

    @Test fun whatWasReadOutsideTheLibraryReplacesAClaimThatStillWaits() = runBlocking {
        val (computer, phone) = bookOnTwoDevices()
        val (off, offBook) = phone
        off.opens(offBook, 3)
        off.exec("UPDATE novels SET favorite = 0 WHERE id = ?", offBook)
        off.store.transaction { }
        delay(5)
        off.open(offBook, "/c/8", System.currentTimeMillis())
        off.comesIn(offBook)
        computer.first.engine.sync()
        assertEquals(8, accountChapter())
        assertEquals("/c/8", off.continues(offBook))
    }

    @Test fun theAccountsOwnChapterReadOutsideTheLibraryBeatsAPlaceMadeBeforeItThatArrivesLater() = runBlocking {
        val (computer, phone) = bookOnTwoDevices()
        val (on, onBook) = computer
        val (off, offBook) = phone
        off.opens(offBook, 6)
        off.engine.sync()
        on.engine.sync()
        // Made before the phone reads 6 again, and not sent yet.
        on.opens(onBook, 7)
        off.exec("UPDATE novels SET favorite = 0 WHERE id = ?", offBook)
        off.store.transaction { }
        delay(5)
        off.open(offBook, "/c/6", System.currentTimeMillis())
        off.comesIn(offBook)
        on.engine.sync()
        off.engine.sync()
        on.engine.sync()
        assertEquals(6, accountChapter())
        assertEquals("/c/6", off.continues(offBook))
        assertEquals("/c/6", on.continues(onBook))
    }

    @Test fun anOlderOpeningOutsideTheLibraryDoesNotReplaceALaterPlace() = runBlocking {
        val (computer, phone) = outsideOnThePhone()
        val (off, offBook) = phone
        off.opens(offBook, 8)
        computer.first.opens(computer.second, 9)
        computer.first.engine.sync()
        off.engine.sync()
        off.comesIn(offBook)
        assertEquals(9, accountChapter())
        assertEquals("/c/9", off.continues(offBook))
    }

    /**
     * The account is on 3. The book leaves the phone's library, by the phone or by the computer, and 8 is read
     * on the phone. Then the computer adds it back.
     */
    private suspend fun cameBack(removedHere: Boolean, later: Int? = null): Pair<Pair<Device, Long>, Pair<Device, Long>> {
        val (computer, phone) = bookOnTwoDevices()
        val (on, onBook) = computer
        val (off, offBook) = phone
        on.opens(onBook, 3)
        on.engine.sync()
        off.engine.sync()
        val (remover, removed) = if (removedHere) off to offBook else on to onBook
        remover.exec("UPDATE novels SET favorite = 0 WHERE id = ?", removed)
        remover.engine.sync()
        on.engine.sync()
        off.engine.sync()
        delay(5)
        off.open(offBook, "/c/8", System.currentTimeMillis())
        on.exec("UPDATE novels SET favorite = 1 WHERE id = ?", onBook)
        if (later != null) on.opens(onBook, later)
        repeat(2) {
            on.engine.sync()
            off.engine.sync()
        }
        return computer to phone
    }

    private suspend fun assertBothOn(c: Int, computer: Pair<Device, Long>, phone: Pair<Device, Long>) {
        assertEquals(c, accountChapter())
        assertEquals("/c/$c", computer.first.continues(computer.second))
        assertEquals("/c/$c", phone.first.continues(phone.second))
    }

    @Test fun whatWasReadHereIsKeptWhenTheOtherDeviceBringsTheBookBack() = runBlocking {
        for (removedHere in listOf(true, false)) {
            service.clear()
            val (computer, phone) = cameBack(removedHere)
            assertBothOn(8, computer, phone)
        }
    }

    @Test fun aLaterPlaceOfTheDeviceThatBringsTheBookBackWins() = runBlocking {
        val (computer, phone) = cameBack(removedHere = false, later = 5)
        assertBothOn(5, computer, phone)
    }

    /** 3, the account's, was opened again with the book outside the library, while an older opening of 8 still waits. */
    @Test fun theAccountsChapterOpenedWhileOutsideWinsOverAnOlderOpeningThatWaits() = runBlocking {
        val (computer, phone) = bookOnTwoDevices()
        val (on, onBook) = computer
        val (off, offBook) = phone
        on.opens(onBook, 3)
        on.engine.sync()
        off.engine.sync()
        delay(5)
        off.opens(offBook, 8)
        off.exec("UPDATE novels SET favorite = 0 WHERE id = ?", offBook)
        off.store.transaction { }
        delay(5)
        off.open(offBook, "/c/3", System.currentTimeMillis())
        off.comesIn(offBook)
        on.engine.sync()
        assertBothOn(3, computer, phone)
    }

    /** The computer is at 6 with 1 to 5 finished, the phone has heard so, and the book is outside the library on the phone. */
    private suspend fun finishedAndOutside(signedOutBefore: Boolean = false): Pair<Pair<Device, Long>, Pair<Device, Long>> {
        val (computer, phone) = bookOnTwoDevices()
        val (on, onBook) = computer
        val (off, offBook) = phone
        on.finishes(onBook, 1, 2, 3, 4, 5)
        on.opens(onBook, 6)
        on.engine.sync()
        off.syncs()
        if (signedOutBefore) {
            off.signOut()
            off.signIn()
        }
        off.exec("UPDATE novels SET favorite = 0 WHERE id = ?", offBook)
        off.syncs()
        // The time of a finish is cut to whole seconds.
        delay(1_100)
        return computer to phone
    }

    private suspend fun Device.readsAgain(novel: Long, c: Int, place: Double = 0.4) {
        opens(novel, c)
        exec("UPDATE chapters SET readProgress = ? WHERE novelId = ? AND url = '/c/$c'", place, novel)
        store.transaction { }
    }

    private fun Device.placeIn(c: Int) = database.sql.query("SELECT readProgress FROM chapters WHERE url = '/c/$c'") { it.double(0)!! }.single()
    private fun accountPlace(c: Int) =
        (service[RecordRef(RecordKind.CHAPTER_STATE, chapterId(1, c))] as SyncRecord.ChapterState).progress!!.fraction

    @Test fun aChapterReadAgainOutsideTheLibraryIsWhereEverybodyContinues() = runBlocking {
        for (signedOutBefore in listOf(false, true)) {
            service.clear()
            val (computer, phone) = finishedAndOutside(signedOutBefore)
            val (off, offBook) = phone
            off.readsAgain(offBook, 3, 0.7)
            off.readsAgain(offBook, 4)
            // Also into a category that is hidden.
            off.exec("INSERT INTO categories (id, name, `order`, isDefault, isHidden) VALUES (77, 'Hidden', 5, 0, 1)")
            off.exec("UPDATE novels SET categoryId = 77 WHERE id = ?", offBook)
            off.comesIn(offBook)
            computer.first.engine.sync()
            off.syncs()
            assertBothOn(4, computer, phone)
            for (device in listOf(computer.first, off)) assertEquals(listOf(0.7, 0.4), listOf(device.placeIn(3), device.placeIn(4)))
            // Nothing is offered or sent another time for it.
            assertNull(off.long("SELECT 1 FROM kept_places"))
            assertNull(off.long("SELECT 1 FROM sync_places_outside"))
            assertEquals(0, off.queue().size)
        }
    }

    /** Chapter 3 stands at 0.35 in the account, and the book has left the library of the phone. */
    private suspend fun partlyReadAndOutside(): Pair<Pair<Device, Long>, Pair<Device, Long>> {
        val (computer, phone) = bookOnTwoDevices()
        computer.first.readsAgain(computer.second, 3, 0.35)
        computer.first.engine.sync()
        phone.first.engine.sync()
        phone.first.exec("UPDATE novels SET favorite = 0 WHERE id = ?", phone.second)
        phone.first.engine.sync()
        // The time of a finish is cut to whole seconds.
        delay(1_100)
        return computer to phone
    }

    @Test fun whatWasReadOnOutsideTheLibraryIsSentOnceAndNothingIsOfferedForIt() = runBlocking {
        val (computer, phone) = partlyReadAndOutside()
        val (off, offBook) = phone
        off.readsAgain(offBook, 3, 0.7)
        off.engine.sync()
        assertEquals("not before the book is back", 0.35, accountPlace(3), 0.0)
        off.comesIn(offBook)
        computer.first.engine.sync()
        assertEquals(0.7, accountPlace(3), 0.0)
        for (device in listOf(computer.first, off)) assertEquals(0.7, device.placeIn(3), 1e-6)
        assertNull(off.long("SELECT 1 FROM kept_places"))
        assertNull(off.long("SELECT 1 FROM sync_places_outside"))
        assertEquals(0, off.queue().size)
    }

    @Test fun aChapterFinishedOutsideTheLibraryIsFinishedEverywhereAtItsPlace() = runBlocking {
        for (byHand in listOf(false, true)) {
            service.clear()
            val (computer, phone) = partlyReadAndOutside()
            val (off, offBook) = phone
            off.readsAgain(offBook, 3, 0.9)
            val at = System.currentTimeMillis()
            if (byHand) {
                off.exec("UPDATE chapters SET read = 1, firstReadAt = ? WHERE novelId = ? AND url = '/c/3'", at, offBook)
                off.exec("INSERT INTO read_requests (chapterId, read, at) SELECT id, 1, ? FROM chapters WHERE novelId = ? AND url = '/c/3'", at, offBook)
            } else {
                off.exec("UPDATE chapters SET read = 1, readProgress = 1, firstReadAt = ? WHERE novelId = ? AND url = '/c/3'", at / 1000 * 1000, offBook)
            }
            off.comesIn(offBook)
            computer.first.engine.sync()
            val account = service[RecordRef(RecordKind.CHAPTER_STATE, chapterId(1, 3))] as SyncRecord.ChapterState
            assertEquals("by hand $byHand", true, account.read)
            assertEquals("by hand $byHand", if (byHand) 0.9 else 1.0, account.progress!!.fraction, 0.0)
            for (device in listOf(computer.first, off)) {
                assertEquals("by hand $byHand", 1L, device.long("SELECT read FROM chapters WHERE url = '/c/3'"))
                assertEquals("by hand $byHand", if (byHand) 0.9 else 1.0, device.placeIn(3), 1e-6)
            }
        }
    }

    /** The sync that takes the removal finds the note of the place too, and the book is not in the library any more. */
    @Test fun aPlaceThatWasNotCollectedBeforeTheRemovalIsKeptForTheReturn() = runBlocking {
        for (privately in listOf(false, true)) {
            service.clear()
            val (computer, phone) = bookOnTwoDevices()
            val (off, offBook) = phone
            off.readsAgain(offBook, 3, 0.35)
            off.engine.sync()
            computer.first.engine.sync()
            delay(5)
            off.exec("UPDATE chapters SET readProgress = 0.7 WHERE novelId = ? AND url = '/c/3'", offBook)
            if (privately) {
                off.exec("INSERT INTO sync_incognito (id) VALUES (1)")
                off.exec("UPDATE chapters SET readProgress = 0.8 WHERE novelId = ? AND url = '/c/3'", offBook)
                off.exec("DELETE FROM sync_incognito")
            }
            off.exec("UPDATE novels SET favorite = 0 WHERE id = ?", offBook)
            off.engine.sync()
            assertEquals(0.35, accountPlace(3), 0.0)
            off.comesIn(offBook)
            computer.first.engine.sync()
            assertEquals("in Incognito $privately", if (privately) 0.35 else 0.7, accountPlace(3), 0.0)
            assertEquals("in Incognito $privately", if (privately) 0.35 else 0.7, computer.first.placeIn(3), 1e-6)
            assertEquals("in Incognito $privately", if (privately) 0.8 else 0.7, off.placeIn(3), 1e-6)
        }
    }

    @Test fun whatIsReadInAPrivateBookOutsideTheLibraryIsNotSaid() = runBlocking {
        val (_, phone) = bookOnTwoDevices()
        val (off, _) = phone
        off.exec("INSERT INTO categories (id, name, `order`, isDefault, isHidden) VALUES (77, 'Hidden', 5, 0, 1)")
        off.engine.sync()
        val secret = off.save(novel(9, favorite = false).copy(categoryId = 77))
        off.save(chapter(secret, 1))
        off.open(secret, "/c/1", System.currentTimeMillis())
        off.exec("UPDATE chapters SET readProgress = 0.5 WHERE novelId = ?", secret)
        off.engine.sync()
        assertEquals(0, off.queue().size)
        assertTrue(service.values.none { it is SyncRecord.Novel && it.novelId == novelId(9) || it is SyncRecord.ChapterState && it.novelId == novelId(9) })
    }

    /** The computer marks chapter 4 unread, and the phone hears of it while the book is out of both libraries: it shows it as finished still. */
    @Test fun readingAgainOutsideTheLibraryDoesNotBringBackAFinishTakenBackSince() = runBlocking {
        val (computer, phone) = finishedAndOutside()
        val (on, onBook) = computer
        val (off, offBook) = phone
        suspend fun favorite(yes: Boolean) { on.exec("UPDATE novels SET favorite = ? WHERE id = ?", if (yes) 1L else 0L, onBook); on.store.transaction { }; on.engine.sync() }
        on.engine.sync()
        favorite(true)
        on.exec("UPDATE chapters SET read = 0, readProgress = 0 WHERE novelId = ? AND url = '/c/4'", onBook)
        on.store.transaction { }
        on.engine.sync()
        favorite(false)
        off.syncs()
        delay(5)
        off.readsAgain(offBook, 4)
        off.comesIn(offBook)
        on.engine.sync()
        off.syncs()
        val account = service[RecordRef(RecordKind.CHAPTER_STATE, chapterId(1, 4))] as SyncRecord.ChapterState
        assertEquals("the place is sent", 0.4, account.progress!!.fraction, 0.0)
        for (device in listOf(on, off)) assertEquals("/c/4", device.continues(if (device === on) onBook else offBook))
        assertEquals("the unread is later than the finish", false, account.read)
        for (device in listOf(on, off)) assertEquals(0L, device.long("SELECT read FROM chapters WHERE url = '/c/4'"))
    }

    @Test fun aPlaceFromBeforeTheRemovalIsNotSentForAnOpeningAlone() = runBlocking {
        val (computer, phone) = bookOnTwoDevices()
        val (on, onBook) = computer
        val (off, offBook) = phone
        on.finishes(onBook, 1, 2, 3, 4, 5)
        on.engine.sync()
        off.engine.sync()
        off.readsAgain(offBook, 4)
        off.engine.sync()
        on.engine.sync()
        off.exec("UPDATE novels SET favorite = 0 WHERE id = ?", offBook)
        off.store.transaction { }
        delay(5)
        on.finishes(onBook, 4)
        on.engine.sync()
        off.engine.sync()
        off.opens(offBook, 4)
        assertEquals("As it was left", 0.4, off.placeIn(4), 0.0)
        off.comesIn(offBook)
        assertEquals(1.0, accountPlace(4), 0.0)
        assertEquals(1.0, off.placeIn(4), 0.0)
    }

    /** The place stays where it was read: nothing says when that was, or somebody asked that nobody hears of it. */
    @Test fun whatIsReadAgainInIncognitoOutsideTheLibraryIsNotSent() = runBlocking {
        val (computer, phone) = finishedAndOutside()
        val (off, offBook) = phone
        off.readsAgain(offBook, 4)
        off.exec("INSERT INTO sync_incognito (id) VALUES (1)")
        off.exec("UPDATE chapters SET readProgress = 0.6 WHERE url = '/c/4'")
        off.exec("DELETE FROM sync_incognito")
        off.comesIn(offBook)
        computer.first.engine.sync()
        assertEquals(1.0, accountPlace(4), 0.0)
        assertEquals("/c/6", computer.first.continues(computer.second))
    }

    @Test fun anOpeningOutsideTheLibraryBeforeTheFinishWasHeardOfIsNoReread() = runBlocking {
        val (computer, phone) = bookOnTwoDevices()
        val (on, onBook) = computer
        val (off, offBook) = phone
        off.exec("UPDATE novels SET favorite = 0 WHERE id = ?", offBook)
        off.engine.sync()
        on.finishes(onBook, 1, 2, 3, 4, 5)
        on.opens(onBook, 6)
        on.engine.sync()
        off.opens(offBook, 4)
        off.engine.sync()
        off.comesIn(offBook)
        on.engine.sync()
        off.engine.sync()
        assertEquals(6, accountChapter())
        assertEquals("/c/6", off.continues(offBook))
    }

    /** 8 was opened on the phone while its clock ran a day ahead; the computer has read 9 since. */
    private suspend fun openedAhead(): Pair<Pair<Device, Long>, Pair<Device, Long>> {
        val (computer, phone) = bookOnTwoDevices()
        val (on, onBook) = computer
        val (off, offBook) = phone
        off.open(offBook, "/c/8", System.currentTimeMillis() + 86_400_000L)
        off.engine.sync()
        on.engine.sync()
        on.opens(onBook, 9)
        on.engine.sync()
        off.engine.sync()
        return computer to phone
    }

    @Test fun anOpeningDatedAheadDoesNotPullAnyoneBackAtUndo() = runBlocking {
        val (computer, phone) = openedAhead()
        val (off, offBook) = phone
        off.exec("UPDATE novels SET favorite = 0 WHERE id = ?", offBook)
        off.store.transaction { }
        off.comesIn(offBook)
        computer.first.engine.sync()
        assertBothOn(9, computer, phone)
    }

    @Test fun anOpeningDatedAheadDoesNotPullAnyoneBackAtSignIn() = runBlocking {
        val (computer, phone) = openedAhead()
        phone.first.signOut()
        phone.first.signIn()
        computer.first.engine.sync()
        assertEquals(9, accountChapter())
        assertEquals("/c/9", computer.first.continues(computer.second))
        assertEquals("/c/9", phone.first.continues(phone.second))
    }

    @Test fun theAccountsPlaceDoesNotStandOverWhatItCannotAnswer() = runBlocking {
        val (computer, phone) = bookOnTwoDevices()
        val (on, onBook) = computer
        phone.first.opens(phone.second, 10)
        phone.first.engine.sync()
        on.engine.sync()
        // Opened here later, as an earlier version did, with no note for sync.
        delay(5)
        on.open(onBook, "/c/8", System.currentTimeMillis())
        on.exec("DELETE FROM sync_changes")
        assertEquals("/c/10", on.continues(onBook))

        on.exec("UPDATE sync_state SET fullResync = 1")
        assertEquals("before a full pull has ended", "/c/8", on.continues(onBook))
        on.exec("UPDATE sync_state SET fullResync = 0")

        for ((kind, field) in listOf("resume" to "backfill", "novel" to "membership", "novel" to "entered")) {
            on.exec("INSERT INTO sync_changes (kind, localId, field, at) VALUES ('$kind', ?, '$field', 0)", onBook)
            assertEquals("while $kind $field waits", "/c/8", on.continues(onBook))
            on.exec("DELETE FROM sync_changes")
        }

        on.exec("UPDATE novels SET favorite = 0 WHERE id = ?", onBook)
        assertEquals("outside the library", "/c/8", on.continues(onBook))
        on.exec("UPDATE novels SET favorite = 1 WHERE id = ?", onBook)
        on.exec("DELETE FROM sync_changes")

        assertEquals("/c/10", on.continues(onBook))
        on.save(chapter(onBook, 8).copy(name = "Another", chapterNumber = 8f))
        assertEquals("over a shared link", "/c/8", on.continues(onBook))
    }

    private suspend fun Device.signOut() {
        val scope = CoroutineScope(Job())
        SyncRunner(database, scope, SyncDevice(SyncDevice.Platform.ANDROID, "1.0"), { remote }).leave()
        scope.cancel()
    }

    /** As the app does: a new engine for the new session. */
    private suspend fun Device.signIn(deviceId: String = "dev_again${++seed}") {
        install()
        store.transaction { saveState(SyncState("owner", deviceId)) }
        sessions.remove(this)
        val session = SyncEngine(
            "owner", SyncDevice(SyncDevice.Platform.ANDROID, "1.0"), store, remote, time, Random(++seed),
            sourceFileConsent = { edits -> SourceFileConsent(edits.mapTo(HashSet()) { it.novelId }) },
        )
        sessions[this] = session
        session.sync()
        session.sync()
    }

    private val sessions = java.util.IdentityHashMap<Device, SyncEngine>()

    private suspend fun Device.syncs() = (sessions[this] ?: engine).sync()

    @Test fun anOpeningNotSentBeforeSigningOutIsStillSentAfterwards() = runBlocking {
        val (computer, phone) = bookOnTwoDevices()
        val (on, onBook) = computer
        val (off, offBook) = phone
        on.opens(onBook, 3)
        on.engine.sync()
        off.engine.sync()
        off.opens(offBook, 8)

        off.signOut()
        off.signIn()
        on.engine.sync()

        assertEquals(8, accountChapter())
        assertEquals("/c/8", off.continues(offBook))
        assertEquals("/c/8", on.continues(onBook))
    }

    @Test fun aWaitingReopeningOutlivesRemoveWithUndoAndSigningInAgain() = runBlocking {
        for (signsOut in listOf(false, true)) {
            service.clear()
            val (computer, phone) = bookOnTwoDevices()
            val (on, onBook) = computer
            val (off, offBook) = phone
            off.opens(offBook, 8)
            off.engine.sync()
            on.engine.sync()
            on.opens(onBook, 3)
            on.engine.sync()
            off.opens(offBook, 8)

            if (signsOut) {
                off.signOut()
                off.signIn()
            } else {
                off.exec("UPDATE novels SET favorite = 0 WHERE id = ?", offBook)
                off.store.transaction { }
                off.exec("UPDATE novels SET favorite = 1 WHERE id = ?", offBook)
                off.store.transaction { }
            }
            off.syncs()
            off.syncs()
            on.engine.sync()

            assertEquals("signs out: $signsOut", 8, accountChapter())
            assertEquals("signs out: $signsOut", "/c/8", on.continues(onBook))
        }
    }

    @Test fun whatWasOpenedWhileSignedOutDoesNotUndoAFinishElsewhereItHadNotHeardOf() = runBlocking {
        for (heard in listOf(false, true)) {
            service.clear()
            val (computer, phone) = bookOnTwoDevices()
            val (on, onBook) = computer
            val (off, offBook) = phone
            off.opens(offBook, 3)
            off.engine.sync()
            on.engine.sync()
            suspend fun computerReadsOn() {
                on.finishes(onBook, 1, 2, 3)
                on.opens(onBook, 10)
                on.engine.sync()
            }
            if (heard) {
                computerReadsOn()
                off.engine.sync()
                off.signOut()
            } else {
                off.signOut()
                computerReadsOn()
            }
            delay(5)
            off.open(offBook, "/c/3", System.currentTimeMillis())
            delay(5)

            off.signIn("dev_phone")
            on.engine.sync()

            // Heard of before: a reread. Otherwise it was simply behind.
            assertEquals("heard: $heard", if (heard) 3 else 10, accountChapter())
        }
    }

    @Test fun theLaterOpeningWinsWhenTheAccountHadNoPlaceWhicheverSignsInFirst() = runBlocking {
        val (computer, phone) = bookOnTwoDevices()
        val (on, onBook) = computer
        val (off, offBook) = phone
        on.signOut()
        off.signOut()
        delay(5)
        on.open(onBook, "/c/2", System.currentTimeMillis())
        delay(5)
        off.open(offBook, "/c/4", System.currentTimeMillis())
        delay(20)

        on.signIn()
        off.signIn()
        on.syncs()

        assertEquals(4, accountChapter())
        assertEquals("/c/4", on.continues(onBook))
    }

    @Test fun reopeningAChapterThatStillWaitsToBeSentCountsFromTheReopening() = runBlocking {
        val (computer, phone) = bookOnTwoDevices()
        val (on, onBook) = computer
        val (off, offBook) = phone
        off.opens(offBook, 8)
        on.opens(onBook, 10)
        off.opens(offBook, 8)
        on.engine.sync()
        off.engine.sync()
        on.engine.sync()
        assertEquals("/c/8", off.continues(offBook))
        assertEquals("/c/8", on.continues(onBook))
    }

    @Test fun anotherChapterOpenedBeforeGoingBackToTheAccountsPlaceMakesItANewPlace() = runBlocking {
        val (computer, phone) = bookOnTwoDevices()
        val (on, onBook) = computer
        val (off, offBook) = phone
        on.opens(onBook, 8)
        on.engine.sync()
        off.engine.sync()
        off.opens(offBook, 10)
        delay(5)
        on.open(onBook, "/c/9", System.currentTimeMillis())
        delay(5)
        on.open(onBook, "/c/8", System.currentTimeMillis())
        on.engine.sync()
        off.engine.sync()
        on.engine.sync()
        assertEquals("/c/8", on.continues(onBook))
        assertEquals("/c/8", off.continues(offBook))
    }

    private fun accountResume() = service.getValue(RecordRef(RecordKind.RESUME, novelId(1))) as SyncRecord.Resume

    @Test fun readingWhileSignedOutGoesToTheAccountOnlyWhenItIsNewer() = runBlocking {
        for (signedOutIsNewer in listOf(true, false)) {
            service.clear()
            val computer = Device(deviceId = "dev_computer")
            val here = computer.save(novel(1))
            for (c in 1..10) computer.save(chapter(here, c).copy(chapterNumber = c.toFloat()))
            computer.engine.sync()
            val phone = Device(install = false, state = false)
            val there = phone.save(novel(1))
            for (c in 1..10) phone.save(chapter(there, c).copy(chapterNumber = c.toFloat()))

            if (!signedOutIsNewer) phone.open(there, "/c/3", System.currentTimeMillis())
            delay(5)
            computer.opens(here, 8)
            computer.engine.sync()
            delay(5)
            if (signedOutIsNewer) phone.open(there, "/c/3", System.currentTimeMillis())

            phone.install()
            phone.store.transaction { saveState(SyncState("owner", "dev_phone")) }
            phone.engine.sync()
            phone.engine.sync()
            computer.engine.sync()

            val expected = if (signedOutIsNewer) 3 else 8
            assertEquals(chapterId(1, expected), accountResume().chapterId)
            assertEquals("/c/$expected", phone.continues(there))
            assertEquals("/c/$expected", computer.continues(here))
        }
    }

    @Test fun openingTheAccountsFinishedChapterIsSentAsAReread() = runBlocking {
        val (computer, phone) = bookOnTwoDevices()
        val (on, onBook) = computer
        val (off, offBook) = phone
        on.opens(onBook, 8)
        on.engine.sync()
        off.engine.sync()
        val first = accountResume().hlc

        // Not finished: the account's own chapter is no news.
        off.opens(offBook, 8)
        off.engine.sync()
        assertEquals(first, accountResume().hlc)

        delay(1_600)
        off.exec(
            "UPDATE chapters SET read = 1, readProgress = 0.5, firstReadAt = ? WHERE novelId = ? AND url = '/c/8'",
            System.currentTimeMillis() - 1_500, offBook,
        )
        off.engine.sync()
        off.opens(offBook, 8)
        off.engine.sync()
        assertTrue(accountResume().hlc > first)
        assertEquals("/c/8", off.continues(offBook))
    }

    @Test fun deferredProgressAppliesWhenActiveReaderClosesWithoutLocalWriteAndRespectsLocalWrite() = runBlocking {
        var activeId: Long? = null
        val deferred = ArrayList<Pair<Long, Boolean>>()
        val a = Device(deferIfChapterActive = { id, reset ->
            if (id == activeId) {
                deferred += id to reset
                true
            } else false
        })
        a.pulledAll()
        val novel = a.save(novel(1))
        a.save(chapter(novel, 1).copy(readProgress = 0.2f, readAnchorItemIndex = 3, readAnchorItemOffset = 7))
        a.save(chapter(novel, 2).copy(readProgress = 0.2f, readAnchorItemIndex = 4, readAnchorItemOffset = 8))
        a.exec("INSERT INTO reading_checkpoints (chapterId, state) VALUES (1, 'cp1'), (2, 'cp2')")
        a.sent()

        // Pull 0.85 while chapter 1 is active -> deferred, local row untouched.
        activeId = 1L
        a.pull(chapterRecord(1, 1, read = false).copy(progress = ChapterProgress(0.85)))
        assertEquals(listOf(1L to false), deferred)
        assertEquals(0.2, a.database.sql.query("SELECT readProgress FROM chapters WHERE id = 1") { it.double(0)!! }.single(), 1e-6)
        assertEquals(1L, a.long("SELECT COUNT(*) FROM reading_checkpoints WHERE chapterId = 1"))

        // Reader closes chapter 1 without local writes -> reconcile applies 0.85 without queueing an echo.
        activeId = null
        a.mirror.reconcileDeferredChapter(a.store, 1L)
        assertEquals(0.85, a.database.sql.query("SELECT readProgress FROM chapters WHERE id = 1") { it.double(0)!! }.single(), 1e-6)
        assertEquals(0L, a.long("SELECT COUNT(*) FROM reading_checkpoints WHERE chapterId = 1"))
        a.assertQuiet()

        // Pull 0.85 while chapter 2 is active, then user writes local 0.50 -> reconcile must NOT overwrite 0.50.
        activeId = 2L
        a.pull(chapterRecord(1, 2, read = false).copy(progress = ChapterProgress(0.85)))
        a.exec("UPDATE chapters SET readProgress = 0.5 WHERE id = 2")
        activeId = null
        a.mirror.reconcileDeferredChapter(a.store, 2L)
        assertEquals(0.5, a.database.sql.query("SELECT readProgress FROM chapters WHERE id = 2") { it.double(0)!! }.single(), 1e-6)
        assertEquals(listOf(state(1, 2).copy(progress = ChapterProgress(0.5))), a.edits())
    }

    @Test fun restoringAMarkWithoutProgressResetsOnlySyncedPlaces() = runBlocking {
        var active = false
        var deferredReset = false
        val a = Device(deferIfChapterActive = { id, reset ->
            (active && id == 2L).also { if (it) deferredReset = reset }
        })
        a.pulledAll()
        val novel = a.save(novel(1))
        for (n in 1..5) a.save(chapter(novel, n))
        a.sent()
        for (n in 1..4) a.pull(chapterRecord(1, n).copy(progress = ChapterProgress(0.65)))
        a.exec("UPDATE chapters SET readProgress = 0.65, readAnchorItemIndex = 3")
        a.exec("UPDATE chapters SET readProgress = 0.6500001 WHERE id = 1")
        a.exec("DELETE FROM sync_changes")
        a.exec("INSERT INTO reading_checkpoints (chapterId, state) SELECT id, 'cp' FROM chapters")
        a.exec("UPDATE chapters SET readProgress = 0.45 WHERE id = 3")
        a.exec("INSERT INTO sync_incognito_progress (chapterId) VALUES (4)")
        active = true
        for (n in 1..5) a.pull(chapterRecord(1, n))
        assertTrue(deferredReset)
        fun places() = a.database.sql.query("SELECT readProgress FROM chapters ORDER BY id") { it.double(0)!! }
        assertEquals(listOf(0.0, 0.65, 0.45, 0.65, 0.65), places())
        assertEquals(0L, a.long("SELECT readAnchorItemIndex FROM chapters WHERE id = 1"))
        assertEquals(4L, a.long("SELECT count(*) FROM reading_checkpoints"))
        active = false
        a.mirror.reconcileDeferredChapter(a.store, 2, reset = deferredReset)
        assertEquals(listOf(0.0, 0.0, 0.45, 0.65, 0.65), places())
        assertEquals(3L, a.long("SELECT count(*) FROM reading_checkpoints"))
    }

    @Test fun deferredTombstoneRemovalClearsActiveChapterOnCloseAndIsSupersededByNewerState() = runBlocking {
        val tracker = ActiveReaderTracker()
        val a = Device(deferIfChapterActive = tracker::deferIfActive)
        a.pulledAll()
        val novel = a.save(novel(1))
        a.save(chapter(novel, 1).copy(readProgress = 0.65f, readAnchorItemIndex = 4, readAnchorItemOffset = 18))
        a.save(chapter(novel, 2).copy(readProgress = 0.65f, readAnchorItemIndex = 5, readAnchorItemOffset = 22))
        a.exec("INSERT INTO reading_checkpoints (chapterId, state) VALUES (1, 'cp1'), (2, 'cp2')")
        a.sent()

        // Chapter 1: active at 0.65 with offsets and checkpoint; removing stored ChapterState defers reset.
        tracker.enter(1L)
        a.sync { remove(RecordRef(RecordKind.CHAPTER_STATE, chapterId(1, 1))) }
        assertEquals(
            "0.65|4|18",
            a.database.sql.query("SELECT readProgress, readAnchorItemIndex, readAnchorItemOffset FROM chapters WHERE id = 1") {
                "${it.double(0)!!.toFloat()}|${it.long(1)}|${it.long(2)}"
            }.single(),
        )
        assertEquals(1L, a.long("SELECT COUNT(*) FROM reading_checkpoints WHERE chapterId = 1"))

        // Close chapter 1 without a local write -> deferred reset clears progress, offsets, and checkpoint without echo.
        var release1: DeferredChapterRelease? = null
        val wait1 = launch(start = CoroutineStart.UNDISPATCHED) { release1 = tracker.releasedDeferred.first() }
        tracker.leave(1L)
        wait1.join()
        assertEquals(DeferredChapterRelease(1L, reset = true), release1)
        a.mirror.reconcileDeferredChapter(a.store, release1!!.chapterId, release1!!.reset)
        assertEquals(
            "0.0|0|0",
            a.database.sql.query("SELECT readProgress, readAnchorItemIndex, readAnchorItemOffset FROM chapters WHERE id = 1") {
                "${it.double(0)}|${it.long(1)}|${it.long(2)}"
            }.single(),
        )
        assertEquals(0L, a.long("SELECT COUNT(*) FROM reading_checkpoints WHERE chapterId = 1"))
        a.assertQuiet()

        // Chapter 2: tombstone removal followed by a newer remote state while still active supersedes the reset.
        tracker.enter(2L)
        a.sync { remove(RecordRef(RecordKind.CHAPTER_STATE, chapterId(1, 2))) }
        a.pull(chapterRecord(1, 2, read = false).copy(progress = ChapterProgress(0.4)))
        var release2: DeferredChapterRelease? = null
        val wait2 = launch(start = CoroutineStart.UNDISPATCHED) { release2 = tracker.releasedDeferred.first() }
        tracker.leave(2L)
        wait2.join()
        assertEquals(DeferredChapterRelease(2L, reset = false), release2)
        a.mirror.reconcileDeferredChapter(a.store, release2!!.chapterId, release2!!.reset)
        assertEquals(0.4, a.database.sql.query("SELECT readProgress FROM chapters WHERE id = 2") { it.double(0)!! }.single(), 1e-6)
        assertEquals(0L, a.long("SELECT COUNT(*) FROM reading_checkpoints WHERE chapterId = 2"))
        a.assertQuiet()
    }

    @Test fun lateFetchedChapterActiveBeforeCollectDefersProgressAndReconcilesOnClose() = runBlocking {
        val tracker = ActiveReaderTracker()
        val a = Device(deferIfChapterActive = tracker::deferIfActive)
        a.pull(
            novelRecord(1),
            chapterRecord(1, 1, read = false).copy(progress = ChapterProgress(0.65)),
        )
        // Chapter is inserted and opened before sync consumes its chapter_added note.
        val chId = a.save(chapter(1, 1))
        tracker.enter(chId)
        assertEquals(emptyList<SyncEdit>(), a.edits())
        assertEquals(0.0, a.database.sql.query("SELECT readProgress FROM chapters WHERE id = ?", listOf(chId)) { it.double(0)!! }.single(), 1e-6)

        var release: DeferredChapterRelease? = null
        val wait = launch(start = CoroutineStart.UNDISPATCHED) { release = tracker.releasedDeferred.first() }
        tracker.leave(chId)
        wait.join()
        assertEquals(DeferredChapterRelease(chId, reset = false), release)
        a.mirror.reconcileDeferredChapter(a.store, release!!.chapterId, release!!.reset)
        assertEquals(0.65, a.database.sql.query("SELECT readProgress FROM chapters WHERE id = ?", listOf(chId)) { it.double(0)!! }.single(), 1e-6)
        a.assertQuiet()
    }

    @Test fun restoreRemovingBothNovelAndResumeRevertsMirroredHistoryAndLastReadAt() {
        val a = Device()
        val one = a.save(novel(1))
        val two = a.save(novel(2))
        for (c in 1..3) {
            a.save(chapter(one, c).copy(chapterNumber = c.toFloat()))
            a.save(chapter(two, c).copy(chapterNumber = c.toFloat()))
        }
        a.sent()

        // Novel 1: remote-only history. Novel 2: genuine local history (/c/1 at T) + remote resume (/c/3).
        a.open(two, "/c/1", T)
        a.exec("UPDATE novels SET lastReadAt = ? WHERE id = ?", T, two)
        a.sent()
        val base2 = a.long("SELECT openedAt FROM reading_history WHERE novelId = ? ORDER BY openedAt DESC LIMIT 1", two)!!
        a.exec("UPDATE novels SET lastReadAt = ? WHERE id = ?", base2, two)

        val r1 = SyncRecord.Resume(novelId(1), chapterId(1, 2), null, ++seq, Hlc(T + 5_000, 0, "dev_other"))
        val r2 = SyncRecord.Resume(novelId(2), chapterId(2, 3), null, ++seq, Hlc(base2 + 10_000, 0, "dev_other"))
        a.pull(r1, r2)
        assertEquals(1L, a.long("SELECT COUNT(*) FROM reading_history WHERE novelId = ?", one))
        assertEquals(T + 5_000, a.long("SELECT lastReadAt FROM novels WHERE id = ?", one))
        assertEquals("/c/3", a.text("SELECT chapterUrl FROM reading_history WHERE novelId = ? ORDER BY openedAt DESC, id DESC LIMIT 1", two))

        // Full-pull restore removes both novels (clearing favorite = 0 first) and their resumes.
        a.sync { removeOlderThan(2) }
        assertEquals(0L, a.long("SELECT favorite FROM novels WHERE id = ?", one))
        assertEquals(0L, a.long("SELECT COUNT(*) FROM reading_history WHERE novelId = ?", one))
        assertEquals(0L, a.long("SELECT lastReadAt FROM novels WHERE id = ?", one))
        assertEquals(0L, a.long("SELECT favorite FROM novels WHERE id = ?", two))
        assertEquals(listOf("/c/1"), a.database.sql.query("SELECT chapterUrl FROM reading_history WHERE novelId = ?", listOf(two)) { it.text(0)!! })
        assertEquals(T, a.long("SELECT openedAt FROM reading_history WHERE novelId = ?", two))
        assertEquals(T, a.long("SELECT lastReadAt FROM novels WHERE id = ?", two))
        assertEquals(0L, a.long("SELECT COUNT(*) FROM ${LibraryMirror.MIRRORED_RESUMES}"))
        a.assertQuiet()
    }

    @Test fun removingResumeAfterLocalOpenAndTwoNewerRemoteResumesRestoresOriginalOpenedAt() {
        val a = Device()
        val novel = a.save(novel(1))
        a.save(chapter(novel, 1).copy(chapterNumber = 1f))
        a.sent()

        // Local open of /c/1 at T, synced, then overwritten twice by newer remote resumes for /c/1.
        a.open(novel, "/c/1", T)
        a.exec("UPDATE novels SET lastReadAt = ? WHERE id = ?", T, novel)
        a.sent()
        val base = maxOf(T, a.long("SELECT openedAt FROM reading_history WHERE novelId = ? ORDER BY openedAt DESC LIMIT 1", novel)!!)

        val r1 = SyncRecord.Resume(novelId(1), chapterId(1, 1), null, ++seq, Hlc(base + 5_000, 0, "dev_other"))
        val r2 = SyncRecord.Resume(novelId(1), chapterId(1, 1), null, ++seq, Hlc(base + 10_000, 0, "dev_other"))
        a.pull(r1)
        assertEquals(base + 5_000, a.long("SELECT openedAt FROM reading_history WHERE novelId = ?", novel))
        a.pull(r2)
        assertEquals(base + 10_000, a.long("SELECT openedAt FROM reading_history WHERE novelId = ?", novel))
        assertEquals(base + 10_000, a.long("SELECT lastReadAt FROM novels WHERE id = ?", novel))

        // Removing the synced resume must restore the original local openedAt == T and novels.lastReadAt == T.
        a.sync { remove(r2.ref) }
        assertEquals(1L, a.long("SELECT COUNT(*) FROM reading_history WHERE novelId = ?", novel))
        assertEquals("/c/1", a.text("SELECT chapterUrl FROM reading_history WHERE novelId = ?", novel))
        assertEquals(T, a.long("SELECT openedAt FROM reading_history WHERE novelId = ?", novel))
        assertEquals(T, a.long("SELECT lastReadAt FROM novels WHERE id = ?", novel))
        a.assertQuiet()
    }

    @Test fun upgradedInstallReconcilesStoredProgressAndResumesInBoundedPages() = runBlocking {
        val a = Device()
        a.pulledAll()
        val n1 = a.save(novel(1))
        val n2 = a.save(novel(2))
        val n3 = a.save(novel(3))
        for (c in 1..5) a.save(chapter(n1, c).copy(chapterNumber = c.toFloat()))
        a.save(chapter(n2, 1).copy(chapterNumber = 1f))
        a.save(chapter(n3, 1).copy(chapterNumber = 1f))
        a.sent()

        a.exec("DROP TABLE ${LibraryMirror.MIRRORED_RESUMES}")
        for (c in 1..5) {
            a.exec(
                "INSERT OR REPLACE INTO sync_chapter_states (id, novelId, chapterUrl, read, firstReadAt, progress, anchor, seq, hlc, generation) " +
                    "VALUES (?, ?, ?, 0, NULL, ?, NULL, ?, '$T:0:dev_other', 1)",
                chapterId(1, c), novelId(1), "/c/$c", c * 0.15, 10L + c,
            )
        }
        for ((idx, pair) in listOf(1 to 5, 2 to 1, 3 to 1).withIndex()) {
            val (n, ch) = pair
            a.exec(
                "INSERT OR REPLACE INTO sync_resumes (id, chapterId, anchor, seq, hlc, generation) VALUES (?, ?, NULL, ?, '${T + 5_000 + idx}:0:dev_other', 1)",
                novelId(n), chapterId(n, ch), 20L + idx,
            )
        }

        a.install()
        var transactions = 0
        val countingDb = object : SyncSqlDatabase {
            override suspend fun <T> transaction(block: suspend (SyncSql) -> T): T {
                transactions++
                return a.database.transaction(block)
            }
        }
        val pagedStore = SqlSyncStore(countingDb, a.mirror)
        a.mirror.seed(pagedStore, chunkSize = 2)

        // 5 chapter states + 3 resumes at chunkSize = 2 requires at least 4 bounded transactions.
        assertTrue("Expected bounded multi-transaction paging, got $transactions transactions", transactions >= 4)
        for (c in 1..5) {
            assertEquals(
                c * 0.15,
                a.database.sql.query("SELECT readProgress FROM chapters WHERE novelId = ? AND url = ?", listOf(n1, "/c/$c")) {
                    it.double(0)!!
                }.single(),
                1e-5,
            )
        }
        assertEquals("/c/5", a.text("SELECT chapterUrl FROM reading_history WHERE novelId = ?", n1))
        assertEquals("/c/1", a.text("SELECT chapterUrl FROM reading_history WHERE novelId = ?", n2))
        assertEquals("/c/1", a.text("SELECT chapterUrl FROM reading_history WHERE novelId = ?", n3))
        a.assertQuiet()
    }

    @Test fun incomingResumeUsesBrowsingHistorySourcePackageWhenInstalledSourceIsUnknown() {
        val a = Device(sourcePackageFor = { null })
        val novel = a.save(novel(1))
        a.save(chapter(novel, 1).copy(chapterNumber = 1f))
        a.sent()

        a.exec(
            "INSERT INTO browsing_history (sourcePackage, novelId, novelUrl, novelTitle, openedAt) VALUES (?, ?, ?, ?, ?)",
            "io.grimoire.ext.cached", novel, "/n/1", "Novel 1", T - 1_000,
        )
        val resume = SyncRecord.Resume(novelId(1), chapterId(1, 1), null, ++seq, Hlc(T + 5_000, 0, "dev_other"))
        a.pull(resume)
        assertEquals("io.grimoire.ext.cached", a.text("SELECT sourcePackage FROM reading_history WHERE novelId = ?", novel))
        assertEquals("/c/1", a.text("SELECT chapterUrl FROM reading_history WHERE novelId = ?", novel))
        assertEquals(T + 5_000, a.long("SELECT lastReadAt FROM novels WHERE id = ?", novel))
        a.assertQuiet()
    }

    @Test fun incomingResumeWithBlankChapterNameUsesCleanFallbackInsteadOfRawUrl() {
        val a = Device()
        val novel = a.save(novel(1))
        a.save(chapter(novel, 1).copy(name = "", chapterNumber = 5f))
        a.save(chapter(novel, 2).copy(name = "   ", chapterNumber = -1f))
        a.sent()

        // Blank local name + null remote title with chapterNumber = 5 -> "Chapter 5", never "/c/1".
        a.pull(SyncRecord.Resume(novelId(1), chapterId(1, 1), null, ++seq, Hlc(T + 5_000, 0, "dev_other"), chapterTitle = null))
        assertEquals("Chapter 5", a.text("SELECT chapterName FROM reading_history WHERE novelId = ? AND chapterUrl = '/c/1'", novel))

        // Blank local name + null remote title with no chapter number -> "Untitled chapter", never "/c/2".
        a.pull(SyncRecord.Resume(novelId(1), chapterId(1, 2), null, ++seq, Hlc(T + 10_000, 0, "dev_other"), chapterTitle = null))
        assertEquals("Untitled chapter", a.text("SELECT chapterName FROM reading_history WHERE novelId = ? AND chapterUrl = '/c/2'", novel))
        a.assertQuiet()
    }

    @Test fun removingResumeRevertsMirroredHistoryAndLastReadAtWithoutDeletingLocalHistory() {
        val a = Device()
        val one = a.save(novel(1))
        val two = a.save(novel(2))
        for (c in 1..3) {
            a.save(chapter(one, c).copy(chapterNumber = c.toFloat()))
            a.save(chapter(two, c).copy(chapterNumber = c.toFloat()))
        }
        a.sent()

        // Novel 1 has no local history: pulling a resume projects history and lastReadAt, removing it reverts both.
        val r1 = SyncRecord.Resume(novelId(1), chapterId(1, 2), null, ++seq, Hlc(T + 5_000, 0, "dev_other"))
        a.pull(r1)
        assertEquals(1L, a.long("SELECT COUNT(*) FROM reading_history WHERE novelId = ?", one))
        assertEquals(T + 5_000, a.long("SELECT lastReadAt FROM novels WHERE id = ?", one))
        a.sync { remove(r1.ref) }
        assertEquals(0L, a.long("SELECT COUNT(*) FROM reading_history WHERE novelId = ?", one))
        assertEquals(0L, a.long("SELECT lastReadAt FROM novels WHERE id = ?", one))
        a.assertQuiet()

        // Novel 2 has genuine local history (/c/1 at T): pulling remote /c/3 then removing it reverts /c/3 and restores /c/1.
        a.open(two, "/c/1", T)
        a.exec("UPDATE novels SET lastReadAt = ? WHERE id = ?", T, two)
        a.sent()
        val base2 = a.long("SELECT openedAt FROM reading_history WHERE novelId = ? ORDER BY openedAt DESC LIMIT 1", two)!!
        a.exec("UPDATE novels SET lastReadAt = ? WHERE id = ?", base2, two)
        val r2 = SyncRecord.Resume(novelId(2), chapterId(2, 3), null, ++seq, Hlc(base2 + 10_000, 0, "dev_other"))
        a.pull(r2)
        assertEquals("/c/3", a.text("SELECT chapterUrl FROM reading_history WHERE novelId = ? ORDER BY openedAt DESC, id DESC LIMIT 1", two))
        assertEquals(base2 + 10_000, a.long("SELECT lastReadAt FROM novels WHERE id = ?", two))
        a.sync { remove(r2.ref) }
        assertEquals(listOf("/c/1"), a.database.sql.query("SELECT chapterUrl FROM reading_history WHERE novelId = ?", listOf(two)) { it.text(0)!! })
        assertEquals(T, a.long("SELECT openedAt FROM reading_history WHERE novelId = ?", two))
        assertEquals(T, a.long("SELECT lastReadAt FROM novels WHERE id = ?", two))
        a.assertQuiet()
    }

    @Test fun upgradedInstallReconcilesStoredProgressAndResumesOnceWithoutOverwritingPendingEdits() = runBlocking {
        val a = Device()
        a.pulledAll()
        val novel = a.save(novel(1))
        a.save(chapter(novel, 1).copy(chapterNumber = 1f))
        a.save(chapter(novel, 2).copy(chapterNumber = 2f))
        a.sent()

        // Simulate an already-signed-in pre-two-way install: sync tables already hold progress and resume,
        // local chapters/history have not applied them yet, and sync_mirrored_resumes does not exist.
        a.exec("DROP TABLE ${LibraryMirror.MIRRORED_RESUMES}")
        a.exec(
            "INSERT OR REPLACE INTO sync_chapter_states (id, novelId, chapterUrl, read, firstReadAt, progress, anchor, seq, hlc, generation) " +
                "VALUES (?, ?, '/c/1', 0, NULL, 0.75, NULL, 10, '$T:0:dev_other', 1), " +
                "(?, ?, '/c/2', 0, NULL, 0.90, NULL, 11, '$T:0:dev_other', 1)",
            chapterId(1, 1), novelId(1), chapterId(1, 2), novelId(1),
        )
        a.exec(
            "INSERT OR REPLACE INTO sync_resumes (id, chapterId, anchor, seq, hlc, generation) VALUES (?, ?, NULL, 12, '${T + 5_000}:0:dev_other', 1)",
            novelId(1), chapterId(1, 1),
        )
        // Chapter 2 also has an unsent local progress change made offline before upgrade.
        a.exec("UPDATE chapters SET readProgress = 0.4 WHERE id = 2")

        // Upgrade install notes one-shot reconcile; seeding reconciles ch 1 + resume while preserving ch 2's local 0.4 edit.
        a.install()
        a.mirror.seed(a.store)
        assertEquals(0.75, a.database.sql.query("SELECT readProgress FROM chapters WHERE id = 1") { it.double(0)!! }.single(), 1e-6)
        assertEquals(0.4, a.database.sql.query("SELECT readProgress FROM chapters WHERE id = 2") { it.double(0)!! }.single(), 1e-6)
        assertEquals("/c/1", a.text("SELECT chapterUrl FROM reading_history WHERE novelId = ? ORDER BY openedAt DESC LIMIT 1", novel))
        assertEquals(T + 5_000, a.long("SELECT lastReadAt FROM novels WHERE id = ?", novel))
        assertEquals(listOf(state(1, 2).copy(progress = ChapterProgress(0.4), chapterNumber = 2.0)), a.edits())

        // Installing again does not schedule another upgrade reconcile.
        a.sent()
        a.install()
        a.assertQuiet()
    }

    @Test fun progressOnlyPullPreservesGuardedReadingStateBinding() {
        val a = Device()
        val novel = a.save(novel(1))
        a.save(chapter(novel, 1).copy(readAnchorItemIndex = 2, readAnchorItemOffset = 10))
        a.exec("INSERT INTO reading_checkpoints (chapterId, state) VALUES (1, 'cp')")
        a.exec("INSERT INTO reading_states (chapterId, state) VALUES (1, 'tts-session-binding')")
        a.sent()

        // Progress-only pull (read and firstReadAt unchanged) must NOT fire reading_state_legacy trigger.
        a.pull(chapterRecord(1, 1, read = false, firstReadAt = null).copy(progress = ChapterProgress(0.65)))
        assertEquals(0.65, a.database.sql.query("SELECT readProgress FROM chapters WHERE id = 1") { it.double(0)!! }.single(), 1e-6)
        assertEquals(0L, a.long("SELECT COUNT(*) FROM reading_checkpoints WHERE chapterId = 1"))
        assertEquals("tts-session-binding", a.text("SELECT state FROM reading_states WHERE chapterId = 1"))
        a.assertQuiet()
    }

    @Test fun incomingResumeWithoutKnownSourcePackageAdvancesLastReadAtWithoutInsertingHistory() {
        val a = Device(sourcePackageFor = { null })
        val novel = a.save(novel(1))
        a.save(chapter(novel, 1).copy(chapterNumber = 1f))
        a.sent()

        val resume = SyncRecord.Resume(novelId(1), chapterId(1, 1), null, ++seq, Hlc(T + 5_000, 0, "dev_other"))
        a.pull(resume)
        assertEquals(T + 5_000, a.long("SELECT lastReadAt FROM novels WHERE id = ?", novel))
        assertEquals(0L, a.long("SELECT COUNT(*) FROM reading_history"))
        a.assertQuiet()

        // Removing the resume reverts the mirrored lastReadAt as well.
        a.sync { remove(resume.ref) }
        assertEquals(0L, a.long("SELECT lastReadAt FROM novels WHERE id = ?", novel))
        a.assertQuiet()
    }

    @Test fun removingStoredChapterStateClearsProgressOffsetsAndCheckpointWithoutEcho() {
        val a = Device()
        a.pulledAll()
        val novel = a.save(novel(1))
        a.save(chapter(novel, 1).copy(readProgress = 0.65f, readAnchorItemIndex = 4, readAnchorItemOffset = 18))
        a.exec("INSERT INTO reading_checkpoints (chapterId, state) VALUES (1, 'cp')")
        a.sent()

        a.sync { remove(RecordRef(RecordKind.CHAPTER_STATE, chapterId(1, 1))) }
        assertEquals("0.0|0|0", a.database.sql.query(
            "SELECT readProgress, readAnchorItemIndex, readAnchorItemOffset FROM chapters WHERE id = 1",
        ) { "${it.double(0)}|${it.long(1)}|${it.long(2)}" }.single())
        assertEquals(0L, a.long("SELECT COUNT(*) FROM reading_checkpoints WHERE chapterId = 1"))
        a.assertQuiet()
    }

    @Test fun lateFetchedChapterAdoptsRemoteProgressWithoutErasingLocalReadMetadata() {
        val a = Device()
        a.pull(
            novelRecord(1),
            chapterRecord(1, 1, read = false).copy(progress = ChapterProgress(0.65)),
        )
        // Pre-populate local read metadata with zero progress to isolate progress adoption from read-state writes.
        a.save(chapter(1, 1, read = true, firstReadAt = T).copy(readProgress = 0f))
        val queued = a.edits()
        assertEquals(listOf(state(1, 1).copy(read = read(ReadCause.BULK), firstReadAt = T, progress = null)), queued)
        assertEquals(0.65, a.database.sql.query("SELECT readProgress FROM chapters WHERE id = 1") { it.double(0)!! }.single(), 1e-6)
        assertEquals(listOf("1|1|$T"), a.chapters())
    }

    @Test fun whatWasReadBeforeLabelsWereSentFillsOnlyWhatTheAccountLacks() {
        val a = Device()
        val one = a.save(novel(1))
        a.save(chapter(one, 1, read = true, firstReadAt = T).copy(chapterNumber = 1f))
        a.save(chapter(one, 2))
        a.save(chapter(one, 3, read = true, firstReadAt = T))
        val two = a.save(novel(2))
        a.save(chapter(two, 1))
        a.sent()
        // As the version before left it: no such triggers, and records without labels.
        for (name in listOf("chapter_progress", "chapter_label", "chapter_opened")) a.exec("DROP TRIGGER ${LibraryMirror.PREFIX}$name")
        a.pull(chapterRecord(1, 1, firstReadAt = T).copy(chapterTitle = null), chapterRecord(1, 3, firstReadAt = T).copy(chapterTitle = null))
        a.exec("UPDATE chapters SET readProgress = 0.25 WHERE novelId = ? AND url = '/c/2'", one)
        a.open(one, "/c/2", T)
        a.open(two, "/c/1", T)
        a.assertQuiet()

        // The update pulls everything again. Until that ends, sync may lack what the account has: nothing goes.
        a.install()
        assertEquals(emptyList<SyncEdit>(), a.sent())
        assertEquals(5, a.notes().size)

        // The account has a label for chapter 3, and another device's place in novel 2.
        a.pull(
            chapterRecord(1, 1, firstReadAt = T).copy(chapterTitle = null),
            chapterRecord(1, 3, firstReadAt = T).copy(chapterTitle = "Theirs"),
            SyncRecord.Resume(novelId(2), chapterId(2, 9), null, ++seq, STAMP, "Chapter 9", 9.0),
        )
        a.pulledAll()
        assertEquals(
            listOf(
                // Nothing is said about its read state: nobody changed it.
                state(1, 1).copy(chapterNumber = 1.0),
                state(1, 2).copy(progress = ChapterProgress(0.25)),
                SyncEdit.PutResume(novelId(1), chapterId(1, 2), chapterTitle = "Chapter 2"),
            ),
            a.sent(),
        )
        a.install()
        a.assertQuiet()
    }

    @Test fun aNovelThatEntersBeforeTheFirstFullPullSendsItsPlacesWithTheirOwnTime() {
        val a = Device()
        val novel = a.save(novel(1, favorite = false))
        a.save(chapter(novel, 1).copy(readProgress = 0.5f))
        a.open(novel, "/c/1", T)
        a.exec("UPDATE novels SET favorite = 1")
        // Where the book was opened last waits for what the account says. The place goes as of when the chapter was opened.
        val queue = a.queue()
        assertEquals(listOf(entered(1), state(1, 1).copy(progress = ChapterProgress(0.5))), queue.map { it.edit })
        assertEquals(T, queue.last().hlc.wallMillis)
        a.sent()

        // The account had read further on another device.
        a.pull(
            chapterRecord(1, 1, read = false).copy(progress = ChapterProgress(0.9)),
            SyncRecord.Resume(novelId(1), chapterId(1, 1), null, ++seq, STAMP, "Chapter 1", null),
        )
        a.pulledAll()
        a.assertQuiet()
        assertEquals(0L, a.long("SELECT COUNT(*) FROM sync_changes"))
    }

    @Test fun whatIsReadInIncognitoStaysOnTheDevice() {
        val a = Device()
        val novel = a.save(novel(1))
        a.save(chapter(novel, 1))
        a.sent()
        val incognito = IncognitoSwitch(a.database)
        runBlocking { incognito.set(true) }
        a.exec("UPDATE chapters SET readProgress = 0.4")
        a.open(novel, "/c/1", T)
        a.assertQuiet()

        runBlocking { incognito.set(false) }
        // Sync has no progress for the chapter, and what the row holds came from incognito: it fills no gap.
        a.pulledAll()
        a.exec("UPDATE chapters SET read = 1")
        assertEquals(listOf(state(1, 1).copy(read = read())), a.sent())
        a.exec("UPDATE chapters SET readProgress = 0.6")
        assertEquals(listOf(state(1, 1).copy(progress = ChapterProgress(0.6))), a.sent())
    }

    @Test fun aChapterPartlyReadIsSentWithItsNewName() {
        val a = Device()
        val novel = a.save(novel(1))
        a.save(chapter(novel, 1).copy(readProgress = 0.3f))
        a.exec("UPDATE chapters SET readProgress = 0.3")
        a.sent()
        a.exec("UPDATE chapters SET name = 'Renamed' WHERE id = 1")
        assertEquals(listOf(state(1, 1).copy(chapterTitle = "Renamed")), a.sent())
    }

    @Test fun aSeedBeforeTheFullPullKeepsWhatWaitsForIt() {
        val a = Device()
        val novel = a.save(novel(1))
        a.save(chapter(novel, 1))
        a.sent()
        a.exec("UPDATE chapters SET readProgress = 0.4")
        a.sent()
        // Sync lacks the progress (as an older version left it), and the update notes the gap.
        val ref = chapterRecord(1, 1).ref
        service.remove(ref)
        a.exec("DELETE FROM sync_chapter_states")
        a.exec("INSERT INTO sync_changes (kind, localId, field, at) VALUES ('chapter', 1, '${LibraryMirror.BACKFILL}', 0)")
        // Marked read before the full pull ends: the place does not wait for that. Nobody noted when it was made, so it
        // goes by itself at a time that every known one stands over.
        a.exec("UPDATE chapters SET read = 1")
        runBlocking { a.mirror.seed(a.store) }
        assertEquals(listOf(1_577_836_800_000L), a.queue().filter { (it.edit as SyncEdit.PutChapterState).progress != null }.map { it.hlc.wallMillis })
        assertEquals(listOf(state(1, 1).copy(progress = ChapterProgress(0.4)), state(1, 1).copy(read = read())), a.sent())
        assertEquals(listOf("chapter 1 ${LibraryMirror.BACKFILL}"), a.notes())

        a.pulledAll()
        assertEquals(emptyList<SyncEdit>(), a.sent())
        a.assertQuiet()
    }

    @Test fun aRefusedReadStateGoesAgainWithTheNextProgress() {
        val a = Device()
        val novel = a.save(novel(1))
        for (c in 1..2) a.save(chapter(novel, c))
        a.sent()

        a.exec("UPDATE chapters SET read = 1, firstReadAt = ? WHERE id = 1", T)
        a.sync { for (entry in queued(0, 100)) replace(entry.copy(rejection = Rejection.QUOTA_EXCEEDED)) }
        a.exec("UPDATE chapters SET readProgress = 0.3 WHERE id = 1")
        // The refused edit leaves, and what the row says takes its place, as the user's choice.
        assertEquals(listOf(state(1, 1).copy(read = read(), firstReadAt = T, progress = ChapterProgress(0.3))), a.edits())
        a.sent()

        // Without a refusal, progress says nothing of the read state.
        a.exec("UPDATE chapters SET read = 1, firstReadAt = ? WHERE id = 2", T)
        a.sent()
        a.exec("UPDATE chapters SET readProgress = 0.3 WHERE id = 2")
        assertEquals(listOf(state(1, 2).copy(progress = ChapterProgress(0.3))), a.sent())
    }

    @Test fun aFailedTransactionKeepsTheNotes() {
        val a = Device()
        a.save(novel(1))
        try {
            a.sync { check(queued(0, 10).size == 1); throw IllegalStateException("stop") }
            fail("The failure was swallowed")
        } catch (expected: IllegalStateException) {
            assertEquals("stop", expected.message)
        }
        assertEquals(listOf("novel 1 membership"), a.notes())
        assertEquals(listOf(entered(1)), a.sent())

        // Nor does the mirror remember the chapters it read in a transaction that failed.
        a.save(chapter(1, 1))
        try {
            a.sync { put(chapterRecord(1, 1, firstReadAt = T), 1); throw IllegalStateException("stop") }
            fail("The failure was swallowed")
        } catch (expected: IllegalStateException) {
            assertEquals(listOf("1|0|null"), a.chapters())
        }
        a.save(chapter(1, 2))
        a.pull(chapterRecord(1, 2, firstReadAt = T))
        assertEquals(listOf("1|0|null", "2|1|$T"), a.chapters())
    }

    // ---- What the service takes ----

    @Test fun textIsReadAsTheServiceTakesIt() {
        val a = Device()
        // Each of these takes two `Char`s, and the service counts it once.
        val long = "\uD835\uDD0A".repeat(600)
        val cut = "\uD835\uDD0A".repeat(500)
        val category = a.save(CategoryEntity(name = long))
        val nameless = a.save(CategoryEntity(name = ""))
        val one = a.save(
            novel(1).copy(title = long, author = "", thumbnailUrl = "", overrideTitle = "", overrideAuthor = long, categoryId = category),
        )
        a.save(novel(2).copy(title = "", author = null, thumbnailUrl = "https://covers.test/" + "c".repeat(2048)))
        val far = "/n/" + "u".repeat(700)
        a.save(novel(3).copy(url = far, title = ""))
        val sent = a.sent()
        assertEquals(
            listOf(
                SyncEdit.PutCategory(a.categoryId(category)!!, cut, 0, false),
                // The service takes no empty name.
                SyncEdit.PutCategory(a.categoryId(nameless)!!, " ", 0, false),
                put(1).copy(
                    membership = Membership(true, 0), snapshot = NovelSnapshot(cut), overrides = NovelOverrides(author = cut),
                    category = Choice.Set(a.categoryId(category)!!),
                ),
                // With no title, the address is what a device shows.
                put(2).copy(membership = Membership(true, 0), snapshot = NovelSnapshot("/n/2")),
                // An address is cut like any title.
                SyncEdit.PutNovel(
                    SyncIds.novelId(SOURCE, far), SOURCE, far, Membership(true, 0),
                    NovelSnapshot(far.take(500), "Author 3", "https://covers.test/3"),
                ),
            ),
            sent,
        )

        // The answers say what was sent. The rows keep what they hold, and nothing is sent again.
        assertEquals(long, a.text("SELECT overrideAuthor FROM novels WHERE id = ?", one))
        assertEquals("", a.text("SELECT overrideTitle FROM novels WHERE id = ?", one))
        assertEquals(long, a.text("SELECT name FROM categories WHERE id = ?", category))
        assertEquals("", a.text("SELECT name FROM categories WHERE id = ?", nameless))
        a.assertQuiet()

        // A change the service would not see is no change.
        a.exec("UPDATE novels SET overrideTitle = NULL, overrideAuthor = ? WHERE id = ?", cut + "more", one)
        a.exec("UPDATE categories SET name = ? WHERE id = ?", cut + "more", category)
        a.exec("UPDATE categories SET name = ' ' WHERE id = ?", nameless)
        assertEquals(3, a.notes().size)
        a.assertQuiet()

        // One it would see is sent as it takes it.
        a.exec("UPDATE novels SET overrideTitle = ? WHERE id = ?", "Mine", one)
        assertEquals(listOf(put(1).copy(overrides = NovelOverrides("Mine", cut))), a.sent())
    }

    @Test fun whatTheServiceCouldNotAddressStaysOnTheDevice() {
        val a = Device()
        fun address(prefix: String, length: Int) = prefix + "x".repeat(length - prefix.length)
        val far = a.save(novel(1).copy(url = address("/n/", 2049)))
        a.save(chapter(far, 1, read = true, firstReadAt = T))
        val nowhere = a.save(novel(2).copy(url = ""))
        a.save(chapter(nowhere, 1, read = true, firstReadAt = T))
        val near = a.save(novel(3))
        a.save(ChapterEntity(novelId = near, url = address("/c/", 2049), name = "Far", read = true, firstReadAt = T))
        a.save(ChapterEntity(novelId = near, url = "", name = "Nowhere", read = true, firstReadAt = T))
        a.save(chapter(near, 3, read = true, firstReadAt = T))
        assertEquals(listOf(entered(3), state(3, 3).copy(read = read(ReadCause.BULK), firstReadAt = T)), a.sent())
        a.assertQuiet()

        // Nor does a later change to one of them go out.
        a.exec("UPDATE novels SET userRating = 5, overrideTitle = 'Mine' WHERE id IN (?, ?)", far, nowhere)
        a.exec("UPDATE chapters SET read = 0 WHERE novelId IN (?, ?) OR url != '/c/3'", far, nowhere)
        a.exec("UPDATE novels SET favorite = 0 WHERE id = ?", far)
        a.exec("DELETE FROM novels WHERE id = ?", nowhere)
        assertTrue(a.notes().isNotEmpty())
        a.assertQuiet()

        // The longest address the service takes is synced.
        val edge = address("/n/", 2048)
        val last = a.save(novel(4).copy(url = edge))
        a.save(ChapterEntity(novelId = last, url = address("/c/", 2048), name = "Edge", read = true))
        val novelId = SyncIds.novelId(SOURCE, edge)
        assertEquals(
            listOf(
                SyncEdit.PutNovel(novelId, SOURCE, edge, Membership(true, 0), snapshot(4)),
                SyncEdit.PutChapterState(
                    SyncIds.chapterId(novelId, address("/c/", 2048)), novelId, address("/c/", 2048), read(ReadCause.BULK),
                    chapterTitle = "Edge",
                ),
            ),
            a.sent(),
        )
    }

    // ---- From sync to the app ----

    @Test fun aNovelFromTheServiceGetsARowAndItsChaptersWhenTheyCome() {
        val a = Device()
        val fantasy = "cat_fantasy"
        a.pull(
            chapterRecord(1, 1, firstReadAt = T),
            novelRecord(1, category = fantasy, rating = 9, overrides = NovelOverrides("Theirs", "Them")),
            novelRecord(2, inLibrary = false, rating = 2),
            chapterRecord(1, 2, read = false, firstReadAt = T + 1),
        )
        assertTrue(a.novels().isEmpty())
        a.pull(categoryRecord(fantasy, "Fantasy", 3, hidden = true))
        a.pull(SyncRecord.Novel(novelId(3), SOURCE, "/n/3", true, 1, seq = ++seq, hlc = STAMP))
        // Every other column is what the app gives a new novel; with no snapshot, the URL stands in for the title.
        val template = novel(1).copy(id = 1, categoryId = 2, userRating = 9, overrideTitle = "Theirs", overrideAuthor = "Them")
        val expected = Device(install = false).also {
            it.save(CategoryEntity(name = "Fantasy", order = 3, isHidden = true))
            it.save(template)
            it.save(NovelEntity(id = 2, sourceId = SOURCE, url = "/n/3", title = "/n/3", favorite = true))
        }
        assertEquals(expected.database.rows("novels"), a.database.rows("novels"))

        assertEquals(listOf("2|Fantasy|3|1"), a.categories())
        assertEquals(listOf("1|1|2|9|Theirs|Them", "2|1|null|null|null|null"), a.novels())
        a.assertQuiet()

        // The chapter list is fetched later: each new row takes the state sync holds for it.
        for (c in 1..3) a.save(chapter(1, c))
        assertEquals(listOf("chapter 1 new", "chapter 2 new", "chapter 3 new"), a.notes())
        a.assertQuiet()
        assertEquals(listOf("1|1|$T", "2|0|${T + 1}", "3|0|null"), a.chapters())
    }

    @Test fun aRecordIsWrittenOverTheRow() {
        val a = Device()
        val fantasy = a.save(CategoryEntity(name = "Fantasy", order = 1))
        val novel = a.save(novel(1).copy(categoryId = fantasy, userRating = 4, overrideTitle = "Mine"))
        a.save(chapter(novel, 1, read = true, firstReadAt = T))
        a.save(chapter(novel, 2))
        a.save(chapter(novel, 2))
        a.sent()
        val id = a.categoryId(fantasy)!!
        val other = "cat_other"
        val untouched = a.database.rows("novels").single().split("|")

        a.pull(
            categoryRecord(id, "Fiction", 7, hidden = true), categoryRecord(other, "Other"),
            novelRecord(1, category = other, rating = 10, overrides = NovelOverrides(author = "Them")),
            chapterRecord(1, 1, read = false, firstReadAt = T - 9), chapterRecord(1, 2, firstReadAt = T + 9),
        )
        assertEquals(listOf("2|Fiction|7|1", "3|Other|0|0"), a.categories())
        assertEquals(listOf("1|1|3|10|null|Them"), a.novels())
        // Neither row behind the shared address can take the account's mark.
        assertEquals(listOf("1|0|${T - 9}", "2|0|null", "3|0|null"), a.chapters())
        a.assertQuiet()

        // The first read is the service's too, also when it is later or gone: a restore can do both.
        a.pull(chapterRecord(1, 1, firstReadAt = T), chapterRecord(1, 2, read = false), novelRecord(1))
        assertEquals(listOf("1|1|$T", "2|0|null", "3|0|null"), a.chapters())
        assertEquals(listOf("1|1|null|null|null|null"), a.novels())
        // Sync wrote only its own columns of the novel.
        val after = a.database.rows("novels").single().split("|")
        val written = LibraryInstall.NOVEL_COLUMNS.filterIndexed { at, _ -> untouched[at + 1] != after[at + 1] }
        assertEquals(listOf("categoryId", "userRating", "overrideTitle"), written)
        a.assertQuiet()
    }

    @Test fun whatIsStillQueuedIsNotWrittenOver() {
        val a = Device()
        val fantasy = a.save(CategoryEntity(name = "Fantasy", order = 1))
        val mine = a.save(CategoryEntity(name = "Mine"))
        val novel = a.save(novel(1))
        a.save(novel(2))
        a.save(chapter(novel, 1))
        a.sent()
        val id = a.categoryId(fantasy)!!

        // Each of these waits in the queue when the records below arrive.
        a.exec("UPDATE novels SET userRating = 5, categoryId = ?, overrideAuthor = 'Me' WHERE id = 1", mine)
        a.exec("UPDATE chapters SET read = 1, firstReadAt = ? WHERE id = 1", T)
        a.save(CategoryEntity(id = fantasy, name = "Renamed", order = 1))
        a.save(CategoryEntity(id = mine, name = "Mine", order = 5, isHidden = true))
        val waiting = a.edits()
        assertEquals(4, waiting.size)
        val theirs = arrayOf(
            categoryRecord(id, "Theirs", 8, hidden = true),
            categoryRecord(a.categoryId(mine)!!, "Theirs too", 9),
            novelRecord(1, category = id, rating = 9, overrides = NovelOverrides("Theirs")),
            novelRecord(2, category = id, rating = 9, overrides = NovelOverrides("Theirs")),
            chapterRecord(1, 1, read = false, firstReadAt = T - 1),
        )
        a.pull(*theirs)
        // The name of one category, the order and hidden of the other, the novel's three fields and
        // the chapter's flag and first read stay as the user left them.
        assertEquals(listOf("2|Renamed|8|1", "3|Theirs too|5|1"), a.categories())
        assertEquals(listOf("1|1|$mine|5|null|Me", "2|1|$fantasy|9|Theirs|null"), a.novels())
        assertEquals(listOf("1|1|$T"), a.chapters())
        assertEquals(waiting, a.edits())

        // Once the service has answered, its record is the row.
        a.sent()
        a.pull(*theirs)
        assertEquals(listOf("2|Theirs|8|1", "3|Theirs too|9|0"), a.categories())
        assertEquals(listOf("1|1|$fantasy|9|Theirs|null", "2|1|$fantasy|9|Theirs|null"), a.novels())
        assertEquals(listOf("1|0|${T - 1}"), a.chapters())
        a.assertQuiet()
    }

    @Test fun aChoiceToLeaveOrDeleteWaitsForItsAnswer() {
        val a = Device()
        val fantasy = a.save(CategoryEntity(name = "Fantasy"))
        a.save(novel(1))
        a.save(novel(2))
        val id = (a.sent().first() as SyncEdit.PutCategory).categoryId
        a.pull(categoryRecord(id, "Fantasy"), novelRecord(1), novelRecord(2))

        a.exec("UPDATE novels SET favorite = 0 WHERE id = 1")
        a.exec("DELETE FROM novels WHERE id = 2")
        a.exec("DELETE FROM categories WHERE id = ?", fantasy)
        assertEquals(3, a.edits().size)
        // The service has not heard yet, and says what it said before.
        a.pull(categoryRecord(id, "Fantasy"), novelRecord(1, rating = 4), novelRecord(2))
        assertEquals(emptyList<String>(), a.categories())
        assertEquals(listOf("1|0|null|null|null|null"), a.novels())
        assertEquals(3, a.sent().size)
        a.assertQuiet()
    }

    @Test fun aRemovalOnTheServiceTakesTheNovelOutOfTheLibraryAndKeepsItsRow() {
        val a = Device()
        val novel = a.save(novel(1).copy(userRating = 5))
        a.save(chapter(novel, 1, read = true, firstReadAt = T))
        a.save(chapter(novel, 2))
        a.sent()

        a.pull(
            chapterRecord(1, 2, firstReadAt = T),
            novelRecord(1, inLibrary = false, revision = 2, rating = 9), chapterRecord(1, 1, read = false),
        )
        // Out of the library, sync leaves the row and its chapters as they are: the chapter
        // state that came before the removal is written, the one after it is not.
        assertEquals(listOf("1|0|null|5|null|null"), a.novels())
        assertEquals(listOf("1|1|$T", "2|1|$T"), a.chapters())
        a.assertQuiet()

        // A record that is not in the library makes no row either.
        a.pull(novelRecord(2, inLibrary = false))
        assertEquals(1, a.novels().size)
    }

    @Test fun aNovelTheServiceAddsToARowAlreadyHereIsWeighedAgainstIt() {
        val a = Device()
        val novel = a.save(novel(1, favorite = false).copy(userRating = 4))
        a.save(chapter(novel, 1, read = true, firstReadAt = T))
        a.save(chapter(novel, 2))
        a.pull(chapterRecord(1, 2, firstReadAt = T + 1))
        assertEquals(listOf("1|1|$T", "2|0|null"), a.chapters())

        a.pull(novelRecord(1, revision = 3, rating = 9, overrides = NovelOverrides("Theirs")))
        assertEquals(listOf("novel 1 entered"), a.notes())
        // The next transaction: what the user set here goes out, the rest comes in.
        assertEquals(
            listOf(put(1).copy(rating = Choice.Set(4)), state(1, 1).copy(read = read(ReadCause.BULK), firstReadAt = T)),
            a.sent(),
        )
        assertEquals(listOf("1|1|null|4|Theirs|null"), a.novels())
        assertEquals(listOf("1|1|$T", "2|1|${T + 1}"), a.chapters())
        a.assertQuiet()

        // All in one pull, the novel first: nothing of the row is written before it is weighed.
        val two = a.save(novel(2, favorite = false).copy(userRating = 4))
        a.save(chapter(two, 1, read = true, firstReadAt = T))
        a.pull(novelRecord(2, category = "cat_x", rating = 9), categoryRecord("cat_x", "X"), chapterRecord(2, 1, read = false))
        assertEquals("2|1|null|4|null|null", a.novels()[1])
        assertEquals("3|1|$T", a.chapters()[2])
        assertEquals(
            listOf(put(2).copy(rating = Choice.Set(4)), state(2, 1).copy(read = read(ReadCause.BULK), firstReadAt = T)),
            a.sent(),
        )
        assertEquals("2|1|2|4|null|null", a.novels()[1])
        assertEquals("3|1|$T", a.chapters()[2])
        a.assertQuiet()
        // Weighed, the row is sync's to write again.
        a.pull(novelRecord(2, category = "cat_x", rating = 7), chapterRecord(2, 1, read = false))
        assertEquals("2|1|2|7|null|null", a.novels()[1])
        assertEquals("3|0|null", a.chapters()[2])
    }

    @Test fun aChapterStateIsWrittenWheneverItsNovelIsInTheLibraryHere() {
        val a = Device()
        // Of a novel that is not here: nothing to write. What the library held then is not remembered.
        a.pull(chapterRecord(1, 1, read = false))
        val novel = a.save(novel(1))
        a.save(chapter(novel, 1))
        a.save(chapter(novel, 2, read = true, firstReadAt = T))
        // The novel's own edit still waits: the store has no record of the novel.
        val waiting = a.edits()
        assertEquals(listOf(entered(1), state(1, 2).copy(read = read(ReadCause.BULK), firstReadAt = T)), waiting)

        a.pull(chapterRecord(1, 1, firstReadAt = T + 1))
        assertEquals(listOf("1|1|${T + 1}", "2|1|$T"), a.chapters())
        // And it is taken back the same way.
        a.sync { remove(RecordRef(RecordKind.CHAPTER_STATE, chapterId(1, 1))) }
        assertEquals(listOf("1|0|null", "2|1|$T"), a.chapters())
        assertEquals(waiting, a.edits())
        assertEquals(emptyList<String>(), a.notes())
    }

    @Test fun aNovelWithNothingSetHereTakesAllThatSyncHas() {
        val a = Device()
        a.save(novel(1, favorite = false))
        a.pull(
            categoryRecord("cat_one", "One"),
            novelRecord(1, category = "cat_one", rating = 9, overrides = NovelOverrides("Theirs", "Them")),
        )
        // In the library at once; its values come in the next transaction, with nothing to send.
        assertEquals(listOf("1|1|null|null|null|null"), a.novels())
        assertEquals(emptyList<SyncEdit>(), a.edits())
        assertEquals(listOf("1|1|2|9|Theirs|Them"), a.novels())
        a.assertQuiet()
    }

    @Test fun aCategoryDeletedOnTheServiceIsDeletedHere() {
        val a = Device()
        a.pull(
            categoryRecord("cat_one", "One"), categoryRecord("cat_two", "Two"),
            novelRecord(1, category = "cat_one"), novelRecord(2, category = "cat_two"),
        )
        assertEquals(listOf("1|1|2|null|null|null", "2|1|3|null|null|null"), a.novels())

        a.sync {
            remove(RecordRef(RecordKind.CATEGORY, "cat_one"))
            remove(RecordRef(RecordKind.CATEGORY, "cat_unknown"))
        }
        assertEquals(listOf("3|Two|0|0"), a.categories())
        assertEquals(listOf("1|1|null|null|null|null", "2|1|3|null|null|null"), a.novels())
        assertNull(a.categoryId(2))
        assertEquals(listOf("1|Default|0|1|0", "3|Two|0|0|0"), a.database.rows("categories"))
        a.assertQuiet()

        // A rename of the other category still waits when the service deletes that one too.
        a.save(CategoryEntity(id = 3, name = "Renamed"))
        assertEquals(listOf(SyncEdit.PutCategory("cat_two", name = "Renamed")), a.edits())
        val gone = SyncRecord.Deleted(RecordRef(RecordKind.CATEGORY, "cat_two"), ++seq, STAMP)
        service[gone.ref] = gone
        a.sync { remove(gone.ref) }
        assertEquals(emptyList<String>(), a.categories())
        // A delete is final on the service: its answer to the rename is the deletion, and nothing comes back.
        assertEquals(1, a.sent().size)
        assertEquals(emptyList<String>(), a.categories())
        assertEquals(listOf("1|1|null|null|null|null", "2|1|null|null|null|null"), a.novels())
        a.assertQuiet()
    }

    @Test fun aRecordTheServiceTookBackIsTakenBackHere() {
        val a = Device()
        val novel = a.save(novel(1).copy(userRating = 6))
        for (c in 1..3) a.save(chapter(novel, c, read = true, firstReadAt = T))
        a.save(novel(2))
        a.save(novel(3))
        a.sent()
        a.exec("UPDATE novels SET favorite = 0 WHERE id = 3")
        a.sent()
        // The user's newer choices still wait: one chapter marked unread, one novel added again.
        a.exec("UPDATE chapters SET read = 0 WHERE id = 2")
        a.exec("UPDATE novels SET favorite = 1 WHERE id = 3")
        val waiting = listOf(state(1, 2).copy(read = ReadIntent(false, ReadCause.EXPLICIT)), entered(3, base = 2))
        assertEquals(waiting, a.edits())

        // A restore to before these records were made deletes them.
        a.sync {
            remove(RecordRef(RecordKind.CHAPTER_STATE, chapterId(1, 1)))
            remove(RecordRef(RecordKind.CHAPTER_STATE, chapterId(1, 2)))
            remove(RecordRef(RecordKind.NOVEL, novelId(2)))
            remove(RecordRef(RecordKind.NOVEL, novelId(3)))
        }
        assertEquals(listOf("1|0|null", "2|0|null", "3|1|$T"), a.chapters())
        assertEquals(listOf("1|1|null|6|null|null", "2|0|null|null|null|null", "3|1|null|null|null|null"), a.novels())
        assertEquals(waiting, a.edits())
        assertEquals(emptyList<String>(), a.notes())
    }

    @Test fun whatAFullPullDoesNotReturnIsTakenBack() {
        val a = Device()
        a.pull(
            categoryRecord("cat_one", "One"), novelRecord(1, category = "cat_one", rating = 6), novelRecord(2),
            chapterRecord(1, 1, firstReadAt = T), chapterRecord(2, 1, firstReadAt = T),
        )
        a.save(chapter(1, 1))
        a.save(chapter(2, 1))
        a.assertQuiet()
        assertEquals(listOf("1|1|$T", "2|1|$T"), a.chapters())

        // The second full pull returns one novel and nothing else.
        a.sync {
            put(novelRecord(2), 2)
            removeOlderThan(2)
        }
        assertEquals(emptyList<String>(), a.categories())
        // The novel that is gone leaves the library with its row as it was; the chapter of the one that stays is unread.
        assertEquals(listOf("1|0|null|6|null|null", "2|1|null|null|null|null"), a.novels())
        assertEquals(listOf("1|1|$T", "2|0|null"), a.chapters())
        a.assertQuiet()
    }

    @Test fun aRecordOfALocalBookIsIgnored() {
        val a = Device()
        a.pull(SyncRecord.Novel("nvl_book", LOCAL_SOURCE_ID, "/book", true, 1, seq = 1, hlc = STAMP))
        assertEquals(emptyList<String>(), a.novels())
    }

    // ---- Through the engine ----

    @Test fun twoDevicesEndWithTheSameLibrary() = runBlocking {
        val a = Device(install = false, state = false)
        val b = Device(install = false, state = false)
        // The first device has a library before it has sync.
        val fantasy = a.save(CategoryEntity(name = "Fantasy", order = 1))
        val one = a.save(novel(1).copy(categoryId = fantasy, userRating = 8, overrideTitle = "Mine"))
        a.save(chapter(one, 1, read = true, firstReadAt = T))
        a.save(chapter(one, 2))
        a.save(novel(2))
        a.save(novel(3, favorite = false))
        a.install()
        b.install()
        assertEquals(SyncReport(pushed = 5, pulled = 4, fullResync = true, completedPull = true), a.engine.sync())
        assertEquals(SyncReport(pulled = 4, fullResync = true, completedPull = true), b.engine.sync())
        assertEquals(
            listOf("novel /n/1|Fantasy|8|Mine|null|Novel 1", "novel /n/2|null|null|null|null|Novel 2", "category Fantasy|1|0"),
            b.library(),
        )

        // The second device fetches the chapters, and the user goes on there.
        for (c in 1..3) b.save(chapter(1, c))
        b.exec("UPDATE chapters SET read = 1, firstReadAt = ? WHERE id = 2", T + 60_000)
        val later = b.save(CategoryEntity(name = "Later", isHidden = true))
        b.exec("UPDATE novels SET categoryId = ?, userRating = 3 WHERE url = '/n/2'", later)
        b.exec("UPDATE novels SET overrideTitle = NULL, overrideAuthor = 'Me' WHERE url = '/n/1'")
        b.save(CategoryEntity(id = 2, name = "Fiction", order = 5))
        assertEquals(5, b.engine.sync().pushed)
        // A chapter the first device has no row for yet is kept until it has.
        a.save(chapter(one, 3))
        a.exec("UPDATE chapters SET read = 1, firstReadAt = ? WHERE url = '/c/3'", T + 90_000)
        a.engine.sync()
        b.engine.sync()
        assertEquals(
            listOf(
                "novel /n/1|Fiction|8|null|Me|Novel 1", "novel /n/2|Later|3|null|null|Novel 2",
                "category Fiction|5|0", "category Later|0|1",
                "chapter /n/1/c/1|1|$T", "chapter /n/1/c/2|1|${T + 60_000}", "chapter /n/1/c/3|1|${T + 90_000}",
            ),
            a.library(),
        )
        assertEquals(a.library(), b.library())

        // One device takes a novel out and deletes a category; the other follows.
        b.exec("UPDATE novels SET favorite = 0 WHERE url = '/n/2'")
        b.exec("UPDATE novels SET categoryId = NULL WHERE categoryId = ?", later)
        b.exec("DELETE FROM categories WHERE id = ?", later)
        b.engine.sync()
        a.engine.sync()
        assertEquals(a.library().filterNot { it.startsWith("novel /n/2") || it.startsWith("category Later") }, a.library())
        assertEquals(a.library(), b.library())

        // Nothing either device wrote for sync comes back as a change of its own.
        for (device in listOf(a, b)) {
            assertEquals(SyncReport(completedPull = true), device.engine.sync())
            device.assertQuiet()
        }
        assertEquals(3, a.database.rows("novels").size)
    }

    @Test fun installedSourceNameIsSentOnAddAndNeverReplacedWithEmpty() = runBlocking {
        var sourceLabel: String? = "Royal Road"
        val phone = Device(sourceNameFor = { if (it == SOURCE) sourceLabel else null })
        val other = Device(sourceNameFor = { null })

        // Added on this phone with the source installed: snapshot carries its name.
        val row = phone.save(novel(1))
        val bookUrl = "epub:sha256:" + "a".repeat(64)
        phone.save(NovelEntity(sourceId = LOCAL_SOURCE_ID, url = bookUrl, title = "Local Book", favorite = true))
        val sent = phone.sent()
        assertEquals(
            NovelSnapshot("Novel 1", "Author 1", "https://covers.test/1", "Royal Road"),
            sent.filterIsInstance<SyncEdit.PutNovel>().single { it.novelUrl == "/n/1" }.snapshot,
        )
        assertNull(sent.filterIsInstance<SyncEdit.PutNovel>().single { it.novelUrl == bookUrl }.snapshot?.sourceName)

        // The other device (without the source installed) pulls the name and keeps it across remove + re-add.
        other.engine.sync()
        assertEquals("Royal Road", other.text("SELECT sourceName FROM sync_novels WHERE id = ?", novelId(1)))
        other.exec("UPDATE novels SET favorite = 0 WHERE url = '/n/1'")
        other.engine.sync()
        other.exec("UPDATE novels SET favorite = 1 WHERE url = '/n/1'")
        other.engine.sync()
        assertEquals("Royal Road", (service[RecordRef(RecordKind.NOVEL, novelId(1))] as SyncRecord.Novel).snapshot?.sourceName)

        // Blank or missing source name on this phone never replaces a known name either.
        sourceLabel = "   "
        phone.engine.sync()
        phone.exec("UPDATE novels SET favorite = 0 WHERE id = ?", row)
        phone.engine.sync()
        phone.exec("UPDATE novels SET favorite = 1 WHERE id = ?", row)
        phone.engine.sync()
        assertEquals("Royal Road", (service[RecordRef(RecordKind.NOVEL, novelId(1))] as SyncRecord.Novel).snapshot?.sourceName)
    }

    @Test fun differentSourceNamesDoNotPingPongAndExistingLibraryDoesNotReupload() = runBlocking {
        // Device A had synced a novel without a source name (older version).
        val legacy = Device(sourceNameFor = { null })
        legacy.save(novel(1))
        legacy.engine.sync()
        assertNull((service[RecordRef(RecordKind.NOVEL, novelId(1))] as SyncRecord.Novel).snapshot?.sourceName)

        // Device B pulls it while having the source installed: no re-upload just for the name.
        val b = Device(sourceNameFor = { if (it == SOURCE) "Royal Road" else null })
        assertEquals(SyncReport(pulled = 1, fullResync = true, completedPull = true), b.engine.sync())
        assertEquals(SyncReport(completedPull = true), b.engine.sync())
        b.assertQuiet()
        assertNull((service[RecordRef(RecordKind.NOVEL, novelId(1))] as SyncRecord.Novel).snapshot?.sourceName)

        // When B edits the novel (e.g. rates it), the missing sourceName piggybacks onto that edit.
        b.exec("UPDATE novels SET userRating = 8 WHERE url = '/n/1'")
        assertEquals(SyncReport(pushed = 1, pulled = 1, completedPull = true), b.engine.sync())
        assertEquals("Royal Road", (service[RecordRef(RecordKind.NOVEL, novelId(1))] as SyncRecord.Novel).snapshot?.sourceName)

        // Device C has a different label for the same source: pulling or editing never ping-pongs the name.
        val c = Device(sourceNameFor = { if (it == SOURCE) "RoyalRoad" else null })
        assertEquals(SyncReport(pulled = 1, fullResync = true, completedPull = true), c.engine.sync())
        assertEquals(SyncReport(completedPull = true), c.engine.sync())
        c.assertQuiet()
        c.exec("UPDATE novels SET userRating = 9 WHERE url = '/n/1'")
        assertEquals(SyncReport(pushed = 1, pulled = 1, completedPull = true), c.engine.sync())
        assertEquals("Royal Road", (service[RecordRef(RecordKind.NOVEL, novelId(1))] as SyncRecord.Novel).snapshot?.sourceName)
        assertEquals(SyncReport(pulled = 1, completedPull = true), b.engine.sync())
        assertEquals(SyncReport(completedPull = true), b.engine.sync())
        assertEquals(SyncReport(completedPull = true), c.engine.sync())
    }

    @Test fun missingExtensionResumeIsNotMarkedAdoptedAndLegacyNullRowsRecoverOnInstall() = runBlocking {
        val d = Device(sourcePackageFor = { null })
        val novelRow = d.save(novel(1))
        val untouchedMissingExt = d.save(novel(2))
        for (c in 1..3) {
            d.save(chapter(novelRow, c).copy(chapterNumber = c.toFloat()))
            d.save(chapter(untouchedMissingExt, c).copy(chapterNumber = c.toFloat()))
        }
        d.sent()

        // Missing extension receives an ordinary remote resume: stored with historyRowId = NULL and appliedLastReadAt != NULL.
        d.pull(SyncRecord.Resume(novelId(1), chapterId(1, 2), null, ++seq, Hlc(T + 5_000, 0, "dev_other")))
        d.pull(SyncRecord.Resume(novelId(2), chapterId(2, 2), null, ++seq, Hlc(T + 5_000, 0, "dev_other")))
        assertNull(d.long("SELECT historyRowId FROM ${LibraryMirror.MIRRORED_RESUMES} WHERE novelId = ?", novelRow))
        assertEquals(T + 5_000, d.long("SELECT appliedLastReadAt FROM ${LibraryMirror.MIRRORED_RESUMES} WHERE novelId = ?", novelRow))

        // Opening locally clears the missing-extension mirrored row, and an older remote resume never hijacks it as adopted.
        d.open(novelRow, "/c/3", T + 10_000)
        d.pull(SyncRecord.Resume(novelId(1), chapterId(1, 1), null, ++seq, Hlc(T + 2_000, 0, "dev_other")))
        assertEquals(0L, d.long("SELECT COUNT(*) FROM ${LibraryMirror.MIRRORED_RESUMES} WHERE novelId = ?", novelRow))

        // Upgrade from 5b5e2e6d: dead missing-extension rows (historyRowId IS NULL AND appliedLastReadAt IS NULL,
        // left behind when 5b5e2e6d's resumed() cleared appliedLastReadAt after a local open of Ch 5) are deleted
        // on install() rather than promoted to ADOPTED_HISTORY_ROW_ID. Active missing-extension rows
        // (appliedLastReadAt IS NOT NULL) and real adopted rows (ADOPTED_HISTORY_ROW_ID) stay intact.
        val legacyRow = d.save(novel(3))
        for (c in 1..5) d.save(chapter(legacyRow, c).copy(chapterNumber = c.toFloat()))
        d.open(legacyRow, "/c/5", T + 10_000)
        d.exec(
            "INSERT OR REPLACE INTO ${LibraryMirror.MIRRORED_RESUMES} " +
                "(novelId, historyRowId, chapterUrl, openedAt, previousOpenedAt, appliedLastReadAt, previousLastReadAt) " +
                "VALUES (?, NULL, '/c/2', ?, NULL, NULL, NULL)",
            legacyRow, T + 5_000,
        )
        val adoptedRow = d.save(novel(4))
        d.exec(
            "INSERT OR REPLACE INTO ${LibraryMirror.MIRRORED_RESUMES} " +
                "(novelId, historyRowId, chapterUrl, openedAt, previousOpenedAt, appliedLastReadAt, previousLastReadAt) " +
                "VALUES (?, ?, '/c/11', ?, NULL, NULL, NULL)",
            adoptedRow, LibraryMirror.ADOPTED_HISTORY_ROW_ID, T + 6_000,
        )
        d.database.transaction { sql -> d.mirror.install(sql) }
        assertEquals(0L, d.long("SELECT COUNT(*) FROM ${LibraryMirror.MIRRORED_RESUMES} WHERE novelId = ?", legacyRow))
        // An older remote resume after upgrading cannot hijack the legacy novel into adopted mode.
        d.pull(SyncRecord.Resume(novelId(3), chapterId(3, 1), null, ++seq, Hlc(T + 2_000, 0, "dev_other")))
        assertEquals(0L, d.long("SELECT COUNT(*) FROM ${LibraryMirror.MIRRORED_RESUMES} WHERE novelId = ?", legacyRow))
        assertEquals("/c/5", d.text("SELECT chapterUrl FROM reading_history WHERE novelId = ? ORDER BY openedAt DESC, id DESC LIMIT 1", legacyRow))
        assertEquals(
            LibraryMirror.ADOPTED_HISTORY_ROW_ID,
            d.long("SELECT historyRowId FROM ${LibraryMirror.MIRRORED_RESUMES} WHERE novelId = ?", adoptedRow),
        )
        assertNull(d.long("SELECT historyRowId FROM ${LibraryMirror.MIRRORED_RESUMES} WHERE novelId = ?", untouchedMissingExt))
    }

    // Opening a chapter stamps the SQLite trigger at insertion, independently of history.openedAt.
    // Wait on the opening device's estimate of service time so ties cannot reverse the fixture order.
    private suspend fun Device.waitPastResume(stamp: Hlc) {
        val sample = store.transaction { checkNotNull(state()) }
        kotlinx.coroutines.withTimeout(5_000) {
            while (sample.time(System.currentTimeMillis()) <= stamp.wallMillis) kotlinx.coroutines.delay(1)
        }
    }

    @Test fun reconcileResumesUsesOnlyTheLatestWaitingReadEditInBothDirections() = runBlocking {
        val now = System.currentTimeMillis() + 10_000L

        // Direction 1 (Case 2): Phone finishes Ch 8 offline, opens Ch 11, then marks Ch 8 UNREAD offline.
        // Because the latest waiting read edit for Ch 8 is read=false, Case 2 must NOT re-stamp Ch 11.
        val phone1 = Device(deviceId = "dev_phone_1")
        val other1 = Device(deviceId = "dev_other_1")
        val p1 = phone1.save(novel(1))
        for (c in 1..12) phone1.save(chapter(p1, c).copy(chapterNumber = c.toFloat()))
        phone1.engine.sync()
        other1.engine.sync()
        val o1 = other1.long("SELECT id FROM novels WHERE url = '/n/1'")!!
        for (c in 1..12) other1.save(chapter(o1, c).copy(chapterNumber = c.toFloat()))
        other1.engine.sync()

        // Phone finishes Ch 8 -> opens Ch 11 -> collects into outbox without pushing -> marks Ch 8 unread.
        phone1.exec("UPDATE chapters SET read = 1, readProgress = 1.0, firstReadAt = ? WHERE novelId = ? AND url = '/c/8'", now, p1)
        phone1.open(p1, "/c/11", now + 1_000)
        val firstStamp = phone1.store.transaction {
            queued(0, 100).single { it.edit is SyncEdit.PutResume }.hlc
        }
        phone1.exec("UPDATE chapters SET read = 0 WHERE novelId = ? AND url = '/c/8'", p1)

        // Other device opens Ch 8 LATER and syncs first.
        other1.waitPastResume(firstStamp)
        other1.open(o1, "/c/8", now + 50_000)
        other1.engine.sync()
        val other1Resume = service[RecordRef(RecordKind.RESUME, novelId(1))] as SyncRecord.Resume

        // Phone pulls before pushing: latest waiting read edit for Ch 8 is read=false, so Case 2 does NOT re-stamp Ch 11
        // above other1's resume. Older than that, it is not sent at all.
        phone1.engine.fetch()
        assertTrue(phone1.store.transaction { queued(0, 100) }.none { it.edit is SyncEdit.PutResume })
        phone1.engine.sync()
        assertEquals(other1Resume, service[RecordRef(RecordKind.RESUME, novelId(1))])

        // Direction 2 (Case 1): Ch 8 arrived finished from other device; phone offline marked Ch 8 unread
        // then marked it read again (latest waiting edit is read=true, not unread) -> localUnreadWaiting is false ->
        // Case 1 still drops phone's stale Ch 8 open in favor of other device's further Ch 11 resume.
        val phone2 = Device(deviceId = "dev_phone_2")
        val other2 = Device(deviceId = "dev_other_2")
        val p2 = phone2.save(novel(2))
        for (c in 1..12) phone2.save(chapter(p2, c).copy(chapterNumber = c.toFloat()))
        phone2.engine.sync()
        other2.engine.sync()
        val o2 = other2.long("SELECT id FROM novels WHERE url = '/n/2'")!!
        for (c in 1..12) other2.save(chapter(o2, c).copy(chapterNumber = c.toFloat()))
        other2.engine.sync()

        // Other device finishes Ch 8 and moves to Ch 11.
        other2.exec("UPDATE chapters SET read = 1, readProgress = 1.0, firstReadAt = ? WHERE novelId = ? AND url = '/c/8'", now, o2)
        other2.open(o2, "/c/11", now + 1_000)
        other2.engine.sync()

        // Phone (offline, unaware of other2) opens Ch 8 later, marks unread -> collected -> marks read again.
        phone2.waitPastResume(service.getValue(RecordRef(RecordKind.RESUME, novelId(2))).hlc)
        phone2.open(p2, "/c/8", now + 50_000)
        phone2.exec("UPDATE chapters SET read = 0 WHERE novelId = ? AND url = '/c/8'", p2)
        phone2.store.transaction { }
        phone2.exec("UPDATE chapters SET read = 1, readProgress = 1.0, firstReadAt = ? WHERE novelId = ? AND url = '/c/8'", now + 51_000, p2)

        phone2.engine.fetch()
        val remainingResumes = phone2.store.transaction { queued(0, 100) }.filter { it.edit is SyncEdit.PutResume }
        assertTrue("Case 1 must drop phone2's stale Ch 8 waiting resume", remainingResumes.isEmpty())
        assertEquals(
            LibraryMirror.ADOPTED_HISTORY_ROW_ID,
            phone2.long("SELECT historyRowId FROM ${LibraryMirror.MIRRORED_RESUMES} WHERE novelId = ?", p2),
        )
        assertEquals("/c/11", phone2.text("SELECT chapterUrl FROM ${LibraryMirror.MIRRORED_RESUMES} WHERE novelId = ?", p2))
    }

    @Test fun offlineOpenAndFinishOfUnreadChapterFinishedElsewhereFollowsFurtherRemoteResume() = runBlocking {
        val now = System.currentTimeMillis() + 10_000L
        val phone = Device(deviceId = "dev_phone_fin")
        val other = Device(deviceId = "dev_other_fin")
        val pRow = phone.save(novel(1))
        for (c in 1..10) phone.save(chapter(pRow, c).copy(chapterNumber = c.toFloat()))
        phone.engine.sync()
        other.engine.sync()
        val oRow = other.long("SELECT id FROM novels WHERE url = '/n/1'")!!
        for (c in 1..10) other.save(chapter(oRow, c).copy(chapterNumber = c.toFloat()))
        other.engine.sync()

        // Other device finishes Ch 5 and moves on to Ch 8.
        other.exec("UPDATE chapters SET read = 1, readProgress = 1.0, firstReadAt = ? WHERE novelId = ? AND url = '/c/5'", now, oRow)
        other.open(oRow, "/c/8", now + 1_000)
        other.engine.sync()

        // Phone (offline, unaware) opens unread Ch 5 later and finishes it in the same offline session.
        phone.waitPastResume(service.getValue(RecordRef(RecordKind.RESUME, novelId(1))).hlc)
        phone.open(pRow, "/c/5", now + 50_000)
        phone.exec("UPDATE chapters SET read = 1, readProgress = 1.0, firstReadAt = ? WHERE novelId = ? AND url = '/c/5'", now + 51_000, pRow)

        // Sync pulls before pushing: markedReadAfterOpen keeps knownRead=false, so Case 1 drops Ch 5
        // and adopts Ch 8 instead of rolling Continue back to Ch 5.
        phone.engine.sync()
        other.engine.sync()
        assertEquals(
            LibraryMirror.ADOPTED_HISTORY_ROW_ID,
            phone.long("SELECT historyRowId FROM ${LibraryMirror.MIRRORED_RESUMES} WHERE novelId = ?", pRow),
        )
        assertEquals("/c/8", phone.text("SELECT chapterUrl FROM ${LibraryMirror.MIRRORED_RESUMES} WHERE novelId = ?", pRow))
        val serviceResume = service[RecordRef(RecordKind.RESUME, novelId(1))] as SyncRecord.Resume
        assertEquals(chapterId(1, 8), serviceResume.chapterId)
    }

    @Test fun laterRemoteResumeStillOlderThanLocalHistoryUpdatesAdoptedMarkerWithoutTouchingHistory() = runBlocking {
        val d = Device(deviceId = "dev_phone_adopt")
        val novelRow = d.save(novel(1))
        for (c in 1..12) d.save(chapter(novelRow, c).copy(chapterNumber = c.toFloat()))
        d.sent()

        // Local history is at T + 50_000 on Ch 5; Ch 8 (T + 10_000) was adopted over it.
        d.open(novelRow, "/c/5", T + 50_000)
        d.exec("DELETE FROM sync_changes")
        d.exec(
            "INSERT OR REPLACE INTO ${LibraryMirror.MIRRORED_RESUMES} " +
                "(novelId, historyRowId, chapterUrl, openedAt, previousOpenedAt, appliedLastReadAt, previousLastReadAt) " +
                "VALUES (?, ?, '/c/8', ?, NULL, NULL, NULL)",
            novelRow, LibraryMirror.ADOPTED_HISTORY_ROW_ID, T + 10_000,
        )

        // Another device moves on to Ch 10 at T + 20_000 (newer than adopted T + 10_000, still older than local T + 50_000).
        d.pull(SyncRecord.Resume(novelId(1), chapterId(1, 10), null, ++seq, Hlc(T + 20_000, 0, "dev_other")))
        assertEquals(
            LibraryMirror.ADOPTED_HISTORY_ROW_ID,
            d.long("SELECT historyRowId FROM ${LibraryMirror.MIRRORED_RESUMES} WHERE novelId = ?", novelRow),
        )
        assertEquals("/c/10", d.text("SELECT chapterUrl FROM ${LibraryMirror.MIRRORED_RESUMES} WHERE novelId = ?", novelRow))
        assertEquals(T + 20_000, d.long("SELECT openedAt FROM ${LibraryMirror.MIRRORED_RESUMES} WHERE novelId = ?", novelRow))
        // Local reading_history stays intact.
        assertEquals(
            "/c/5",
            d.text("SELECT chapterUrl FROM reading_history WHERE novelId = ? ORDER BY openedAt DESC, id DESC LIMIT 1", novelRow),
        )
        assertEquals(
            T + 50_000,
            d.long("SELECT openedAt FROM reading_history WHERE novelId = ? ORDER BY openedAt DESC, id DESC LIMIT 1", novelRow),
        )
    }

    private companion object {
        const val SOURCE = 17L
        const val DEVICE = "dev_a"

        const val HOUR = 3_600_000L

        /** A time of day in 2023. */
        const val T = 1_700_000_000_000L

        /** Before the app existed. */
        const val EARLY = 1_500_000_000_000L
        val STAMP = Hlc(T, 0, "dev_other")
    }
}
