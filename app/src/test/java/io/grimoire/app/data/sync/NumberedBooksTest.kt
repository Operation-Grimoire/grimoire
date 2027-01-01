package io.grimoire.app.data.sync

import io.grimoire.app.data.book.NumberedChapter
import io.grimoire.app.data.book.addressesOf
import io.grimoire.app.data.book.bookOf
import io.grimoire.app.data.book.isAbsentChapter
import io.grimoire.app.data.book.passedPages
import io.grimoire.app.data.book.readOnlyHere
import io.grimoire.app.data.book.sourceChapterPlace
import io.grimoire.app.data.book.story
import io.grimoire.app.data.local.dao.REQUEST_READ
import io.grimoire.app.data.local.dao.UNLISTED_CHAPTERS
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.reading.ContinueResets
import io.grimoire.app.data.reading.resolveResume
import io.grimoire.app.data.reading.selectContinueChapter
import io.grimoire.reading.sync.ChapterMarks
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.PushResponse
import io.grimoire.reading.sync.RemoteFailure
import io.grimoire.reading.sync.StampedEdit
import io.grimoire.reading.sync.StampedHiddenLock
import io.grimoire.reading.sync.SyncDevice
import io.grimoire.reading.sync.SyncEdit
import io.grimoire.reading.sync.SyncEngine
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.SyncRecords
import io.grimoire.reading.sync.SyncRemote
import io.grimoire.reading.sync.SyncRemoteException
import io.grimoire.reading.sync.SyncSql
import io.grimoire.reading.sync.SyncSqlRow
import io.grimoire.reading.sync.SyncState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/**
 * Source EPUBs that earlier versions of the two apps numbered differently, on devices of one account that move to the
 * lasting addresses at different times, or never.
 */
class NumberedBooksTest {
    /** A document of the file: which of the two apps had it in its list, and what it was called there. */
    private class Page(val title: String, val phone: Boolean = true, val computer: Boolean = true, val text: String? = null)

    /** The first of these is the way of Persuasion: the computer left the headings of the volumes out. */
    private val volumes = listOf(
        Page("Persuasion"), Page("Volume the First", computer = false), Page("Kellynch"), Page("Uppercross"), Page("Lyme"),
        Page("Volume the Second", computer = false), Page("Bath"), Page("The Letter"), Page("Finis"),
    )
    private val counted = listOf(Page("Cover")) + Page("Volume 1", computer = false) + (1..3).map { Page("Chapter $it") } +
        Page("Volume 2", computer = false) + (1..3).map { Page("Chapter $it") }
    /** The way of Northanger Abbey: every page is called like the book. */
    private val alike = listOf(Page("Northanger Abbey"), Page("Northanger Abbey", computer = false)) + List(5) { Page("Northanger Abbey") }

    /** The same as the file is: the computer left the first page out, a cover without text. 34 chapters there, 33 here. */
    private val covered = listOf(Page("Start", computer = false)) + List(33) { Page("Northanger Abbey") }

    private val clock = TestClock()
    private val service = SyncModelFuzzTest.ModelService(clock.now)
    /** The answer to the next push is lost. */
    private var loses = false
    private val pushes = ArrayList<SyncEdit>()
    private val remote = object : SyncRemote by service {
        override suspend fun push(
            deviceId: String, clientToken: String, edits: List<StampedEdit>, hiddenLock: StampedHiddenLock?, cursor: String?, chapterMarks: ChapterMarks?,
        ): PushResponse {
            val answer = service.push(deviceId, clientToken, edits, hiddenLock, cursor, chapterMarks)
            pushes += edits.map { it.edit }
            if (loses) { loses = false; throw SyncRemoteException(RemoteFailure.UNAVAILABLE) }
            return answer
        }
    }
    private var seed = 5L
    /** Of the service's clock over the one of the devices. */
    private var ahead = 0L
    private fun advance() { clock.now += 2000; service.nowMillis = clock.now + ahead }

