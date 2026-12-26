package io.grimoire.reading.epub

import org.jsoup.parser.Parser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** docs/epub-text.md: every visible text of a document once, in its order. */
class EpubDocumentTest {
    private val title = "Chapter 1: The Start"

    private fun document(body: String) =
        EpubDocument("<?xml version='1.0' encoding='utf-8'?><html><head><title>Head</title></head><body>$body</body></html>".toByteArray())

    /** Only files whose name says so are missing from the book. */
    private fun EpubDocument.shown(title: String, contents: Boolean = false): List<String> =
        text(title, contents) { EpubDocument.imageAddress(it)?.contains("missing") == false }?.blocks.orEmpty().map { block ->
            when (block) {
                is EpubBlock.Text -> block.text
                is EpubBlock.Image -> "[image ${EpubDocument.imageAddress(block.element)}]"
                EpubBlock.Separator -> "[break]"
            }
        }

    private fun shown(body: String, title: String = this.title, contents: Boolean = false) = document(body).shown(title, contents)

    @Test fun `text counts whatever holds it`() {
        assertEquals(listOf("one", "two", "three"), shown("<div>one<p>two</p>three</div>"))
        assertEquals(listOf("bare", "in a section", "after"), shown("bare<section>in a section</section>after"))
        assertEquals(listOf("a", "b"), shown("<dl><dt>a</dt><dd>b</dd></dl>"))
        assertEquals(listOf("[image art.png]", "A ship"), shown("<figure><img src='art.png'/><figcaption>A ship</figcaption></figure>"))
        assertEquals(listOf("Rates", "a b", "c d"), shown("<table><caption>Rates</caption><tr><th>a</th><th>b</th></tr><tr><td>c</td><td>d</td></tr></table>"))
        assertEquals(listOf("one", "two"), shown("<table><tr><td><p>one</p><p>two</p></td></tr></table>"))
        assertEquals(listOf("made up", "a < b & c"), shown("<x-verse>made <b>up</b></x-verse><p><![CDATA[a < b]]> &amp; c</p>"))
        assertEquals(listOf("In SVG"), shown("<svg><title>not shown</title><text>In <tspan>SVG</tspan></text></svg>"))
    }

    @Test fun `nested blocks give their text once`() {
        assertEquals(listOf("a", "b"), shown("<blockquote>a<p>b</p></blockquote>"))
        assertEquals(listOf("a", "b", "c"), shown("<ul><li>a<ul><li>b</li></ul>c</li></ul>"))
        assertEquals(listOf("one", "two"), shown("<ol><li><p>one</p></li><li><blockquote><p>two</p></blockquote></li></ol>"))
    }

    @Test fun `only what the author broke is a new line`() {
        assertEquals(listOf("It was the best of times, it was the worst of times."), shown("<p>It was the best\n  of <i>times,\n</i>\n it was the worst of times.</p>"))
        assertEquals(listOf("Two roads\nin a wood", "And sorry"), shown("<p>Two roads<br/>\n in a wood<br/><br/>And sorry</p>"))
        assertEquals(listOf("  one\n    more  room", "  two"), shown("<pre>  one\n    more  room\n\n\n  two\n</pre>"))
        assertEquals(listOf("a\u00a0b\u00adc\u200bd"), shown("<p>a&#160;b&#173;c&#8203;d</p>"))
        // Whole paragraphs with one break between them are no verse.
        val long = "word ".repeat(40).trim()
        assertEquals(listOf(long, "Short.", long), shown("<div>$long<br/>Short.<br/>$long</div>"))
    }

    @Test fun `what nobody sees stays out`() {
        assertEquals(
            listOf("a", "read aloud", "漢(kan)"),
            shown("""<p>a<span hidden="">b</span><span style="color: red; display:none">c</span></p><script>d</script><style>e</style>
                <noscript>f</noscript><template>g</template><div style="visibility: hidden"><p>h</p></div><iframe>i</iframe><!-- j -->
                <math><annotation>k</annotation></math><p aria-hidden="true">read aloud</p><ruby>漢<rp>(</rp><rt>kan</rt><rp>)</rp></ruby>"""),
        )
        // Nothing is seen at all: no chapter.
        assertNull(document("<p hidden=''>a</p><hr/>").text(title, false) { true })
        // However the style is written, and whatever stands inside.
        assertEquals(listOf("a"), shown("""<p>a</p><p style="color:red ; DISPLAY : None !important">b</p>
            <div style="visibility:hidden"><p style="visibility:visible">c</p></div><div hidden="hidden"><p>d</p></div>"""))
        assertEquals(listOf("a"), shown("<p style='content: display:none; display: block'>a</p>"))
    }

