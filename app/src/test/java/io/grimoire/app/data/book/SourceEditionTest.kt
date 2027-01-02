package io.grimoire.app.data.book

import io.grimoire.app.data.backup.BackupChapter
import io.grimoire.app.data.backup.mergeBackupChapter
import io.grimoire.app.data.backup.ofThisEdition
import io.grimoire.app.data.epub.EpubParser
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.local.entity.SourceChapterEntity
import io.grimoire.app.data.local.entity.encodeChapterContent
import io.grimoire.app.data.reading.ContinueResets
import io.grimoire.app.data.reading.resolveResume
import io.grimoire.app.data.reading.selectContinueChapter
import io.grimoire.app.data.sync.LibraryInstall
import io.grimoire.app.data.sync.MIGRATION_43_44
import io.grimoire.app.data.sync.StandInRemote
import io.grimoire.reading.sync.ChapterProgress
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.SyncState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Random
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal fun story(title: String, body: String = "Story of $title") = BookChapter(title, listOf(BookPage.Text(body)))

internal fun bookOf(vararg chapters: BookChapter) = ParsedBook("Book", null, null, emptyList(), null, null, chapters.toList())

/** What a device keeps when the file of a source EPUB is another edition than the one it had. */
class SourceEditionTest {
    @get:Rule val temporary = TemporaryFolder()

    /** Read and unread by turns, each with a place of its own. */
    private fun rowsOf(book: ParsedBook) = book.chapters.mapIndexed { i, chapter ->
        ChapterEntity(id = i + 1L, novelId = 1, url = "$URL/$i", name = chapter.title, chapterNumber = i + 1f,
            read = i % 2 == 0, readProgress = if (i % 2 == 0) 1f else .1f * (i + 1), wordCount = 3)
    }

    private fun knownOf(book: ParsedBook) =
        book.chapters.mapIndexed { i, chapter -> i + 1L to sourceChapterIdentity(i + 1L, chapter, listOf(chapter.title), "") }.toMap()

    /** The rows by the positions of [book]. */
    private fun match(rows: List<ChapterEntity>, book: ParsedBook, known: Map<Long, SourceChapterEntity> = emptyMap()): List<Long?> {
        val found = matchEdition(URL, rows, known, book.chapters, book.titles())
        return book.chapters.indices.map { found[it]?.id }
    }

    private fun match(old: ParsedBook, new: ParsedBook) = match(rowsOf(old), new, knownOf(old))

    @Test fun anInsertedChapterTakesNobodysMark() {
        val old = bookOf(story("Forest"), story("River"))
        val new = bookOf(story("Preface"), story("Forest"), story("River"))
        assertEquals(listOf(null, 1L, 2L), match(old, new))
        assertEquals("With titles alone", listOf(null, 1L, 2L), match(rowsOf(old), new))
        assertEquals("Titles that only count", listOf(null, null, null),
            match(rowsOf(bookOf(story("One"), story("Two"))), bookOf(story("Preface"), story("One"), story("Two"))))
        assertEquals(listOf(null, null, null), match(emptyList(), new))
    }

    @Test fun marksStayOnlyOnChaptersThatCanBeTold() {
        val old = bookOf(story("Forest", "A"), story("Notes", "B"), story("Notes", "C"), story("Epilogue", "D"))
        val (forest, notes, others, epilogue) = old.chapters
        fun matched(vararg chapters: BookChapter) = match(old, bookOf(*chapters))

        assertEquals("The same file", listOf(1L, 2L, 3L, 4L), match(old, old))
        assertEquals("Reordered", listOf(4L, 3L, 2L, 1L), matched(epilogue, others, notes, forest))
        assertEquals("Removed at the start", listOf(2L, 3L, 4L), matched(notes, others, epilogue))
        assertEquals("Removed between equal titles", listOf(1L, 3L, 4L), matched(forest, others, epilogue))
        assertEquals("Inserted between equal titles", listOf(1L, 2L, null, 3L, 4L), matched(forest, notes, story("Notes", "N"), others, epilogue))
        assertEquals("Renamed", listOf(1L, 2L, 3L, 4L), matched(*old.chapters.map { it.copy(title = "Renamed") }.toTypedArray()))
        assertEquals("Equal titles with other texts, one gone", listOf(null, null, 4L), matched(story("Notes", "X"), story("Notes", "Y"), story("Epilogue", "Edited")))
        assertEquals("The same, and nothing can be told", listOf(null, null), matched(story("Notes", "X"), story("Notes", "Y")))
        assertEquals("One text twice", listOf(null, null), matched(notes, notes))
        assertEquals("Another book", listOf(null, null), matched(story("Other", "O"), story("Else", "E")))
        assertEquals("Only case, spaces and punctuation changed", listOf(null, 1L, 2L, 3L, 4L),
            matched(story("Preface"), story("1", "«a»"), story("2", "b."), story("3", " C "), story("4", "d!")))
        assertEquals("The text of one under the name of the other", listOf(null, 1L), matched(story("Preface"), story("Epilogue", "A")))
    }

