package io.grimoire.app.data.sync

import io.grimoire.app.data.local.dao.REQUEST_READ
import io.grimoire.app.data.local.entity.CategoryEntity
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.reading.ActiveReaderTracker
import io.grimoire.app.ui.screen.reader.ContinuedOpening
import io.grimoire.reading.place.PlaceOffer
import io.grimoire.reading.place.PlaceRule
import io.grimoire.reading.sync.Choice
import io.grimoire.reading.sync.EditResult
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.PullResponse
import io.grimoire.reading.sync.PushResponse
import io.grimoire.reading.sync.RecordRef
import io.grimoire.reading.sync.RemoteFailure
import io.grimoire.reading.sync.SqlSyncStore
import io.grimoire.reading.sync.StampedEdit
import io.grimoire.reading.sync.SyncDevice
import io.grimoire.reading.sync.SyncEdit
import io.grimoire.reading.sync.SyncEngine
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.SyncRemote
import io.grimoire.reading.sync.SyncRemoteException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/**
 * The case table of docs/sync.md, "Reading places", and marks that are asked for, on the app's own
 * tables: whole installs with their engines, against one account where the newest edit of each field wins.
 */
class ReadingPlacesTest {
    /** The time of the service and of both devices. */
    private val clock = TestClock()

    // Two moments in a test are never the same one: each device judges the service's time by when an
    // answer came, and answers are on their way for less than this.
    private fun tick() { clock.now += 25 }

    private var way = 0L

    /** The service's time in an answer. Each answer is on its way for another time, as on a network. */
    private fun answered(): Long = clock.now.also {
        way = (way + 7) % 20
        clock.now += way
    }

    /** The service's rule for the fields these tests use. The time of a record is that of its latest change. */
    private inner class Account : SyncRemote {
        val records = LinkedHashMap<RecordRef, SyncRecord>()
        private val stamps = HashMap<Pair<RecordRef, String>, Hlc>()
        private var seq = 0L
        private var epoch = 1
        private var tooOld = 0L
        var offline = false
        var edits = 0

        private fun newer(ref: RecordRef, field: String, hlc: Hlc): Boolean =
            (stamps[ref to field]?.let { it < hlc } != false).also { if (it) stamps[ref to field] = hlc }

        private fun apply(edit: SyncEdit, hlc: Hlc): SyncRecord {
            val ref = edit.target
            val old = records[ref]
            val latest = listOfNotNull(old?.hlc, hlc).max()
            val record = when (edit) {
                is SyncEdit.PutNovel -> ((old as? SyncRecord.Novel) ?: SyncRecord.Novel(edit.novelId, edit.sourceId, edit.novelUrl, false, 0, seq = 0, hlc = hlc))
                    .let {
                        it.copy(
                            inLibrary = edit.membership?.inLibrary ?: it.inLibrary,
                            snapshot = edit.snapshot ?: it.snapshot,
                            categoryId = when (val c = edit.category) {
                                is Choice.Set -> c.value
                                is Choice.Clear -> null
                                null -> it.categoryId
                            },
                            rating = when (val r = edit.rating) {
                                is Choice.Set -> r.value
                                is Choice.Clear -> null
                                null -> it.rating
                            },
                            seq = ++seq,
                            hlc = latest,
                        )
                    }
                is SyncEdit.PutCategory -> SyncRecord.Category(edit.categoryId, edit.name!!, edit.order ?: 0, false, ++seq, latest)
                is SyncEdit.PutChapterState -> {
                    val was = old as? SyncRecord.ChapterState ?: SyncRecord.ChapterState(edit.chapterId, edit.novelId, edit.chapterUrl, false, seq = 0, hlc = hlc)
                    was.copy(
                        read = edit.read?.takeIf { newer(ref, "read", hlc) }?.read ?: was.read,
                        progress = edit.progress?.takeIf { newer(ref, "progress", hlc) } ?: was.progress,
                        firstReadAt = listOfNotNull(was.firstReadAt, edit.firstReadAt).minOrNull(),
                        chapterTitle = edit.chapterTitle ?: was.chapterTitle, chapterNumber = edit.chapterNumber ?: was.chapterNumber,
                        seq = ++seq, hlc = latest,
                    )
                }
                is SyncEdit.PutResume -> if (newer(ref, "resume", hlc)) SyncRecord.Resume(edit.novelId, edit.chapterId, null, ++seq, hlc) else old!!
                else -> error("Not used here: $edit")
            }
            records[ref] = record
            return record
        }

        override suspend fun register(deviceId: String, device: SyncDevice) = Unit

        override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>): PushResponse {
            if (offline) throw SyncRemoteException(RemoteFailure.UNAVAILABLE)
            this.edits += edits.size
            return PushResponse(edits.map { EditResult.Accepted(EditResult.Outcome.APPLIED, apply(it.edit, it.hlc)) }, answered())
        }

        override suspend fun pull(deviceId: String, cursor: String?, limit: Int): PullResponse {
            if (offline) throw SyncRemoteException(RemoteFailure.UNAVAILABLE)
            val from = cursor?.split('.')?.let { (_, epoch, seq) ->
                if (epoch.toInt() != this.epoch || seq.toLong() < tooOld) throw SyncRemoteException(RemoteFailure.CURSOR_EXPIRED)
                seq.toLong()
            }
            val news = records.values.filter { it.seq > (from ?: 0) }.sortedBy { it.seq }
            return PullResponse(news, "c1.$epoch.$seq", true, answered())
        }

        /**
         * A restore on the website: the marks of [chapters] go back to [read], or to no record at all.
         * What it writes gets a time after everything before it. What is so already is left alone.
         */
        fun restore(chapters: Iterable<Int>, read: Boolean?) {
            for (n in chapters) {
                val old = chapter(n) ?: continue
                if (old.read == read) continue
                val at = Hlc(maxOf(clock.now, old.hlc.wallMillis) + 1, 0, "restore")
                for (field in listOf("read", "progress")) stamps[old.ref to field] = at
                records[old.ref] =
                    if (read == null) SyncRecord.Deleted(old.ref, ++seq, at) else old.copy(read = read, seq = ++seq, hlc = at)
            }
            tick()
        }

