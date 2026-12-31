package io.grimoire.app.data.sync

import io.grimoire.app.data.backup.BackupChapter
import io.grimoire.app.data.backup.mergeBackupChapter
import io.grimoire.app.data.backup.ofThisEdition
import io.grimoire.app.data.book.*
import io.grimoire.app.data.local.dao.REQUEST_READ
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.reading.sync.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.util.Random

/** Marks on phones that take another file of the same book: the last thing a reader did to a chapter counts. */
class SourceEditionMarksTest {
    private val clock = TestClock()
    private val service = SyncModelFuzzTest.ModelService(clock.now)
    private val url = "/tales"
    private val old = bookOf(story("Forest"), story("River"))
    private val next = bookOf(story("Preface"), story("Forest"), story("River"))
    private var seed = 771L
    private fun advance() { clock.now += 2000; service.nowMillis = clock.now }
    private inner class Phone(book: ParsedBook, remote: SyncRemote = service) {
        val app = LibraryInstall(remote, Random(++seed), Random(++seed), clock = clock)
        val novel = NovelEntity(sourceId = 7, url = url, title = "Book", favorite = true).let { it.copy(id = app.save(it)) }
        init { app.install(); take(book) }
        fun take(book: ParsedBook) { advance(); app.download(novel, book) }
        fun sync() { advance(); runBlocking { assertEquals(0, app.engine.sync().rejected) } }
        fun value(title: String, field: String = "read") = app.long(
            "SELECT $field FROM chapters JOIN source_chapter_identities k ON k.chapterId = chapters.id WHERE k.listed = 1 AND name = ?", title)
        fun mark(title: String, read: Boolean) {
            advance()
            val row = checkNotNull(value(title, "id"))
            val flag = if (read) 1L else 0L
            val changed = value(title) != flag
            val sql = app.database.sql
            val before = LibraryMirror.maxChangeId(sql)
            app.exec("UPDATE chapters SET read=?, firstReadAt=CASE WHEN ?=1 THEN COALESCE(firstReadAt,?) ELSE firstReadAt END WHERE id=?",
                flag, flag, clock.now, row)
            app.exec(REQUEST_READ.replace(Regex(":\\w+"), "?"), row, flag, clock.now)
            LibraryMirror.recordMarkAction(sql = sql, novelLocalId = novel.id, read = read, chapters = listOf(row to changed),
                changeStartId = before + 1, changeEndId = LibraryMirror.maxChangeId(sql), atMillis = clock.now, clock = clock)
        }
    }
    private fun settle(vararg phones: Phone) {
        repeat(4) { phones.forEach { it.sync() } }
        val before = service.seq
        phones.forEach { it.sync(); it.app.assertQuiet() }
        assertEquals("Repeated sends with no reader action", before, service.seq)
    }

    @Test fun aLaterManualUnreadMustSurviveAnOlderPhonesChangeOfEdition() {
        val a = Phone(old)
        val b = Phone(old)
        a.mark("Forest", true)
        settle(a, b)
        assertEquals(1L, b.value("Forest"))
        b.mark("Forest", false)
        b.sync()
        assertEquals(0L, b.value("Forest"))
        // A has not yet pulled the deliberate unread. Merely getting a file is not a new read.
        a.take(next)
        a.sync()
        b.sync()
        b.take(next)
        settle(b, a)
        assertEquals("No one read Forest again", listOf(0L, 0L), listOf(a.value("Forest"), b.value("Forest")))
    }

    /** The other order: the phone with the new file has sent the mark from its new address already. */
    @Test fun aLaterManualUnreadAfterTheOtherPhonesChangeOfEditionSurvivesToo() {
        val a = Phone(old)
        val b = Phone(old)
        a.mark("Forest", true)
        settle(a, b)
        a.take(next)
        settle(a)
        b.mark("Forest", false)
        settle(b, a)
        b.take(next)
        settle(b, a)
        assertEquals(listOf(0L, 0L), listOf(a.value("Forest"), b.value("Forest")))
    }

    /** Preface takes the address of Forest in the cloud, and with it the last record of what the reader did to Forest. */
    @Test fun aLaterUnreadCountsAlsoWhenAnotherChapterTookItsPlaceInTheCloud() {
        for (unreadFirst in listOf(true, false)) {
            val a = Phone(old)
            val b = Phone(old)
            a.mark("Forest", true)
            settle(a, b)
            if (unreadFirst) { b.mark("Forest", false); b.sync() }
            a.take(next)
            a.sync()
            if (!unreadFirst) { b.mark("Forest", false); b.sync() }
            a.mark("Preface", true)
            settle(a, b)
            b.take(next)
            settle(b, a)
            assertEquals("Unread first: $unreadFirst", listOf(1L, 0L, 1L, 0L), listOf(a, b).flatMap { listOf(it.value("Preface"), it.value("Forest")) })
        }
    }

    /** The same with a mark that still waited when the file changed: it goes out with its own time. */
    @Test fun aMarkThatWaitedThroughAChangeOfFileIsNoLaterThanItWas() {
        val a = Phone(old)
        val b = Phone(old)
        b.mark("River", true)
        settle(b, a)
        a.mark("Forest", true)
        b.mark("Forest", false)
        b.sync()
        a.take(next)
        settle(a, b)
        b.take(next)
        settle(b, a)
        for (phone in listOf(a, b)) assertEquals(listOf(0L, 0L, 1L), listOf("Preface", "Forest", "River").map { phone.value(it) })
    }