    /** [computer] says which app it has. To the code here its own list is the one of the phone, so a computer has both lists the other way round. */
    private inner class Device(pages: List<Page>, val computer: Boolean, has: Boolean = true, favorite: Boolean = true) {
        private inner class Edition(pages: List<Page>) {
            private fun list(of: (Page) -> Boolean, pages: List<Page>) = pages.withIndex().filter { of(it.value) }.map { NumberedChapter(it.value.title, it.index) }
            val book = bookOf(*pages.mapIndexed { i, page -> story(page.title, page.text ?: "What page $i tells") }.toTypedArray())
            val own = list(if (computer) Page::computer else Page::phone, pages)
            val file = addressesOf(book, own, list(if (computer) Page::phone else Page::computer, pages))
        }
        private var edition = Edition(pages)
        private val book get() = edition.book
        private val file get() = edition.file
        private val own = edition.own
        val app = LibraryInstall(remote, Random(++seed), Random(++seed), clock = clock)
        val sql get() = app.database.sql
        val novel = NovelEntity(sourceId = 7, url = "/book?id=1", title = "Book", favorite = favorite).let { it.copy(id = app.save(it)) }
        init { databases += app.database; app.install(); ContinueResets.install(sql); if (has) { advance(); app.numbered(novel, book, own) } }

        val moved get() = app.long("SELECT count(*) FROM epub_numbers") == 1L
        fun move() { advance(); app.download(novel, book, file, move = true) }
        /** The reader gets another edition of the book. Pages are counted by it from then on. */
        fun take(pages: List<Page>) { advance(); edition = Edition(pages); app.download(novel, book, file) }
        private var session = app.engine
        fun sync() { advance(); runBlocking { assertEquals(0, session.sync().rejected) } }
        /** As the app does it: after a sync the account says which app the others of [all] have, and another sync follows. */
        fun syncAndAsk(vararg all: Device) {
            sync()
            if (NumberWriters.asked(sql).isEmpty()) return
            knows(*(all.toList() - this).toTypedArray())
            sql.query("SELECT novelId FROM epub_numbers") { it.long(0)!! }.forEach { LibraryMirror.numbersToRead(sql, it) }
            sync()
        }
        /** Pulls, and sends nothing. */
        fun fetch() { advance(); runBlocking { checkNotNull(session.fetch()) } }
        fun signOut() = runBlocking {
            val scope = CoroutineScope(Job())
            SyncRunner(app.database, scope, SyncDevice(SyncDevice.Platform.ANDROID, "1.0"), { remote }).leave()
            scope.cancel()
        }
        fun signIn() {
            app.install()
            runBlocking { app.store.transaction { saveState(SyncState("owner", "dev_again${++seed}")) } }
            session = SyncEngine("owner", SyncDevice(SyncDevice.Platform.ANDROID, "1.0"), app.store, remote, clock, Random(++seed))
            sync()
        }
        fun knows(vararg others: Device) = NumberWriters.remember(sql, others.associate { other ->
            other.app.text("SELECT deviceId FROM sync_state")!! to if (other.computer == computer) SyncDevice.Platform.ANDROID else SyncDevice.Platform.DESKTOP_LINUX
        })

        fun has(page: Int) = moved || own.any { it.chapter == page }
        fun url(page: Int) = if (moved) file.addresses[page] else "${novel.url}/${own.indexOfFirst { it.chapter == page }}"
        fun pageOf(url: String): Int? = if (isAbsentChapter(url)) null else
            sourceChapterPlace(novel.url, url)?.let { own[it].chapter } ?: file.addresses.indexOf(url).takeIf { it >= 0 }
        private fun row(page: Int) = checkNotNull(app.long("SELECT id FROM chapters WHERE url = ?", url(page))) { "$page is not here" }

        fun mark(page: Int, read: Boolean = true) {
            advance()
            val row = row(page)
            val flag = if (read) 1L else 0L
            val changed = app.long("SELECT read FROM chapters WHERE id = ?", row) != flag
            val before = LibraryMirror.maxChangeId(sql)
            app.exec("UPDATE chapters SET read=?, firstReadAt=CASE WHEN ?=1 THEN COALESCE(firstReadAt,?) ELSE firstReadAt END WHERE id=?", flag, flag, clock.now, row)
            app.exec(REQUEST_READ.replace(Regex(":\\w+"), "?"), row, flag, clock.now)
            LibraryMirror.recordMarkAction(sql = sql, novelLocalId = novel.id, read = read, chapters = listOf(row to changed),
                changeStartId = before + 1, changeEndId = LibraryMirror.maxChangeId(sql), atMillis = clock.now, clock = clock)
        }
        fun place(page: Int, at: Double) { advance(); app.exec("UPDATE chapters SET readProgress = ? WHERE id = ?", at, row(page)) }
        fun placeOf(page: Int) = app.database.sql.query("SELECT readProgress FROM chapters WHERE id = ?", listOf(row(page))) { it.double(0) }.single()!!
        fun open(page: Int) { advance(); app.open(novel.id, url(page), clock.now) }

        /** The pages that are read, without those the reader was only past. A page that has no chapter any more is -1. */
        fun read(): Set<Int> {
            val passed = passedPages(sql, novel.id)
            return sql.query("SELECT id, url FROM chapters WHERE read = 1 AND novelId = ?", listOf(novel.id)) { it.long(0)!! to it.text(1)!! }
                .filter { it.first !in passed }.map { pageOf(it.second) ?: -1 }.toSortedSet()
        }
        fun passed(): Set<Int> = passedPages(sql, novel.id).map { pageOf(app.text("SELECT url FROM chapters WHERE id = ?", it)!!)!! }.toSortedSet()
        fun doubted(): Set<Int> = sql.query("SELECT c.url FROM numbered_marks m JOIN chapters c ON c.id = m.chapterId") { pageOf(it.text(0)!!) ?: -1 }.toSortedSet()

        /** The page the account resumes at, as this device reads it. */
        fun resume(): Int? {
            val novelId = SyncIds.novelId(7, novel.url)
            val record = SyncRecords(sql).resume(novelId)?.let { SourceChapters(sql).here(novel.id, it) } ?: return null
            return sql.query("SELECT url FROM chapters") { it.text(0)!! }.firstOrNull { SyncIds.chapterId(novelId, it) == record.chapterId }?.let(::pageOf)
        }
        /** What the Continue button opens, by what the novel page puts together. */
        fun continues(): Int? = runBlocking {
            val scope = CoroutineScope(Job())
            val target = SyncRunner(app.database, scope, SyncDevice(SyncDevice.Platform.ANDROID, "1.0"), { remote }).resumeTargetFor(7, novel.url)
            scope.cancel()
            val list = sql.query("SELECT id, url, chapterNumber, read, readProgress, firstReadAt FROM chapters WHERE novelId = ? AND id NOT IN ($UNLISTED_CHAPTERS)", listOf(novel.id)) {
                ChapterEntity(id = it.long(0)!!, novelId = novel.id, url = it.text(1)!!, name = "", chapterNumber = it.double(2)!!.toFloat(),
                    read = it.long(3) == 1L, readProgress = it.double(4)!!.toFloat(), firstReadAt = it.long(5))
            }
            val last = sql.query("SELECT chapterUrl, openedAt, chapterId FROM reading_history WHERE novelId = ? ORDER BY openedAt DESC, id DESC LIMIT 1", listOf(novel.id)) {
                Triple(it.text(0)!!, it.long(1)!!, it.long(2))
            }.firstOrNull()
            val nothing = list.all { !it.read && it.readProgress == 0f }
            val resume = resolveResume(
                7, novel.url, list, last?.first, last?.second, target?.resume, preferSyncedResume = target?.preferOverHistory == true,
                fallbackSyncedChapterUrl = target?.fallbackChapterUrl, fallbackSyncedOpenedAt = target?.fallbackOpenedAt,
                timing = ContinueResets.times(sql, novel.id, 7, novel.url, nothing, clock.now), latestHistoryChapterId = last?.third,
            )
            selectContinueChapter(list, resume)?.let { pageOf(it.url) }
        }
        fun opened(): Int? = app.text("SELECT chapterUrl FROM reading_history ORDER BY openedAt DESC, id DESC LIMIT 1")?.let(::pageOf)
    }

    private fun settle(vararg devices: Device) {
        repeat(4) { devices.forEach { it.sync() } }
        val before = service.seq
        devices.forEach { it.sync(); it.app.assertQuiet() }
        assertEquals("Sent again with no reader action", before, service.seq)
    }
    private fun records() = service.records.values.filterIsInstance<SyncRecord.ChapterState>()
    private val databases = ArrayList<LibraryDatabase>()
    private fun restart() { service.records.clear(); close() }
    @After fun close() { databases.forEach { it.close() }; databases.clear() }

    @Test fun everythingOfABookMovesWithItsTimes() {
        val phone = Device(volumes, computer = false)
        phone.mark(2); phone.place(3, .4); phone.open(3); phone.mark(4); phone.mark(4, read = false)
        settle(phone)
        val then = records().associate { it.chapterTitle to it.hlc.wallMillis }
        phone.mark(6) // Waits through the move.
        phone.move()
        assertEquals(setOf(2, 6), phone.read())
        assertEquals(.4, phone.placeOf(3), 1e-6)
        assertEquals(3, phone.opened())
        assertEquals(3, phone.resume())
        assertEquals(emptySet<Int>(), phone.doubted())
        settle(phone)
        val now = records().filter { it.chapterUrl.startsWith("epub:") }
        assertEquals(setOf("Kellynch", "Uppercross", "Lyme", "Bath"), now.map { it.chapterTitle }.toSet())
        for (record in now) if (record.chapterTitle != "Bath") assertEquals("${record.chapterTitle}", then[record.chapterTitle], record.hlc.wallMillis)
        phone.move()
        settle(phone)
        assertEquals(setOf(2, 6), phone.read())
    }