    @Test fun `navigation stays out unless it is the page`() {
        assertEquals(listOf("a"), shown("<p>a</p><nav><a href='x'>Next</a></nav>"))
        assertEquals(listOf("c"), shown("<nav><ol><li>c</li></ol></nav>"))
        assertEquals(
            listOf("Contents", "One", "Two"),
            shown("""<h1>Contents</h1><nav epub:type="toc"><ol><li><a href="a">One</a></li><li><a href="b">Two</a></li></ol></nav>
                <nav epub:type="landmarks"><a href="a">Cover</a></nav>""", contents = true),
        )
        assertEquals(listOf("One"), shown("<nav epub:type='toc' hidden=''><a href='a'>One</a></nav><nav epub:type='page-list' hidden=''>1</nav>", contents = true))
        // Of a contents page that is not the book's own, the heading is what is left, and it stays.
        assertEquals(listOf("Contents"), shown("<h1>Contents</h1><nav><a href='a'>One</a></nav>", title = "Contents"))
    }

    @Test fun `every image in the book is one image at its place`() {
        assertEquals(
            listOf("before", "[image art.png]", "after", "[image art.png]", "[image art.svg]", "[break]", "end"),
            shown("""<p>before<img src="art.png" alt="not text"/>after</p><svg><image xlink:href="art.png"/></svg><image xlink:href="art.svg"/>
                <img src="missing.png"/><img src="https://example.test/art.png"/><img src="data:image/png;base64,AA=="/><hr/><p>end</p>"""),
        )
        assertEquals(listOf("[image art.png]"), shown("<svg><image href='art.png'/></svg>"))
    }

    @Test fun `a heading that only repeats the title is not text`() {
        assertEquals(listOf("a"), shown("<h1>Chapter 1:<br/>The Start</h1><p>a</p>"))
        assertEquals(listOf("a"), shown("<h2>CHAPTER 1</h2><h3>The start.</h3><p>a</p>"))
        assertEquals(listOf("[image art.png]", "[image art.png]", "a"), shown("<img src='art.png'/><h2>Chapter 1 <img src='art.png'/> The Start</h2><p>a</p>"))
        assertEquals(listOf("A motto", "a"), shown("<h2>Chapter 1</h2><h2>The Start</h2><h3>A motto</h3><p>a</p>"))
        assertEquals(listOf("[image art.png]", "[break]", "a"), shown("<h2>Chapter 1</h2><img src='art.png'/><hr/><h2>The Start</h2><p>a</p>"))
        // These say something else, or come later.
        assertEquals(listOf("Chapter 1: The Start", "By me", "a"), shown("<h2>Chapter 1: The Start<br/><br/>By me</h2><p>a</p>"))
        assertEquals(listOf("Chapter 1", "a"), shown("<h2>Chapter 1</h2><p>a</p>"))
        assertEquals(listOf("Chapter 1", "The Start and more", "a"), shown("<h2>Chapter 1</h2><h2>The Start and more</h2><p>a</p>"))
        assertEquals(listOf("a", "Chapter 1: The Start"), shown("<p>a</p><h2>Chapter 1: The Start</h2>"))
        assertEquals(listOf("Chapter 1: The Start", "a"), shown("<p>Chapter 1: The Start</p><p>a</p>"))
        assertEquals(listOf("* * *", "a"), shown("<h2>* * *</h2><p>a</p>", title = "* * *"))
        // A page with nothing but its title is a page still.
        assertEquals(listOf("Chapter 1: The Start"), shown("<h2>Chapter 1: The Start</h2>"))
        assertEquals(listOf("Chapter 1: The Start", "[break]"), shown("<h2>Chapter 1: The Start</h2><hr/>"))
    }

