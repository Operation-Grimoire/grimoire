package io.grimoire.app.data.book

import io.grimoire.api.model.novel.NovelPage
import io.grimoire.api.model.novel.PageContent
import io.grimoire.app.data.epub.EpubParser
import io.grimoire.app.data.library.StandInService
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.local.entity.SourceChapterEntity
import io.grimoire.app.data.sync.LibraryInstall
import io.grimoire.app.data.sync.TestClock
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import io.grimoire.reading.anchor.AnchorPosition
import io.grimoire.reading.anchor.AnchorPrecision
import io.grimoire.reading.anchor.AnchorResolution
import io.grimoire.reading.anchor.CanonicalDocument
import io.grimoire.reading.anchor.ReadingAnchor
import io.grimoire.reading.anchor.resolveReadingAnchor
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Random
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Books that are in the library already, when their file is read by the present rule. */
class BookTextTest {
    @get:Rule val temporary = TemporaryFolder()

    private val url = "epub:sha256:" + "a".repeat(64)

    /** A part page, a chapter the contents leave out, one they name, one that shows nothing, and a licence without paragraphs. */
    private val documents = listOf(
        "part.xhtml" to "<h1>Part One</h1>",
        "one.xhtml" to "<h2>The Letter</h2><p>First.</p><blockquote><p>Dear all,</p><p>Goodbye.</p></blockquote><p>Last.</p>",
        "hidden.xhtml" to "<p hidden=''>Notes for the printer</p>",
        "picture.xhtml" to "<image xlink:href=\"art.png\"/>",
        "two.xhtml" to "<h2>Two</h2><p>Story.</p><div>Licence</div><p>End.</p>",
    )

    private val parsed by lazy {
        val file = temporary.newFile("book.epub")
        ZipOutputStream(file.outputStream()).use { zip ->
            fun entry(name: String, content: String) {
                zip.putNextEntry(ZipEntry(name)); zip.write(content.toByteArray()); zip.closeEntry()
            }
            entry("META-INF/container.xml", """<container><rootfiles><rootfile full-path="book.opf"/></rootfiles></container>""")
            entry("book.opf", "<package><metadata/><manifest><item id=\"nav\" href=\"nav.xhtml\" properties=\"nav\"/>" +
                documents.joinToString("") { (name, _) -> "<item id=\"$name\" href=\"$name\"/>" } + "</manifest><spine>" +
                documents.joinToString("") { (name, _) -> "<itemref idref=\"$name\"/>" } + "</spine></package>")
            entry("nav.xhtml", "<nav epub:type=\"toc\"><a href=\"part.xhtml\">Part One</a><a href=\"two.xhtml#top\">Two</a></nav>")
            entry("art.png", "png")
            documents.forEach { (name, body) -> entry(name, "<html><head><title>My Book</title></head><body>$body</body></html>") }
        }
        EpubParser.parse(file, null)
    }

    private fun texts(vararg texts: String) = texts.mapIndexed { index, text -> NovelPage(index, PageContent.Text(text)) }

    /** The rows version 1.0.6 made of this file. */
    private fun earlierRows() = listOf("part.xhtml" to "Part One", "one.xhtml" to "My Book", "hidden.xhtml" to "My Book", "two.xhtml#top" to "Two")
        .mapIndexed { index, (place, name) ->
            ChapterEntity(id = index + 1L, novelId = 1, url = "$url/$place", name = name, chapterNumber = index + 1f, read = index < 2, firstReadAt = if (index < 2) 9 else null)
        }

    private fun place(change: ChapterChange) = change.url.removePrefix("$url/")

