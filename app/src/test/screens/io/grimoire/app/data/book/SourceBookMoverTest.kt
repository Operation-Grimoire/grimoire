package io.grimoire.app.data.book

import android.database.sqlite.SQLiteFullException
import io.grimoire.app.data.book.SourceShelf.Companion.BOOK
import io.grimoire.app.data.book.SourceShelf.Companion.PERSUASION
import io.grimoire.app.data.book.SourceShelf.Companion.SOURCE
import io.grimoire.app.data.book.SourceShelf.Companion.epub
import io.grimoire.app.data.local.entity.ReadingHistoryEntity
import io.grimoire.app.data.tts.chaptersNow
import io.grimoire.app.testing.AndroidJvmTest
import io.grimoire.reading.epub.EpubTestBook
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException

/** Source EPUBs of beta 425 get their lasting addresses, or stay as they are. With real files on the app's database. */
class SourceBookMoverTest : AndroidJvmTest() {
    private val shelf by lazy { SourceShelf(context) }
    private val chapters get() = shelf.database.chapterDao()
    @After fun close() = shelf.close()

    private suspend fun mark(row: Long) = chapters.setRead(row, true)
    private suspend fun place(row: Long) = chapters.setReadAnchor(row, .4f, 3, 25)
    private fun abort(on: String) = shelf.sql.execute("CREATE TRIGGER stop BEFORE $on BEGIN SELECT RAISE(ABORT, 'stopped'); END")

    @Test fun everythingOfTheBookMovesByItsOwnFile() = runBlocking {
        val novel = shelf.numbered(epub(PERSUASION, picture = "Lyme"))
        val before = shelf.rows(novel)
        assertEquals(PERSUASION.map { it.first }, before.map { it.name })
        val texts = before.associate { it.id to shelf.text(it.id) }
        mark(before[2].id); mark(before[4].id); place(before[5].id)
        shelf.database.readingHistoryDao().upsert(ReadingHistoryEntity(sourcePackage = "source", novelId = novel.id, novelUrl = BOOK, novelTitle = "Persuasion",
            chapterUrl = "$BOOK/5", chapterName = "Lyme", openedAt = 1000, chapterId = before[5].id))

        shelf.mover().moveAll()
        assertTrue(shelf.hasMoved(novel))
        val after = shelf.listed(novel)
        assertEquals(before.map { it.id }, after.map { it.id })
        assertTrue(after.all { hasLastingAddress(it.url) && it.downloadStatus == 3 })
        assertEquals(texts, after.associate { it.id to shelf.text(it.id) })
        assertEquals(listOf("Kellynch", "Volume the Second"), shelf.read(novel))
        after[5].run { assertEquals(listOf(.4f, 3, 25), listOf(readProgress, readAnchorItemIndex, readAnchorItemOffset)) }
        assertEquals(after[5].url, shelf.sql.query("SELECT chapterUrl FROM reading_history") { it.text(0) }.single())
        val revision = shelf.database.chapterDownloadStateDao().find(after[5].id)?.cacheRevision
        assertNotNull("The picture is here", (0..5).firstNotNullOfOrNull { shelf.images.localImageFile(novel.id, after[5].url, it, revision) })
        // Once is enough, and a chapter that a screen knows by its number is found.
        val moved = shelf.dump()
        shelf.mover().moveAll()
        assertEquals(moved, shelf.dump())
        assertEquals(after[5].url, shelf.mover().addressNow(novel.id, BOOK, "$BOOK/5"))
        assertNull(shelf.mover().addressNow(novel.id, BOOK, after[5].url))
    }