    @Test fun bothMoveInEitherOrder() {
        for (pages in listOf(volumes, counted)) for (phoneFirst in listOf(true, false)) {
            restart()
            val phone = Device(pages, computer = false)
            val computer = Device(pages, computer = true)
            phone.mark(7); phone.place(3, .4); computer.mark(8)
            settle(phone, computer)
            computer.mark(2)
            val (a, b) = if (phoneFirst) phone to computer else computer to phone
            a.move(); settle(a, b); b.move(); settle(b, a)
            assertEquals(setOf(2, 7, 8), phone.read())
            assertEquals(setOf(2, 7, 8), computer.read())
            for (device in listOf(phone, computer)) assertEquals(.4, device.placeOf(3), 1e-6)
        }
    }

    @Test fun anOldComputerIsUnderstoodAndShowsNothingWrong() {
        val phone = Device(volumes, computer = false)
        val computer = Device(volumes, computer = true)
        phone.mark(7); settle(phone, computer); phone.move(); settle(phone, computer)
        computer.mark(4); computer.place(6, .5); settle(computer, phone)
        assertEquals(setOf(4, 7), phone.read())
        assertEquals(.5, phone.placeOf(6), 1e-6)
        val before = computer.read()
        phone.mark(3); settle(phone, computer)
        assertEquals(before, computer.read())
        computer.mark(4, read = false); settle(computer, phone)
        assertEquals("A later unread there", setOf(3, 7), phone.read())
        phone.mark(4); settle(phone, computer)
        computer.move(); settle(computer, phone)
        assertEquals(setOf(3, 4, 7), computer.read())
        assertEquals(phone.read(), computer.read())
    }

    @Test fun aNewPhoneReadsWhatTheAccountHasUnderNumbers() {
        val phone = Device(volumes, computer = false)
        val computer = Device(volumes, computer = true)
        phone.mark(7); computer.mark(8); phone.place(3, .4); computer.open(4)
        settle(phone, computer)
        val fresh = Device(volumes, computer = false, has = false)
        settle(fresh)
        fresh.move(); settle(fresh)
        assertEquals(setOf(7, 8), fresh.read())
        assertEquals(.4, fresh.placeOf(3), 1e-6)
        assertEquals(4, fresh.resume())
    }

    @Test fun continueGoesToTheChapterTheOldNumberMeant() {
        for (phoneMoves in listOf(true, false)) {
            restart()
            val phone = Device(volumes, computer = false)
            val computer = Device(volumes, computer = true)
            phone.open(2); settle(phone, computer)
            computer.open(7); settle(computer, phone)
            val (moves, other) = if (phoneMoves) phone to computer else computer to phone
            moves.move(); settle(moves, other)
            assertEquals(7, moves.resume())
            assertEquals(7, moves.opened())
            other.open(3); settle(other, moves)
            assertEquals(3, moves.resume())
            assertEquals(3, moves.opened())
        }
    }

    /** The move, or what the old computer does, falls into the time without an account. */
    @Test fun aSignOutInBetween() {
        for (heard in listOf(false, true)) for (movesSignedOut in listOf(false, true)) {
            restart()
            val what = "heard $heard, moves signed out $movesSignedOut"
            val phone = Device(volumes, computer = false)
            val computer = Device(volumes, computer = true)
            phone.mark(2); phone.open(3); settle(phone, computer)
            if (!movesSignedOut) phone.move()
            fun computerReadsOn() { computer.mark(3); computer.open(7); settle(computer) }
            if (heard) { computerReadsOn(); phone.sync() }
            phone.signOut()
            if (!heard) computerReadsOn()
            if (movesSignedOut) phone.move()
            phone.mark(4); phone.open(3)
            phone.signIn()
            settle(phone, computer)
            assertEquals(what, setOf(2, 3, 4), phone.read())
            // Heard of before: a reread. Otherwise it was simply behind.
            assertEquals(what, if (heard) 3 else 7, phone.resume())
            computer.move(); settle(computer, phone)
            assertEquals(what, setOf(2, 3, 4), computer.read())
            assertEquals(what, phone.resume(), computer.resume())
        }
    }

    /** Openings made while two devices did not hear of each other, one of them with the old numbers. */
    @Test fun aFinishUnderAnOldNumberCountsForContinue() {
        restart()
        var phone = Device(volumes, computer = false)
        var computer = Device(volumes, computer = true)
        phone.move(); settle(phone, computer)
        computer.mark(3); computer.open(7); settle(computer)
        phone.open(3)
        settle(phone, computer)
        assertEquals("3 was finished on the computer, unknown to the phone", 7, phone.resume())
        assertEquals(setOf(3), phone.read())

        restart()
        phone = Device(volumes, computer = false)
        computer = Device(volumes, computer = true)
        phone.move(); settle(phone, computer)
        phone.open(7)
        computer.mark(3); computer.open(3); settle(computer)
        settle(phone, computer)
        assertEquals("the computer knew that it had finished 3, and reads it again", 3, phone.resume())
    }

    /** Another device began the book again, and this one heard of that under the old numbers. */
    @Test fun aBookBegunAgainElsewhereBeginsAgainAfterTheMove() {
        for (otherIsComputer in listOf(false, true)) {
            restart()
            val phone = Device(volumes, computer = false)
            val other = Device(volumes, computer = otherIsComputer)
            phone.mark(6); phone.open(7); settle(phone, other); phone.knows(other); other.knows(phone)
            if (otherIsComputer) other.mark(6)
            other.mark(6, read = false); settle(other, phone)
            if (!otherIsComputer) assertEquals(0, phone.continues())
            phone.move()
            if (!otherIsComputer) assertEquals("Before the next sync", 0, phone.continues())
            settle(phone, other)
            assertEquals("computer $otherIsComputer", 0, phone.continues())
        }
    }