    @Test fun `a chapter is named by the contents, its first heading, its title or its position`() {
        val named = document("<h2 hidden=''>No</h2><div style='display:none'><h1>Nor this</h1></div><h4>Not this</h4><h3>A <i>na&shy;me</i><br/>and <b hidden=''>no </b>more</h3><p>a</p>")
        assertEquals("One", named.chapterTitle(" One ", 7))
        assertEquals("A name and more", named.chapterTitle(" ", 7))
        assertEquals(listOf("Not this", "A na\u00adme\nand more", "a"), named.shown("A name and more"))
        assertEquals("Head", document("<p>a</p>").chapterTitle(null, 7))
        assertEquals("Chapter 7", EpubDocument("<p>a</p>".toByteArray()).chapterTitle(null, 7))
        assertEquals(listOf("a"), shown("<h2>A name</h2><p>a</p>", title = document("<h2>A name</h2>").chapterTitle(null, 1)))
    }

    @Test fun `a mid-file contents entry combines with the previous contents chapter name`() {
        val midDoc = document("<p>Continuing the story.</p><h2 id='pg-footer-heading'>THE FULL PROJECT GUTENBERG LICENSE</h2><p>Terms.</p>")
        assertEquals(19, midDoc.lettersBefore("pg-footer-heading"))
        assertEquals(19, midDoc.lettersBefore("#pg-footer-heading"))
        assertEquals(0, midDoc.lettersBefore(null))
        assertEquals(0, midDoc.lettersBefore("missing-id"))
        // With an earlier chapter named by the contents, combine with middle dot.
        assertEquals(
            "The Yellow Wallpaper · THE FULL PROJECT GUTENBERG LICENSE",
            midDoc.chapterTitle("THE FULL PROJECT GUTENBERG LICENSE", "pg-footer-heading", "The Yellow Wallpaper", 3),
        )
        // Without a previous contents chapter (e.g. first entry after a Gutenberg preamble), keep plain label.
        assertEquals(
            "The Yellow Wallpaper",
            midDoc.chapterTitle("The Yellow Wallpaper", "pg-footer-heading", null, 2),
        )
        // Entry at start (no fragment, missing id, or only hidden/nav/image before it) keeps plain label.
        assertEquals("License", midDoc.chapterTitle("License", null, "The Yellow Wallpaper", 3))
        assertEquals("License", midDoc.chapterTitle("License", "missing", "The Yellow Wallpaper", 3))
        val hiddenBefore = document("<p hidden=''>Hidden</p><nav><a>Nav</a></nav><img src='a.png'/><h2 id='start'>License</h2><p>Text</p>")
        assertEquals(0, hiddenBefore.lettersBefore("start"))
        assertEquals("License", hiddenBefore.chapterTitle("License", "start", "The Yellow Wallpaper", 3))
        // Heading fallback skips mid-file headings when a previous contents chapter name is available.
        assertEquals("Head", midDoc.chapterTitle(null, null, "The Yellow Wallpaper", 3))
        assertEquals(
            "Chapter 3",
            EpubDocument("<p>Story tail.</p><h2>THE FULL PROJECT GUTENBERG LICENSE</h2>".toByteArray())
                .chapterTitle(null, null, "The Yellow Wallpaper", 3),
        )
        // Heading at start is still used when a previous contents name is available.
        assertEquals("License", hiddenBefore.chapterTitle(null, null, "The Yellow Wallpaper", 3))
        // Without a previous contents name, heading fallback stays as before.
        assertEquals("THE FULL PROJECT GUTENBERG LICENSE", midDoc.chapterTitle(null, null, null, 3))
        // Letters of the chapter are unchanged by the combined title.
        assertEquals(
            midDoc.shown("THE FULL PROJECT GUTENBERG LICENSE"),
            midDoc.shown("The Yellow Wallpaper · THE FULL PROJECT GUTENBERG LICENSE"),
        )
    }

