package io.grimoire.app.data.sync

import io.grimoire.app.data.book.BookChapter
import io.grimoire.app.data.book.addressesOf
import io.grimoire.app.data.book.bookOf
import io.grimoire.app.data.book.story
import io.grimoire.app.data.local.dao.REQUEST_READ
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.reading.sync.ChapterMarks
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.HttpSyncRemote
import io.grimoire.reading.sync.LocalSyncService
import io.grimoire.reading.sync.PushResponse
import io.grimoire.reading.sync.RemoteFailure
import io.grimoire.reading.sync.StampedEdit
import io.grimoire.reading.sync.StampedHiddenLock
import io.grimoire.reading.sync.SyncEdit
import io.grimoire.reading.sync.SyncRemote
import io.grimoire.reading.sync.SyncRemoteException
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.Random

/**
 * Two or three devices of one account that each take one edition after the other of a source EPUB, read, and sync,
 * in any order. Chapters are inserted, removed, moved, corrected and renamed. Pushes get lost on the way there or back,
 * together with choices about a book that has nothing to do with it.
 */
class SourceEditionDevicesTest {
    /** A chapter through all editions. Its [text] and [title] change one at a time. */
    private data class Tale(val id: Int, val text: Int = 0, val title: Int = 0) {
        val name get() = "${NAMES[id]}${" again".repeat(title)}"
        val chapter: BookChapter get() = story(name, "The story of ${NAMES[id]}, told ${"once more ".repeat(text)}for you.")
        val letters get() = id to text
    }

    /**
     * Notes the chapters whose marks the records cannot put in order: a record has one time, for its mark and its place
     * together, and an address keeps the time of its first reading, whichever chapter that was of. See "Known limits" in docs/sync.md.
     *
     * It also loses pushes, and then holds the device to repeating each one as it was.
     */
    private class Watch(
        private val remote: SyncRemote, private val unordered: MutableSet<Int>, private val held: MutableMap<String, Held>,
        /** Chapters whose record got a mark or place of another one: that edit was written before its device could see the record. */
        private val mixed: MutableSet<Int>,
        /** Whether this device read on in a chapter and says its mark with that, later than another one decided otherwise. */
        private val decidedElse: (tale: Int, read: Boolean, at: Long) -> Boolean = { _, _, _ -> false },
    ) : SyncRemote by remote {
        class Held(val title: String, val at: Hlc, val everRead: Boolean)
        enum class Lost { PUSH, ANSWER }

        /** What happens to the next push. */
        var loses: Lost? = null
        private var unanswered: Triple<String, List<StampedEdit>, ChapterMarks?>? = null
        private val arrived = HashSet<String>()

        override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>) = push(deviceId, clientToken, edits, null, null, null)

        override suspend fun push(
            deviceId: String, clientToken: String, edits: List<StampedEdit>, hiddenLock: StampedHiddenLock?, cursor: String?, chapterMarks: ChapterMarks?,
        ): PushResponse {
            val push = Triple(clientToken, edits, chapterMarks)
            unanswered?.let { assertEquals("A push without an answer is repeated as it was", it, push) }
            unanswered = push
            val lost = loses.also { loses = null }
            if (lost == Lost.PUSH) throw SyncRemoteException(RemoteFailure.UNAVAILABLE)
            if (arrived.add(clientToken)) edits.forEach(::note)
            val answer = remote.push(deviceId, clientToken, edits, hiddenLock, cursor, chapterMarks)
            if (lost == Lost.ANSWER) throw SyncRemoteException(RemoteFailure.UNAVAILABLE)
            unanswered = null
            return answer
        }