    /** The move alone, before the next sync, changes nothing of what Continue opens, and nor does that sync. */
    @Test fun continueIsRightAtOnceAfterTheMove() {
        val failures = ArrayList<String>()
        for (otherIsComputer in listOf(false, true)) repeat(ROUNDS) { round ->
            restart()
            val random = Random(round * 11L + 3)
            val phone = Device(volumes, computer = false)
            val other = Device(volumes, computer = otherIsComputer)
            settle(phone, other); phone.knows(other); other.knows(phone)
            val done = ArrayList<String>()
            repeat(12) {
                val device = if (random.nextInt(3) > 0) other else phone
                val who = if (device === phone) "phone" else "other"
                val page = random.nextInt(volumes.size).takeIf(device::has) ?: return@repeat
                when (random.nextInt(8)) {
                    0, 1 -> { device.mark(page); done += "$who marks $page" }
                    2, 3, 4 -> { device.open(page); done += "$who opens $page" }
                    5 -> { device.place(page, .5); done += "$who place $page" }
                    6 -> { volumes.indices.filter(device::has).forEach { device.mark(it, read = false); if (device.placeOf(it) > 0) device.place(it, 0.0) }; ContinueResets.remember(device.sql, device.novel.id, clock.now); done += "$who starts again" }
                    else -> { settle(other, phone); done += "sync" }
                }
            }
            if (random.nextBoolean()) { settle(other, phone); done += "sync" }
            val before = phone.continues()
            phone.move()
            val now = phone.continues()
            val read = phone.read()
            if (random.nextInt(4) == 0) {
                val page = random.nextInt(volumes.size)
                phone.open(page)
                if (page !in read && phone.continues() != page) failures += "$otherIsComputer $round: opened $page, continues ${phone.continues()}; $done"
                return@repeat
            }
            phone.sync(); phone.sync()
            val then = phone.continues()
            // Before the move the phone did not know which chapters the numbers of a computer meant, and the sync can bring a mark.
            val known = otherIsComputer || before == now
            if (!known || now != then && phone.read() == read) failures += "$otherIsComputer $round: before $before, now $now, after sync $then; $done"
        }
        assertEquals("${failures.size}\n" + failures.take(12).joinToString("\n"), 0, failures.size)
    }

    /**
     * This device read something under an old number and has not sent it when the book moves. Another one took it back
     * since. It ends as it does for a book that does not move, and the older mark is not sent from the new address.
     */
    @Test fun aLaterUnreadOfAnotherDeviceStandsOverWhatWaitsThroughTheMove() {
        val failures = ArrayList<String>()
        for (otherIsComputer in listOf(false, true)) for (what in listOf("mark", "place", "both")) for (heard in listOf(false, true)) for (known in listOf(false, true)) for (otherMoved in listOf(false, true)) for (syncs in 0..3) {
            fun run(moves: Boolean): String {
                restart()
                val phone = Device(volumes, computer = false)
                val other = Device(volumes, computer = otherIsComputer && moves)
                settle(phone, other); phone.knows(other); other.knows(phone)
                if (known) { other.mark(6); other.place(6, .3); settle(other, phone); phone.mark(6, read = false) }
                fun between() { if (syncs > 0) other.sync(); if (syncs == 2) phone.fetch(); if (syncs == 3) phone.sync() }
                if (otherMoved && moves) other.move()
                if (what != "mark") { phone.place(6, .5); between() }
                if (what != "place") { phone.mark(6); between() }
                if (!known) { other.mark(6); between() }
                other.mark(6, read = false); between()
                if (known) other.place(6, 0.0)
                other.sync(); other.sync()
                if (heard) phone.fetch()
                if (moves) phone.move()
                val sent = pushes.size
                settle(phone, other)
                if (moves) { other.move(); settle(other, phone) }
                val again = moves && pushes.drop(sent).any { edit -> edit is SyncEdit.PutChapterState && edit.read?.read == true }
                return "read ${phone.read()} ${other.read()} places ${phone.placeOf(6)} ${other.placeOf(6)} again $again"
            }
            val expected = run(moves = false)
            val case = "computer $otherIsComputer, $what, heard $heard, known $known, other moved $otherMoved, syncs $syncs"
            assertTrue("$case: $expected", expected.startsWith("read [] []") && (!known && what != "mark" || "places 0.0 0.0" in expected))
            run(moves = true).let { if (it != expected) failures += "$case: $it, not moved: $expected" }
        }
        assertEquals("${failures.size}\n" + failures.joinToString("\n"), 0, failures.size)
    }

    /** Two records about one chapter come in one sync, or in two: the mark that arrived is nothing this device said itself. */
    @Test fun aMarkThatArrivesInTheSameSyncIsNotOfThisDevice() {
        val failures = ArrayList<String>()
        for (oldIsComputer in listOf(false, true)) for (unsent in listOf(false, true)) for (placed in listOf(false, true)) for (between in listOf(false, true)) for (moved in listOf(false, true)) {
            restart()
            val old = Device(volumes, computer = oldIsComputer)
            val tablet = Device(volumes, computer = false)
            val phone = Device(volumes, computer = false)
            val all = arrayOf(old, tablet, phone)
            settle(*all)
            for (device in all) device.knows(*(all.toList() - device).toTypedArray())
            if (moved) old.move()
            tablet.move(); phone.move()
            if (unsent) phone.place(6, .1)
            tablet.mark(6); tablet.sync()
            if (between) phone.sync()
            if (placed) old.place(6, .5)
            old.mark(6); old.mark(6, read = false); old.sync()
            phone.sync()
            val first = phone.read()
            settle(*all); old.move(); settle(*all)
            if (first.isNotEmpty() || all.any { it.read().isNotEmpty() }) {
                failures += "computer $oldIsComputer, unsent $unsent, placed $placed, between $between, moved $moved: first $first, then ${all.map { it.read() }}"
            }
        }
        assertEquals("${failures.size}\n" + failures.joinToString("\n"), 0, failures.size)
    }

    /** The same with a place: the account's is of an old number and of the new address, and this device has an older one. */
    @Test fun aPlaceThatArrivesInTheSameSyncIsNotOfThisDevice() {
        for (fetched in listOf(false, true)) {
            restart()
            val a = Device(volumes, computer = false)
            val b = Device(volumes, computer = false)
            settle(a, b); a.knows(b); b.knows(a)
            b.move(); a.place(0, .2); b.place(0, .1); a.mark(0); a.sync(); a.move(); a.place(0, .9); a.sync()
            if (fetched) b.fetch()
            b.sync(); settle(a, b)
            for (device in listOf(a, b)) {
                assertEquals("fetched $fetched", .9, device.placeOf(0), 1e-6)
                assertEquals("fetched $fetched", setOf(0), device.read())
            }
        }
    }

    /** With no work for each chapter that grows with the book: 10,000 took six seconds in one write. */
    @Test fun takingBackALongBookIsQuick() {
        for (passed in listOf(false, true)) {
            restart()
            val app = LibraryInstall(remote, Random(++seed), Random(++seed), clock = clock).also { databases += it.database; it.install() }
            val novel = app.save(NovelEntity(sourceId = 7, url = "/long", title = "Long", favorite = true))
            fun time(count: Int): Long {
                app.exec("DELETE FROM chapters")
                app.exec("WITH RECURSIVE k(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM k WHERE i < $count) INSERT INTO chapters (novelId, url, name, uploadDate, chapterNumber, read, " +
                    "readProgress, readAnchorItemIndex, readAnchorItemOffset, downloadStatus, queueOrder, wordCount, locked, firstReadAt) " +
                    "SELECT $novel, '/long/' || i, 'Chapter ' || i, 0, i, i % 1000 != 0, 0, 0, 0, 0, 0, 0, 0, 5 FROM k")
                if (passed) readOnlyHere(app.database.sql, app.database.sql.query("SELECT id FROM chapters WHERE read = 0") { it.long(0)!! })
                app.exec("INSERT OR IGNORE INTO read_requests (chapterId, read, at) SELECT id, 0, 7 FROM chapters")
                val start = System.nanoTime()
                app.exec("UPDATE chapters SET read = 0 WHERE novelId = ?", novel)
                assertEquals(0L, app.long("SELECT count(*) FROM chapters WHERE read = 1"))
                assertEquals(0L, app.long("SELECT count(*) FROM read_requests WHERE onlyHere > 0"))
                return (System.nanoTime() - start) / 1_000_000
            }
            time(1000)
            val long = time(10_000)
            assertTrue("passed pages $passed: $long ms", long < 1500)
        }
    }