    @Test fun `pg-boilerplate and section wrappers define where an entry part begins`() {
        // Licence-only file wrapped in pg-boilerplate (like The Yellow Wallpaper's last file):
        // preamble inside pg-boilerplate belongs to the licence, so lettersBefore is 0.
        val licenceOnly = document(
            "<div/><div class='pg-boilerplate pgheader footer' id='pg-footer'>" +
                "<div>*** END OF THE PROJECT GUTENBERG EBOOK ***</div>" +
                "<div>Updated editions will replace the previous one.</div>" +
                "<h2 id='pg-footer-heading'>THE FULL PROJECT GUTENBERG™ LICENSE</h2>" +
                "<p>Terms.</p></div>",
        )
        assertEquals(0, licenceOnly.lettersBefore("pg-footer-heading"))
        assertEquals(
            "THE FULL PROJECT GUTENBERG™ LICENSE",
            licenceOnly.chapterTitle("THE FULL PROJECT GUTENBERG™ LICENSE", "pg-footer-heading", "The Yellow Wallpaper", 3),
        )
        // Heading fallback also accepts the licence heading when its pg-boilerplate wrapper starts at 0.
        assertEquals(
            "THE FULL PROJECT GUTENBERG™ LICENSE",
            licenceOnly.chapterTitle(null, null, "The Yellow Wallpaper", 3),
        )

        // Story + pg-boilerplate in the same file (like A Modest Proposal's last file):
        // only the story text before pg-boilerplate counts, not the licence preamble inside it.
        val storyAndLicence = document(
            "<p>Essay text.</p>" +
                "<div class='pg-boilerplate pgheader footer' id='pg-footer'>" +
                "<div>*** END ***</div>" +
                "<h2 id='pg-footer-heading'>THE FULL PROJECT GUTENBERG™ LICENSE</h2>" +
                "<p>Terms.</p></div>",
        )
        assertEquals(10, storyAndLicence.lettersBefore("pg-footer-heading"))
        assertEquals(
            "A Modest Proposal · THE FULL PROJECT GUTENBERG™ LICENSE",
            storyAndLicence.chapterTitle("THE FULL PROJECT GUTENBERG™ LICENSE", "pg-footer-heading", "A Modest Proposal", 3),
        )
        assertEquals("Head", storyAndLicence.chapterTitle(null, null, "A Modest Proposal", 3))

        // A <section> holding the entire body's text does NOT hide story text before a mid-file entry.
        val wholeBodySection = document(
            "<section id='whole'><p>Story before.</p><h2 id='mid'>Appendix</h2><p>Notes.</p></section>",
        )
        assertEquals(12, wholeBodySection.lettersBefore("mid"))
        assertEquals(
            "Chapter 1 · Appendix",
            wholeBodySection.chapterTitle("Appendix", "mid", "Chapter 1", 2),
        )

        // When an outer <section> holds all text of body, the next inner <section> is used instead.
        val nestedSection = document(
            "<section id='whole'><p>Story before.</p>" +
                "<section id='part2'><p>Part preamble.</p><h2 id='mid'>Appendix</h2><p>Notes.</p></section>" +
                "</section>",
        )
        assertEquals(12, nestedSection.lettersBefore("mid"))
        assertEquals(
            "Chapter 1 · Appendix",
            nestedSection.chapterTitle("Appendix", "mid", "Chapter 1", 2),
        )

        // A <section> that does NOT hold the whole body's text starts the entry's part at that <section>.
        val twoSections = document(
            "<section id='first'><p>Epigraph.</p><h2 id='ch1'>Part One</h2><p>Body.</p></section>" +
                "<section id='second'><p>Part Two.</p></section>",
        )
        assertEquals(0, twoSections.lettersBefore("ch1"))
        assertEquals("Part One", twoSections.chapterTitle("Part One", "ch1", "Prologue", 2))

        // Without a TOC entry, a heading after story paragraphs inside a <section> must NOT name the file.
        val midSectionHeading = document(
            "<section><p>Continuing the story...</p><p>More story...</p><h2>Subheading halfway down</h2></section>" +
                "<section><p>Next part</p></section>",
        )
        assertEquals("Head", midSectionHeading.chapterTitle(null, null, "Chapter 1", 2))
        // A heading right at the start of the first <section> (no preceding story text) still names the file.
        val startSectionHeading = document(
            "<section><h2>Part Two</h2><p>Story body.</p></section>" +
                "<section><p>More.</p></section>",
        )
        assertEquals("Part Two", startSectionHeading.chapterTitle(null, null, "Part One", 2))
    }