    /** The files both apps check their lists by. */
    @Test fun aRowGoesWhereItsNumberWas() = runBlocking {
        for (book in EpubTestBook.all()) {
            // No version could store the one with the damaged picture.
            val old = book.oldNumbersPhone?.takeIf { book.chapters != null && book.name != "a picture that is cut off" } ?: continue
            val file = book.write(File(context.cacheDir, "test-book.epub"))
            for (noted in listOf(true, false)) {
                val url = "/${book.name}/$noted"
                val novel = shelf.numbered(file.readBytes(), url, noted)
                val before = shelf.rows(novel)
                val at = old.indices.last { old[it].address != null }
                mark(before[at].id)
                shelf.mover().moveAll()
                assertTrue(book.name, shelf.hasMoved(novel))
                val after = shelf.listed(novel)
                assertEquals(book.name, book.chapters!!.map { it.second }, after.map { it.name })
                assertEquals(book.name, book.chapters!!.map { it.first }, after.map { it.url.substringAfter('/') })
                assertEquals(book.name, listOf(old[at].address), after.filter { it.read }.map { it.url.substringAfter('/') })
                assertTrue(book.name, after.all { shelf.text(it.id) != null })
            }
        }
    }

    @Test fun aMoveThatStopsChangesNothingAndIsDoneAtTheNextStart() = runBlocking {
        val novel = shelf.numbered(epub(PERSUASION))
        mark(shelf.rows(novel)[2].id)
        val before = shelf.dump()
        // At the beginning, in the middle, and with the last thing that is written.
        for (point in listOf("UPDATE OF url ON chapters", "INSERT ON epub_numbers", "INSERT ON source_chapter_identities")) {
            abort(point)
            val mover = shelf.mover()
            mover.moveAll()
            shelf.sql.execute("DROP TRIGGER stop")
            assertEquals(point, before, shelf.dump())
            mover.moveAll()
            assertEquals("Not again in one run", before, shelf.dump())
            shelf.files.forgetTextAttempts(shelf.database.novelDao().original(novel.id)!!.storedAs)
        }
        shelf.mover().moveAll()
        assertTrue(shelf.hasMoved(novel))
        assertEquals(listOf("Kellynch"), shelf.read(novel))
    }

    /** With the app's own way to store a book, also when that stops, and to delete its download. */
    @Test fun aMarkInDoubtStaysInDoubtWhenTheBookIsStoredAgain() = runBlocking {
        val novel = shelf.numbered(epub(PERSUASION))
        shelf.mover().moveAll()
        val row = shelf.listed(novel)[2].id
        mark(row)
        shelf.sql.execute("INSERT INTO numbered_marks (chapterId, app) VALUES (?, NULL)", listOf(row))
        suspend fun check(what: String) {
            assertEquals(what, listOf(row to null), shelf.sql.query("SELECT chapterId, app FROM numbered_marks") { it.long(0) to it.text(1) })
            assertEquals(what, listOf("Kellynch"), shelf.read(novel))
        }
        val other = PERSUASION.toMutableList().apply { add(0, "Preface" to "To the reader."); removeAt(4) }
        val without = PERSUASION.filter { it.first != "Kellynch" }
        for ((at, edition) in listOf(PERSUASION, other, PERSUASION, without, other).withIndex()) {
            for (point in listOf("INSERT ON epub_numbers", "INSERT ON source_chapter_identities", "INSERT ON numbered_marks")) {
                val before = shelf.dump()
                abort(point)
                val stopped = shelf.importer.importEpubBytes(epub(edition), SOURCE, BOOK).isFailure
                shelf.sql.execute("DROP TRIGGER stop")
                // The numbers of the same file are not written again.
                assertTrue("$at $point", stopped || at == 0 && point == "INSERT ON epub_numbers")
                if (stopped) assertEquals("$at $point", before, shelf.dump())
            }
            shelf.fetch(epub(edition))
            check("edition $at")
            shelf.importer.deleteSourceDownload(SOURCE, BOOK, shelf.database.novelDao().original(novel.id)!!.sha256, confirmed = true)
            check("deleted $at")
            shelf.fetch(epub(edition))
            check("loaded again $at")
        }
    }