    /** Pages that count as read only because the reader was past them say nothing once nothing else is read. */
    @Test fun pagesThatWereOnlyPassedMakeNoBookBegun() {
        for (byHand in listOf(false, true)) {
            restart()
            val phone = Device(volumes, computer = true)
            val other = Device(volumes, computer = false)
            settle(phone, other); phone.knows(other); other.knows(phone)
            phone.mark(0); phone.mark(2); phone.open(3); settle(phone, other)
            phone.move(); other.move(); settle(phone, other)
            assertEquals(setOf(1), phone.passed())
            val reader = if (byHand) phone else other
            reader.mark(0, read = false)
            settle(other, phone)
            assertEquals("Something else is read still", setOf(1), phone.passed())
            reader.mark(2, read = false)
            settle(other, phone)
            assertEquals("by hand $byHand", emptySet<Int>(), phone.passed())
            assertEquals("by hand $byHand", 0L, phone.app.long("SELECT count(*) FROM chapters WHERE read = 1"))
            assertEquals("by hand $byHand", 0, phone.continues())
            assertTrue(records().none { it.chapterTitle.orEmpty().startsWith("Volume") })
        }
    }

    /** It was read elsewhere, moved here, and only then came into the library. */
    @Test fun aBookThatComesIntoTheLibraryAfterItsMove() {
        for (moveFirst in listOf(true, false)) {
            restart()
            val computer = Device(volumes, computer = true)
            computer.mark(4); computer.place(6, .5); computer.open(6)
            val phone = Device(volumes, computer = false, favorite = false)
            if (moveFirst) phone.move()
            settle(computer, phone)
            if (!moveFirst) phone.move()
            phone.app.exec("UPDATE novels SET favorite = 1")
            settle(phone, computer)
            assertEquals("$moveFirst", setOf(4), phone.read())
            assertEquals("$moveFirst", .5, phone.placeOf(6), 1e-6)
            assertEquals("$moveFirst", 6, phone.continues())
        }
    }

    /** Clearing History is the reader's decision. A later opening elsewhere is something new, and is listed. */
    @Test fun aClearedLineOfHistoryStaysCleared() {
        for (openedHere in listOf(true, false)) for (beforeTheMove in listOf(true, false)) for (then in listOf("sync", "answer", "mark")) {
            restart()
            val what = "opened here $openedHere, cleared before the move $beforeTheMove, then $then"
            val phone = Device(volumes, computer = false)
            // Before the move this phone understands only the numbers of its own app.
            val other = Device(volumes, computer = openedHere)
            settle(phone, other)
            if (then != "answer") phone.knows(other)
            (if (openedHere) phone else other).let { it.open(4); it.place(4, .3) }
            settle(phone, other)
            assertEquals(what, 4, phone.opened())
            fun clear() {
                phone.app.exec("DELETE FROM reading_history")
                assertEquals(what, 0L, phone.app.long("SELECT COUNT(*) FROM sync_known_read"))
                phone.sync()
            }
            if (beforeTheMove) clear()
            phone.move(); phone.sync()
            if (!beforeTheMove) clear()
            when (then) {
                "answer" -> phone.syncAndAsk(phone, other)
                "mark" -> { other.mark(7); other.sync() }
            }
            settle(phone, other)
            assertEquals(what, null, phone.opened())
            assertEquals(what, 4, phone.continues())
            assertEquals(what, .3, phone.placeOf(4), 1e-6)

            other.open(8); settle(other, phone)
            phone.syncAndAsk(phone, other)
            assertEquals(what, 8, phone.opened())
        }
    }

    /**
     * The other device finishes three chapters, or reads the start of them, and says so by its numbers. The phone reads one
     * of them again, or on, outside the library.
     */
    private fun readAgainOutside(pages: List<Page>, computer: Boolean, moves: String, known: Boolean = true, later: Boolean = false, finished: Boolean = true): Pair<Device, Device> {
        restart()
        val phone = Device(pages, computer = false)
        val other = Device(pages, computer = computer)
        settle(phone, other)
        for (page in listOf(2, 3, 4)) { if (finished) other.mark(page); other.place(page, if (finished) 1.0 else .2) }
        other.open(6); settle(other, phone)
        if (moves == "before") phone.move()
        if (known) phone.syncAndAsk(phone, other)
        settle(phone, other)
        phone.app.exec("UPDATE novels SET favorite = 0"); phone.sync()
        if (moves == "outside") phone.move()
        phone.open(3); phone.place(3, .4)
        // The book has left the library there too, once it hears of that.
        if (later) { other.sync(); other.open(3); other.place(3, .5); other.place(3, 1.0); other.open(6); other.sync() }
        phone.app.exec("UPDATE novels SET favorite = 1"); phone.sync()
        if (moves == "after") phone.move()
        settle(phone, other)
        return phone to other
    }

    @Test fun aChapterReadAgainOutsideTheLibraryKeepsItsPlace() {
        for (finished in listOf(true, false)) for ((computer, moves) in listOf(true to "before", false to "before", false to "outside", false to "after")) for (later in listOf(false, true)) {
            val (phone, other) = readAgainOutside(volumes, computer, moves, later = later, finished = finished)
            for (both in listOf(false, true)) {
                if (both) { other.move(); settle(other, phone) }
                for (device in listOf(phone, other)) {
                    val what = "finished $finished, computer $computer, moves $moves, read to the end later $later, both moved $both, ${if (device === phone) "phone" else "other"}"
                    // An old computer understands a lasting address only once its book moved.
                    if (!both && !device.moved && phone.moved) continue
                    assertEquals(what, if (later) 1.0 else .4, device.placeOf(3), 1e-6)
                    assertEquals(what, if (later) 6 else 3, device.continues())
                }
            }
        }
    }

