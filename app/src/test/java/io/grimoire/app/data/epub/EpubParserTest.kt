package io.grimoire.app.data.epub

import io.grimoire.app.data.book.BookPage
import io.grimoire.app.data.book.withEachPlaceOnce
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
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
                "OEBPS/toc/nav.xhtml#here", "OEBPS/Text/d.xhtml", "OEBPS/Text/ch%2001.xhtml#start",
            ),
            parsed.chapters.map { it.href },
        )
        assertEquals(5, parsed.withEachPlaceOnce().chapters.size)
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
        assertEquals(listOf("Chapter 1", "Start of Content", "Chapter 3"), parsed.chapters.map { it.earlier!!.title })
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

    private fun ZipOutputStream.entry(path: String, content: () -> String) {
        putNextEntry(ZipEntry(path))
        write(content().toByteArray(Charsets.UTF_8))
        closeEntry()
    }
}