        private fun note(sent: StampedEdit) {
            val edit = sent.edit as? SyncEdit.PutChapterState ?: return
            val title = edit.chapterTitle ?: return
            val tale = NAMES.indexOf(title.substringBefore(" again"))
            val before = held[edit.chapterUrl]
            if (before != null && before.title != title && (before.at > sent.hlc || edit.read == null || edit.progress == null)) {
                mixed += NAMES.indexOf((if (before.at > sent.hlc) before.title else title).substringBefore(" again"))
            }
            // A chapter with a new title is another one to a device that has the file with the old one.
            if (before != null && before.title != title && before.at < sent.hlc) {
                // Said after a later record about another chapter, so with a time later than its own.
                val late = before.at.wallMillis == sent.hlc.wallMillis
                // Never read, at an address that says somebody did.
                val notRead = before.everRead && edit.read?.read == false
                if (late || notRead) unordered += tale
            }
            if (edit.read?.let { decidedElse(tale, it.read, sent.hlc.wallMillis) } == true) unordered += tale
            val everRead = before?.everRead == true || edit.firstReadAt != null || edit.read?.read == true
            held[edit.chapterUrl] = if (before != null && before.at > sent.hlc) Held(before.title, before.at, everRead) else Held(title, sent.hlc, everRead)
        }
    }

    private data class Reading(val read: Boolean, val place: Long)

    private inner class Phone(private val remote: Watch, seed: Long, clock: TestClock?, url: String, private val name: String) {
        val app = LibraryInstall(remote, Random(seed), Random(seed + 1), clock = clock)
        val novel = NovelEntity(sourceId = 7, url = url, title = "Book", favorite = true).let { it.copy(id = app.save(it)) }
        /** A book from the web, with nothing to do with the other one but the pushes. */
        private val web = app.save(NovelEntity(sourceId = 7, url = "/web$url", title = "Web", favorite = true))
        var edition = emptyList<Tale>()
        private var addresses = emptyList<String>()
        fun url(position: Int) = addresses[position]

        /** Tales that got a mark here since the last sync. */
        val marked = HashSet<Int>()

        init { app.install() }

        /** With their tales, also those beside the list. */
        fun readings(): List<Pair<Int, Reading>> = app.database.sql.query(
            "SELECT c.name, c.read, round(c.readProgress * 100000) FROM chapters c WHERE c.novelId = ? AND (c.read OR c.readProgress > 0)", listOf(novel.id),
        ) { row -> NAMES.indexOf(row.text(0)!!.substringBefore(" again")) to Reading(row.long(1) == 1L, row.long(2)!!) }

        /** In the order of the list, with the tale each row is of. */
        fun list(): List<Pair<Int, Reading>> = app.database.sql.query(
            "SELECT c.name, c.read, round(c.readProgress * 100000) FROM chapters c JOIN source_chapter_identities k ON k.chapterId = c.id " +
                "WHERE c.novelId = ? AND k.listed = 1 ORDER BY c.chapterNumber", listOf(novel.id),
        ) { row -> NAMES.indexOf(row.text(0)!!.substringBefore(" again")) to Reading(row.long(1) == 1L, row.long(2)!!) }

        /** Tales of which a chapter is kept beside the list: this device could not tell that the new one is the same. */
        fun aside(): List<Int> = app.database.sql.query(
            "SELECT c.name FROM chapters c JOIN source_chapter_identities k ON k.chapterId = c.id WHERE c.novelId = ? AND k.listed = 0", listOf(novel.id),
        ) { row -> NAMES.indexOf(row.text(0)!!.substringBefore(" again")) }

        fun download(tales: List<Tale>) {
            val before = readings()
            val listedBefore = list()
            val was = edition.associateBy { it.id }
            // With one of an earlier edition beside the list, that one is listed again if the file has its text again.
            val twice = aside()
            val book = bookOf(*tales.map { it.chapter }.toTypedArray())
            val file = addressesOf(book)
            app.download(novel, book, file)
            edition = tales
            addresses = file.addresses
            assertEquals("$name lists its file", tales.map { it.id }, list().map { it.first })
            val after = readings().toMutableList()
            for (reading in before) assertTrue("$name lost $reading: $after", after.remove(reading))
            val listed = list().toMap()
            for ((id, reading) in listedBefore) {
                if (id in twice || !reading.read && reading.place == 0L) continue
                val now = tales.firstOrNull { it.id == id } ?: continue
                val old = was.getValue(id)
                if (old.letters == now.letters || old.title == now.title) assertEquals("$name has ${NAMES[id]} in its list", reading, listed[id])
            }
        }

        /** As the app marks a chapter by hand. */
        fun mark(position: Int, read: Boolean, at: Long) {
            val sql = app.database.sql
            val (row, was) = sql.query("SELECT id, read FROM chapters WHERE novelId = ? AND url = ?", listOf(novel.id, url(position))) { it.long(0)!! to it.long(1)!! }.single()
            val flag = if (read) 1L else 0L
            val before = LibraryMirror.maxChangeId(sql)
            app.exec("UPDATE chapters SET read = ?, firstReadAt = CASE WHEN ? = 1 THEN COALESCE(firstReadAt, ?) ELSE firstReadAt END WHERE id = ?", flag, flag, at, row)
            app.exec(REQUEST_READ.replace(Regex(":\\w+"), "?"), row, flag, at)
            LibraryMirror.recordMarkAction(
                sql = sql, novelLocalId = novel.id, read = read, chapters = listOf(row to (was != flag)),
                changeStartId = before + 1, changeEndId = LibraryMirror.maxChangeId(sql), atMillis = at, clock = app.time,
            )
        }

        fun chooseWeb() = app.exec("UPDATE novels SET favorite = 1 - favorite WHERE id = ?", web)
        fun hasWeb() = app.long("SELECT favorite FROM novels WHERE id = ?", web) == 1L

        fun sync() = runBlocking { assertEquals("$name was refused", 0, app.engine.sync().rejected); marked.clear() }

        /** A sync that loses its first push, or the answer to it. One with nothing to send loses nothing. */
        fun sync(loses: Watch.Lost) {
            remote.loses = loses
            val failure = runCatching { sync() }.exceptionOrNull()
            if (failure != null && (failure !is SyncRemoteException || remote.loses != null)) throw failure
            remote.loses = null
            marked.clear()
        }
    }

    /** Some chapters each time inserted, gone, somewhere else, corrected, or renamed. */
    private fun next(tales: List<Tale>, all: MutableMap<Int, Tale>, random: Random): List<Tale> {
        val next = tales.toMutableList()
        repeat(1 + random.nextInt(3)) {
            when (random.nextInt(6)) {
                0, 1 -> all.values.filter { t -> next.none { it.id == t.id } }.randomOrNull(kotlin.random.Random(random.nextLong()))
                    ?.let { next.add(random.nextInt(next.size + 1), it) }
                2 -> if (next.size > 2) next.removeAt(random.nextInt(next.size))
                3 -> next.add(random.nextInt(next.size), next.removeAt(random.nextInt(next.size)))
                4 -> next.indices.random(kotlin.random.Random(random.nextLong())).let { next[it] = next[it].copy(text = next[it].text + 1) }
                else -> next.indices.random(kotlin.random.Random(random.nextLong())).let { next[it] = next[it].copy(title = next[it].title + 1) }
            }
        }
        next.forEach { all[it.id] = it }
        return next
    }

    private fun run(seed: Long, clock: TestClock?, timePassed: (Long) -> Unit = {}, remote: () -> SyncRemote) {
        val random = Random(seed)
        val url = "/book/$seed"
        val names = listOf("A", "B", "C").take(2 + random.nextInt(2))
        val unordered = HashSet<Int>()
        val held = HashMap<String, Watch.Held>()
        val mixed = HashSet<Int>()
        /** Of the last decision about a chapter: the mark, the phone and the time. */
        val decidedAt = HashMap<Int, Triple<Boolean, String, Long>>()
        /** Chapters with a new place on a phone since its last sync. */
        val placed = names.associateWith { HashSet<Int>() }
        val phones = names.mapIndexed { i, name -> Phone(Watch(remote(), unordered, held, mixed) { tale, read, at ->
            decidedAt[tale]?.let { (was, by, since) -> was != read && by != name && since <= at && tale in placed.getValue(name) } == true
        }, seed * 100 + i * 10, clock, url, name) }
        val all = NAMES.indices.associateWith { Tale(it) }.toMutableMap()
        val editions = ArrayList<List<Tale>>()
        editions += NAMES.indices.shuffled(random).take(4).map { all.getValue(it) }
        var step = 1L
        /** Every place is another one, so that a place tells which chapter it is of. */
        val placeOf = HashMap<Long, Int>()
        val finished = HashSet<Int>()
        /** What a reader last did to the mark of a chapter, and on which phone. */
        val decided = HashMap<Int, Pair<Boolean, Phone>>()
        /** Read on in since then, on any phone: a mark that is sent or moved after that has the time of the place. */
        val readOn = HashSet<Int>()
        fun pass() {
            if (clock == null) return Thread.sleep(2)
            clock.now += 1_000 + random.nextInt(5_000)
            timePassed(clock.now)
        }
        fun check(what: String) {
            for (phone in phones) for ((tale, reading) in phone.readings()) if (tale !in mixed) {
                if (reading.read) assertTrue("$what: ${NAMES[tale]} was never finished", tale in finished)
                if (reading.place > 0) assertEquals("$what: a place of another chapter", NAMES[tale], placeOf[reading.place]?.let(NAMES::get))
            }
        }
        phones.forEach { it.download(editions.first()) }
        repeat(50) {
            pass()
            val phone = phones[random.nextInt(phones.size)]
            when (random.nextInt(13)) {
                0 -> { editions += next(editions.last(), all, random) }
                1, 2 -> phone.download(editions[maxOf(0, editions.lastIndex - random.nextInt(2))])
                in 3..6 -> {
                    val position = random.nextInt(phone.edition.size)
                    val tale = phone.edition[position].id
                    val place = (step++ * 7) % 99_991
                    placeOf[place] = tale
                    val time = clock?.now ?: System.currentTimeMillis()
                    phone.app.open(phone.novel.id, phone.url(position), time)
                    // One change of a mark between two syncs: to a sync, read and unread again is none, with or without editions.
                    if (random.nextInt(4) == 0 && phone.marked.add(tale)) {
                        val read = !phone.list()[position].second.read
                        if (read) finished += tale
                        decided[tale] = read to phone
                        decidedAt[tale] = Triple(read, names[phones.indexOf(phone)], time)
                        readOn -= tale
                        phone.mark(position, read, time)
                    } else if (random.nextInt(3) == 0 && tale !in phone.marked) {
                        // Reading one to its end that is read already changes no mark.
                        if (!phone.list()[position].second.read) {
                            decided[tale] = true to phone
                            decidedAt[tale] = Triple(true, names[phones.indexOf(phone)], time)
                            readOn -= tale
                        }
                        phone.marked += tale
                        finished += tale
                        phone.app.exec("UPDATE chapters SET read = 1, firstReadAt = COALESCE(firstReadAt, ?) WHERE novelId = ? AND url = ?", time, phone.novel.id, phone.url(position))
                    } else {
                        if (tale in decided) readOn += tale
                        placed.getValue(names[phones.indexOf(phone)]) += tale
                        phone.app.exec("UPDATE chapters SET readProgress = ? WHERE novelId = ? AND url = ?", place / 100_000.0, phone.novel.id, phone.url(position))
                    }
                }
                10 -> phone.chooseWeb()
                11 -> phone.sync(if (random.nextBoolean()) Watch.Lost.PUSH else Watch.Lost.ANSWER)
                else -> { phone.sync(); placed.getValue(names[phones.indexOf(phone)]).clear() }
            }
            check("Step $it of seed $seed")
        }
        // Whatever editions they have: after a while nobody has anything to say.
        fun settle(what: String) {
            // One device after the other can find that another one has its file now, chapter by chapter.
            repeat(12) { phones.forEach { pass(); it.sync() } }
            check("$what of seed $seed")
            fun records() = phones.map { it.app.database.rows("sync_chapter_states") + it.app.database.rows("sync_resumes") }
            val before = records()
            phones.forEach { it.app.assertQuiet(); pass(); it.sync() }
            assertEquals("$what of seed $seed: somebody still has something to say", before, records())
        }
        settle("Different files")
        val before = phones.map { it.readings() }
        val last = next(editions.last(), all, random)
        for (phone in phones) { pass(); phone.download(last); if (random.nextBoolean()) phone.sync() }
        settle("The same file")
        // A chapter with another title and another text is a new one to a device that did not see them change one by one.
        // What was decided about it before stays on that device.
        val unsure = phones.associateWith { it.aside().toSet() }
        assertEquals("The same choice about the other book of seed $seed", 1, phones.map { it.hasWeb() }.distinct().size)
        val same = phones.map { phone -> phone.list().filter { (tale) -> unsure.values.none { tale in it } } }
        for (list in same) assertEquals("The same file of seed $seed, the same marks\nbefore $before\n${same.joinToString("\n")}", same.first(), list)
        val lists = phones.map { phone ->
            phone.list().filter { (tale) -> tale !in unordered && tale !in mixed && tale !in readOn && tale !in unsure.getValue(phone) && decided[tale]?.let { tale in unsure.getValue(it.second) } != true }
        }
        for (list in lists) for ((tale, reading) in list) {
            assertEquals("The last decision about ${NAMES[tale]} of seed $seed\nbefore $before\n${lists.joinToString("\n")}", decided[tale]?.first ?: false, reading.read)
        }
        phones.forEach { it.app.database.close() }
    }

    @Test fun devicesWithTheSameFileAgreeAndNothingIsLost() {
        for (seed in 1L..(System.getenv("SYNC_FUZZ_SEEDS")?.toLongOrNull() ?: 60L)) {
            val clock = TestClock()
            val service = SyncModelFuzzTest.ModelService(clock.now)
            run(seed, clock, { service.nowMillis = it }) { service }
        }
    }

    /** The other edition has another chapter at the address of one read here, and its record replaces the one from here. */
    @Test fun whatAnotherEditionReplacedIsSentOnceMoreWhenThatDeviceHasTheSameFile() {
        val clock = TestClock()
        val service = SyncModelFuzzTest.ModelService(clock.now)
        val (a, b) = listOf("A", "B").mapIndexed { i, name -> Phone(Watch(service, HashSet(), HashMap(), HashSet()), i * 10L, clock, "/book", name) }
        fun sync(phone: Phone) { clock.now += 5_000; service.nowMillis = clock.now; phone.sync() }
        fun Phone.finish(position: Int) = app.exec("UPDATE chapters SET read = 1, firstReadAt = ? WHERE url = ?", clock.now, url(position))
        val (forest, river, meadow) = List(3) { Tale(it) }
        a.download(listOf(meadow, forest, river))
        b.download(listOf(forest, river))
        a.finish(0)
        sync(a)
        b.finish(0)
        sync(b)
        fun records() = a.app.database.rows("sync_chapter_states")
        sync(a)
        val replaced = records()
        repeat(3) { sync(a); sync(b) }
        assertEquals("Nobody answers while the editions differ", replaced, records())
        b.download(listOf(meadow, forest, river))
        repeat(3) { sync(b); sync(a) }
        val read = listOf(2 to true, 0 to true, 1 to false)
        for (phone in listOf(a, b)) {
            assertEquals(read, phone.list().map { (tale, reading) -> tale to reading.read })
            phone.app.assertQuiet()
        }
    }

    /** The same with the service itself. */
    @Test fun theyAgreeThroughTheServiceToo() {
        assumeTrue("GRIMOIRE_SYNC_SERVICE names no service binary", LocalSyncService.binary != null)
        val client = OkHttpClient()
        try {
            for (seed in 1001L..1012L) LocalSyncService.start().use { service ->
                run(seed, null) { HttpSyncRemote(service.endpoint, { service.token }, OkHttpSyncTransport(client)) }
            }
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    private companion object {
        val NAMES = listOf("Forest", "River", "Meadow", "Harbor", "Lantern", "Orchard", "Quarry", "Bridge")
    }
}
