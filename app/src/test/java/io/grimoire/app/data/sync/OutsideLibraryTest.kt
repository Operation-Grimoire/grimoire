package io.grimoire.app.data.sync

import io.grimoire.app.data.backup.BackupChapter
import io.grimoire.app.data.backup.restoreChapters
import io.grimoire.app.data.local.dao.ChapterDao
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.reading.sync.EditResult
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.PullResponse
import io.grimoire.reading.sync.PushResponse
import io.grimoire.reading.sync.RecordKind
import io.grimoire.reading.sync.RecordRef
import io.grimoire.reading.sync.StampedEdit
import io.grimoire.reading.sync.SyncDevice
import io.grimoire.reading.sync.SyncEdit
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.SyncRemote
import io.grimoire.reading.sync.SyncState
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import java.lang.reflect.Proxy
import java.util.Random

/**
 * What a phone says of the chapters it read while their book was outside the library, edit by edit and with their times.
 * The places that result on two devices are in `continue-sync-vectors-outside.json`.
 */
class OutsideLibraryTest {
    private val start = 1_767_225_600_000L
    private val service = Service()
    private val readers = ArrayList<Reader>()

    /** The last writer of each field wins. */
    private inner class Service : SyncRemote {
        var now = start
        val sent = ArrayList<Pair<String, StampedEdit>>()
        val records = LinkedHashMap<RecordRef, SyncRecord>()
        private val stamps = HashMap<Pair<RecordRef, String>, Hlc>()
        private var seq = 0L

        /** Another account. */
        fun clear() {
            now = start
            sent.clear()
            records.clear()
            stamps.clear()
        }

        private fun wins(ref: RecordRef, field: String, hlc: Hlc): Boolean =
            (stamps[ref to field]?.let { it > hlc } != true).also { if (it) stamps[ref to field] = hlc }

        private fun take(edit: SyncEdit, hlc: Hlc): SyncRecord {
            val ref = edit.target
            val old = records[ref]
            val latest = maxOf(old?.hlc ?: hlc, hlc)
            return when (edit) {
                is SyncEdit.PutNovel -> {
                    val was = old as? SyncRecord.Novel ?: SyncRecord.Novel(edit.novelId, edit.sourceId, edit.novelUrl, false, 0, seq = 0, hlc = hlc)
                    was.copy(
                        inLibrary = edit.membership?.inLibrary ?: was.inLibrary,
                        membershipRevision = was.membershipRevision + if (edit.membership != null) 1 else 0,
                        snapshot = edit.snapshot ?: was.snapshot, seq = ++seq, hlc = latest,
                    )
                }
                is SyncEdit.PutChapterState -> {
                    val was = old as? SyncRecord.ChapterState ?: SyncRecord.ChapterState(edit.chapterId, edit.novelId, edit.chapterUrl, false, seq = 0, hlc = hlc)
                    was.copy(
                        read = edit.read?.takeIf { wins(ref, "read", hlc) }?.read ?: was.read,
                        progress = edit.progress?.takeIf { wins(ref, "progress", hlc) } ?: was.progress,
                        firstReadAt = listOfNotNull(was.firstReadAt, edit.firstReadAt).minOrNull(),
                        chapterTitle = edit.chapterTitle ?: was.chapterTitle, chapterNumber = edit.chapterNumber ?: was.chapterNumber,
                        seq = ++seq, hlc = latest,
                    )
                }
                is SyncEdit.PutResume ->
                    if (old != null && !wins(ref, "resume", hlc)) old
                    else SyncRecord.Resume(edit.novelId, edit.chapterId, edit.anchor, ++seq, hlc, edit.chapterTitle, edit.chapterNumber)
                else -> error("Not part of these tests: $edit")
            }.also { records[ref] = it }
        }

        override suspend fun register(deviceId: String, device: SyncDevice) = Unit

        override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>): PushResponse {
            sent += edits.map { deviceId to it }
            return PushResponse(edits.map { EditResult.Accepted(EditResult.Outcome.APPLIED, take(it.edit, it.hlc)) }, now)
        }