    /** A file that names one document twice: earlier versions listed it twice, and History can have both. */
    @Test fun aDocumentThatWasListedTwice() = runBlocking {
        for (moves in listOf(true, false)) for ((first, second) in listOf(0 to 3, 3 to 0)) {
            val url = "/twice/$moves$first"
            val file = epub(PERSUASION.take(3), spine = listOf(0, 1, 2, 0))
            val novel = shelf.numbered(file, url)
            val before = shelf.rows(novel)
            assertEquals(4, before.size)
            mark(before[0].id)
            for ((at, n) in listOf(first, second).withIndex()) shelf.database.readingHistoryDao().upsert(ReadingHistoryEntity(sourcePackage = "source",
                novelId = novel.id, novelUrl = url, novelTitle = "Persuasion", chapterUrl = "$url/$n", chapterName = "Persuasion",
                openedAt = 1000L + at, chapterId = before[n].id))
            if (moves) shelf.mover().moveAll() else shelf.fetch(file, url)
            assertTrue(shelf.hasMoved(novel))
            val after = shelf.listed(novel)
            assertEquals(3, after.size)
            assertEquals(listOf("Persuasion"), shelf.read(novel))
            assertEquals(listOf("${after[0].url} ${after[0].id} 1001"),
                shelf.sql.query("SELECT chapterUrl, chapterId, openedAt FROM reading_history WHERE novelId = ?", listOf(novel.id)) { "${it.text(0)} ${it.long(1)} ${it.long(2)}" })
        }
    }

    /** SQLite itself has no page left, in the middle of the move. */
    @Test fun aDeviceThatIsReallyFull() = runBlocking {
        val novel = shelf.numbered(epub(PERSUASION + List(60) { "Page ${it + 1}" to "What page $it tells. ".repeat(200) }))
        mark(shelf.rows(novel)[2].id)
        val before = shelf.dump()
        val pages = shelf.sql.query("PRAGMA page_count") { it.long(0)!! }.single()
        for (more in listOf(0, 1, 3)) repeat(2) {
            shelf.sql.query("PRAGMA max_page_count = ${pages + more}") { it.long(0) }
            shelf.mover().moveAll()
            assertFalse("$more", shelf.hasMoved(novel))
            shelf.sql.query("PRAGMA max_page_count = 1000000") { it.long(0) }
            assertEquals("$more", before, shelf.dump())
        }
        shelf.mover().moveAll()
        assertTrue("None of these was an attempt", shelf.hasMoved(novel))
        assertEquals(listOf("Kellynch"), shelf.read(novel))
    }

    /** Read aloud starts while the book moves: it waits, and goes on with the chapter that was tapped. */
    @Test fun readAloudWhileTheBookMoves() = runBlocking {
        val novel = shelf.numbered(epub(PERSUASION))
        val tapped = shelf.listed(novel)
        val running = CompletableDeferred<Unit>()
        val goOn = CompletableDeferred<Unit>()
        val mover = shelf.mover { running.complete(Unit); goOn.await(); shelf.importer.moveSource(it) }
        val move = launch(Dispatchers.IO) { mover.moveAll() }
        running.await()
        shelf.inUse = true // As the player says before it asks for anything.
        val list = async(Dispatchers.IO) { chaptersNow(mover, chapters, novel.id, tapped) }
        delay(100)
        assertFalse("It would have the numbers", list.isCompleted)
        goOn.complete(Unit)
        val now = list.await()
        assertTrue(shelf.hasMoved(novel))
        assertEquals(shelf.listed(novel).map { it.url }, now.map { it.url })
        assertEquals(tapped.map { it.id }, now.map { it.id })
        move.join()

        // Once it plays, no move starts.
        val other = shelf.numbered(epub(PERSUASION), "/other")
        val playing = shelf.listed(other)
        assertSame(playing, chaptersNow(mover, chapters, other.id, playing))
        shelf.mover().moveAll()
        assertFalse(shelf.hasMoved(other))
        assertEquals(playing.map { it.url }, shelf.listed(other).map { it.url })
    }