    @Test fun `lettersBefore stops at a skipped nav or hidden ancestor without counting text after it`() {
        val inNav = document("<nav><a id='toc-entry'>Contents</a></nav><p>Visible body after nav.</p>")
        assertEquals(0, inNav.lettersBefore("toc-entry"))
        assertEquals("Contents", inNav.chapterTitle("Contents", "toc-entry", "Cover", 2))

        val inHidden = document("<p>Before</p><div hidden=''><span id='hid'>Secret</span></div><p>After visible text.</p>")
        assertEquals(6, inHidden.lettersBefore("hid"))

        val hiddenAtStart = document("<div style='display:none'><h2 id='hid2'>Hidden</h2></div><p>After visible text.</p>")
        assertEquals(0, hiddenAtStart.lettersBefore("hid2"))
        assertEquals("Intro", hiddenAtStart.chapterTitle("Intro", "hid2", "Cover", 2))
    }

    @Test fun `firstHeading with previousTitle runs in linear time on files with thousands of headings`() {
        val manyHeadings = buildString {
            append("<p>Opening paragraph.</p>")
            repeat(2000) { i -> append("<h2>Heading $i</h2><p>Body $i.</p>") }
        }
        val doc = document(manyHeadings)
        val started = System.nanoTime()
        assertEquals("Head", doc.chapterTitle(null, null, "Previous", 2))
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue("Expected linear scan (<2000 ms), took ${elapsedMs}ms", elapsedMs < 2_000)

        // Same when wrapped in a whole-body <section>.
        val wrapped = document("<section>$manyHeadings</section>")
        val startedWrapped = System.nanoTime()
        assertEquals("Head", wrapped.chapterTitle(null, null, "Previous", 2))
        val elapsedWrappedMs = (System.nanoTime() - startedWrapped) / 1_000_000
        assertTrue("Expected linear scan on whole-body section (<2000 ms), took ${elapsedWrappedMs}ms", elapsedWrappedMs < 2_000)
    }

    @Test fun `continuationTitle picks the last entry with non-heading text in a single walk`() {
        // Two real chapters in one file -> carries forward the second.
        val twoChapters = document(
            "<h1 id='ch1'>Chapter 1</h1><p>First story.</p><h1 id='ch2'>Chapter 2</h1><p>Second story.</p>",
        )
        assertEquals(
            "Chapter 2",
            twoChapters.continuationTitle(listOf("Chapter 1" to "ch1", "Chapter 2" to "ch2")),
        )

        // Title-page file with headings only after each entry (like A Modest Proposal) -> falls back to first entry.
        val titlePage = document(
            "<div class='pg-boilerplate'><p>Preamble.</p></div>" +
                "<h1 id='p0'>A Modest Proposal</h1>" +
                "<h3 id='p1'>For preventing the children...</h3>" +
                "<h2>by Dr. Jonathan Swift</h2>" +
                "<h3 id='p2'>1729</h3>",
        )
        assertEquals(
            "A Modest Proposal",
            titlePage.continuationTitle(
                listOf("A Modest Proposal" to "p0", "For preventing the children..." to "p1", "1729" to "p2"),
            ),
        )

        // Trailing heading-only entry after a real chapter does not replace the real chapter.
        val trailingHeading = document(
            "<h1 id='ch1'>Chapter 1</h1><p>Real text.</p><h2 id='end'>End of Part I</h2>",
        )
        assertEquals(
            "Chapter 1",
            trailingHeading.continuationTitle(listOf("Chapter 1" to "ch1", "End of Part I" to "end")),
        )

        // Scales linearly with thousands of TOC entries in one file.
        val entries = ArrayList<Pair<String, String?>>(2000)
        val body = buildString {
            repeat(2000) { i ->
                entries += "Entry $i" to "e$i"
                append("<h2 id='e$i'>Entry $i</h2>")
                if (i == 1500) append("<p>Real text only here.</p>")
            }
        }
        val huge = document(body)
        val started = System.nanoTime()
        assertEquals("Entry 1500", huge.continuationTitle(entries))
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue("Expected single-walk continuationTitle (<2000 ms), took ${elapsedMs}ms", elapsedMs < 2_000)
    }

