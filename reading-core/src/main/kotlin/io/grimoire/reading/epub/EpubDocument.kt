package io.grimoire.reading.epub

import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException

/**
 * One document of an EPUB, and what a reader sees of it. Every app takes the text of a chapter from here,
 * so that all of them count the same letters: a reading place is a number of letters. The rule is
 * docs/epub-text.md.
 */
class EpubDocument(bytes: ByteArray) {
    private val document: Document = parse(bytes)
    val body: Element get() = document.body()

    /** The document's own `<title>`, or null without one. */
    val documentTitle: String? get() = document.title().trim().takeIf { it.isNotEmpty() }

    /**
     * The title of the chapter: [label], that of its first entry in the table of contents, else its first
     * heading, else the `<title>`, else its [position] in the reading order, counted from 1.
     */
    fun chapterTitle(label: String?, position: Int): String =
        label?.trim()?.takeIf { it.isNotEmpty() } ?: firstHeading() ?: documentTitle ?: "Chapter $position"

    private fun firstHeading(): String? = body.select("h1, h2, h3").firstNotNullOfOrNull { heading ->
        if (generateSequence(heading) { if (it === body) null else it.parent() }.any { it !== body && it.isHidden() }) return@firstNotNullOfOrNull null
        EpubTextWalk(heading, emptyList()) { false }.blocks.filterIsInstance<EpubBlock.Text>()
            .joinToString(" ") { it.text.replace('\n', ' ') }
            .filterNot { it == SOFT_HYPHEN || it == ZERO_WIDTH_SPACE }.trim().takeIf { it.isNotEmpty() }
    }

    /**
     * The text of the chapter, or null for a document that shows neither text nor an image, which is no
     * chapter. [title] is the chapter's title, which a heading at the start may repeat. [isContents] is true for
     * the navigation document of the book, whose table of contents is the page itself. [hasImage] tells
     * whether the book has the file an `<img>` or an SVG `<image>` names, see [imageAddress].
     */
    fun text(title: String, isContents: Boolean, hasImage: (Element) -> Boolean): EpubText? {
        val navs = body.select("nav")
        val contents = navs.filter { "toc" in it.attr("epub:type").split(WHITE_SPACE) }.ifEmpty { navs }
        val shown = EpubTextWalk(body, if (isContents) contents else emptyList(), hasImage).takeIf { it.hasContent }
            ?: EpubTextWalk(body, navs, hasImage).takeIf { it.hasContent }
            ?: return null
        return shown.withoutTitle(title)
    }

    companion object {
        private const val SOFT_HYPHEN = '\u00AD'
        private const val ZERO_WIDTH_SPACE = '\u200B'
        private val WHITE_SPACE = Regex("\\s+")
        private val ELSEWHERE = Regex("^([A-Za-z][A-Za-z0-9+.-]*:|//)")

        /**
         * The file [image] shows, as an address relative to its document, or null for one that is not in the
         * book. Look it up without `?` and `#` and what follows, with `%XX` read, by the exact path first and then
         * without regard to case.
         */
        fun imageAddress(image: Element): String? =
            listOf("src", "xlink:href", "href", "data-src", "data-original").map { image.attr(it).trim() }
                .firstOrNull { it.isNotEmpty() && !ELSEWHERE.containsMatchIn(it) }

        /** An EPUB is UTF-8, whatever a document says of itself. Only where its bytes are not, the encoding it names is used. */
        private fun parse(bytes: ByteArray): Document {
            val utf8 = try {
                Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
            } catch (_: CharacterCodingException) {
                return Jsoup.parse(ByteArrayInputStream(bytes), null, "")
            }
            return Jsoup.parse(utf8.removePrefix("\uFEFF"))
        }
    }
}

/** A paragraph, an image or a break between scenes, in the order of the document. */
sealed interface EpubBlock {
    data class Text(val text: String) : EpubBlock
    /** [element] is the `<img>` or the SVG `<image>`. */
    class Image(val element: Element) : EpubBlock
    data object Separator : EpubBlock
}

/** What a document shows: every visible text once and every image. */
class EpubText internal constructor(val blocks: List<EpubBlock>, private val starts: Map<Element, Int>) {
    /** Which of [blocks] the content of [element] begins at, or null when it was left out. */
    fun startOf(element: Element): Int? = starts[element]?.coerceAtMost(blocks.lastIndex)
}