    @Test fun aDamagedFileIsTriedThreeTimesAndTheBookWorksAsBefore() = runBlocking {
        val novel = shelf.numbered(epub(PERSUASION))
        mark(shelf.rows(novel)[2].id)
        val file = shelf.file(novel)
        val whole = file.readBytes()
        file.writeBytes(whole.copyOf(whole.size / 2))
        val before = shelf.dump()
        repeat(4) { shelf.mover().moveAll() }
        assertEquals(before, shelf.dump())
        var tried = 0
        shelf.mover { tried++; true }.moveAll()
        assertEquals(0, tried)
        // The next download brings the addresses.
        shelf.fetch(epub(PERSUASION))
        assertTrue(shelf.hasMoved(novel))
        assertEquals(PERSUASION.map { it.first }, shelf.listed(novel).map { it.name })
        assertEquals(listOf("Kellynch"), shelf.read(novel))
    }

    @Test fun aFullDeviceOrAStopIsNoAttempt() = runBlocking {
        val novel = shelf.numbered(epub(PERSUASION))
        repeat(5) { shelf.mover { throw SQLiteFullException() }.moveAll() }
        repeat(5) { shelf.mover { throw IOException("write failed: ENOSPC") }.moveAll() }
        repeat(5) { runCatching { shelf.mover { throw CancellationException() }.moveAll() } }
        shelf.mover().moveAll()
        assertTrue(shelf.hasMoved(novel))
    }

    @Test fun aBookThatIsOpenWaits() = runBlocking {
        val novel = shelf.numbered(epub(PERSUASION))
        shelf.inUse = true
        shelf.mover().moveAll()
        shelf.mover().moveForReader(novel.id)
        assertFalse(shelf.hasMoved(novel))
        shelf.inUse = false
        shelf.mover().moveForReader(novel.id)
        assertTrue(shelf.hasMoved(novel))
    }

    @Test fun aFileThatIsGoneLeavesTheBookAndBringsTheAddressesWhenItComesBack() = runBlocking {
        val other = PERSUASION.toMutableList().apply { add(3, "Winthrop" to "The Hayters."); removeAt(0) }
        for ((at, edition) in listOf(PERSUASION, other).withIndex()) for (noted in listOf(true, false)) for (deleted in listOf(true, false)) {
            val url = "$BOOK/$at$noted$deleted"
            val novel = shelf.numbered(epub(PERSUASION), url, noted)
            shelf.rows(novel).let { mark(it[2].id); mark(it[6].id); place(it[5].id) }
            // By the reader, or by something else on the device.
            if (deleted) shelf.importer.deleteSourceDownload(SOURCE, url, shelf.database.novelDao().original(novel.id)!!.sha256, confirmed = true)
            else shelf.file(novel).delete()
            val before = shelf.dump()
            shelf.mover().moveAll()
            assertEquals(before, shelf.dump())
            shelf.fetch(epub(edition), url)
            val now = shelf.listed(novel)
            assertEquals(edition.map { it.first }, now.map { it.name })
            assertTrue(now.all { hasLastingAddress(it.url) })
            assertEquals(url, listOf("Kellynch", "Bath"), now.filter { it.read }.map { it.name })
            assertEquals(url, listOf("Lyme"), now.filter { it.readProgress > 0 }.map { it.name })
        }
    }

    /** What the old numbers mean is known from the old file while it is here, also when the new one is another edition. */
    @Test fun anotherEditionComesBeforeTheMove() = runBlocking {
        val alike = List(6) { "Northanger Abbey" to "What page $it tells." }
        val novel = shelf.numbered(epub(alike))
        shelf.rows(novel).let { mark(it[1].id); mark(it[4].id) }
        shelf.fetch(epub(listOf("Northanger Abbey" to "A new preface.") + alike))
        val now = shelf.listed(novel)
        assertEquals(listOf(2, 5), now.indices.filter { now[it].read })
        assertNull("A number of two editions", shelf.mover().addressNow(novel.id, BOOK, "$BOOK/4"))
    }
}