    /** The other device marks a chapter unread again, by its number, while the phone has the book outside the library and shows it as finished. */
    @Test fun aFinishTakenBackUnderANumberStaysTakenBack() {
        for (computer in listOf(true, false)) for (moves in listOf("before", "outside")) for (again in listOf(true, false)) {
            restart()
            val what = "computer $computer, moves $moves, read again $again"
            val phone = Device(volumes, computer = false)
            val other = Device(volumes, computer = computer)
            settle(phone, other)
            for (page in listOf(2, 3, 4)) { other.mark(page); other.place(page, 1.0) }
            other.open(6); settle(other, phone)
            if (moves == "before") phone.move()
            phone.syncAndAsk(phone, other)
            settle(phone, other)
            phone.app.exec("UPDATE novels SET favorite = 0"); phone.sync()
            if (moves == "outside") phone.move()
            other.sync(); other.app.exec("UPDATE novels SET favorite = 1"); other.sync()
            other.place(3, .0); other.mark(3, read = false); other.sync()
            if (again) { phone.open(3); phone.place(3, .4) }
            phone.app.exec("UPDATE novels SET favorite = 1"); phone.sync()
            settle(phone, other)
            other.move(); settle(other, phone)
            for (device in listOf(phone, other)) {
                assertEquals(what, setOf(2, 4), device.read())
                if (again) assertEquals(what, .4, device.placeOf(3), 1e-6)
                if (again) assertEquals(what, 3, device.continues())
            }
        }
    }

    /** Which chapter the account's word is about is in doubt: nothing is said of this one. */
    @Test fun aChapterReadAgainOutsideTheLibraryWaitsWhileInDoubt() {
        for (moves in listOf("before", "outside")) {
            val (phone, computer) = readAgainOutside(alike, computer = true, moves, known = false)
            assertEquals(moves, .4, phone.placeOf(3), 1e-6)
            assertEquals(moves, 3, phone.continues())
            assertEquals(moves, listOf(1.0, 1.0, 1.0), (2..4).map(computer::placeOf))
            assertEquals(moves, 6, computer.continues())
        }
    }

    /** What nobody said is not sent: that a chapter is unread, or has no place, when only the other was done to it. */
    @Test fun aPlaceSavedAfterTheMoveTakesNoMarkBackAndAMarkNoPlace() {
        for (otherIsComputer in listOf(true, false)) for (otherMoved in listOf(true, false)) {
            restart()
            val what = "computer $otherIsComputer, moved $otherMoved"
            val phone = Device(volumes, computer = false)
            val other = Device(volumes, computer = otherIsComputer)
            settle(phone, other)
            if (otherMoved) other.move()
            other.mark(4); other.place(6, .6); settle(other)
            phone.move()
            phone.place(4, .3); phone.mark(6)
            settle(phone, other)
            if (!otherMoved) { other.move(); settle(other, phone) }
            for (device in listOf(phone, other)) {
                assertEquals(what, setOf(4, 6), device.read())
                assertEquals(what, .3, device.placeOf(4), 1e-6)
                assertEquals(what, .6, device.placeOf(6), 1e-6)
            }
        }
    }

    /** Both apps had the document at numbers of their own, and one has the mark, the other the place. */
    @Test fun aMarkAndAPlaceUnderTwoNumbersOfOneChapter() {
        val phone = Device(volumes, computer = false)
        val computer = Device(volumes, computer = true)
        phone.mark(6); settle(phone); computer.place(6, .5); settle(computer)
        val fresh = Device(volumes, computer = false, has = false)
        settle(fresh); fresh.move(); settle(fresh)
        assertEquals(setOf(6), fresh.read())
        assertEquals(.5, fresh.placeOf(6), 1e-6)
    }

    /** The first sync after the move writes something of every chapter. It reads the book once for that, not once for each. */
    @Test fun aLongBookIsNotReadAgainForEachChapter() {
        val pages = List(200) { Page("Chapter ${it + 1}") }
        val phone = Device(pages, computer = false)
        phone.move()
        var reads = 0
        val sources = SourceChapters(object : SyncSql by phone.sql {
            override fun <T> query(sql: String, args: List<Any?>, read: (SyncSqlRow) -> T): List<T> {
                if ("source_chapter_identities k" in sql) reads++
                return phone.sql.query(sql, args, read)
            }
        })
        val rows = phone.sql.query("SELECT id FROM chapters", emptyList()) { it.long(0)!! }
        val decision = SourceChapters.Decision(Hlc(clock.now, 0, "dev"), null, "/old")
        for (row in rows) sources.decided(phone.novel.id, row, decision)
        for (row in rows) assertEquals(decision.toString(), sources.decision(phone.novel.id, row).toString())
        assertEquals(1, reads)
        assertEquals(decision.toString(), SourceChapters(phone.sql).decision(phone.novel.id, rows.last()).toString())
    }

    @Test fun equalTitlesNeedToKnowTheApp() {
        for (known in listOf(true, false)) {
            restart()
            val phone = Device(alike, computer = false)
            val computer = Device(alike, computer = true)
            settle(phone, computer)
            if (known) phone.knows(computer)
            computer.mark(4); settle(computer, phone)
            assertEquals("The old fault: another page with that name", setOf(3), phone.read())
            phone.mark(6); settle(phone)
            phone.move()
            assertEquals("It stays here, and is no one else's", setOf(3), phone.doubted())
            settle(phone)
            assertEquals(if (known) setOf(3, 4, 6) else setOf(3, 6), phone.read())
            assertTrue(records().none { it.chapterUrl == phone.url(3) })
            // The reader has the last word.
            phone.mark(3); settle(phone)
            assertEquals(emptySet<Int>(), phone.doubted())
            assertTrue(records().single { it.chapterUrl == phone.url(3) }.read)
            computer.mark(5); settle(computer, phone)
            assertEquals(known, 5 in phone.read())
        }
    }