    /** Titles that only count say nothing once a chapter came before them. */
    @Test fun aCountedTitleDoesNotHandAMarkOn() {
        for (count in listOf<(Int) -> String>({ "Chapter $it" }, { "$it" }, { "第${it}章" }, { "Part Two, Chapter $it" }, { listOf("I", "II", "III", "IV", "V", "VI")[it - 1] })) {
            fun counted(vararg bodies: String) = bookOf(*bodies.mapIndexed { i, body -> story(count(i + 1), "Tale $body") }.toTypedArray())
            val old = counted("a", "b", "c", "d", "e")
            assertEquals(listOf(null, 1L, 2L, 3L, 4L, 5L), match(old, counted("new", "a", "b", "c", "d", "e")))
            assertEquals("One text was corrected too", listOf(null, 1L, 2L, null, 4L, 5L), match(old, counted("new", "a", "b", "c, but longer", "d", "e")))
            assertEquals("Corrected where it stands", listOf(1L, 2L, 3L, 4L, 5L), match(old, counted("a", "b", "c, but longer", "d", "e")))
            assertEquals("All corrected, and more at the end", listOf(1L, 2L, 3L, 4L, 5L, null), match(old, counted("a1", "b1", "c1", "d1", "e1", "f")))
            assertEquals("All corrected, and one gone", listOf(null, null, null, null), match(old, counted("b1", "c1", "d1", "e1")))
        }
        // One got another name and text. What stands before one that is still in its place has its place too.
        val old = bookOf(story("Chapter 1", "Tale a"), story("Chapter 2", "Tale b"), story("Chapter 3", "Tale c"), story("Chapter 4", "Tale d"))
        val new = bookOf(story("Chapter 1", "Tale a1"), story("The Fall", "Tale b1"), story("Chapter 3", "Tale c"), story("Chapter 4", "Tale d1"))
        assertEquals(listOf(1L, null, 3L, null), match(old, new))
    }

    @Test fun continueFindsAChapterByANameThatOnlyItHas() {
        val titles = listOf(listOf("Preface"), listOf("Chapter 1"), listOf("Harbor", "The Harbor"), listOf("Notes"), listOf("Notes"), listOf("Part 1 Chapter 2"), listOf("Part 1 Chapter 3"))
        fun named(title: String) = chapterNamed(titles, title)
        assertEquals(listOf(0, 2, 2), listOf("Preface", "Harbor", "The Harbor").map(::named))
        for (title in listOf("Chapter 1", "Notes", "Part 1 Chapter 2", "Elsewhere", "4")) assertNull(title, named(title))
    }

    /** A new device, or one that got its rows from a backup, knows titles and numbers and never had the text. */
    @Test fun marksWithoutAnyTextCountOnlyWhereEverythingAgrees() {
        val notes = bookOf(story("Forest"), story("Notes", "B"), story("Notes", "C"), story("Epilogue"))
        val read = rowsOf(notes).slice(listOf(1, 2, 3))
        assertEquals(listOf(null, 2L, 3L, 4L), match(read, notes))
        val longer = bookOf(story("Preface"), *notes.chapters.toTypedArray())
        assertEquals("Only the title that no other has is safe", listOf(null, null, null, null, 4L), match(read, longer))
    }