    @Test fun `a document is read as UTF-8 unless its bytes are not`() {
        fun text(bytes: ByteArray) = EpubDocument(bytes).shown(title)
        val page = "<html><head><meta charset='iso-8859-1'/></head><body><p>Café</p></body></html>"
        assertEquals(listOf("Café"), text(page.toByteArray()))
        assertEquals(listOf("Café"), text(("\uFEFF$page").toByteArray()))
        assertEquals(listOf("Café"), text(page.toByteArray(Charsets.ISO_8859_1)))
        assertEquals(listOf("Café"), text(page.replace("iso-8859-1", "utf-16").toByteArray(Charsets.UTF_16)))
    }

    private fun letters(text: String) = text.filterNot { it.isWhitespace() }

    /** The letters of the source itself, counted without the parser: tags off, entities read. */
    private fun sourceLetters(body: String) = letters(Parser.unescapeEntities(
        body.replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), "")
            .replace(Regex("<(script|style|template|noscript)\\b.*?</\\1>", RegexOption.DOT_MATCHES_ALL), "")
            .replace(Regex("<[^>]+>"), ""),
        false,
    ))

    @Test fun `no letter is lost, doubled or moved, whatever the markup`() {
        val blocks = listOf("div", "p", "section", "blockquote", "h2", "h4", "pre", "article", "aside", "center", "figure", "figcaption", "main", "header", "address")
        val inline = listOf("span", "i", "b", "a", "sup", "ruby", "big", "x-own", "code", "q", "small")
        val random = java.util.Random(7)
        var word = 0
        fun words() = (0..random.nextInt(4)).joinToString(listOf(" ", "\n  ", "&#160;", "&amp;")[random.nextInt(4)]) { "w${word++}" }
        fun phrase(depth: Int): String = (0..random.nextInt(3)).joinToString("") {
            when (random.nextInt(if (depth > 3) 2 else 5)) {
                0, 1 -> words()
                2 -> "<br/>" + words()
                3 -> " <!-- c${word++} --> "
                else -> inline[random.nextInt(inline.size)].let { "<$it>${phrase(depth + 1)}</$it>" }
            }
        }
        // `p` ends where a block begins, so what a file nests in one is only phrases.
        fun flow(depth: Int): String = (0..random.nextInt(4)).joinToString("") {
            when (random.nextInt(if (depth > 4) 2 else 8)) {
                0 -> words()
                1, 2 -> "<p>${phrase(0)}</p>"
                3 -> "<ul>" + (0..random.nextInt(3)).joinToString("\n") { "<li>${flow(depth + 1)}</li>" } + "</ul>"
                4 -> "<table>" + (0..random.nextInt(2)).joinToString("") { "<tr><td>${flow(depth + 1)}</td><th>${phrase(0)}</th></tr>" } + "</table>"
                5 -> "<dl><dt>${phrase(0)}</dt><dd>${flow(depth + 1)}</dd></dl>"
                6 -> "<script>var s${word++}</script><style>.s${word++}{}</style>" + words()
                else -> blocks[random.nextInt(blocks.size)].let { "<$it>${if (it == "p" || it.startsWith("h") && it != "header") phrase(0) else flow(depth + 1)}</$it>" }
            }
        }
        repeat(500) { round ->
            val body = "<p>s</p>" + flow(0)
            assertEquals("Round $round: $body", sourceLetters(body), letters(shown(body).joinToString("")))
            // An element that is shown begins at a block that is there.
            val document = document(body)
            val text = document.text(title, false) { false }!!
            document.body.select("p, li").forEach { element ->
                val rest = letters(text.blocks.drop(text.startOf(element)!!).joinToString("") { (it as EpubBlock.Text).text })
                assertTrue("Round $round: ${element.outerHtml()}", rest.startsWith(letters(element.wholeText()).take(3)))
            }
        }
    }
}