    @Test fun aBackupOfAnotherEditionMarksTheChapterOfThatName() {
        val phone = Phone(next)
        val rows = phone.app.database.sql.query("SELECT id, url, name, chapterNumber FROM chapters") {
            ChapterEntity(id = it.long(0)!!, novelId = 1, url = it.text(1)!!, name = it.text(2)!!, chapterNumber = it.double(3)!!.toFloat())
        }
        val forest = addressesOf(next).addresses[1]
        // From the edition before, where it was the first one. This one was known here by its number too.
        val mark = BackupChapter("$url/0", "Forest", chapterNumber = 1f, read = true, readProgress = 1f)
        val restored = ofThisEdition(phone.app.database.sql, 1, rows, listOf(mark)).single()
        assertEquals(forest, restored.url)
        val merged = mergeBackupChapter(restored, rows.single { it.url == restored.url }, 1)
        phone.app.exec("UPDATE chapters SET read = 1, readProgress = 1 WHERE id = ?", merged.id)
        for (book in listOf(old, next, old)) {
            phone.take(book)
            assertEquals(1L, phone.value("Forest"))
        }
        assertEquals(1L, phone.app.long("SELECT COUNT(*) FROM chapters WHERE name = 'Forest'"))
    }

    /** Three phones with three files: what one of them has can leave the cloud, and never the phone that made it. */
    @Test fun threePhonesWithThreeFilesComeToAnEndAndKeepTheirOwnMarks() {
        val a = Phone(next)
        val b = Phone(old)
        val c = Phone(bookOf(story("Introduction"), story("Forest")))
        settle(a, b, c)
        a.mark("Preface", true)
        a.sync()
        b.mark("Forest", true)
        b.sync()
        a.sync()
        c.mark("Forest", true)
        c.sync()
        settle(a, b, c)
        assertEquals(listOf(1L, 1L, 1L), listOf(a.value("Preface"), b.value("Forest"), c.value("Forest")))
    }

    @Test fun growingAtTheEndWithTwoNamesCannotConfuseOtherText() {
        val a = Phone(bookOf(story("Forest", "Pine trees"), story("River", "Small fish")).copy(
            listed = lazyOf(listOf(ListedChapter("Chapter 1", 0), ListedChapter("Chapter 2", 1)))))
        a.mark("Forest", true)
        a.take(bookOf(story("Preface", "New introduction"), story("Forest", "Big pine trees"), story("River", "Many small fish")).copy(
            listed = lazyOf(listOf(ListedChapter("Chapter 1", 0), ListedChapter("Chapter 2", 1), ListedChapter("Chapter 3", 2)))))
        assertEquals(listOf(0L, 1L, 0L), listOf("Preface", "Forest", "River").map { a.value(it) })
    }

    @Test fun anUnsentRecordOfARemovedChapterStaysOnItsPhone() {
        val a = Phone(old)
        a.sync()
        a.mark("Forest", true)
        assertTrue(a.app.edits().any { it is SyncEdit.PutChapterState && it.chapterTitle == "Forest" })
        a.take(bookOf(story("River")))
        assertEquals(1L, a.app.long("SELECT count(*) FROM chapters WHERE url LIKE 'absent:%' AND read=1"))
        a.sync()
        val sent = service.records.values.filterIsInstance<SyncRecord.ChapterState>()
        assertTrue("An absent row went to the service: $sent", sent.none { it.chapterTitle == "Forest" })
    }

    @Test fun manualMarkSurvivesAnInterruptedPullAndLeavesOnRecovery() {
        var offline = false
        val interrupt = object : SyncRemote by service {
            override suspend fun pull(deviceId: String, cursor: String?, limit: Int, blocks: Boolean): PullResponse {
                if (offline) throw SyncRemoteException(RemoteFailure.UNAVAILABLE)
                return service.pull(deviceId, cursor, limit, blocks)
            }
            override suspend fun pull(deviceId: String, cursor: String?, limit: Int) = pull(deviceId, cursor, limit, false)
        }
        val phone = Phone(old, interrupt)
        phone.sync()
        phone.mark("Forest", true)
        offline = true
        assertTrue(runCatching { phone.sync() }.exceptionOrNull() is SyncRemoteException)
        assertTrue(phone.app.edits().isNotEmpty())
        offline = false
        settle(phone)
        assertTrue(service.records.values.filterIsInstance<SyncRecord.ChapterState>().single().read)
    }

    @Test fun oppositeEditionsDoNotLoseAnExplicitUnreadOnASecondReplacement() {
        val a = Phone(next)
        val b = Phone(old)
        settle(a, b)
        a.mark("Preface", true)
        a.sync()
        b.mark("Forest", true)
        settle(b, a)
        b.take(next)
        settle(b, a)
        assertEquals(1L, b.value("Preface"))
        b.mark("Preface", false)
        settle(b, a)
        assertEquals(0L, a.value("Preface"))
        b.take(old)
        b.mark("Forest", false)
        settle(b, a)
        b.take(next)
        settle(b, a)
        for (phone in listOf(a,b)) {
            assertEquals(0L, phone.value("Preface"))
            assertEquals(0L, phone.value("Forest"))
        }
    }
}