    @Test fun reorderedIllustratedChaptersWithUniqueNamesKeepTheirPlaces() {
        fun illustrated(vararg names: String): ParsedBook {
            val file = temporary.newFile()
            ZipOutputStream(file.outputStream()).use { zip ->
                fun entry(name: String, body: String) {
                    zip.putNextEntry(ZipEntry(name)); zip.write(body.toByteArray()); zip.closeEntry()
                }
                entry("META-INF/container.xml", """<container><rootfiles><rootfile full-path="book.opf"/></rootfiles></container>""")
                entry("book.opf", "<package><metadata/><manifest>" + names.joinToString("") { """<item id="$it" href="$it.xhtml"/>""" } +
                    "</manifest><spine>" + names.joinToString("") { """<itemref idref="$it"/>""" } + "</spine></package>")
                names.forEach { name ->
                    entry("$name.png", name)
                    entry("$name.xhtml", """<html><head><title>$name</title></head><body><h1>$name</h1><img src="$name.png"/><p>See diagram.</p></body></html>""")
                }
            }
            return EpubParser.parse(file, null)
        }
        assertEquals(listOf(null, 2L, 1L), match(illustrated("Forest", "River"), illustrated("Hills", "River", "Forest")))
    }

    @Test fun aTitleIsComparedInFullLengthHere() {
        val heading = "The collected paintings of the coast ".repeat(15)
        assertEquals(listOf(null), match(bookOf(story(heading + "Forest", "The green valley")), bookOf(story(heading + "River", "Sailing downstream"))))
    }

    @Test fun marksComeBackWithTheirChaptersThroughManyEditions() {
        val original = (0..11).map { story(if (it % 2 == 0) "Notes" else "Chapter $it", "Body $it") }
        val phone = device()
        val novel = phone.novel()
        phone.download(novel, bookOf(*original.toTypedArray()))
        phone.exec("UPDATE chapters SET readProgress = id / 100.0")
        fun shown() = phone.database.sql.query(
            "SELECT c.readProgress * 100 FROM chapters c JOIN source_chapter_identities k ON k.chapterId = c.id WHERE k.listed = 1 ORDER BY c.chapterNumber",
        ) { Math.round(it.double(0)!!).toInt() - 1 }
        val rng = kotlin.random.Random(931)
        repeat(50) { n ->
            val next = if (n % 3 == 2) original else original.shuffled(rng).take(rng.nextInt(3, 12))
            phone.download(novel, bookOf(*next.toTypedArray()))
            assertEquals(next.map(original::indexOf), shown())
            assertEquals(12L, phone.long("SELECT count(*) FROM chapters"))
            assertEquals(addressesOf(bookOf(*next.toTypedArray())).addresses,
                phone.database.sql.query("SELECT url FROM chapters ORDER BY chapterNumber, id") { it.text(0)!! }.filterNot(::isAbsentChapter))
        }
    }

    /** Nobody read them, so there is nothing to keep. */
    @Test fun chaptersNobodyReadAreNotKept() {
        val phone = device()
        val novel = phone.novel()
        phone.download(novel, bookOf(story("Forest"), story("River"), story("Hills")))
        phone.exec("UPDATE chapters SET read = 1 WHERE name = 'River'")
        phone.open(novel.id, phone.text("SELECT url FROM chapters WHERE name = 'River'")!!, 1000)
        phone.download(novel, bookOf(story("Meadow")))
        assertEquals(listOf("River", "Meadow"), phone.database.sql.query("SELECT name FROM chapters ORDER BY id") { it.text(0) })
        val history = phone.text("SELECT chapterUrl FROM reading_history")!!
        assertTrue(isAbsentChapter(history))
        assertEquals(history, phone.text("SELECT url FROM chapters WHERE name = 'River'"))
        phone.download(novel, bookOf(story("Meadow"), story("River")))
        val now = addressesOf(bookOf(story("Meadow"), story("River"))).addresses[1]
        assertEquals(now to now, phone.text("SELECT chapterUrl FROM reading_history") to phone.text("SELECT url FROM chapters WHERE read = 1"))
    }