    @Test fun everyRowStaysTheDocumentItWas() {
        val changes = keyedChanges(url, earlierRows(), parsed)
        assertEquals(
            listOf("part.xhtml" to "Part One", "one.xhtml" to "The Letter", "picture.xhtml" to "My Book", "two.xhtml#top" to "Two"),
            changes.map { place(it) to it.chapter.title },
        )
        // The page that shows nothing any more is not among them, so nothing touches its row. The picture is new.
        assertEquals(listOf(1L, 2L, null, 4L), changes.map { it.row?.id })
        assertTrue(changes.all { it.row == null || it.row!!.url == it.url })
        assertEquals(listOf(1f, 2f, 3f, 4f), changes.map { it.number })
        // The part page still has text, and is still read.
        assertEquals(texts("Part One"), changes[0].chapter.novelPages())
        assertTrue(changes[0].row!!.read)
        // Without a new chapter no number changes.
        val known = earlierRows() + ChapterEntity(id = 9, novelId = 1, url = "$url/picture.xhtml", name = "Chapter 4", chapterNumber = 7f)
        assertEquals(listOf(1f, 2f, 7f, 4f), keyedChanges(url, known, parsed).map { it.number })
    }

    /** The rows a version before the shared rule made of a file with odd links. */
    @Test fun rowsAtAddressesOfAnEarlierVersionMoveToTheirDocument() = runBlocking {
        val service = StandInService()
        val clock = TestClock()
        val phone = LibraryInstall(service, Random(1), Random(2), clock = clock).also { it.install() }
        val novel = NovelEntity(sourceId = 0, url = url, title = "My Book", favorite = true).let { it.copy(id = phone.save(it)) }
        val rows = listOf(
            "part.xhtml" to true, "One.xhtml?from=toc" to true, "one.XHTML#x" to false, "two.xhtml" to false, "gone.xhtml" to true,
        ).mapIndexed { index, (place, read) ->
            ChapterEntity(novelId = novel.id, url = "$url/$place", name = "Old $index", chapterNumber = index + 1f)
                .let { it.copy(id = phone.save(it)) }.let { row -> if (read) row.copy(read = true, firstReadAt = clock.now).also { phone.save(it) } else row }
        }
        phone.exec("UPDATE chapters SET readProgress = 0.5 WHERE id = ?", rows[3].id)
        phone.open(novel.id, rows[2].url, clock.now)
        phone.engine.sync()
        val then = service.chapterStates().associateBy { it.chapterUrl }
        clock.now += 60_000

        fun rows() = phone.database.sql.query("SELECT id, url, read, readProgress, name, chapterNumber, firstReadAt FROM chapters ORDER BY id", emptyList()) {
            ChapterEntity(id = it.long(0)!!, novelId = novel.id, url = it.text(1)!!, read = it.long(2) == 1L, readProgress = it.double(3)!!.toFloat(),
                name = it.text(4)!!, chapterNumber = it.double(5)!!.toFloat(), firstReadAt = it.long(6))
        }
        val book = phone.database.transaction { rowsOfBook(it, novel, rows(), parsed) }
        assertEquals(listOf("part.xhtml", "one.xhtml", "picture.xhtml", "two.xhtml#top"), book.changes.map(::place))
        assertEquals("Of two rows the one that was read is left", listOf(rows[0].id, rows[1].id, null, rows[3].id), book.changes.map { it.row?.id })
        assertEquals(rows.subList(1, 4).map { it.url }.toSet(), book.left.toSet())
        assertEquals("The document is not in the file: the row stays", listOf(1L, 2L, 4L, 5L), rows().map { it.id })
        assertEquals("$url/one.xhtml", phone.text("SELECT chapterUrl FROM reading_history"))
        assertEquals(rows[1].id, phone.long("SELECT chapterId FROM reading_history"))

        phone.engine.sync()
        val now = service.chapterStates().associateBy { it.chapterUrl }
        assertEquals(then, now.filterKeys(then::containsKey))
        assertEquals(setOf("$url/one.xhtml", "$url/two.xhtml#top"), now.keys - then.keys)
        assertTrue(now.getValue("$url/one.xhtml").read)
        assertEquals(0.5, now.getValue("$url/two.xhtml#top").progress!!.fraction, 0.0)
        for ((new, old) in listOf("one.xhtml" to rows[1].url, "two.xhtml#top" to rows[3].url)) {
            assertEquals("With the time the reader did it", then.getValue(old).hlc.wallMillis, now.getValue("$url/$new").hlc.wallMillis)
        }
        phone.assertQuiet()
        assertEquals("Only once", emptyList<String>(), phone.database.transaction { rowsOfBook(it, novel, rows(), parsed) }.left)
    }

