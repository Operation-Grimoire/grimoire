package io.grimoire.app.data.epub

import io.grimoire.app.data.book.BookImportFailure
import io.grimoire.app.data.book.BookPage
import io.grimoire.app.data.book.UnreadableBookException
import io.grimoire.app.data.book.readingOrder
import io.grimoire.reading.epub.EpubLimits
import io.grimoire.reading.epub.EpubTestBook
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class EpubParserTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun `minimal EPUB produces a neutral parsed book`() {
        val file = temporary.newFile("book.epub")
        writeMinimalEpub(file, "Neutral book")

        val parsed = EpubParser.parse(file, "Fallback.epub")

        assertEquals("Neutral book", parsed.title)
        assertEquals("en", parsed.language)
        assertEquals(listOf("Chapter one"), parsed.chapters.map { it.title })
        assertEquals(listOf("Chapter text."), parsed.chapters.single().pages.map { (it as BookPage.Text).text })
    }

    @Test fun `missing OPF title falls back to the original filename`() {
        val file = temporary.newFile("untitled.epub")
        writeMinimalEpub(file, title = null)

        val parsed = EpubParser.parse(file, "Fallback.epub")

        assertEquals("Fallback", parsed.title)
    }

    private fun parse(vararg entries: Pair<String, String>) = temporary.newFile().let { file ->
        ZipOutputStream(file.outputStream()).use { zip -> entries.forEach { (path, text) -> zip.entry(path) { text } } }
        EpubParser.parse(file, null)
    }

    private fun container(opf: String) = "META-INF/container.xml" to "<container><rootfiles><rootfile full-path=\"$opf\"/></rootfiles></container>"
    private fun page(text: String) = "<html><head><title>$text</title></head><body><p>$text</p></body></html>"

    private fun book(vararg entries: Pair<String, String>, spine: String = "a", manifest: String = "") = arrayOf(
        container("OEBPS/content.opf"),
        "OEBPS/content.opf" to """<package><metadata/><manifest><item id="a" href="a.xhtml"/>$manifest</manifest>
            <spine>${spine.split(' ').joinToString("") { "<itemref idref=\"$it\"/>" }}</spine></package>""",
        *entries,
    )

    private fun parse(limits: EpubLimits, vararg entries: Pair<String, String>) = temporary.newFile().let { file ->
        ZipOutputStream(file.outputStream()).use { zip -> entries.forEach { (path, text) -> zip.entry(path) { text } } }
        EpubParser.parse(file, null, limits)
    }

    @Test fun `a file that unpacks to more than a book holds is refused`() {
        val long = "<html><body><p>${"a".repeat(5_000)}</p></body></html>"
        val short = page("Text")
        assertEquals(1, parse(EpubLimits(document = 10_000), *book("OEBPS/a.xhtml" to long)).chapters.size)
        for ((limits, entries) in listOf(
            EpubLimits(document = 4_000) to book("OEBPS/a.xhtml" to long),
            EpubLimits(book = 9_000) to book("OEBPS/a.xhtml" to long, "OEBPS/b.xhtml" to long, spine = "a b", manifest = "<item id='b' href='b.xhtml'/>"),
        )) {
            val refused = assertThrows(UnreadableBookException::class.java) { parse(limits, *entries) }
            assertEquals(BookImportFailure.ADD_FAILED, refused.failure)
        }
        // One document, listed again and again, is one chapter and read once.
        assertEquals(1, parse(EpubLimits(book = 9_000), *book("OEBPS/a.xhtml" to long, spine = "a a a a a")).chapters.size)
        // An image is unpacked when it is stored. With one that is too large the book is refused then.
        val image = parse(EpubLimits(image = 100), *book("OEBPS/a.xhtml" to "<html><body><p>Text</p><img src='p.png'/></body></html>", "OEBPS/p.png" to "x".repeat(101)))
            .chapters.single().pages.last() as BookPage.Image
        assertEquals(BookImportFailure.ADD_FAILED, assertThrows(UnreadableBookException::class.java) { image.bytes }.failure)
        assertEquals(1, parse(EpubLimits(), *book("OEBPS/a.xhtml" to short)).chapters.size)
    }

    /** The chapters are those of every other app. */
    @Test fun `the test books of all apps`() {
        for (book in EpubTestBook.all()) {
            val chapters = try {
                EpubParser.parse(book.write(temporary.newFile()), null).chapters.map { it.href to it.title }
            } catch (_: UnreadableBookException) {
                null
            }
            assertEquals(book.name, book.chapters, chapters)
        }
    }

    /** What the file says of the size of an entry need not be true. */
    @Test fun `images count by what they really hold`() {
        val file = temporary.newFile()
        val picture = "x".repeat(5_000)
        ZipOutputStream(file.outputStream()).use { zip ->
            book("OEBPS/a.xhtml" to "<html><body><p>Text</p>${"<img src='p.png'/>".repeat(10)}</body></html>", "OEBPS/p.png" to picture).forEach { (path, text) -> zip.entry(path) { text } }
        }
        // In the list at the end of the file: the real size of the image, and then 1.
        val bytes = file.readBytes()
        val name = "OEBPS/p.png".toByteArray()
        val at = (0..bytes.size - name.size).last { start -> name.indices.all { bytes[start + it] == name[it] } } - 46
        val size = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(picture.length, size.getInt(at + 24))
        size.putInt(at + 24, 1)
        file.writeBytes(bytes)

        val parsed = EpubParser.parse(file, null, EpubLimits(book = 20_000))
        val images = parsed.chapters.single().pages.filterIsInstance<BookPage.Image>()
        assertEquals(10, images.size)
        var read = 0
        assertThrows(UnreadableBookException::class.java) { images.forEach { read += it.bytes.size } }
        assertTrue("$read bytes were read", read <= 20_000)
    }

    @Test fun `an illustration is read from where the file is when it is stored`() {
        val file = temporary.newFile()
        ZipOutputStream(file.outputStream()).use { zip ->
            book("OEBPS/a.xhtml" to "<html><body><p>Text</p><img src='p.png'/></body></html>", "OEBPS/p.png" to "picture").forEach { (path, text) -> zip.entry(path) { text } }
        }
        val parsed = EpubParser.parse(file, null)
        val kept = File(temporary.root, "kept.epub")
        assertTrue(file.renameTo(kept))
        parsed.source!!.file = kept
        assertEquals("picture", (parsed.chapters.single().pages.last() as BookPage.Image).bytes.decodeToString())
    }

    @Test fun `addresses from the root and with backslashes name the same files`() {
        val parsed = parse(*book(
            "OEBPS/a.xhtml" to "<html><body><img src='\\img\\p.png'/><img src='/pictures/q.png'/><p>One</p></body></html>",
            "OEBPS/Text/b.xhtml" to page("Two"), "OEBPS/Text/c.xhtml" to page("Three"),
            // From the root as it says, and in the package's directory as some books mean it.
            "img/p.png" to "root", "OEBPS/pictures/q.png" to "here",
            spine = "a b c", manifest = "<item id='b' href='/OEBPS/Text/b.xhtml'/><item id='c' href='Text\\c.xhtml'/>",
        ))
        assertEquals(listOf("One", "Two", "Three"), parsed.chapters.map { chapter -> chapter.pages.filterIsInstance<BookPage.Text>().single().text })
        assertEquals(listOf("root", "here"), parsed.chapters.first().pages.filterIsInstance<BookPage.Image>().map { it.bytes.decodeToString() })
    }

    @Test fun `a cover is stored under a plain extension`() {
        val names = listOf("cover.JPG", "cover.png?v=1", "OEBPS.1/cover", "cover", "a.b/c.webp#x", "cover.a/b", "dir\\cover.gif", "cover.")
        assertEquals(listOf("jpg", "png", "jpg", "jpg", "webp", "jpg", "gif", "jpg"), names.map(EpubParser::imageExtension))
    }

    @Test fun `a chapter is placed by the first contents entry that opens its document`() {
        val parsed = parse(
            container("OEBPS/content.opf"),
            "OEBPS/content.opf" to """<package><metadata/><manifest>
                <item id="nav" href="toc/nav.xhtml" properties="scripted nav"/>
                <item id="a" href="Text/ch%2001.xhtml"/><item id="b" href="Text/第1章.xhtml"/><item id="c" href="../c.xhtml"/>
                <item id="d" href="Text/d.xhtml"/>
                </manifest><spine><itemref idref="a"/><itemref idref="b"/><itemref idref="c"/><itemref idref="nav"/><itemref idref="d"/>
                <itemref idref="a"/></spine></package>""",
            "OEBPS/toc/nav.xhtml" to """<html><body>
                <nav epub:type="landmarks"><a href="../Text/d.xhtml#cover">Cover</a></nav>
                <nav epub:type="toc"><a href="../Text/ch 01.xhtml#start">One</a><a href="../Text/ch%2001.xhtml#later">One, later</a>
                <a href="../Text/第1章.xhtml#節 1">Two</a><a href="https://example.test/Text/d.xhtml#x">Elsewhere</a>
                <a href="#here">Contents</a></nav></body></html>""",
            "OEBPS/Text/ch 01.xhtml" to page("a"), "OEBPS/Text/第1章.xhtml" to page("b"), "c.xhtml" to page("c"), "OEBPS/Text/d.xhtml" to page("d"),
        )
        assertEquals(
            listOf(
                "OEBPS/Text/ch%2001.xhtml#start", "OEBPS/Text/%E7%AC%AC1%E7%AB%A0.xhtml#%E7%AF%80%201", "c.xhtml",
                "OEBPS/toc/nav.xhtml#here", "OEBPS/Text/d.xhtml",
            ),
            parsed.chapters.map { it.href },
        )
        assertEquals(listOf(0, 1, 2, 3, 4, 0), parsed.readingOrder().map { it.chapter })
    }

    @Test fun `an EPUB 2 places its chapters by the NCX`() {
        val parsed = parse(
            container("book.opf"),
            "book.opf" to """<package><metadata/><manifest><item id="ncx" href="toc/toc.ncx" media-type="application/x-dtbncx+xml"/>
                <item id="a" href="a.xhtml"/><item id="b" href="b.xhtml"/></manifest>
                <spine toc="ncx"><itemref idref="a"/><itemref idref="b"/></spine></package>""",
            "toc/toc.ncx" to """<ncx><navMap><navPoint><navLabel><text>One</text></navLabel><content src="../a.xhtml#p1"/></navPoint>
                </navMap></ncx>""",
            "a.xhtml" to page("a"), "b.xhtml" to page("b"),
        )
        assertEquals(listOf("a.xhtml#p1", "b.xhtml"), parsed.chapters.map { it.href })
        assertEquals(listOf("One", "b"), parsed.chapters.map { it.title })
    }

    @Test fun `titles come from the table of contents alone, and images are found as the address means them`() {
        val parsed = parse(
            container("book.opf"),
            "book.opf" to """<package><metadata/><manifest><item id="nav" href="nav.xhtml" properties="nav"/>
                <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
                <item id="a" href="a.xhtml"/><item id="b" href="b.xhtml"/></manifest>
                <spine toc="ncx"><itemref idref="nav"/><itemref idref="a"/><itemref idref="b"/></spine></package>""",
            "nav.xhtml" to """<html><body><nav epub:type="landmarks"><a href="a.xhtml">Start of Content</a></nav>
                <nav epub:type="toc" hidden=""><a href="#toc">Contents</a><a href="a.xhtml"><img src="x.png"/></a></nav></body></html>""",
            "toc.ncx" to "<ncx><navMap><navPoint><navLabel><text>From the NCX</text></navLabel><content src=\"b.xhtml\"/></navPoint></navMap></ncx>",
            "a.xhtml" to "\uFEFF<html><body><h2>A name</h2><p>Text</p><img src='Art/Pic%201.PNG?x=1#y'/><img src='gone.png'/></body></html>",
            "b.xhtml" to "<html><body><p>End</p></body></html>",
            "art/pic 1.png" to "png",
        )
        assertEquals(listOf("Contents", "A name", "Chapter 3"), parsed.chapters.map { it.title })
        assertEquals(listOf("Chapter 1", "Start of Content", "Chapter 3"), parsed.readingOrder().map { it.title })
        assertEquals(listOf(BookPage.Text("Text"), "png"), parsed.chapters[1].pages.map { if (it is BookPage.Image) it.bytes.decodeToString() else it })
    }

    /** `EPUB_TEXT_BOOKS=<folder>` prints what each document of the EPUBs in it gave before and gives now. */
    @Test fun `letters of real books`() {
        fun letters(text: String?) = text.orEmpty().count { !it.isWhitespace() }
        val folder = System.getenv("EPUB_TEXT_BOOKS") ?: return
        File(folder).listFiles { it -> it.extension == "epub" }.orEmpty().sorted().forEach { file ->
            EpubParser.parse(file, null).chapters.forEach { chapter ->
                println("${file.name} | ${chapter.title} | before ${chapter.earlier?.pages.orEmpty().sumOf(::letters)} | now " +
                    chapter.pages.sumOf { letters((it as? BookPage.Text)?.text) })
            }
        }
    }

    private fun writeMinimalEpub(file: File, title: String?) {
        val titleElement = title?.let { "<dc:title>$it</dc:title>" }.orEmpty()
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.entry("META-INF/container.xml") {
                """
                <container><rootfiles><rootfile full-path="book.opf" /></rootfiles></container>
                """.trimIndent()
            }
            zip.entry("book.opf") {
                """
                <package xmlns:dc="http://purl.org/dc/elements/1.1/">
                  <metadata>$titleElement<dc:language>en</dc:language></metadata>
                  <manifest><item id="chapter" href="chapter.xhtml" media-type="application/xhtml+xml" /></manifest>
                  <spine><itemref idref="chapter" /></spine>
                </package>
                """.trimIndent()
            }
            zip.entry("chapter.xhtml") {
                """
                <html><head><title>Chapter one</title></head><body><p>Chapter text.</p></body></html>
                """.trimIndent()
            }
        }
    }

    @Test
    fun midFileTocEntriesCombineWithPreviousPlainContentsNameWithoutChangingTextOrUrls() {
        // Mirrors Gutenberg books (cover, preamble+title file with mid-file first entry, story+licence file,
        // third mid-file entry so names don't grow, and an unlabelled file with a mid-file h2).
        val epub = temporary.newFile("gutenberg.epub")
        ZipOutputStream(epub.outputStream()).use { zip ->
            zip.entry("META-INF/container.xml") {
                """
                <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                  <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
                </container>
                """.trimIndent()
            }
            zip.entry("OEBPS/content.opf") {
                """
                <package xmlns="http://www.idpf.org/2007/opf" version="2.0">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:title>The Yellow Wallpaper</dc:title>
                  </metadata>
                  <manifest>
                    <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
                    <item id="cover" href="wrap.html" media-type="application/xhtml+xml"/>
                    <item id="img" href="cover.jpg" media-type="image/jpeg"/>
                    <item id="p0" href="part0.html" media-type="application/xhtml+xml"/>
                    <item id="p1" href="part1.html" media-type="application/xhtml+xml"/>
                    <item id="p2" href="part2.html" media-type="application/xhtml+xml"/>
                    <item id="p3" href="part3.html" media-type="application/xhtml+xml"/>
                  </manifest>
                  <spine toc="ncx">
                    <itemref idref="cover"/>
                    <itemref idref="p0"/>
                    <itemref idref="p1"/>
                    <itemref idref="p2"/>
                    <itemref idref="p3"/>
                  </spine>
                </package>
                """.trimIndent()
            }
            zip.entry("OEBPS/toc.ncx") {
                """
                <ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1">
                  <navMap>
                    <navPoint id="n1"><navLabel><text>The Yellow Wallpaper</text></navLabel><content src="part0.html#pgepubid00000"/></navPoint>
                    <navPoint id="n2"><navLabel><text>THE FULL PROJECT GUTENBERG LICENSE</text></navLabel><content src="part1.html#pg-footer-heading"/></navPoint>
                    <navPoint id="n3"><navLabel><text>Appendix</text></navLabel><content src="part2.html#app"/></navPoint>
                  </navMap>
                </ncx>
                """.trimIndent()
            }
            zip.entry("OEBPS/cover.jpg") { "jpg" }
            zip.entry("OEBPS/wrap.html") {
                """<html><head><title>Cover</title></head><body><img src="cover.jpg"/></body></html>"""
            }
            zip.entry("OEBPS/part0.html") {
                """<html><head><title>The Yellow Wallpaper</title></head><body><h2>Preamble text before title</h2><h1 id="pgepubid00000">The Yellow Wallpaper</h1><p>Story opening.</p></body></html>"""
            }
            zip.entry("OEBPS/part1.html") {
                """<html><head><title>The Yellow Wallpaper</title></head><body><p>Ending of the story.</p><div class="pg-boilerplate pgheader footer" id="pg-footer"><div>*** END ***</div><h2 id="pg-footer-heading">THE FULL PROJECT GUTENBERG LICENSE</h2><p>License text.</p></div></body></html>"""
            }
            zip.entry("OEBPS/part2.html") {
                """<html><head><title>The Yellow Wallpaper</title></head><body><p>More license.</p><h2 id="app">Appendix</h2><p>Notes.</p></body></html>"""
            }
            zip.entry("OEBPS/part3.html") {
                """<html><head><title>Afterword Doc</title></head><body><p>Continuation without TOC.</p><h2>Mid-file License</h2></body></html>"""
            }
        }

        val book = EpubParser.parse(epub, "The Yellow Wallpaper.epub")
        assertEquals(
            listOf(
                "Cover",
                "The Yellow Wallpaper",
                "The Yellow Wallpaper · THE FULL PROJECT GUTENBERG LICENSE",
                "THE FULL PROJECT GUTENBERG LICENSE · Appendix",
                "Afterword Doc",
            ),
            book.chapters.map { it.title },
        )
        // Canonical sync hrefs stay unchanged so reading places and read marks are preserved.
        assertEquals(
            listOf(
                "OEBPS/wrap.html",
                "OEBPS/part0.html#pgepubid00000",
                "OEBPS/part1.html#pg-footer-heading",
                "OEBPS/part2.html#app",
                "OEBPS/part3.html",
            ),
            book.chapters.map { it.href },
        )
        // Story text and license text are all preserved intact in part1.
        assertEquals(
            listOf("Ending of the story.", "*** END ***", "THE FULL PROJECT GUTENBERG LICENSE", "License text."),
            book.chapters[2].pages.map { (it as io.grimoire.app.data.book.BookPage.Text).text },
        )
    }

    @Test
    fun pgBoilerplateLicenceOnlyFileKeepsPlainTitleWhileSectionWholeBodyDoesNotHidePrecedingStory() {
        val epub = temporary.newFile("gutenberg-wrappers.epub")
        ZipOutputStream(epub.outputStream()).use { zip ->
            zip.entry("META-INF/container.xml") {
                """
                <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                  <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
                </container>
                """.trimIndent()
            }
            zip.entry("OEBPS/content.opf") {
                """
                <package xmlns="http://www.idpf.org/opf" version="2.0">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:title>The Yellow Wallpaper</dc:title>
                  </metadata>
                  <manifest>
                    <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
                    <item id="p0" href="part0.html" media-type="application/xhtml+xml"/>
                    <item id="p1" href="part1.html" media-type="application/xhtml+xml"/>
                    <item id="p2" href="part2.html" media-type="application/xhtml+xml"/>
                  </manifest>
                  <spine toc="ncx">
                    <itemref idref="p0"/>
                    <itemref idref="p1"/>
                    <itemref idref="p2"/>
                  </spine>
                </package>
                """.trimIndent()
            }
            zip.entry("OEBPS/toc.ncx") {
                """
                <ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1">
                  <navMap>
                    <navPoint id="n1"><navLabel><text>The Yellow Wallpaper</text></navLabel><content src="part0.html#pgepubid00000"/></navPoint>
                    <navPoint id="n2"><navLabel><text>THE FULL PROJECT GUTENBERG™ LICENSE</text></navLabel><content src="part1.html#pg-footer-heading"/></navPoint>
                    <navPoint id="n3"><navLabel><text>Afterword</text></navLabel><content src="part2.html#after"/></navPoint>
                  </navMap>
                </ncx>
                """.trimIndent()
            }
            zip.entry("OEBPS/part0.html") {
                """<html><head><title>The Yellow Wallpaper</title></head><body><div class="pg-boilerplate">Header</div><h1 id="pgepubid00000">The Yellow Wallpaper</h1><p>Full story.</p></body></html>"""
            }
            // Mirrors The Yellow Wallpaper's licence-only last file: pg-boilerplate wraps the whole body.
            zip.entry("OEBPS/part1.html") {
                """<html><head><title>The Yellow Wallpaper</title></head><body><div/><div class="pg-boilerplate pgheader footer" id="pg-footer"><div>*** END OF THE PROJECT GUTENBERG EBOOK ***</div><div>Updated editions will replace the previous one.</div><h2 id="pg-footer-heading">THE FULL PROJECT GUTENBERG™ LICENSE</h2><p>Terms.</p></div></body></html>"""
            }
            // A <section> wrapping the entire body must not hide preceding text before a mid-file heading.
            zip.entry("OEBPS/part2.html") {
                """<html><head><title>Notes</title></head><body><section><p>Story epilogue.</p><h2 id="after">Afterword</h2><p>Notes.</p></section></body></html>"""
            }
        }

        val book = EpubParser.parse(epub, "The Yellow Wallpaper.epub")
        assertEquals(
            listOf(
                "The Yellow Wallpaper",
                "THE FULL PROJECT GUTENBERG™ LICENSE",
                "THE FULL PROJECT GUTENBERG™ LICENSE · Afterword",
            ),
            book.chapters.map { it.title },
        )
    }

    @Test
    fun multiEntryEarlierFileUsesLastBodyEntryOrFirstEntryWhenHeadingsOnly() {
        // Case 1: part1.html has two real chapters ("Chapter 1" and "Chapter 2"), and part2.html
        // continues Chapter 2 before mid-file #ch3 ("Chapter 3") -> "Chapter 2 · Chapter 3".
        val multiChapter = temporary.newFile("multi-chapter.epub")
        ZipOutputStream(multiChapter.outputStream()).use { zip ->
            zip.entry("META-INF/container.xml") {
                """
                <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                  <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
                </container>
                """.trimIndent()
            }
            zip.entry("OEBPS/content.opf") {
                """
                <package xmlns="http://www.idpf.org/2007/opf" version="2.0">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>Anthology</dc:title></metadata>
                  <manifest>
                    <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
                    <item id="p1" href="part1.html" media-type="application/xhtml+xml"/>
                    <item id="p2" href="part2.html" media-type="application/xhtml+xml"/>
                  </manifest>
                  <spine toc="ncx"><itemref idref="p1"/><itemref idref="p2"/></spine>
                </package>
                """.trimIndent()
            }
            zip.entry("OEBPS/toc.ncx") {
                """
                <ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1">
                  <navMap>
                    <navPoint id="n1"><navLabel><text>Chapter 1</text></navLabel><content src="part1.html#ch1"/></navPoint>
                    <navPoint id="n2"><navLabel><text>Chapter 2</text></navLabel><content src="part1.html#ch2"/></navPoint>
                    <navPoint id="n3"><navLabel><text>Chapter 3</text></navLabel><content src="part2.html#ch3"/></navPoint>
                  </navMap>
                </ncx>
                """.trimIndent()
            }
            zip.entry("OEBPS/part1.html") {
                """<html><head><title>Part 1</title></head><body><h1 id="ch1">Chapter 1</h1><p>First chapter text.</p><h1 id="ch2">Chapter 2</h1><p>Second chapter opening.</p></body></html>"""
            }
            zip.entry("OEBPS/part2.html") {
                """<html><head><title>Part 2</title></head><body><p>End of chapter two.</p><h1 id="ch3">Chapter 3</h1><p>Third chapter text.</p></body></html>"""
            }
        }
        val parsedMulti = EpubParser.parse(multiChapter, "Anthology.epub")
        assertEquals(listOf("Chapter 1", "Chapter 2 · Chapter 3"), parsedMulti.chapters.map { it.title })

        // Case 2: mirrors A Modest Proposal's title-page file with 3 flat NCX headings and no non-heading
        // text after any of them -> falls back to the first entry ("A Modest Proposal").
        val modestProposal = temporary.newFile("modest-proposal.epub")
        ZipOutputStream(modestProposal.outputStream()).use { zip ->
            zip.entry("META-INF/container.xml") {
                """
                <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                  <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
                </container>
                """.trimIndent()
            }
            zip.entry("OEBPS/content.opf") {
                """
                <package xmlns="http://www.idpf.org/2007/opf" version="2.0">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>A Modest Proposal</dc:title></metadata>
                  <manifest>
                    <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
                    <item id="p0" href="part0.html" media-type="application/xhtml+xml"/>
                    <item id="p1" href="part1.html" media-type="application/xhtml+xml"/>
                  </manifest>
                  <spine toc="ncx"><itemref idref="p0"/><itemref idref="p1"/></spine>
                </package>
                """.trimIndent()
            }
            zip.entry("OEBPS/toc.ncx") {
                """
                <ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1">
                  <navMap>
                    <navPoint id="n1"><navLabel><text>A Modest Proposal</text></navLabel><content src="part0.html#p0"/></navPoint>
                    <navPoint id="n2"><navLabel><text>For preventing the children...</text></navLabel><content src="part0.html#p1"/></navPoint>
                    <navPoint id="n3"><navLabel><text>1729</text></navLabel><content src="part0.html#p2"/></navPoint>
                    <navPoint id="n4"><navLabel><text>THE FULL PROJECT GUTENBERG™ LICENSE</text></navLabel><content src="part1.html#pg-footer-heading"/></navPoint>
                  </navMap>
                </ncx>
                """.trimIndent()
            }
            zip.entry("OEBPS/part0.html") {
                """<html><head><title>A Modest Proposal</title></head><body><div class="pg-boilerplate"><p>Preamble.</p></div><h1 id="p0">A Modest Proposal</h1><h3 id="p1">For preventing the children...</h3><h2>by Dr. Jonathan Swift</h2><h3 id="p2">1729</h3></body></html>"""
            }
            zip.entry("OEBPS/part1.html") {
                """<html><head><title>A Modest Proposal</title></head><body><p>It is a melancholy object to those who walk through this great town.</p><div class="pg-boilerplate pgheader footer" id="pg-footer"><div>*** END ***</div><h2 id="pg-footer-heading">THE FULL PROJECT GUTENBERG™ LICENSE</h2><p>Terms.</p></div></body></html>"""
            }
        }
        val parsedModest = EpubParser.parse(modestProposal, "A Modest Proposal.epub")
        assertEquals(
            listOf("A Modest Proposal", "A Modest Proposal · THE FULL PROJECT GUTENBERG™ LICENSE"),
            parsedModest.chapters.map { it.title },
        )
    }

    private fun ZipOutputStream.entry(path: String, content: () -> String) {
        putNextEntry(ZipEntry(path))
        write(content().toByteArray(Charsets.UTF_8))
        closeEntry()
    }
}