        override suspend fun pull(deviceId: String, cursor: String?, limit: Int): PullResponse {
            val after = cursor?.toLong() ?: 0
            return PullResponse(records.values.filter { it.seq > after }.sortedBy { it.seq }, seq.toString(), true, now)
        }
    }

    /** A device whose clock runs [ahead] of the service's. */
    private inner class Reader(val id: String, val ahead: Long = 0, val clock: TestClock = TestClock(1_767_225_600_000L + ahead)) :
        LibraryInstall(service, Random(id.length.toLong()), Random(id.length + 1L), clock = clock) {
        init {
            readers += this
            install()
            sync { saveState(SyncState("owner", id)) }
        }

        val novel get() = long("SELECT id FROM novels WHERE url = '/n/1'")!!

        fun syncs() = runBlocking { engine.sync() }
        fun collects() = sync { }
        fun library(yes: Boolean) = exec("UPDATE novels SET favorite = ? WHERE id = ?", if (yes) 1L else 0L, novel)
        fun moves(c: Int, place: Double) = exec("UPDATE chapters SET readProgress = ? WHERE url = '/c/$c'", place)

        fun reads(c: Int, place: Double) {
            open(novel, "/c/$c", clock.now)
            moves(c, place)
        }

        fun finishes(c: Int) = exec("UPDATE chapters SET read = 1, readProgress = 1, firstReadAt = ? WHERE url = '/c/$c'", clock.now / 1000 * 1000)

        fun marksUnread(c: Int) {
            exec("UPDATE chapters SET read = 0, readProgress = 0 WHERE url = '/c/$c'")
            exec("INSERT INTO read_requests (chapterId, read, at) SELECT id, 0, ? FROM chapters WHERE url = '/c/$c'", clock.now)
        }

        fun shows(c: Int): Pair<Boolean, Double> =
            database.sql.query("SELECT read, readProgress FROM chapters WHERE url = '/c/$c'") { (it.long(0) == 1L) to it.double(1)!! }.single()

        fun restores(vararg backup: BackupChapter) = runBlocking {
            // Only Room's calls are replaced: the merge, the triggers and the tables are the app's own.
            val dao = Proxy.newProxyInstance(ChapterDao::class.java.classLoader, arrayOf(ChapterDao::class.java)) { _, method, args ->
                when (method.name) {
                    "getChaptersOnce" -> database.sql.query("SELECT id, url, name, chapterNumber, read, readProgress, firstReadAt FROM chapters ORDER BY id") {
                        ChapterEntity(
                            id = it.long(0)!!, novelId = novel, url = it.text(1)!!, name = it.text(2)!!, chapterNumber = it.double(3)!!.toFloat(),
                            read = it.long(4) == 1L, readProgress = it.double(5)!!.toFloat(), firstReadAt = it.long(6),
                        )
                    }
                    "restoreChapters", "upsertAll" -> (args[0] as List<*>).forEach { save(it as ChapterEntity) }
                    else -> error(method.name)
                }
            } as ChapterDao
            database.transaction { dao.restoreChapters(database.support, novel, backup.toList()) }
        }

        /** Each edit of a chapter this device has sent since the book left, with its time in seconds after the start. */
        fun said(): List<String> = service.sent.drop(before).filter { it.first == id }.mapNotNull { (_, sent) ->
            val edit = sent.edit as? SyncEdit.PutChapterState ?: return@mapNotNull null
            listOfNotNull(
                edit.chapterUrl, edit.read?.let { if (it.read) "read" else "unread" }, edit.firstReadAt?.let { "first ${seconds(it)}" },
                edit.progress?.let { "place ${it.fraction}" }, "at ${seconds(sent.hlc.wallMillis)}",
            ).joinToString(" ")
        }
    }

    private var before = 0

    private fun seconds(at: Long) = (at - start) / 1000.0

    private fun at(second: Int) {
        service.now = start + second * 1000L
        for (reader in readers) reader.clock.now = service.now + reader.ahead
    }

    private fun account(c: Int): Pair<Boolean, Double?> = (service.records[
        RecordRef(RecordKind.CHAPTER_STATE, SyncIds.chapterId(SyncIds.novelId(17, "/n/1"), "/c/$c")),
    ] as SyncRecord.ChapterState).let { it.read to it.progress?.fraction }

    /** Chapters 3 and 4 stand at 0.25 everywhere, and the book has left the library of both devices, unless it [stays]. */
    private fun devices(ahead: Long = 0, stays: Boolean = false): Pair<Reader, Reader> {
        val computer = Reader("dev_computer")
        val phone = Reader("dev_phone", ahead)
        computer.save(NovelEntity(sourceId = 17, url = "/n/1", title = "One", favorite = true))
        for (device in listOf(computer, phone)) {
            device.syncs()
            for (c in 1..5) device.save(ChapterEntity(novelId = device.novel, url = "/c/$c", name = "Chapter $c", chapterNumber = c.toFloat()))
        }
        at(1)
        for (c in 3..4) phone.reads(c, 0.25)
        for (device in listOf(phone, computer, phone)) device.syncs()
        if (!stays) {
            at(10)
            phone.library(false)
            for (device in listOf(phone, computer)) device.syncs()
        }
        before = service.sent.size
        return computer to phone
    }

    /**
     * The [phone] has sent [said] and nothing else of the chapters, also once all have heard of everything. A further sync
     * sends nothing then, and the devices show what the account has.
     */
    private fun settled(phone: Reader, said: List<String>, vararg chapters: Pair<Int, Pair<Boolean, Double>>) {
        assertEquals(said.sorted(), phone.said().sorted())
        val second = ((service.now - start) / 1000).toInt()
        at(second + 30)
        repeat(2) { readers.forEach { it.syncs() } }
        val sent = service.sent.size
        at(second + 40)
        readers.forEach { it.syncs() }
        assertEquals("sent by an idle sync", emptyList<Any>(), service.sent.drop(sent))
        assertEquals("after settling", said.sorted(), phone.said().sorted())
        for ((c, state) in chapters) {
            assertEquals("chapter $c in the account", state, account(c))
            for (reader in readers) assertEquals("chapter $c on ${reader.id}", state, reader.shows(c))
        }
    }

    @After fun close() {
        readers.forEach { it.database.close() }
        readers.clear()
        service.clear()
    }

    @Test fun aPlaceIsSaidOnceWithItsOwnTime() {
        val (_, phone) = devices()
        at(20)
        phone.reads(3, 0.75)
        // What is read in Incognito is not said, also not while it waits.
        phone.exec("INSERT INTO sync_incognito (id) VALUES (1)")
        phone.moves(4, 0.5)
        phone.exec("DELETE FROM sync_incognito")
        at(30)
        phone.library(true)
        phone.syncs()
        settled(phone, listOf("/c/3 place 0.75 at 20.0"), 3 to (false to 0.75))
        assertEquals(false to 0.25, account(4))
    }

    @Test fun aFinishIsSaidOnceWithItsDateAndPlace() {
        val (_, phone) = devices()
        at(20)
        phone.reads(3, 0.75)
        phone.reads(4, 0.75)
        at(25)
        phone.finishes(3)
        phone.finishes(4)
        at(27)
        phone.moves(4, 0.5)
        at(30)
        phone.library(true)
        phone.syncs()
        val said = listOf("/c/3 read first 25.0 place 1.0 at 25.0", "/c/4 read first 25.0 at 25.0", "/c/4 place 0.5 at 27.0")
        settled(phone, said, 3 to (true to 1.0), 4 to (true to 0.5))
    }

    @Test fun restoringABackupIsNoReading() {
        val (_, phone) = devices()
        at(20)
        phone.reads(4, 0.5)
        at(25)
        phone.restores(
            BackupChapter("/c/3", "Chapter 3", chapterNumber = 3f, readProgress = 0.75f),
            BackupChapter("/c/4", "Chapter 4", chapterNumber = 4f, readProgress = 0.125f),
        )
        assertEquals(0.75, phone.shows(3).second, 0.0)
        at(30)
        phone.library(true)
        phone.syncs()
        settled(phone, listOf("/c/4 place 0.5 at 20.0"), 3 to (false to 0.25), 4 to (false to 0.5))
    }

    @Test fun aPlaceFromABackupIsNotKeptWhenTheBookLeavesBeforeItWasSent() {
        val (_, phone) = devices(stays = true)
        at(20)
        phone.moves(4, 0.5)
        phone.restores(BackupChapter("/c/3", "Chapter 3", chapterNumber = 3f, readProgress = 0.75f))
        at(21)
        phone.library(false)
        phone.syncs()
        at(30)
        phone.library(true)
        phone.syncs()
        settled(phone, listOf("/c/4 place 0.5 at 20.0"), 3 to (false to 0.25), 4 to (false to 0.5))
    }

    /** The clock of the phone runs 90 seconds ahead, and it knows that. */
    @Test fun aFinishOnAFastPhoneDoesNotWinOverALaterUnread() {
        val (computer, phone) = devices(ahead = 90_000)
        at(20)
        phone.finishes(3)
        at(21)
        computer.library(true)
        computer.collects()
        computer.finishes(3)
        computer.collects()
        at(23)
        computer.marksUnread(3)
        computer.collects()
        // The phone decides what it says before it can hear of that.
        at(25)
        phone.library(true)
        phone.collects()
        computer.syncs()
        at(26)
        phone.syncs()
        settled(phone, listOf("/c/3 read first 20.0 place 1.0 at 20.0"), 3 to (false to 0.0))
    }

    /** The clock of the phone runs 90 seconds behind, and the date it has is the computer's. */
    @Test fun aFinishTheAccountKnowsIsNoNewOneOnASlowPhone() {
        val (computer, phone) = devices(ahead = -90_000, stays = true)
        at(5)
        computer.finishes(3)
        for (device in listOf(computer, phone)) device.syncs()
        at(10)
        phone.library(false)
        for (device in listOf(phone, computer)) device.syncs()
        before = service.sent.size
        at(13)
        computer.library(true)
        computer.collects()
        at(30)
        computer.marksUnread(3)
        computer.syncs()
        at(32)
        computer.library(false)
        computer.syncs()
        phone.syncs()
        assertEquals("the phone still shows it as finished", true to 1.0, phone.shows(3))
        at(180)
        phone.reads(3, 0.5)
        at(190)
        phone.library(true)
        phone.syncs()
        settled(phone, listOf("/c/3 place 0.5 at 180.0"), 3 to (false to 0.5))
    }

    /** Its end is kept too, unless the phone had not heard of the finish when the book came back: then its own place is later. */
    @Test fun aChapterFinishedElsewhereStaysFinishedInWhateverOrderItIsHeardOf() {
        for (heard in listOf(true, false)) {
            val (computer, phone) = devices()
            at(13)
            computer.library(true)
            computer.collects()
            at(15)
            computer.finishes(3)
            computer.syncs()
            at(20)
            phone.reads(3, 0.75)
            phone.reads(4, 0.75)
            at(30)
            // The book comes back with the sync that brings the finish, or here before it.
            if (!heard) {
                phone.library(true)
                phone.collects()
            }
            repeat(2) { phone.syncs() }
            val said = listOfNotNull("/c/3 place 0.75 at 20.0".takeUnless { heard }, "/c/4 place 0.75 at 20.0")
            settled(phone, said, 3 to (true to if (heard) 1.0 else 0.75), 4 to (false to 0.75))
            close()
        }
    }

    @Test fun aMoveInTheLibraryAfterwardsDoesNotDropTheFinish() {
        for (unread in listOf(false, true)) {
            val (computer, phone) = devices()
            at(19)
            phone.reads(3, 0.75)
            at(20)
            phone.finishes(3)
            if (unread) {
                at(21)
                computer.library(true)
                computer.collects()
                computer.finishes(3)
                computer.collects()
                at(25)
                computer.marksUnread(3)
                computer.collects()
            }
            at(30)
            phone.library(true)
            at(31)
            phone.moves(3, 0.5)
            phone.collects()
            if (unread) computer.syncs()
            phone.syncs()
            settled(phone, listOf("/c/3 read first 20.0 at 20.0", "/c/3 place 0.5 at 31.0"), 3 to (!unread to 0.5))
            close()
        }
    }

    @Test fun aPlaceFromWhileSignedOutDoesNotGetTheTimeOfAnEarlierMove() {
        val (_, phone) = devices()
        at(20)
        phone.reads(3, 0.5)
        phone.reads(4, 0.5)
        at(21)
        phone.uninstall()
        at(25)
        phone.reads(3, 0.75)
        at(28)
        // The same installation and account again.
        LibraryMirror.rememberRemovedNovels(phone.database.sql)
        phone.install()
        phone.syncs()
        at(30)
        phone.library(true)
        phone.syncs()
        settled(phone, listOf("/c/4 place 0.5 at 20.0"), 3 to (false to 0.25), 4 to (false to 0.5))
    }
}