    /**
     * A mark in doubt is not sent, however often the book is stored again: from the same file, after its download was deleted,
     * and from other editions, also from one that does not have the chapter. Signing out and in does not send it either.
     */
    @Test fun aDoubtLastsWhenTheBookIsStoredAgain() {
        val texts = alike.mapIndexed { at, page -> Page(page.title, page.phone, page.computer, "What page $at tells") }
        val preface = listOf(Page("Northanger Abbey", text = "A new preface")) + texts
        val without = texts.filterIndexed { at, _ -> at != 3 }
        val mixed = listOf(preface[0], texts[0], texts[3], texts[6], texts[4])
        val again = mapOf<String, List<Pair<Int, Device.() -> Unit>>>(
            "not again" to emptyList(),
            "the same file" to listOf(3 to { move() }, 3 to { move() }),
            "the same file as an edition" to listOf(3 to { take(texts) }),
            "deleted and loaded again" to listOf(3 to {
                app.exec("DELETE FROM chapter_content"); app.exec("UPDATE chapters SET downloadStatus = 0"); move()
            }),
            "another edition" to listOf(4 to { take(preface) }),
            "another edition and back" to listOf(4 to { take(preface) }, 4 to { move() }, 3 to { take(texts) }),
            "an edition without the chapter" to listOf(-1 to { take(without) }),
            "one without it and back" to listOf(-1 to { take(without) }, -1 to { move() }, 3 to { take(texts) }),
            "one without it and another" to listOf(-1 to { take(without) }, 2 to { take(mixed) }, 4 to { take(preface) }),
        )
        for ((what, steps) in again) for (between in listOf(true, false)) for (known in listOf(true, false)) {
            restart()
            val case = "$what, synced between $between, known $known"
            val phone = Device(texts, computer = false)
            val computer = Device(texts, computer = true)
            settle(phone, computer)
            if (known) phone.knows(computer)
            computer.mark(4); settle(computer, phone)
            phone.mark(6); settle(phone)
            phone.move()
            if (between) settle(phone)
            val addresses = hashSetOf(phone.url(3))
            var page = 3
            for ((at, step) in steps) {
                phone.step()
                page = at
                assertEquals(case, setOf(at), phone.doubted())
                assertTrue(case, at in phone.read())
                if (at >= 0) addresses += phone.url(at)
                if (between) settle(phone)
            }
            settle(phone)
            phone.signOut(); phone.signIn(); settle(phone)
            assertEquals(case, setOf(page), phone.doubted())
            assertEquals(case, emptyList<Any>(), records().filter { it.chapterUrl in addresses })
            if (page < 0) continue
            // The reader has the last word.
            phone.mark(page); settle(phone)
            assertEquals(case, emptySet<Int>(), phone.doubted())
            assertTrue(case, records().single { it.chapterUrl == phone.url(page) }.read)
        }
    }

    /**
     * The everyday case: read on one device, and then both move. The device that moves knows a place by a number of which
     * it cannot say whose it is, and must not pass on its own reading of it. In every order, and with an opening made
     * after the move and before the next sync.
     */
    @Test fun theLastPlaceStaysWhereItWasReadWithEqualTitles() {
        val failures = ArrayList<String>()
        for (reads in listOf("phone", "computer", "tablet")) for (heard in listOf(true, false)) for (movesFirst in listOf("phone", "computer")) for (offline in listOf(true, false))
            for (opens in listOf(null, 20)) for (page in listOf(8, 9)) {
                restart(); pushes.clear()
                val phone = Device(covered, computer = false)
                val computer = Device(covered, computer = true)
                val tablet = Device(covered, computer = false)
                val all = if (reads == "tablet") arrayOf(tablet, phone, computer) else arrayOf(phone, computer)
                fun together() { repeat(3) { all.forEach { it.syncAndAsk(*all) } } }
                val reader = when (reads) { "phone" -> phone; "computer" -> computer; else -> tablet }
                val case = "$reads reads $page, heard $heard, $movesFirst first, offline $offline, then opens $opens"
                fun check(what: String, right: Boolean) { if (!right) failures += "$case: $what, ${all.map { "${it.continues()} ${it.opened()}" }}" }
                together()
                reader.open(page)
                val placed = page == 8 // Without it the account has the opening alone.
                if (placed) reader.place(page, .4)
                if (heard) { reader.sync(); all.forEach { it.sync() } }
                val (first, second) = if (movesFirst == "phone") phone to computer else computer to phone
                val before = first.continues()
                first.move()
                check("at once", first.continues() == if (first.opened() == null) 0 else before)
                if (first === reader) check("at once at its place", first.continues() == page)
                if (offline && opens != null) { first.open(opens); check("the opening at once", first.continues() == opens) }
                if (offline) { second.move(); check("the second at once", second !== reader || second.continues() == page) }
                if (!heard) reader.syncAndAsk(*all)
                together()
                if (!offline) {
                    check("one moved", first.continues() == page && first.opened() == page)
                    if (opens != null) { first.open(opens); together() }
                    second.move()
                }
                together()
                if (reads == "tablet") { tablet.move(); together() }
                val last = opens ?: page
                for (device in all) {
                    check("at the end", device.continues() == last && device.opened() == last)
                    check("place", device.placeOf(page) == if (placed) .4 else 0.0)
                }
                val addresses = pushes.filterIsInstance<SyncEdit.PutResume>().map { it.chapterId }.toSet()
                val wrong = covered.indices.filter { it != page && it != opens && SyncIds.chapterId(SyncIds.novelId(7, phone.novel.url), phone.url(it)) in addresses }
                check("sent places at $wrong", wrong.isEmpty())
                val seq = service.seq
                all.forEach { it.syncAndAsk(*all); it.app.assertQuiet() }
                check("sent again", service.seq == seq)
            }
        assertEquals("${failures.size}\n" + failures.joinToString("\n"), 0, failures.size)
    }

    /**
     * The account's place and the chapter opened here after it have the same old number, so nothing was sent of the opening:
     * to earlier versions they were one chapter. After the move they are two, and the later one counts.
     */
    @Test fun anOpeningUnderTheSameNumberAsTheAccountsPlaceCounts() {
        for (readsFirst in listOf("phone", "computer")) for (movesFirst in listOf("phone", "computer")) for (known in listOf(true, false)) {
            restart()
            val phone = Device(covered, computer = false)
            val computer = Device(covered, computer = true)
            val all = arrayOf(phone, computer)
            fun together() = repeat(3) { all.forEach { it.syncAndAsk(*all) } }
            together()
            if (known) { phone.knows(computer); computer.knows(phone) }
            val (one, two) = if (readsFirst == "phone") phone to computer else computer to phone
            val (first, second) = if (movesFirst == "phone") phone to computer else computer to phone
            one.open(9); together()
            // What the released app shows as this place, and the reader reads on there.
            val page = checkNotNull(two.continues())
            assertEquals(if (one === phone) 10 else 8, page)
            two.open(page); together()
            first.move(); together(); second.move(); together()
            for (device in all) assertEquals("$readsFirst read first, $movesFirst moves first, known $known", page, device.continues())
        }
    }

    /** The book left the library, moved, and comes back while nobody knows yet whose number the place is: only an opening here has a say. */
    @Test fun aBookThatComesBackInDoubtClaimsNothing() {
        for (drift in listOf(-40L, 0L, 40L)) for (moveOut in listOf(true, false)) {
            restart()
            val phone = Device(covered, computer = false)
            val computer = Device(covered, computer = true)
            repeat(3) { phone.sync(); computer.sync() }
            computer.open(9); computer.sync(); phone.sync()
            phone.app.exec("UPDATE novels SET favorite = 0")
            if (moveOut) { phone.move(); phone.sync() } else { phone.sync(); phone.move() }
            phone.app.exec("UPDATE novels SET favorite = 1")
            ahead = drift
            repeat(3) { phone.syncAndAsk(phone, computer); computer.syncAndAsk(phone, computer) }
            ahead = 0
            computer.move(); repeat(3) { computer.syncAndAsk(phone, computer); phone.syncAndAsk(phone, computer) }
            assertEquals("drift $drift, moves outside $moveOut", listOf(9, 9), listOf(phone.continues(), computer.continues()))
        }
    }