    @Test fun theSameFileWithVeryManyChaptersIsRecognized() {
        val file = bookOf(*(1..4000).map { story("Chapter $it") }.toTypedArray())
        val rows = rowsOf(file)
        assertEquals(rows.map { it.id }, match(rows, file, knownOf(file)))
        assertEquals(rows.map { it.id }, match(rows, file))
    }

    private val novelId = SyncIds.novelId(7, URL)
    private val stamp = Hlc(1700000000000L, 0, "other")

    private fun device(version: Int? = null) = LibraryInstall(StandInRemote(), Random(1), Random(2), version = version)
    private fun LibraryInstall.novel(): NovelEntity = NovelEntity(sourceId = 7, url = URL, title = "Book", favorite = true).let { it.copy(id = save(it)) }
    private fun chapter(index: Int, name: String) = ChapterEntity(id = index + 1L, novelId = 1, name = name, url = "$URL/$index", chapterNumber = index + 1f)
    private fun LibraryInstall.start() {
        install()
        sync { saveState(SyncState("owner", "here", cursor = "c", fullResync = false)) }
        sync { put(SyncRecord.Novel(novelId, 7, URL, true, 1, seq = 1, hlc = stamp), 1) }
    }

    @Test fun joiningTwoOldAddressesKeepsTheRowWithAnItemAtZeroProgress() {
        val phone = device()
        try {
            val book = phone.novel()
            val empty = chapter(0, "Forest")
            val kept = chapter(1, "Forest").copy(readAnchorItemIndex = 60, readAnchorItemOffset = 15)
            phone.save(empty)
            phone.save(kept)
            val together = ChapterRows(empty.url, empty.name, 1f, listOf(empty, kept))
            val moved = ChapterMove(phone.database.sql, book).move(listOf(together))
            assertEquals(kept.id, moved.rows.getValue(empty.url).id)
            assertEquals(1L, phone.long("SELECT COUNT(*) FROM chapters WHERE readProgress=0 AND readAnchorItemIndex=60 AND readAnchorItemOffset=15"))
        } finally {
            phone.database.close()
        }
    }

    @Test fun anAnchoredFirstParagraphDoesNotBreakATieBetweenOldAddresses() {
        val phone = device()
        try {
            val book = phone.novel()
            val first = chapter(0, "Forest")
            val second = chapter(1, "Forest").copy(readAnchorItemIndex = 1)
            phone.save(first)
            phone.checkpoint(phone.save(second))
            val together = ChapterRows(first.url, first.name, 1f, listOf(first, second))
            val moved = ChapterMove(phone.database.sql, book).move(listOf(together))
            assertEquals(first.id, moved.rows.getValue(first.url).id)
        } finally {
            phone.database.close()
        }
    }

    @Test fun aDownloadOf417IsProtectedRightAfterTheUpgrade() {
        val phone = device(version = 43)
        phone.novel()
        phone.save(chapter(0, "Forest").copy(downloadStatus = 3))
        val content = encodeChapterContent(story("Forest").novelPages())
        phone.exec("INSERT INTO chapter_content(chapterId,content,contentVersion) VALUES(1,?,?)", content.content, content.version)
        phone.exec("ALTER TABLE sync_chapter_states DROP COLUMN readingAt")
        MIGRATION_43_44.migrate(phone.database.support)
        io.grimoire.app.data.local.MIGRATION_44_45.migrate(phone.database.support)
        io.grimoire.app.data.local.MIGRATION_45_46.migrate(phone.database.support)
        assertNull(phone.database.roomAccepts())
        phone.start()
        val id = SyncIds.chapterId(novelId, "$URL/0")
        phone.sync {
            put(SyncRecord.ChapterState(id, novelId, "$URL/0", false, progress = ChapterProgress(0.4), seq = 2, hlc = stamp,
                chapterTitle = "Preface", chapterNumber = 1.0), 1)
            put(SyncRecord.Resume(novelId, id, seq = 3, hlc = stamp, chapterTitle = "Preface", chapterNumber = 1.0), 1)
        }
        assertEquals("Forest received the place and history of Preface", listOf(0L, 0L),
            listOf(phone.long("SELECT round(readProgress*100) FROM chapters"), phone.long("SELECT count(*) FROM reading_history")))
    }