    /** Earlier versions kept a link as the file wrote it. */
    @Test fun oneDocumentHoweverItsLinkIsWritten() {
        val file = "$url/text/\u00c4 1+1.xhtml"
        for (link in listOf("text/%C3%84%201+1.xhtml", "/text/%c3%a4%201+1.xhtml", "text\\\u00e4 1+1.XHTML#here", "./text//%C3%A4 1%2B1.xhtml?from=toc")) {
            assertEquals(link, documentOf(file), documentOf("$url/$link"))
        }
        assertEquals("$url/100%.xhtml", documentOf("$url/100%.xhtml"))
        assertTrue(documentOf("$url/text/a.xhtml") != documentOf("$url/a.xhtml"))

        val phone = LibraryInstall(StandInService(), Random(1), Random(2)).also { it.install() }
        val novel = NovelEntity(sourceId = 0, url = url, title = "My Book", favorite = true).let { it.copy(id = phone.save(it)) }
        val row = ChapterEntity(novelId = novel.id, url = "$url//two.xhtml", name = "Two", chapterNumber = 4f, read = true).let { it.copy(id = phone.save(it)) }
        val book = runBlocking { phone.database.transaction { rowsOfBook(it, novel, listOf(row), parsed) } }
        assertEquals(listOf(null, null, null, row.id), book.changes.map { it.row?.id })
        assertEquals("$url/two.xhtml#top", phone.text("SELECT url FROM chapters"))
    }

    /** A book from a source that an earlier version stored: its chapters are `<address>/<number>`, on every device. */
    @Test fun aBookFromASourceIsKnownByItsTexts() {
        val names = listOf("Part One", "My Book", "My Book", "Two")
        val before = listOf(texts("Part One"), stored, texts("Notes for the printer"), texts("Two", "Story.", "End."))
        val rows = names.mapIndexed { index, name -> ChapterEntity(id = index + 1L, novelId = 1, url = "book/$index", name = name, chapterNumber = index + 1f, read = index == 0) }
        fun known(text: List<NovelPage>, id: Long) = id to SourceChapterEntity(id, textKeyOf(text, listOf(names[id.toInt() - 1])), "", names[id.toInt() - 1], listed = true)
        val held = before.mapIndexed { index, text -> known(text, index + 1L) }.toMap()

        fun found(rows: List<ChapterEntity>, held: Map<Long, SourceChapterEntity>) =
            matchEdition("book", rows, held, parsed.chapters, parsed.titles()).let { found -> parsed.chapters.indices.map { found[it]?.id } }
        assertEquals(listOf("Part One", "The Letter", "My Book", "Two"), parsed.chapters.map { it.title })
        assertEquals(listOf(1L, 2L, 3L, 4L), found(rows, held))
        assertEquals("One is new", listOf(1L, 2L, 3L, null), found(rows.take(3), held))
    }

    @Test fun aBookImportedBeforeKeysIsStillKnownByWhatWasStoredThen() {
        val rows = listOf("Part One" to 2, "My Book" to 9, "My Book" to 4, "Two" to 3).mapIndexed { index, (name, words) ->
            ChapterEntity(id = index + 1L, novelId = 1, url = "epub:x/$index", name = name, chapterNumber = index + 1f, wordCount = words, read = index == 1)
        }
        // "First. Dear all, Goodbye. Dear all, Goodbye. Last." with the heading.
        assertEquals(listOf(2, 10, 4, 3), parsed.readingOrder().map { it.words })
        val counted = rows.map { if (it.id == 2L) it.copy(wordCount = 10) else it }
        val words = parsed.chapters.map { 0 }
        assertTrue(isSameBook(counted, parsed, words))
        assertTrue(!isSameBook(rows, parsed, words))
        assertEquals(listOf(listOf(1L), listOf(2L), emptyList(), listOf(4L)), previousRows(counted, parsed).map { same -> same.map { it.id } })
    }