        /** The whole account as it is now, to go back to: its records keep their old times. */
        fun saved(): () -> Unit {
            val then = LinkedHashMap(records)
            val times = HashMap(stamps)
            return {
                records.clear()
                records.putAll(then)
                stamps.clear()
                stamps.putAll(times)
                epoch++
            }
        }

        /** Every device was away for longer than deletions are kept. */
        fun expireCursors() {
            tooOld = seq
        }

        fun chapter(n: Int) = records.values.filterIsInstance<SyncRecord.ChapterState>().firstOrNull { it.chapterUrl == "/c/$n" }
    }

    private var account = Account()
    private var seed = 0L

    private inner class Device(
        chapters: Int = 1,
        private val reader: ActiveReaderTracker = ActiveReaderTracker(),
        /** Chapters of a second novel, numbered on from the first one's. */
        more: Int = 0,
        oldLine: Boolean = false,
    ) : LibraryInstall(account, Random(++seed), Random(++seed), deferIfChapterActive = reader::deferIfActive, isChapterOpen = reader::isActive, clock = clock) {
        private var current: Pair<SqlSyncStore, SyncEngine> = store to engine
        private var closing: LibraryMirror = mirror

        init {
            if (!oldLine) install()
            val novel = save(NovelEntity(sourceId = 17, url = "/n/1", title = "Novel", favorite = true))
            for (n in 1..chapters) save(ChapterEntity(novelId = novel, url = "/c/$n", name = "Chapter $n", chapterNumber = n.toFloat()))
            if (more > 0) {
                val second = save(NovelEntity(sourceId = 17, url = "/n/2", title = "Second", favorite = true))
                for (n in chapters + 1..chapters + more) save(ChapterEntity(novelId = second, url = "/c/$n", name = "Chapter $n", chapterNumber = n.toFloat()))
            }
            if (oldLine) {
                // After 34 → 35, before first sign-in. The old 29.6% is gone. Its exact line stays.
                exec("UPDATE chapters SET readAnchorItemIndex=55, readAnchorItemOffset=231 WHERE id=1")
                open(novel, "/c/1", clock.now)
                tick()
                install()
            }
            sync()
        }

        /** Until nothing is left to say, as the runner does it. */
        fun sync() {
            runBlocking {
                do current.second.sync() while (long("SELECT COUNT(*) FROM sync_changes WHERE field = '${LibraryMirror.ASKED}'") != 0L)
            }
            tick()
        }

        fun fetch() {
            runBlocking { current.second.fetch() }
            tick()
        }

        /** The process ends and starts: only what the database holds is left. */
        fun restart() {
            closing = LibraryMirror(Random(++seed), clock, deferIfChapterActive = reader::deferIfActive, isChapterOpen = reader::isActive)
            val store = SqlSyncStore(database, closing)
            current = store to SyncEngine("owner", SyncDevice(SyncDevice.Platform.ANDROID, "1.0"), store, account, clock, Random(++seed))
            install()
        }

        fun read(place: Double, chapter: Int = 1) {
            exec("UPDATE chapters SET readProgress = ? WHERE id = ?", place, chapter.toLong())
            tick()
        }

        fun finish(chapter: Int = 1) {
            exec("UPDATE chapters SET read = 1, firstReadAt = 1700000000000, readProgress = 1.0 WHERE id = ?", chapter.toLong())
            tick()
        }

        fun open(chapter: Int = 1) = reader.enter(chapter.toLong())

        fun close(chapter: Int = 1) {
            reader.leave(chapter.toLong())
            runBlocking { closing.reconcileDeferredChapter(current.first, chapter.toLong()) }
        }

        /** What [io.grimoire.app.data.local.RoomReadingStateDao] writes for a mark: every row, and that it was asked for. */
        fun mark(read: Boolean, chapters: Iterable<Int>) {
            val at = clock.now
            for (chapter in chapters) {
                exec("UPDATE chapters SET read = ?, firstReadAt = CASE WHEN ? THEN COALESCE(firstReadAt, ?) ELSE firstReadAt END WHERE id = ?", read.flag(), read.flag(), at, chapter.toLong())
                exec(REQUEST_READ.replace(Regex(":\\w+"), "?"), chapter.toLong(), read.flag(), at)
            }
            tick()
        }

        fun place(chapter: Int = 1): Double =
            database.sql.query("SELECT readProgress FROM chapters WHERE id = ?", listOf(chapter.toLong())) { it.double(0)!! }.single()

        fun offer(chapter: Int = 1): PlaceOffer? = database.sql.query("SELECT fraction, keptAt FROM kept_places WHERE chapterId = ?", listOf(chapter.toLong())) {
            if (it.double(0) == null) PlaceOffer.Finished(it.long(1)!!) else PlaceOffer.Further(it.double(0)!!, it.long(1)!!)
        }.firstOrNull()

        fun offered(chapter: Int = 1): Double? = (offer(chapter) as PlaceOffer.Further?)?.fraction

        fun readChapters(): List<Long> = database.sql.query("SELECT id FROM chapters WHERE read = 1 ORDER BY id") { it.long(0)!! }

        private fun Boolean.flag() = if (this) 1L else 0L
    }

    /** Changes made one after the other are never of the same millisecond. */
    private fun assertPlace(expected: Double, actual: Double) = assertEquals(expected, actual, 1e-6)

    private fun Device.assertLine(item: Long = 55, pixels: Long = 231, fraction: Double = 0.0) {
        assertEquals(item, long("SELECT readAnchorItemIndex FROM chapters WHERE id=1"))
        assertEquals(pixels, long("SELECT readAnchorItemOffset FROM chapters WHERE id=1"))
        assertPlace(fraction, place())
    }

    private fun oldLine(check: (phone: Device, desktop: Device) -> Unit) {
        val desktop = Device(chapters = 2)
        desktop.read(.10)
        desktop.sync()
        clock.now += 60_000
        val phone = Device(chapters = 2, oldLine = true)
        try {
            phone.assertLine()
            assertPlace(.10, account.chapter(1)!!.progress!!.fraction)
            desktop.sync()
            check(phone, desktop)
        } finally {
            phone.database.close()
            desktop.database.close()
        }
    }

    @Test fun aReadMarkAndThenUnreadKeepTheUnsentLineAcrossRestarts() = oldLine { phone, desktop ->
        for (read in listOf(true, false)) {
            phone.restart()
            desktop.mark(read, 1..1)
            desktop.sync()
            phone.sync()
            assertEquals(read, 1L in phone.readChapters())
            assertPlace(.10, account.chapter(1)!!.progress!!.fraction)
            phone.assertLine()
        }
    }

    @Test fun aReadAndUnreadBetweenPullsChangesTheDateButKeepsTheLine() = oldLine { phone, desktop ->
        desktop.mark(true, 1..1)
        desktop.sync()
        desktop.mark(false, 1..1)
        desktop.sync()
        phone.sync()
        assertTrue(phone.readChapters().isEmpty())
        assertTrue(phone.long("SELECT firstReadAt FROM chapters WHERE id=1") != null)
        phone.assertLine()
    }

    @Test fun readAndUnreadBeforeTheDesktopSendsStillKeepsTheLine() = oldLine { phone, desktop ->
        desktop.mark(true, 1..1)
        desktop.mark(false, 1..1)
        desktop.sync()
        phone.sync()
        assertTrue(phone.readChapters().isEmpty())
        assertTrue(phone.long("SELECT firstReadAt FROM chapters WHERE id=1") != null)
        phone.assertLine()
    }

    @Test fun aNewTitleCarriesTheOldFractionEvenOnAFullPull() = oldLine { phone, desktop ->
        desktop.exec("UPDATE chapters SET name='Renamed' WHERE id=1")
        desktop.sync()
        account.expireCursors()
        phone.sync()
        assertEquals("Renamed", phone.text("SELECT chapterTitle FROM sync_chapter_states WHERE chapterUrl='/c/1'"))
        phone.assertLine()
    }

    @Test fun aNewChapterNumberDoesNotMoveTheLine() = oldLine { phone, desktop ->
        // Opening this chapter on the other device also changes History, without moving in it.
        desktop.open(1, "/c/1", clock.now)
        desktop.sync()
        phone.sync()
        desktop.exec("UPDATE chapters SET chapterNumber=3 WHERE id=1")
        desktop.sync()
        phone.sync()
        assertEquals(3L, phone.long("SELECT chapterNumber FROM sync_chapter_states WHERE chapterUrl='/c/1'"))
        phone.assertLine()
    }

    @Test fun aNeighbourAndAnUnchangedListLeaveTheLineAlone() = oldLine { phone, desktop ->
        desktop.mark(true, 2..2)
        desktop.sync()
        phone.sync()
        assertEquals(listOf(2L), phone.readChapters())
        phone.assertLine()
        desktop.exec("UPDATE chapters SET name=name, chapterNumber=chapterNumber")
        desktop.sync()
        phone.exec("UPDATE chapters SET name=name, chapterNumber=chapterNumber")
        phone.restart()
        phone.sync()
        phone.assertLine()
    }

    @Test fun removingAndAddingTheBookKeepsTheLineWithOrWithoutASync() = oldLine { phone, _ ->
        for (between in listOf(false, true)) {
            phone.exec("UPDATE novels SET favorite=0")
            if (between) phone.sync()
            phone.exec("UPDATE novels SET favorite=1")
            phone.sync()
            assertEquals(1L, phone.long("SELECT favorite FROM novels"))
            phone.assertLine()
        }
    }

    @Test fun aMarkWhileTheBookIsAwayDoesNotMoveTheLineOnReentry() = oldLine { phone, desktop ->
        phone.exec("UPDATE novels SET favorite=0")
        desktop.mark(true, 1..1)
        desktop.sync()
        phone.sync()
        assertEquals(0L, phone.long("SELECT favorite FROM novels"))
        assertEquals(1L, phone.long("SELECT read FROM sync_chapter_states WHERE chapterUrl='/c/1'"))
        phone.restart()
        phone.exec("UPDATE novels SET favorite=1")
        phone.sync()
        assertEquals(listOf(1L), phone.readChapters())
        phone.assertLine()
    }

    @Test fun aNewerMoveAfterAMarkStillWins() = oldLine { phone, desktop ->
        desktop.mark(true, 1..1)
        desktop.sync()
        phone.sync()
        phone.assertLine()
        phone.restart()
        desktop.read(.08)
        desktop.sync()
        phone.sync()
        phone.assertLine(0, 0, .08)
    }

    @Test fun goingBackToTheBeginningIsANewPlace() = oldLine { phone, desktop ->
        desktop.read(0.0)
        desktop.sync()
        phone.restart()
        phone.sync()
        phone.assertLine(0, 0)
    }

    @Test fun movingOnThePhoneSendsItsPlaceAndEndsTheProtection() = oldLine { phone, desktop ->
        phone.open(1, "/c/1", clock.now)
        phone.read(.34)
        phone.sync()
        desktop.sync()
        assertPlace(.34, desktop.place())
        desktop.read(.10)
        desktop.sync()
        phone.sync()
        phone.assertLine(0, 0, .10)
    }

    // Opening a chapter is no move in it.

    @Test fun openingAChapterGivesItsPlaceNoNewTime() {
        val phone = Device()
        val desktop = Device()
        phone.read(0.80)
        phone.sync()
        desktop.sync()
        val before = account.chapter(1)

        // The app writes a history row, and that is all: the chapter opened last is told, the place is not.
        phone.open()
        phone.open(novel = 1, url = "/c/1", at = clock.now)
        tick()
        phone.close()
        phone.sync()
        assertEquals(before, account.chapter(1))
        assertEquals(1, account.records.values.count { it is SyncRecord.Resume })

        // A place read elsewhere before that opening, and sent after it, is still the newest.
        desktop.read(0.44)
        phone.open(novel = 1, url = "/c/1", at = clock.now)
        phone.sync()
        desktop.sync()
        phone.sync()
        assertPlace(0.44, phone.place())
        assertPlace(0.44, desktop.place())
    }

    // The newest place wins, and a further one is not lost.

    @Test fun continuingOnADeviceThatIsBehindLeavesTheChapterOpenedElsewhere() {
        val phone = Device(chapters = 10)
        val desktop = Device(chapters = 10)
        fun Device.opens(chapter: Int) = open(novel = 1, url = "/c/$chapter", at = clock.now).also { tick() }
        fun isLast(chapter: Int) = account.records.values.filterIsInstance<SyncRecord.Resume>().single()
            .let { it.chapterId == SyncIds.chapterId(it.novelId, "/c/$chapter") }
        phone.opens(5)
        phone.sync()
        desktop.sync()
        desktop.opens(10)
        desktop.sync()

        // "Continue" on the phone, which knows of chapter 5 only.
        val opening = ContinuedOpening({ false }) { phone.opens(5) }
        opening.shown()
        phone.fetch()
        opening.looked(offered = true)
        phone.sync()
        assertTrue("Chapter 10 is still the last one", isLast(10))
        opening.moved()
        phone.sync()
        assertTrue("The reader stayed with chapter 5", isLast(5))
    }

    @Test fun aLowerPlaceFromAnotherDeviceWinsAndTheFurtherOneIsKept() {
        val phone = Device()
        val desktop = Device()
        phone.read(0.80)
        phone.sync()
        // The other device went on from its old place without having fetched: an older version sends first.
        desktop.read(0.44)
        desktop.sync()
        phone.sync()
        assertPlace(0.44, phone.place())
        assertEquals(0.80, phone.offered()!!, 1e-6)
        assertPlace(0.44, account.chapter(1)!!.progress!!.fraction)
        // The device whose place won had the further one arrive while its own waited.
        assertEquals(0.80, desktop.offered()!!, 1e-6)
    }

    @Test fun aFurtherPlaceThatIsTakenIsNotOffered() {
        val phone = Device()
        val desktop = Device()
        phone.read(0.38)
        phone.sync()
        desktop.sync()
        desktop.read(0.80)
        desktop.sync()
        phone.sync()
        assertPlace(0.80, phone.place())
        assertNull(phone.offer())
        assertNull(desktop.offer())
    }

    @Test fun aSmallStepIsNoOffer() {
        val phone = Device()
        val desktop = Device()
        phone.read(0.66)
        phone.sync()
        desktop.read(0.63)
        desktop.sync()
        phone.sync()
        assertPlace(0.63, phone.place())
        assertNull(phone.offer())
    }

    @Test fun oneSideOfflineReadsOnAndIsOfferedTheFurtherPlaceWhenItIsBack() {
        val phone = Device()
        val desktop = Device()
        account.offline = true
        phone.read(0.30)
        runCatching { phone.sync() }
        account.offline = false
        desktop.read(0.70)
        desktop.sync()
        // The later place of the two is the other device's: it is taken.
        phone.sync()
        assertPlace(0.70, phone.place())
        assertNull(phone.offer())

        desktop.read(0.90)
        desktop.sync()
        phone.read(0.72)
        phone.sync()
        assertPlace(0.72, phone.place())
        assertEquals(0.90, phone.offered()!!, 1e-6)
    }

    @Test fun anOlderFurtherPlaceMadeOfflineLosesAndIsKept() {
        val phone = Device()
        val desktop = Device()
        phone.read(0.70)
        desktop.read(0.30)
        desktop.sync()
        phone.sync()
        assertPlace(0.30, phone.place())
        assertEquals(0.70, phone.offered()!!, 1e-6)
    }

    // Going back to re-read.

    @Test fun goingBackShowsNothingHereAndOneOfferElsewhere() {
        val phone = Device()
        val desktop = Device()
        phone.read(0.80)
        phone.sync()
        desktop.sync()
        desktop.read(0.10)
        desktop.sync()
        phone.sync()
        assertNull(desktop.offer())
        assertPlace(0.10, phone.place())
        assertEquals(0.80, phone.offered()!!, 1e-6)
        // Going on from there on the other device is no second offer.
        val offer = phone.offer()
        desktop.read(0.20)
        desktop.sync()
        phone.sync()
        assertEquals(offer, phone.offer())
    }

    @Test fun aDeviceThatOnlyFollowedIsOfferedNothingWhenTheOtherGoesBack() {
        val phone = Device()
        val desktop = Device()
        desktop.read(0.80)
        desktop.sync()
        phone.sync()
        desktop.read(0.10)
        desktop.sync()
        phone.sync()
        assertPlace(0.10, phone.place())
        assertNull(phone.offer())
    }

    // The chapter is open here.

    @Test fun whileTheChapterIsOpenThePageStaysAndTheFurtherPlaceIsOffered() {
        val phone = Device()
        val desktop = Device()
        phone.read(0.44)
        phone.sync()
        phone.open()
        desktop.sync()
        desktop.read(0.80)
        desktop.sync()
        phone.sync()
        assertPlace(0.44, phone.place())
        assertEquals(0.80, phone.offered()!!, 1e-6)
        // Closed without a move: the newest place is taken, and there is nothing left to offer.
        phone.close()
        assertPlace(0.80, phone.place())
        assertNull(phone.offer())
        phone.sync()
        assertPlace(0.80, account.chapter(1)!!.progress!!.fraction)
    }

    /** Opened at the top seconds after another device was at 26%, before that place was here. */
    @Test fun aPlaceThatArrivesAfterTheChapterOpenedAtTheTopIsOffered() {
        val phone = Device()
        val desktop = Device()
        desktop.sync()
        phone.open()
        desktop.read(0.26)
        desktop.sync()
        phone.fetch()
        assertPlace(0.0, phone.place())
        assertEquals(0.26, phone.offered()!!, 1e-6)
        // The reader starts at the top all the same: the offer stays, and closing sends their own place.
        phone.read(0.05)
        phone.close()
        phone.sync()
        desktop.sync()
        assertPlace(0.05, phone.place())
        assertEquals(0.26, phone.offered()!!, 1e-6)
        assertPlace(0.05, desktop.place())
    }

    @Test fun aReaderWhoMovesOnKeepsTheOfferAndItsPlaceWins() {
        val phone = Device()
        val desktop = Device()
        phone.read(0.40)
        phone.sync()
        phone.open()
        desktop.sync()
        desktop.read(0.80)
        desktop.sync()
        phone.fetch()
        phone.read(0.46)
        phone.close()
        phone.sync()
        desktop.sync()
        assertPlace(0.46, phone.place())
        assertPlace(0.46, desktop.place())
        assertEquals(0.80, phone.offered()!!, 1e-6)
        assertEquals("It was further itself", 0.80, desktop.offered()!!, 1e-6)
    }

    @Test fun aLowerPlaceThatArrivesInAnOpenChapterIsTakenWhenItCloses() {
        val phone = Device()
        val desktop = Device()
        phone.read(0.80)
        phone.sync()
        phone.open()
        desktop.sync()
        desktop.read(0.20)
        desktop.sync()
        phone.sync()
        assertPlace(0.80, phone.place())
        assertNull("The page is there already", phone.offer())
        phone.close()
        assertPlace(0.20, phone.place())
        assertEquals(0.80, phone.offered()!!, 1e-6)
    }

    @Test fun whoWentBackElsewhereWhileTheChapterWasOpenHereIsNotOfferedTheirOwnOldPlace() {
        val phone = Device()
        val desktop = Device()
        desktop.read(0.80)
        desktop.sync()
        phone.sync()
        phone.open()
        desktop.read(0.20)
        desktop.sync()
        phone.sync()
        phone.close()
        assertPlace(0.20, phone.place())
        assertNull(phone.offer())
    }

    // Finishing a chapter.

    @Test fun aChapterFinishedElsewhereWhileItIsOpenOffersTheNextOne() {
        val phone = Device()
        val desktop = Device()
        phone.read(0.44)
        phone.sync()
        phone.open()
        desktop.finish()
        desktop.sync()
        phone.sync()
        assertPlace(0.44, phone.place())
        assertTrue(phone.offer() is PlaceOffer.Finished)
        assertEquals(listOf(1L), phone.readChapters())
        // Reading on is no answer. Reaching the end is.
        phone.read(0.50)
        assertTrue(phone.offer() is PlaceOffer.Finished)
        phone.read(1.0)
        assertNull(phone.offer())
    }

    @Test fun finishingAChapterForgetsWhatWasKeptInIt() {
        val phone = Device()
        val desktop = Device()
        phone.read(0.80)
        phone.sync()
        desktop.read(0.44)
        desktop.sync()
        phone.sync()
        assertEquals(0.80, phone.offered()!!, 1e-6)
        desktop.finish()
        desktop.sync()
        phone.sync()
        assertEquals(listOf(1L), phone.readChapters())
        assertNull(phone.offer())
        assertNull(desktop.offer())
    }

    // An offer that is not answered.

    @Test fun anUnansweredOfferSurvivesClosingTheAppAndHoldsNothingBack() {
        val phone = Device()
        val desktop = Device()
        desktop.read(0.80)
        desktop.sync()
        phone.open()
        phone.read(0.44)
        phone.fetch()
        assertEquals(0.80, phone.offered()!!, 1e-6)
        // The app ends before anything is answered or sent.
        phone.restart()
        assertEquals(0.80, phone.offered()!!, 1e-6)
        phone.sync()
        assertPlace(0.44, account.chapter(1)!!.progress!!.fraction)
        assertEquals("Still offered", 0.80, phone.offered()!!, 1e-6)
    }

    @Test fun twoDevicesWithUnansweredOffersEndAtTheSamePlace() {
        val phone = Device()
        val desktop = Device()
        phone.read(0.80)
        phone.sync()
        desktop.read(0.44)
        desktop.sync()
        phone.sync()
        phone.read(0.50)
        phone.sync()
        desktop.sync()
        assertEquals(0.80, phone.offered()!!, 1e-6)
        assertEquals(0.80, desktop.offered()!!, 1e-6)
        phone.sync()
        desktop.sync()
        assertPlace(0.50, phone.place())
        assertPlace(0.50, desktop.place())
    }

    /** The trigger that forgets a place, whoever writes the row, against the rule it stands for. */
    @Test fun movingForgetsAPlaceExactlyWhenTheRuleSays() {
        val phone = Device()
        for (kept in listOf(0.10, 0.80, 1.0, null)) for (place in listOf(0.0, 0.05, 0.75, 0.7501, 0.76, 0.8, 0.95, 1.0)) for (read in listOf(0L, 1L)) {
            phone.exec("UPDATE chapters SET readProgress = 0.01, read = ?", 1 - read)
            phone.exec("INSERT OR REPLACE INTO kept_places (chapterId, fraction, keptAt) VALUES (1, ?, 5)", kept)
            val offer = phone.offer()
            phone.exec("UPDATE chapters SET readProgress = ?, read = ?", place.toFloat().toDouble(), read)
            assertEquals("$kept at $place, read $read", PlaceRule.moved(offer, place, read == 1L, 5), phone.offer())
        }
    }

    @Test fun aMarkOfUnreadLeavesThePlace() {
        val phone = Device()
        val desktop = Device()
        phone.finish()
        phone.sync()
        desktop.sync()
        desktop.mark(false, 1..1)
        desktop.sync()
        phone.sync()
        assertEquals(emptyList<Long>(), phone.readChapters())
        assertPlace(1.0, phone.place())
        assertNull(phone.offer())
    }

    @Test fun markingUnreadLocallyOrFromAnotherDeviceClearsStaleFinishedAndNeverOffers100Percent() {
        val phone = Device()
        val desktop = Device()
        // Desktop finishes chapter while phone has it open -> phone keeps a Finished offer.
        phone.open(1)
        desktop.finish()
        desktop.sync()
        phone.sync()
        assertTrue(phone.offer() is PlaceOffer.Finished)

        // Marking unread on desktop clears the stale Finished offer on phone and never offers Further(1.0).
        desktop.mark(false, 1..1)
        desktop.sync()
        phone.sync()
        assertEquals(emptyList<Long>(), phone.readChapters())
        assertNull(phone.offer())

        // Repeat with mark unread on phone itself after finishing again.
        phone.close(1)
        desktop.finish()
        desktop.sync()
        phone.sync()
        phone.mark(false, 1..1)
        phone.sync()
        desktop.sync()
        assertNull(phone.offer())
        assertNull(desktop.offer())
    }

    @Test fun returningToReadOfflineSurvivesRestoringTheAccount() {
        val phone = Device(chapters = 3)
        val restore = account.saved()
        phone.mark(true, 1..3)
        phone.sync()
        phone.mark(false, 1..3)
        phone.mark(true, 1..3)
        phone.restart()
        restore()
        phone.fetch()
        phone.sync()
        assertEquals(listOf(1L, 2L, 3L), phone.readChapters())
        for (n in 1..3) assertEquals(true, account.chapter(n)?.read)
    }

    @Test fun finishingAgainCountsAfterAnUnseenUnreadExceptInIncognito() {
        val phone = Device(chapters = 2)
        phone.mark(true, 1..2)
        phone.sync()
        val desktop = Device(chapters = 2)
        phone.mark(false, 1..2)
        phone.sync()
        desktop.read(1.0)
        desktop.exec("INSERT INTO ${LibraryMirror.INCOGNITO} (id) VALUES (1)")
        desktop.read(1.0, 2)
        desktop.exec("DELETE FROM ${LibraryMirror.INCOGNITO}")
        desktop.sync()
        phone.sync()
        assertEquals(listOf(1L), phone.readChapters())
        assertEquals(true, account.chapter(1)?.read)
        assertEquals(false, account.chapter(2)?.read)
        assertNull(account.chapter(2)?.progress)
    }

    @Test fun aLegacyPrivatePlaceStaysLocalAfterIncognitoEndsUntilNormalReading() {
        val phone = Device()
        val desktop = Device()
        // Simulate an older reader which saved progress with Incognito on.
        phone.exec("INSERT INTO ${LibraryMirror.INCOGNITO} (id) VALUES (1)")
        phone.read(0.80)
        phone.exec("DELETE FROM ${LibraryMirror.INCOGNITO}")
        desktop.read(0.20)
        desktop.sync()
        phone.sync()
        assertPlace(0.80, phone.place())
        assertNull(phone.offer())
        assertPlace(0.20, account.chapter(1)!!.progress!!.fraction)
        assertEquals(1L, phone.long("SELECT COUNT(*) FROM sync_incognito_progress"))

        phone.restart()
        phone.sync()
        assertPlace(0.80, phone.place())
        phone.read(0.35)
        phone.sync()
        desktop.sync()
        assertPlace(0.35, desktop.place())
        assertEquals(0L, phone.long("SELECT COUNT(*) FROM sync_incognito_progress"))
    }

    // Read and unread marks that were asked for.

    @Test fun markAllAsUnreadHoldsForMarksOfAnotherDeviceThatArriveLater() {
        val phone = Device(chapters = 19)
        val desktop = Device(chapters = 19)
        // First try of the report: the phone knew only of chapter 3.
        desktop.mark(true, listOf(3))
        desktop.sync()
        phone.sync()
        assertEquals(listOf(3L), phone.readChapters())
        desktop.mark(true, listOf(1, 2, 4, 5))
        phone.mark(false, 1..19)
        desktop.sync()
        phone.sync()
        assertEquals("1, 2, 4 and 5 came back", emptyList<Long>(), phone.readChapters())
        desktop.sync()
        assertEquals(emptyList<Long>(), desktop.readChapters())

        // Second try: it knew of 1, 2, 4 and 5, and the other device marked the rest.
        desktop.mark(true, listOf(1, 2, 4, 5))
        desktop.sync()
        phone.sync()
        assertEquals(listOf(1L, 2L, 4L, 5L), phone.readChapters())
        desktop.mark(true, listOf(3) + (6..19))
        phone.mark(false, 1..19)
        desktop.sync()
        phone.sync()
        assertEquals("3 and 6 to 19 came back", emptyList<Long>(), phone.readChapters())
        desktop.sync()
        phone.sync()
        assertEquals(emptyList<Long>(), desktop.readChapters())
        assertEquals(emptyList<Long>(), phone.readChapters())
    }

    @Test fun aLaterScrollDoesNotDecideWhichMarkWins() = scrollAfterMarks(unreadLater = false)

    @Test fun aLaterUnreadStillWinsWhenBothMarksAreFollowedByAScroll() = scrollAfterMarks(unreadLater = true)

    private fun scrollAfterMarks(unreadLater: Boolean) {
        val phone = Device(chapters = 3)
        val desktop = Device(chapters = 3)
        phone.mark(true, listOf(1))
        phone.sync()
        desktop.sync()
        fun unread() {
            desktop.mark(false, listOf(1))
            desktop.queue()
        }
        if (!unreadLater) unread()
        phone.mark(true, 1..3)
        phone.sync()
        if (unreadLater) unread()
        desktop.read(0.8)
        desktop.restart()
        desktop.sync()
        phone.sync()
        desktop.sync()
        assertEquals(!unreadLater, account.chapter(1)!!.read)
        val sent = account.edits
        for (device in listOf(phone, desktop)) {
            assertEquals(!unreadLater, 1L in device.readChapters())
            assertPlace(0.8, device.place())
            device.sync()
            device.database.close()
        }
        assertEquals(sent, account.edits)
    }

    @Test fun aMarkMadeLaterElsewhereWins() {
        val phone = Device(chapters = 3)
        val desktop = Device(chapters = 3)
        phone.mark(false, 1..3)
        desktop.mark(true, listOf(2))
        desktop.sync()
        phone.sync()
        assertEquals(listOf(2L), phone.readChapters())
        // The request is answered: it does not come up again.
        assertEquals(listOf(1L, 3L), phone.database.sql.query("SELECT chapterId FROM read_requests ORDER BY 1") { it.long(0)!! })
        desktop.sync()
        assertEquals(listOf(2L), desktop.readChapters())
    }

    @Test fun markingAsReadHoldsInTheSameWay() {
        val phone = Device(chapters = 6)
        val desktop = Device(chapters = 6)
        phone.mark(true, 1..6)
        phone.sync()
        desktop.sync()
        desktop.mark(false, listOf(2, 5))
        // "Mark previous as read", where all of them already are.
        phone.mark(true, 1..4)
        desktop.sync()
        phone.sync()
        assertEquals("5 was not asked for", listOf(1L, 2L, 3L, 4L, 6L), phone.readChapters())
        desktop.sync()
        assertEquals(listOf(1L, 2L, 3L, 4L, 6L), desktop.readChapters())
    }

    @Test fun ofTwoOppositeRequestsTheLaterHolds() {
        val phone = Device(chapters = 4)
        val desktop = Device(chapters = 4)
        desktop.mark(true, 1..4)
        phone.mark(true, 1..4)
        phone.mark(false, 1..4)
        desktop.sync()
        phone.sync()
        desktop.sync()
        assertEquals(emptyList<Long>(), phone.readChapters())
        assertEquals(emptyList<Long>(), desktop.readChapters())
    }

    @Test fun aRequestSurvivesARestartBeforeTheOldMarkArrives() {
        val phone = Device(chapters = 4)
        val desktop = Device(chapters = 4)
        desktop.mark(true, 1..4)
        phone.mark(false, 1..4)
        phone.restart()
        desktop.sync()
        phone.sync()
        desktop.sync()
        assertEquals(emptyList<Long>(), phone.readChapters())
        assertEquals(emptyList<Long>(), desktop.readChapters())
    }

    @Test fun aRequestIsForgottenAfterAMonth() {
        val phone = Device(chapters = 2)
        val desktop = Device(chapters = 2)
        desktop.mark(true, 1..2)
        phone.mark(false, 1..2)
        phone.exec("UPDATE read_requests SET at = at - ${PlaceRule.KEEP_MILLIS} WHERE chapterId = 1")
        desktop.sync()
        phone.sync()
        assertEquals(listOf(1L), phone.readChapters())
    }

    @Test fun aRequestThatWasSentIsForgotten() {
        val phone = Device(chapters = 2)
        val desktop = Device(chapters = 2)
        desktop.mark(true, 1..2)
        phone.mark(false, 1..2)
        desktop.sync()
        phone.sync()
        assertEquals("The service holds it now", 0L, phone.long("SELECT COUNT(*) FROM read_requests"))
        desktop.sync()
        assertEquals(emptyList<Long>(), phone.readChapters() + desktop.readChapters())
    }

    @Test fun aRequestFromAClockThatWasAheadHoldsNothingBack() {
        val phone = Device(chapters = 2)
        val desktop = Device(chapters = 2)
        desktop.mark(true, 1..2)
        // Asked while the clock said next year. It has been set right since.
        phone.mark(false, 1..2)
        phone.exec("UPDATE read_requests SET at = at + ${365L * 24 * 60 * 60 * 1000}")
        desktop.sync()
        phone.sync()
        assertEquals(listOf(1L, 2L), phone.readChapters())
        assertEquals(0L, phone.long("SELECT COUNT(*) FROM read_requests"))
    }

    // A restore is a deliberate act: nothing that was asked for before it undoes it.

    /** Chapters 1 to 3 are of one novel, 4 to 6 of another. */
    private fun twoNovels() = Device(chapters = 3, more = 3)

    private val scopes = mapOf("one chapter" to 2..2, "one novel" to 1..3, "the account" to 1..6)

    @Test fun aRestoreWinsOverARequestMadeBeforeIt() {
        for ((scope, restored) in scopes) for (read in listOf(true, false)) {
            account = Account()
            val phone = twoNovels()
            val desktop = twoNovels()
            // The version that is restored later, and then the opposite of it, also asked for here again.
            desktop.mark(read, 1..6)
            desktop.sync()
            desktop.mark(!read, 1..6)
            desktop.sync()
            phone.sync()
            phone.mark(!read, 1..6)
            account.restore(restored, read)
            val sent = account.edits
            repeat(2) { phone.sync(); desktop.sync() }

            val expected = (1..6).filter { (it in restored) == read }.map { it.toLong() }
            assertEquals("$scope to $read, here", expected, phone.readChapters())
            assertEquals("$scope to $read, elsewhere", expected, desktop.readChapters())
            // A same-epoch restore looks like any conflicting record. Only the service
            // knows the mark time. Each unchanged request goes once and loses.
            assertEquals("$scope to $read", sent + restored.count(), account.edits)
        }
    }

    @Test fun aRestoreToBeforeAChapterWasReadWinsOverARequest() {
        for ((scope, restored) in scopes) {
            account = Account()
            val phone = twoNovels()
            phone.mark(true, 1..6)
            phone.sync()
            phone.mark(true, 1..6)
            account.restore(restored, null)
            repeat(2) { phone.sync() }
            assertEquals(scope, (1..6).filter { it !in restored }.map { it.toLong() }, phone.readChapters())
            assertTrue(scope, restored.all { account.chapter(it) == null })
        }
    }

    @Test fun aMarkMadeAfterARestoreHolds() {
        val phone = twoNovels()
        phone.mark(true, 1..6)
        phone.mark(false, 1..6)
        phone.sync()
        account.restore(1..6, true)
        phone.mark(false, 4..6)
        phone.sync()
        assertEquals(listOf(1L, 2L, 3L), phone.readChapters())
    }

    @Test fun restoredAccountBringsBackTheBookAndItsReadingState() {
        val phone = Device(chapters = 3)
        val old = phone.save(CategoryEntity(name = "Old"))
        phone.exec("UPDATE novels SET userRating = 3, categoryId = ?", old)
        phone.read(0.38, 2)
        phone.sync()
        val desktop = Device(chapters = 3)
        val fresh = desktop.save(CategoryEntity(name = "New"))
        desktop.exec("UPDATE novels SET userRating = 8, categoryId = ?", fresh)
        desktop.finish(1)
        desktop.read(0.42, 2)
        desktop.open(1, "/c/3", clock.now)
        desktop.sync()
        val putBack = account.saved()
        phone.exec("UPDATE novels SET favorite = 0")
        phone.sync()
        assertEquals(0L, phone.long("SELECT favorite FROM novels"))
        putBack()
        repeat(3) { phone.sync() }
        assertEquals(1L, phone.long("SELECT favorite FROM novels"))
        assertEquals(
            listOf(listOf(1L), 0.42f, 8L, "New", "/c/3"),
            listOf(
                phone.readChapters(),
                phone.place(2).toFloat(),
                phone.long("SELECT userRating FROM novels"),
                phone.text("SELECT name FROM categories WHERE id = (SELECT categoryId FROM novels)"),
                phone.text("SELECT chapterUrl FROM reading_history ORDER BY openedAt DESC LIMIT 1"),
            ),
        )
    }

    @Test fun readdedBookPreservesExplicitEditGuardsCheckpointsAndOffersFurtherPlace() {
        val phone = Device(chapters = 3)
        val desktop = Device(chapters = 3)
        phone.read(0.38, 1)
        phone.read(0.38, 2)
        phone.read(0.38, 3)
        phone.sync()
        desktop.sync()

        // Save local checkpoints on chapters 1..3 before removing the book.
        for (c in 1..3) {
            phone.exec("INSERT INTO reading_checkpoints (chapterId, state) VALUES (?, 'cp')", c.toLong())
        }
        phone.exec("UPDATE novels SET favorite = 0")
        phone.sync()

        // While removed: desktop leaves ch 1 at 0.38, moves ch 2 back to 0.08, and advances ch 3 to 0.50.
        desktop.read(0.08, 2)
        desktop.read(0.50, 3)
        desktop.sync()
        phone.sync()

        // Phone re-adds the book AND explicitly edits rating = 9 and ch 3 progress = 0.70 on the way in.
        phone.exec("UPDATE novels SET favorite = 1, userRating = 9")
        phone.exec("UPDATE chapters SET readProgress = 0.70 WHERE id = 3")
        repeat(2) { phone.sync(); desktop.sync() }

        // Chapter 1 unchanged (0.38): checkpoint preserved!
        assertPlace(0.38, phone.place(1))
        assertEquals(1L, phone.long("SELECT COUNT(*) FROM reading_checkpoints WHERE chapterId = 1"))
        // Chapter 2 adopted newer lower place 0.08: checkpoint cleared AND 0.38 offered!
        assertPlace(0.08, phone.place(2))
        assertEquals(0L, phone.long("SELECT COUNT(*) FROM reading_checkpoints WHERE chapterId = 2"))
        assertEquals(PlaceOffer.Further(0.38, phone.offer(2)!!.keptAt), phone.offer(2))
        // Chapter 3 explicit local 0.70 and rating 9 win on both devices!
        assertPlace(0.70, phone.place(3))
        assertPlace(0.70, desktop.place(3))
        assertEquals(9L, desktop.long("SELECT userRating FROM novels"))
    }

    @Test fun anAccountPutBackAsAWholeWinsOverALaterRequest() {
        for (read in listOf(true, false)) {
            account = Account()
            val phone = twoNovels()
            phone.mark(true, 1..5)
            if (!read) phone.mark(false, 1..5)
            phone.sync()
            val putBack = account.saved()
            // Later than every record that comes back, but made before they do.
            phone.mark(!read, 1..5)
            phone.sync()
            phone.exec("INSERT INTO read_requests (chapterId, read, at, onlyHere) VALUES (6, 0, 0, 1)")
            putBack()
            val sent = account.edits
            repeat(2) { phone.sync() }
            assertEquals(if (read) (1L..5L).toList() else emptyList(), phone.readChapters())
            assertEquals("nothing is sent against it", sent, account.edits)
            // What stays on this device is no request.
            assertEquals(listOf(6L), phone.database.sql.query("SELECT chapterId FROM read_requests") { it.long(0)!! })
        }
    }

    @Test fun accountRestoreBeforeSchemaUpgradeStillResetsRequestsAndKeepsPrivateMarks() {
        for (read in listOf(true, false)) {
            account = Account()
            val phone = twoNovels()
            phone.mark(true, 1..5)
            if (!read) phone.mark(false, 1..5)
            phone.sync()
            val putBack = account.saved()
            phone.mark(!read, 1..5)
            phone.sync()
            phone.exec("INSERT INTO read_requests (chapterId, read, at, onlyHere) VALUES (6, 0, 0, 1)")
            putBack()
            // Simulate a schema upgrade from 42 -> 43 before seeing the restore: cursor clears and fullResync
            // begins, while previousCursor preserves the old epoch so accountReset still fires.
            phone.exec("UPDATE sync_state SET previousCursor = COALESCE(previousCursor, cursor), cursor = NULL, fullResync = 1, pullFirst = 1, generation = generation + 1")
            val sent = account.edits
            repeat(2) { phone.sync() }
            assertEquals(if (read) (1L..5L).toList() else emptyList(), phone.readChapters())
            assertEquals("nothing is sent against a pre-upgrade account restore", sent, account.edits)
            assertEquals(listOf(6L), phone.database.sql.query("SELECT chapterId FROM read_requests") { it.long(0)!! })
        }
    }

    @Test fun sameEpochSchemaUpgradeRetainsValidOfflineReadRequests() {
        val phone = Device(chapters = 4)
        val desktop = Device(chapters = 4)
        phone.sync()
        desktop.sync()
        desktop.mark(true, 1..4)
        tick()
        phone.mark(false, 1..4)
        desktop.sync()
        // Same-epoch upgrade refresh (no restore): phone's newer offline read_requests must still oppose desktop's older marks.
        phone.exec("UPDATE sync_state SET previousCursor = COALESCE(previousCursor, cursor), cursor = NULL, fullResync = 1, pullFirst = 1, generation = generation + 1")
        phone.sync()
        assertEquals(emptyList<Long>(), phone.readChapters())
        desktop.sync()
        assertEquals(emptyList<Long>(), desktop.readChapters())
    }

    @Test fun aRequestStillHoldsAfterTheDeviceWasAwayForLong() {
        val phone = Device(chapters = 4)
        val desktop = Device(chapters = 4)
        desktop.mark(true, 1..4)
        phone.mark(false, 1..4)
        desktop.sync()
        account.expireCursors()
        phone.sync()
        assertEquals(emptyList<Long>(), phone.readChapters())
        desktop.sync()
        assertEquals(emptyList<Long>(), desktop.readChapters())
    }

    @Test fun aLongNovelSendsOnlyTheMarksThatDisagree() {
        val phone = Device(chapters = 1_000)
        val desktop = Device(chapters = 1_000)
        desktop.mark(true, listOf(10, 500, 990))
        phone.mark(false, 1..1_000)
        desktop.sync()
        val before = account.edits
        phone.sync()
        assertEquals(3, account.edits - before)
        assertEquals(emptyList<Long>(), phone.readChapters())
    }

    @Test fun withoutSyncNothingAskedForIsStored() {
        val alone = LibraryInstall(account, Random(1), Random(2), clock = clock)
        val novel = alone.save(NovelEntity(sourceId = 17, url = "/n/1", title = "Novel", favorite = true))
        alone.save(ChapterEntity(novelId = novel, url = "/c/1", name = "Chapter 1"))
        alone.exec(REQUEST_READ.replace(Regex(":\\w+"), "?"), 1L, 0L, 5L)
        assertEquals(0L, alone.long("SELECT COUNT(*) FROM read_requests"))
    }
}
