package io.grimoire.reading.epub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipOutputStream

class EpubChaptersTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun `every test book has the chapters and the old numbers it should`() {
        val books = EpubTestBook.all()
        assertEquals(19, books.size)
        for (book in books) {
            val file = book.write(folder.newFile())
            val addresses = HashMap<String, String>()
            val chapters = try {
                EpubArchive(file).use { EpubBook(it).chapters { c -> addresses[c.file] = c.href; c.href to c.title } }
            } catch (_: UnreadableEpubException) {
                null
            }
            assertEquals(book.name, book.chapters, chapters)
            fun numbered(app: NumberingApp) = NumberedEpubLists.of(file, app)?.map { EpubTestBook.Old(it.file, it.titles, addresses[it.file]) }
            assertEquals("${book.name}, phone", book.oldNumbersPhone, numbered(NumberingApp.PHONE))
            assertEquals("${book.name}, computer", book.oldNumbersComputer, numbered(NumberingApp.COMPUTER))
        }
    }

    @Test fun `the address holds the file and the place in it`() {
        val file = book("a b.xhtml" to page("Dawn"))
        val hash = "AB".repeat(32)
        assertEquals(
            listOf("epub:sha256:${"ab".repeat(32)}/OEBPS/a%20b.xhtml"),
            EpubArchive(file).use { EpubBook(it).chapters { chapter -> chapter.address(hash) } },
        )
    }

    @Test fun `a file that is no book has no chapters and no numbers`() {
        val nothing = folder.newFile().also { it.writeText("no archive") }
        assertThrows(ZipException::class.java) { EpubArchive(nothing) }
        val empty = zip("a.txt" to "a".toByteArray())
        assertThrows(UnreadableEpubException::class.java) { EpubArchive(empty).use(::EpubBook) }
        val blank = book("a.xhtml" to "<p> </p>")
        assertEquals(emptyList<String>(), EpubArchive(blank).use { EpubBook(it).chapters { chapter -> chapter.title } })
        for (app in NumberingApp.entries) for (file in listOf(nothing, empty, blank)) assertNull(NumberedEpubLists.of(file, app))
    }

    @Test fun `a damaged file has a list or none, and never fails`() {
        for (name in listOf("cover, title page and part pages", "a picture that is cut off")) {
            val bytes = EpubTestBook.all().single { it.name == name }.write(folder.newFile()).readBytes()
            val damaged = folder.newFile()
            for (at in bytes.indices) for (value in listOf(0, 0xFF)) {
                damaged.writeBytes(bytes.copyOf().also { it[at] = value.toByte() })
                for (app in NumberingApp.entries) NumberedEpubLists.of(damaged, app)
            }
            for (length in bytes.indices step 7) {
                damaged.writeBytes(bytes.copyOf(length))
                for (app in NumberingApp.entries) NumberedEpubLists.of(damaged, app)
            }
        }
    }

    @Test fun `the computer refused a book with too many pictures in its text`() {
        val picture = ByteArray(9 * 1024 * 1024)
        val shown = page("Dawn") + "<img src='p.png'/>"
        // As base64, 12 MB each time: twice fits into 32 MB, three times does not.
        val fits = zip(*files("a.xhtml" to shown, "b.xhtml" to shown), "OEBPS/p.png" to picture)
        val tooMuch = zip(*files("a.xhtml" to shown, "b.xhtml" to shown, "c.xhtml" to shown), "OEBPS/p.png" to picture)
        assertEquals(2, NumberedEpubLists.of(fits, NumberingApp.COMPUTER)?.size)
        assertNull(NumberedEpubLists.of(tooMuch, NumberingApp.COMPUTER))
        assertNotNull(NumberedEpubLists.of(tooMuch, NumberingApp.PHONE))
        assertEquals(3, EpubArchive(tooMuch).use { EpubBook(it).chapters { chapter -> chapter.href } }.size)
    }

    @Test fun `what is unpacked is counted`() {
        val file = book("a.xhtml" to page("Dawn"), "b.xhtml" to page("Noon"))
        fun read(limits: EpubLimits) = EpubArchive(file, limits).use { EpubBook(it).chapters { chapter -> chapter.title } }
        assertEquals(listOf("Dawn", "Noon"), read(EpubLimits(document = 2_000, book = 3_000)))
        assertThrows(UnreadableEpubException::class.java) { read(EpubLimits(document = 30)) }
        assertThrows(UnreadableEpubException::class.java) { read(EpubLimits(book = 300)) }
    }

    private fun page(title: String) = "<h2>$title</h2><p>Some words.</p>"

    private fun book(vararg documents: Pair<String, String>): File = zip(*files(*documents))

    private fun files(vararg documents: Pair<String, String>): Array<Pair<String, ByteArray>> {
        val items = documents.withIndex().joinToString("") { (at, document) -> "<item id='d$at' href='${document.first}'/>" }
        val spine = documents.indices.joinToString("") { "<itemref idref='d$it'/>" }
        val all = listOf(
            "META-INF/container.xml" to "<container><rootfile full-path='OEBPS/book.opf'/></container>",
            "OEBPS/book.opf" to "<package><manifest>$items</manifest><spine>$spine</spine></package>",
        ) + documents.map { (name, body) -> "OEBPS/$name" to "<html><body>$body</body></html>" }
        return all.map { (name, text) -> name to text.toByteArray() }.toTypedArray()
    }

    private fun zip(vararg files: Pair<String, ByteArray>): File = folder.newFile().also { file ->
        ZipOutputStream(file.outputStream()).use { zip ->
            files.forEach { (name, bytes) -> zip.putNextEntry(ZipEntry(name)); zip.write(bytes); zip.closeEntry() }
        }
    }
}