    private val chapter by lazy { parsed.chapters[1] }
    private val stored = texts("The Letter", "First.", "Dear all, Goodbye.", "Dear all,", "Goodbye.", "Last.")

    @Test fun aSavedPlaceMovesToTheSameParagraph() {
        val now = chapter.novelPages()
        assertEquals(texts("First.", "Dear all,", "Goodbye.", "Last."), now)
        val moved = MovedText(stored, now, chapter.earlier)
        assertEquals(listOf(0, 0, 1, 1, 2, 3), stored.indices.map(moved::page))
        // In the reader the title is above the text and an end below it.
        assertEquals(ReaderRow(0, 40), moved.row(ReaderRow(0, 40)))
        assertEquals(ReaderRow(3, 12), moved.row(ReaderRow(5, 12)))
        assertEquals("Pixels into another paragraph say nothing", ReaderRow(2, 0), moved.row(ReaderRow(3, 12)))
        assertEquals(ReaderRow(5, 0), moved.row(ReaderRow(7, 3)))

        val key = ChapterKey(NovelKey(0, url), "$url/one.xhtml")
        val before = CanonicalDocument.fromPages(key, stored)
        val after = CanonicalDocument.fromPages(key, now)
        for (page in stored.indices) {
            val anchor = ReadingAnchor(key, before.logicalRevision, AnchorPosition.Block(page, before.blockFingerprint(page), 0, AnchorPrecision.BLOCK_START))
            val there = moved.anchor(key, anchor)
            assertTrue(resolveReadingAnchor(there, after) is AnchorResolution.Exact)
            assertEquals(moved.page(page), (there.position as AnchorPosition.Block).ordinal)
        }
        val end = ReadingAnchor(key, before.logicalRevision, AnchorPosition.End)
        assertEquals(AnchorPosition.End, moved.anchor(key, end).position)
        assertTrue(resolveReadingAnchor(moved.anchor(key, end), after) is AnchorResolution.Exact)
        // Not of this text: it stays what it was.
        val other = end.copy(logicalRevision = "0".repeat(64))
        assertEquals(other, moved.anchor(key, other))
    }

    @Test fun textAnotherVersionStoredKeepsThePlaceByItsLetters() {
        val now = texts("aaaa", "bbbb", "cccc")
        val moved = MovedText(texts("aaaa bbbb", "cccc"), now, chapter.earlier)
        assertEquals(listOf(0, 2), listOf(0, 1).map(moved::page))
        assertEquals(ReaderRow(3, 5), moved.row(ReaderRow(2, 5)))
        assertEquals(ReaderRow(2, 7), MovedText(now, now, null).row(ReaderRow(2, 7)))
    }

    @Test fun readMarksAndSyncedRecordsStayOnTheirPage() = runBlocking {
        val service = StandInService()
        val phone = LibraryInstall(service, Random(1), Random(2)).also { it.install() }
        val novel = phone.save(NovelEntity(sourceId = 0, url = url, title = "My Book", favorite = true))
        earlierRows().forEach { phone.save(it.copy(id = 0, novelId = novel)) }
        phone.engine.sync()
        fun marks() = phone.database.sql.query("SELECT url, read, firstReadAt FROM chapters ORDER BY url", emptyList()) {
            listOf(it.text(0), it.long(1), it.long(2))
        }
        val before = marks()
        val records = service.chapters()

        keyedChanges(url, earlierRows(), parsed).filter { it.row != null }.forEach {
            // The statement of `ChapterDao.setIdentity`.
            phone.exec("UPDATE chapters SET url = ?, name = ?, chapterNumber = ? WHERE url = ?", it.url, it.chapter.title, it.number.toDouble(), it.row!!.url)
        }
        phone.engine.sync()
        assertEquals(before, marks())
        assertEquals(records, service.chapters())
        assertEquals(2, records.size)
    }
}