    @Test fun aBackupOfAnotherEditionLeavesTheTextHereAlone() {
        val phone = device()
        val novel = phone.novel()
        val book = bookOf(story("Preface"), story("Forest"))
        phone.download(novel, book)
        val addresses = addressesOf(book).addresses
        val here = listOf(chapter(0, "Preface"), chapter(1, "Forest")).mapIndexed { at, row -> row.copy(url = addresses[at]) }
        fun restored(vararg backup: BackupChapter) = ofThisEdition(phone.database.sql, novel.id, here, backup.toList())
        val forest = BackupChapter("$URL/0", "Forest", chapterNumber = 1f, read = true, readProgress = 1f, readAnchorItemIndex = 12, readAnchorItemOffset = 40)
        // Also from another position, but no two of them to one row.
        for (from in 0..1) assertEquals(addresses[1] to 2f, restored(forest.copy(url = "$URL/$from")).single().run { url to chapterNumber })
        assertEquals(1, restored(forest, forest.copy(url = "$URL/1")).count { it.url == addresses[1] })
        val old = forest.copy(name = "River")
        val aside = restored(old).single()
        assertTrue(isAbsentChapter(aside.url))
        assertTrue(mergeBackupChapter(aside, null, 1).run { read && name == "River" })
        // A chapter this file does not have is not put into its list, and restoring once more meets the same row.
        val absent = restored(old.copy(url = "$URL/5")).single()
        assertTrue(isAbsentChapter(absent.url))
        val again = ofThisEdition(phone.database.sql, novel.id, here + mergeBackupChapter(aside, null, 1).copy(id = 9), listOf(old)).single()
        assertEquals(aside.url, again.url)
    }

    @Test fun aMarkInAnotherEditionDoesNotResetContinueHere() {
        val phone = device()
        phone.start()
        val rows = (0..2).map { chapter(it, "Part $it") }
        rows.forEach { phone.identify(phone.save(it), it.name) }
        phone.sync { }
        ContinueResets.install(phone.database.sql)
        fun target(): String? {
            val timing = ContinueResets.times(phone.database.sql, 1, 7, URL)
            return selectContinueChapter(rows, resolveResume(7, URL, rows, "$URL/2", stamp.wallMillis - 10, null, timing = timing))?.url
        }
        fun arrive(title: String, seq: Long) = phone.sync {
            put(SyncRecord.ChapterState(SyncIds.chapterId(novelId, "$URL/0"), novelId, "$URL/0", false,
                firstReadAt = stamp.wallMillis - 200, seq = seq, hlc = stamp, chapterTitle = title, chapterNumber = 1.0), 1)
        }
        assertEquals("$URL/2", target())
        arrive("Preface", 2)
        assertEquals("$URL/2", target())
        arrive("Part 0", 3)
        assertEquals("$URL/0", target())
    }

    @Test fun markingTheVisibleBookUnreadStartsItOverEvenWithAnAbsentChapterRead() {
        val phone = device()
        phone.novel()
        for ((i, name) in listOf("Forest", "River", "Missing").withIndex()) phone.identify(phone.save(chapter(i, name)), name, listed = name != "Missing")
        phone.exec("UPDATE chapters SET read=1")
        phone.exec("UPDATE chapters SET read=0 WHERE id IN (1,2)")
        phone.open(1, "$URL/1", 1000)
        val sql = phone.database.sql
        ContinueResets.remember(sql, 1, 2000)
        val rows = listOf(chapter(0, "Forest"), chapter(1, "River"))
        val resume = resolveResume(7, URL, rows, "$URL/1", 1000, null, timing = ContinueResets.times(sql, 1, 7, URL))
        assertEquals(1L, phone.long("SELECT read FROM chapters WHERE name='Missing'"))
        assertEquals("Forest", selectContinueChapter(rows, resume)?.name)
    }

    private companion object {
        const val URL = "/review"
    }
}