    /** That the app of the others is known only once the account was asked for it changes nothing in the end. */
    @Test fun askingLateEndsAsKnowingBefore() {
        val failures = ArrayList<String>()
        repeat(ROUNDS * 2) { round ->
            fun run(known: Boolean): Pair<String, List<String>> {
                restart()
                val random = Random(round * 13L + 1)
                val phone = Device(covered.take(8), computer = false)
                val computer = Device(covered.take(8), computer = true)
                val all = arrayOf(phone, computer)
                val done = ArrayList<String>()
                fun sync(device: Device) = if (known) { device.sync(); advance(); device.sync() } else device.syncAndAsk(*all)
                all.forEach { it.sync() }
                if (known) { phone.knows(computer); computer.knows(phone) }
                repeat(14) {
                    val device = all[random.nextInt(2)]
                    val who = if (device === phone) "phone" else "computer"
                    val page = random.nextInt(8)
                    when (random.nextInt(10)) {
                        0 -> if (!device.moved) { device.move(); done += "$who moves" }
                        1, 2 -> if (device.has(page)) { device.mark(page); done += "$who marks $page" }
                        3, 4, 5 -> if (device.has(page)) { device.open(page); done += "$who opens $page" }
                        6 -> if (device.has(page)) { device.place(page, .5); done += "$who place $page" }
                        else -> { sync(device); done += "$who syncs" }
                    }
                }
                all.forEach { if (!it.moved) it.move() }
                repeat(3) { all.forEach(::sync) }
                return "continues ${all.map { it.continues() }}, read ${all.map { it.read() }}, in doubt ${all.map { it.doubted() }}" to done
            }
            val (expected, done) = run(known = true)
            val (late, _) = run(known = false)
            if (late != expected) failures += "$round: $late, known before: $expected; $done"
        }
        assertEquals("${failures.size}\n" + failures.take(12).joinToString("\n"), 0, failures.size)
    }

    @Test fun anotherDeviceOfTheSameAppIsNoDoubt() {
        val phone = Device(alike, computer = false)
        val tablet = Device(alike, computer = false)
        settle(phone, tablet)
        phone.knows(tablet)
        tablet.mark(4); settle(tablet, phone)
        phone.move(); settle(phone)
        assertEquals(emptySet<Int>(), phone.doubted())
        assertEquals(setOf(4), phone.read())
    }

    @Test fun aFinishedBookStaysFinishedAndNobodyElseHearsOfIt() {
        val computer = Device(volumes, computer = true)
        val pages = volumes.indices.filter { volumes[it].computer }
        pages.forEach { computer.mark(it) }
        settle(computer)
        computer.move()
        assertEquals(setOf(1, 5), computer.passed())
        settle(computer)
        assertTrue(records().none { it.chapterTitle.orEmpty().startsWith("Volume") })
        assertEquals("Read in the list", volumes.size.toLong(), computer.app.long("SELECT count(*) FROM chapters WHERE read = 1"))
        // Unread by hand ends it, and that is said.
        computer.mark(5, read = false); settle(computer)
        assertEquals(setOf(1), computer.passed())

        restart()
        val partly = Device(volumes, computer = true)
        (0..3).filter { volumes[it].computer }.forEach { partly.mark(it) }
        partly.move(); settle(partly)
        assertEquals(setOf(1), partly.passed())
    }

    /** A place in a page the reader was only past says nothing of its mark, and that stays on this device. */
    @Test fun aPlaceInAPageThatWasOnlyPassed() {
        for (case in 0..3) {
            restart()
            val other = Device(volumes, computer = false)
            val phone = Device(volumes, computer = true)
            settle(other, phone)
            if (case != 1) other.move()
            if (case < 2) { other.place(1, .3); other.sync() }
            phone.mark(0); phone.mark(2); phone.move()
            if (case == 2) { settle(phone, other); other.place(1, .3); other.sync() }
            if (case == 3) phone.place(1, .3)
            settle(phone, other)
            if (!other.moved) {
                assertEquals("It has the place at once", .3, phone.placeOf(1), 1e-6)
                assertEquals(setOf(1), phone.passed())
                other.move(); settle(other, phone)
            }
            assertEquals("$case", setOf(1), phone.passed())
            assertEquals("$case", setOf(0, 2), phone.read())
            assertEquals("$case", 1L, phone.app.long("SELECT read FROM chapters WHERE url = ?", phone.url(1)))
            assertEquals("$case", .3, phone.placeOf(1), 1e-6)
            assertEquals("$case", setOf(0, 2), other.read())
        }
    }

    @Test fun aPushThatIsRepeatedStillNamesTheOldNumber() {
        val phone = Device(volumes, computer = false)
        phone.sync()
        phone.mark(7)
        loses = true
        assertTrue(runCatching { phone.sync() }.exceptionOrNull() is SyncRemoteException)
        val old = phone.url(7)
        phone.move(); settle(phone)
        assertEquals(setOf(old, phone.url(7)), records().filter { it.read }.map { it.chapterUrl }.toSet())
        assertEquals(setOf(7), phone.read())
    }

    /** Whatever they do, in whatever order they move: nobody has a chapter read that no one read, and both agree at the end. */
    @Test fun anyOrder() {
        val names = mapOf("volumes" to volumes, "counted" to counted, "alike" to alike)
        for ((name, pages) in names) repeat(ROUNDS) { round ->
            restart()
            val random = Random(round * 7L + name.hashCode())
            val phone = Device(pages, computer = false)
            val computer = Device(pages, computer = true)
            val devices = listOf(phone, computer)
            val ever = HashSet<Int>()
            settle(phone, computer)
            devices.forEach { it.knows(*(devices - it).toTypedArray()) }
            repeat(16) {
                val device = devices[random.nextInt(2)]
                when (random.nextInt(11)) {
                    0 -> if (!device.moved) device.move()
                    in 1..4 -> random.nextInt(pages.size).takeIf(device::has)?.let { page ->
                        val read = random.nextInt(4) > 0
                        if (read) ever += page
                        device.mark(page, read)
                    }
                    9, 10 -> random.nextInt(pages.size).takeIf(device::has)?.let { device.place(it, (1 + random.nextInt(9)) / 10.0) }
                    else -> device.sync()
                }
            }
            devices.forEach { if (!it.moved) it.move() }
            settle(phone, computer)
            for (device in devices) {
                val sure = device.read() - device.doubted()
                // Before the move the old fault could mark another page with the same name.
                if (pages !== alike) assertTrue("$name $round: $sure of $ever", ever.containsAll(sure))
            }
            if (pages !== alike) assertEquals("$name $round", phone.read(), computer.read())
        }
    }

    private companion object {
        val ROUNDS = System.getenv("SYNC_FUZZ_SEEDS")?.toIntOrNull() ?: 60
    }
}
