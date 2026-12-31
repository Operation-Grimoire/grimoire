package io.grimoire.app.data.sync

import io.grimoire.app.data.backup.BackupChapter
import io.grimoire.app.data.backup.RestoreOrigin
import io.grimoire.app.data.backup.restorable
import io.grimoire.app.data.libraryupdate.asStoredRow
import io.grimoire.app.data.local.ChapterCopy
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.reading.ContinueResets
import io.grimoire.reading.sync.*
import java.util.Random
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class ChapterExchangeTest {
    private val clock = TestClock()
    private val remote = StandInRemote().also { it.serverTime = clock.now; it.cursor = "c1.1.1" }
    private val fixture = LibraryInstall(remote, Random(1), Random(2), clock = clock)
    private val sql = fixture.database.sql
    private val id = SyncIds.novelId(9, "/book")
    private fun chapter(url: String) = SyncIds.chapterId(id, url)
    private val stamp = Hlc(clock.now, 2, "other")
    private fun setup(vararg urls: String) = with(fixture) {
        save(NovelEntity(sourceId = 9, url = "/book", title = "Book", favorite = true))
        for ((i, url) in urls.withIndex()) save(ChapterEntity(novelId = 1, url = url, name = "Chapter $i: Dawn", chapterNumber = i.toFloat()))
        install()
        sync { saveState(SyncState("owner", "here", cursor = "c1.1.1", fullResync = false)) }
        exec("DELETE FROM sync_changes")
    }

    private fun record(url: String, read: Boolean = true) =
        SyncRecord.ChapterState(chapter(url), id, url, read, clock.now - 100, ChapterProgress(.5), 1, stamp)

    private fun verify(url: String) = fixture.exec(
        "INSERT OR REPLACE INTO chapter_addresses VALUES(9,'/book',0,?,1,NULL,1,1,0,0,0)", url,
    )

    @Test fun alreadyQueuedMarksSurviveAListGapEvenInABookWithLocks() = with(fixture) {
        setup("one", "two", "three", "four")
        exec("UPDATE chapters SET locked=1 WHERE id=2")
        exec("UPDATE chapters SET read=1 WHERE id=3")
        val queued = queue().single()
        exec("DELETE FROM chapters WHERE id=3")
        kotlinx.coroutines.runBlocking { engine.sync() }
        assertEquals(listOf(queued.edit), remote.sent.map { it.edit })
        assertEquals(queued.hlc, remote.sent.single().hlc)
        assertEquals(0L, long("SELECT COUNT(*) FROM chapter_holds WHERE kind='OUT'"))
    }

    @Test fun aDoubtThatEndsWithAReplacementCannotReleaseThePreviousOwnersEdit() = with(fixture) {
        setup("one")
        verify("one")
        exec("UPDATE chapters SET read=1")
        assertTrue(queue().isEmpty())
        assertEquals("VERIFY", text("SELECT reason FROM chapter_holds WHERE kind='OUT'"))
        exec("DELETE FROM chapters")
        exec("UPDATE chapter_addresses SET verifying=0")
        save(ChapterEntity(novelId = 1, url = "one", name = "Another chapter"))
        assertTrue(queue().isEmpty())
        assertEquals("DISPLACED", text("SELECT reason FROM chapter_holds WHERE kind='OUT'"))
        assertEquals(0L, long("SELECT read FROM chapters"))
    }

    @Test fun onlyTheSameUndisputedChapterCanRecoverAPreviousClaim() = with(fixture) {
        setup("same", "title", "number", "doubt", "lock")
        exec("UPDATE chapters SET locked=1 WHERE id=5")
        val book = NovelEntity(id = 1, sourceId = 9, url = "/book", title = "Book")
        val old = listOf("same", "title", "number", "doubt").mapIndexed { i, url ->
            ChapterEntity(id = i + 1L, novelId = 1, url = url, name = "Chapter $i: Dawn", chapterNumber = i.toFloat())
        }
        sync {
            for (c in old) put(record(c.url).copy(chapterTitle = c.name, chapterNumber = c.chapterNumber.toDouble()), 1)
        }
        assertEquals(4L, long("SELECT COUNT(*) FROM chapters WHERE read AND readProgress=.5"))
        verify("doubt")
        exec("UPDATE chapter_addresses SET verifying=0")
        val ledger = ExchangeBook.read(sql, 1)!!.ledger
        checkReturningChapters(sql, book, ledger, old, emptyList())
        exec("DELETE FROM chapters WHERE id<=4")
        assertEquals(3L, long("SELECT COUNT(*) FROM chapter_holds WHERE kind='MISSING'"))
        val fresh = listOf(old[0], old[1].copy(name = "Noon"), old[2].copy(chapterNumber = 8f), old[3])
        checkReturningChapters(sql, book, ledger, emptyList(), fresh.map { it.asStoredRow() })
        for (row in fresh) save(row.copy(id = 0))
        assertEquals(0L, long("SELECT COUNT(*) FROM chapter_holds WHERE kind='MISSING'"))
        val sent = edits()
        assertEquals(emptyList<SyncEdit>(), sent)
        assertEquals(listOf("same"), sql.query("SELECT url FROM chapters WHERE read OR readProgress>0") { it.text(0) })
        assertEquals(1L, long("SELECT COUNT(*) FROM chapters WHERE read AND readProgress=.5"))
    }

    @Test fun anUnlabelledAccountClaimGetsOnlyItsLabelBackAfterAGap() = with(fixture) {
        setup("same", "lock")
        exec("UPDATE chapters SET locked=1 WHERE id=2")
        sync { put(record("same"), 1) }
        val book = NovelEntity(id = 1, sourceId = 9, url = "/book", title = "Book")
        val old = ChapterEntity(id = 1, novelId = 1, url = "same", name = "Chapter 0: Dawn", chapterNumber = 0f)
        val ledger = ExchangeBook.read(sql, 1)!!.ledger
        checkReturningChapters(sql, book, ledger, listOf(old), emptyList())
        exec("DELETE FROM chapters WHERE id=1")
        checkReturningChapters(sql, book, ledger, emptyList(), listOf(old.asStoredRow()))
        save(old.copy(id = 0))
        val label = SyncEdit.PutChapterState(chapter("same"), id, "same", chapterTitle = old.name, chapterNumber = 0.0)
        assertEquals(listOf(label), edits())
        assertEquals(1L, long("SELECT COUNT(*) FROM chapters WHERE read AND readProgress=.5"))
    }

    @Test fun interleavedPullsClassifyEachBookOncePerPage() = with(fixture) {
        setup()
        for (book in 2L..16L) save(NovelEntity(sourceId = 9, url = "/$book", title = "Book $book"))
        sync {
            val page = ChapterOutbox(sql, this)
            val first = (1L..16L).associateWith { checkNotNull(page.pullBook(it)) }
            repeat(3) { for ((id, snapshot) in first) assertSame(snapshot, page.pullBook(id)) }
        }
    }

    @Test fun onlyEligibleMembersOfAPreviouslyQueuedFallbackReachTheService() = with(fixture) {
        setup("a", "gate", "gate", "z")
        val marks = SyncEdit.PutChapterMarks(id, false, ReadCause.BULK,
            chapters = listOf("a", "gate", "z").map { ChapterMark(it) })
        sync {
            replace(enqueue(marks, stamp, null).copy(fallback = true))
            enqueue(marks.copy(chapters = listOf(ChapterMark("gate"))), stamp.copy(counter = 3), null)
        }
        kotlinx.coroutines.runBlocking { engine.sync() }
        assertEquals(listOf("a", "z"), remote.sent.map { (it.edit as SyncEdit.PutChapterState).chapterUrl })
        assertTrue(remote.sent.all { it.hlc == stamp })
        assertEquals(2L, long("SELECT COUNT(*) FROM chapter_holds WHERE kind='OUT'"))
    }

    @Test fun expiredUnchangedRequestsAreDroppedAndLaterMarksDoNotEraseAnEarlierDate() = with(fixture) {
        setup("a", "b")
        verify("a")
        verify("b")
        val marks = SyncEdit.PutChapterMarks(id, false, ReadCause.BULK, chapters = listOf(ChapterMark("a")))
        val first = SyncEdit.PutChapterState(chapter("b"), id, "b", ReadIntent(true, ReadCause.EXPLICIT),
            firstReadAt = clock.now - 1000, progress = ChapterProgress(.5))
        val later = first.copy(read = ReadIntent(false, ReadCause.EXPLICIT), firstReadAt = null, progress = null)
        sync {
            val entries = listOf(
                enqueue(marks, stamp, null, clock.now, "1", "*"),
                enqueue(first, stamp, null, clock.now),
                enqueue(later, stamp.copy(counter = 3), null, clock.now),
            )
            assertTrue(recheckChapters(entries))
            assertTrue(queued(0, 5).isEmpty())
            saveState(state()!!.copy(cursor = "c1.2.1"))
        }
        exec("UPDATE chapter_addresses SET verifying=0")
        assertEquals(listOf(first.copy(read = null), later), edits())
        assertEquals(0L, long("SELECT COUNT(*) FROM chapter_holds WHERE kind='OUT'"))
    }

    @Test fun aNewerLocalMarkAndScrollSupersedeOnlyThoseFieldsBeforeCollection() = with(fixture) {
        setup("a")
        verify("a")
        exec("UPDATE chapters SET read=1, firstReadAt=?, readProgress=.8 WHERE id=1", clock.now - 500)
        assertTrue(queue().isEmpty())
        clock.now += 2000
        exec("UPDATE chapters SET read=0, readProgress=.25 WHERE id=1")
        exec("UPDATE chapter_addresses SET verifying=0")
        val sent = edits().filterIsInstance<SyncEdit.PutChapterState>()
        assertTrue(sent.none { it.read?.read == true || it.progress?.fraction == .8 })
        assertTrue(sent.any { it.firstReadAt == clock.now - 2500 })
        assertTrue(sent.any { it.progress?.fraction == .25 })
    }

    @Test fun threeRowsNeverShareAMarkAPlaceOrAReset() = with(fixture) {
        setup("/gate", "/gate", "/gate", "/safe")
        exec("UPDATE chapters SET read=1 WHERE id=2")
        exec("UPDATE chapters SET readProgress=.25 WHERE id=3")
        open(1, "/gate", clock.now)
        assertTrue(edits().isEmpty())
        sync { put(record("/gate"), 1) }
        assertEquals(1L, long("SELECT COUNT(*) FROM chapters WHERE read"))
        assertEquals(2L, long("SELECT id FROM chapters WHERE read"))
        assertEquals(3L, long("SELECT id FROM chapters WHERE readProgress=.25"))
        assertEquals(0L, long("SELECT COUNT(*) FROM chapters WHERE firstReadAt IS NOT NULL"))
        sync { put(record("/gate", false), 1) }
        assertNull(ContinueResets.times(sql, 1, 9, "/book", hasLocalResets = false).markedAt)
        sync { remove(record("/gate").ref) }
        assertEquals(2L, long("SELECT id FROM chapters WHERE read"))
        assertEquals(3L, long("SELECT id FROM chapters WHERE readProgress=.25"))
        assertTrue(edits().isEmpty())
        assertEquals("SHARED", text("SELECT permanent FROM chapter_addresses WHERE url='/gate'"))
    }

    @Test fun resumeIsResolvedWithoutAChapterStateAndAnUnsafeSuccessorCannotClearIt() = with(fixture) {
        setup("/safe", "/gate", "/gate")
        val safe = SyncRecord.Resume(id, chapter("/safe"), seq = 1, hlc = stamp)
        sync { put(safe, 1) }
        assertEquals(1L, long("SELECT chapterId FROM reading_history"))
        val shared = safe.copy(chapterId = chapter("/gate"), seq = 2, hlc = stamp.copy(wallMillis = clock.now + 50))
        sync { put(shared, 1) }
        assertEquals(shared, SyncRecords(sql).resume(id))
        assertEquals("/safe", text("SELECT chapterUrl FROM reading_history"))
        sync { remove(shared.ref) }
        assertEquals("/safe", text("SELECT chapterUrl FROM reading_history"))
    }

    @Test fun splitThenReleasePreservesRefusalAndRemapsRequestsWithoutTouchingAFrozenSlice() = with(fixture) {
        setup("a", "b", "c", "d")
        verify("b")
        verify("d")
        val marks = SyncEdit.PutChapterMarks(id, false, ReadCause.BULK, chapters = listOf("a","b","c","d").map { ChapterMark(it) })
        val original = sync {
            val entry = enqueue(marks, stamp, stamp.copy(counter = 1), clock.now, "1", "1-2")
                .copy(rejection = Rejection.OTHER, rejectionDetail = "why", rejectionQuotaCode = "limit", fallback = true)
            replace(entry)
            val frozen = enqueue(marks, stamp, null).copy(batch = "token", batchStart = 1, batchSize = 2, fallback = true)
            replace(frozen)
            assertTrue(recheckChapters(listOf(entry, frozen)))
            val (safe, same) = queued(0, 10)
            assertEquals(frozen, same)
            assertEquals("1", safe.unchangedIndices)
            assertEquals(listOf("a", "c"), (safe.edit as SyncEdit.PutChapterMarks).chapters.map { it.chapterUrl })
            entry
        }
        assertEquals(2L, long("SELECT COUNT(*) FROM chapter_holds WHERE kind='OUT'"))
        exec("UPDATE chapter_addresses SET verifying=0")
        val released = queue().drop(2)
        assertEquals(2, released.size)
        for ((i, item) in released.withIndex()) {
            assertEquals(original.copy(
                position = item.position, edit = marks.copy(chapters = listOf(marks.chapters[1 + 2 * i])),
                unchangedIndices = if (i == 0) "*" else null, requestEpoch = if (i == 0) "1" else null,
            ), item)
        }
        assertEquals(0L, long("SELECT COUNT(*) FROM chapter_holds"))
    }

    @Test fun confirmedOwnerGetsItsEditOnceButNeverItsPredecessors() = with(fixture) {
        setup("/moving")
        verify("/moving")
        exec("UPDATE chapters SET read=1 WHERE id=1")
        assertTrue(queue().isEmpty())
        val held = decodeHeldChapter(text("SELECT payload FROM chapter_holds WHERE kind='OUT'")!!)
        exec("UPDATE chapter_addresses SET verifying=0")
        assertEquals(held, queue().single().copy(position=0))
        assertEquals(1, queue().size)
        exec("INSERT OR REPLACE INTO sync_mirrored_resumes(novelId,historyRowId,chapterUrl,openedAt) VALUES(1,-1,'/moving',1)")
        detachChapters(sql, 1, 9, "/book", setOf("/moving"))
        assertEquals(0L, long("SELECT COUNT(*) FROM sync_mirrored_resumes"))
        exec("DELETE FROM chapters")
        save(ChapterEntity(novelId=1, url="/moving", name="New"))
        sync { assertTrue(recheckChapters(queued(0, 10))) }
        assertTrue(queue().isEmpty())
        assertEquals("DISPLACED", text("SELECT reason FROM chapter_holds WHERE kind='OUT'"))
        sync { put(record("/moving").copy(hlc = held.hlc), 1) }
        assertEquals(0L, long("SELECT read FROM chapters"))
        // A follow-up pull reporting no record must not clear the replacement's local state.
        exec("UPDATE chapters SET read=1,readProgress=.2")
        exec("DELETE FROM sync_changes")
        sync { chapterAbsent(id, chapter("/moving"), "/moving") }
        assertEquals(1L, long("SELECT COUNT(*) FROM chapters WHERE read AND readProgress=.2"))
    }

    @Test fun verifyRechecksIncomingLabelsWithoutEchoAndSignOutClearsOnlyAccountValues() = with(fixture) {
        setup("a")
        verify("a")
        sync { put(record("a").copy(chapterTitle = "Other", chapterNumber = 3.0), 1) }
        assertEquals(0L, long("SELECT read FROM chapters"))
        exec("UPDATE chapter_addresses SET verifying=0")
        assertTrue(queue().isEmpty())
        assertEquals(0L, long("SELECT read FROM chapters"))
        exec("UPDATE chapters SET chapterNumber=3")
        assertTrue(queue().isEmpty())
        assertEquals(1L, long("SELECT read FROM chapters"))
        verify("a")
        exec("UPDATE chapters SET read=0")
        assertTrue(queue().isEmpty())
        uninstall()
        assertEquals(0L, long("SELECT COUNT(*) FROM chapter_holds WHERE account IS NOT NULL"))
        assertEquals(1L, long("SELECT verifying FROM chapter_addresses WHERE url='a'"))
    }

    @Test fun freshRestoreAcceptsMissingOwnersButKeepsEveryRepeatedPrivateMemberOnce() = with(fixture) {
        setup()
        val raw = listOf(
            BackupChapter("/new", "Keep", read = true, privateMark = 2, firstReadAt = 44),
            BackupChapter("/gate", "One", read = true, privateMark = 1),
            BackupChapter("/gate", "Two", readProgress = .25f, privatePlace = true),
            BackupChapter("#", "Three", read = true),
        )
        repeat(2) {
            val safe = ExchangeBook.read(sql, 1)!!.restorable(sql, raw, RestoreOrigin("file-$it", it))
            assertEquals(listOf(raw.first()), safe)
        }
        assertEquals(3L, long("SELECT COUNT(*) FROM chapter_holds WHERE kind='COPY'"))
        val copies = sql.query("SELECT payload FROM chapter_holds WHERE privateValue ORDER BY id") {
            Json.decodeFromString<ChapterCopy>(it.text(0)!!)
        }
        assertEquals(listOf("One","Two"), copies.map { it.name })
        assertTrue(copies.first().mark && copies.first().read)
        assertTrue(copies.last().place && !copies.last().mark)
    }

    @Test fun identicalUnreadSiblingsKeepTheirMultiplicityAcrossFiles() = with(fixture) {
        setup()
        val unread = BackupChapter("/gate", "One", read = false, privateMark = 1)
        val book = ExchangeBook.read(sql, 1)!!
        repeat(3) {
            val seen = mutableMapOf<String, Int>()
            val a = RestoreOrigin("file-$it", 1, setOf("/gate"), occurrences = seen)
            val b = a.copy(index = 4)
            assertTrue(book.restorable(sql, listOf(unread), a).isEmpty())
            assertTrue(book.restorable(sql, listOf(unread), b).isEmpty())
            val rows = sql.query("SELECT payload FROM chapter_holds WHERE kind='COPY'") { row ->
                Json.decodeFromString<ChapterCopy>(row.text(0)!!)
            }
            assertEquals(2, rows.size)
            assertTrue(rows.all { copy -> copy.mark && !copy.read && !copy.place })
        }
    }
}
