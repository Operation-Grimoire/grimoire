package io.grimoire.reading.epub

import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.parser.Tag
import org.jsoup.select.NodeFilter
import org.jsoup.select.NodeFilter.FilterResult
import org.jsoup.select.NodeTraversor
import java.util.IdentityHashMap

/** Reads everything [root] shows, node by node. Of the `nav` elements, only [shownNavs] are shown. */
internal class EpubTextWalk(
    private val root: Element,
    private val shownNavs: List<Element>,
    private val hasImage: (Element) -> Boolean,
) : NodeFilter {
    val blocks = ArrayList<EpubBlock>()
    /** The heading each of [blocks] is from, or null. */
    private val headings = ArrayList<Element?>()
    private val starts = IdentityHashMap<Element, Int>()

    private val paragraph = StringBuilder()
    private var heading: Element? = null
    private var preformatted = 0

    val hasContent: Boolean

    init {
        NodeTraversor.filter(this, root)
        endParagraph()
        hasContent = blocks.any { it !is EpubBlock.Separator }
    }

    override fun head(node: Node, depth: Int): FilterResult {
        if (node is TextNode) append(node.wholeText)
        if (node !is Element) return FilterResult.CONTINUE
        val name = node.localName()
        val shownNav = name == "nav" && shownNavs.any { it === node }
        // The book's own table of contents may be marked hidden: a reading app shows it in a menu of its own.
        if (node !== root && !shownNav && (name == "nav" || node.isHidden())) return FilterResult.SKIP_ENTIRELY
        if (isBlock(name)) endParagraph()
        starts[node] = blocks.size
        when (name) {
            "br" -> endLine()
            "td", "th" -> append(" ")
            "pre" -> preformatted++
            "hr" -> add(EpubBlock.Separator)
            "img", "image" -> if (hasImage(node)) {
                endParagraph()
                starts[node] = blocks.size
                add(EpubBlock.Image(node))
            }
            in HEADINGS -> if (heading == null) heading = node
        }
        return FilterResult.CONTINUE
    }

    override fun tail(node: Node, depth: Int): FilterResult {
        if (node !is Element) return FilterResult.CONTINUE
        val name = node.localName()
        if (isBlock(name)) endParagraph()
        when (name) {
            "td", "th" -> append(" ")
            "pre" -> preformatted--
        }
        if (node === heading) heading = null
        return FilterResult.CONTINUE
    }

    /** White space as in a browser: a run of it, line breaks of the file too, is one space, also across tags. */
    private fun append(text: String) {
        if (preformatted > 0) {
            paragraph.append(text)
            return
        }
        for (char in text) {
            if (char !in HTML_SPACE) paragraph.append(char)
            else if (paragraph.isNotEmpty() && paragraph.last() != ' ' && paragraph.last() != '\n') paragraph.append(' ')
        }
    }

    /** One `br` is a line of verse or of an address. Two leave a gap, which is a new paragraph. */
    private fun endLine() {
        if (preformatted == 0) {
            if (paragraph.endsWith(' ')) paragraph.setLength(paragraph.length - 1)
            if (paragraph.isEmpty() || paragraph.endsWith('\n')) return endParagraph()
        }
        paragraph.append('\n')
    }

    private fun endParagraph() {
        val text = paragraph.toString()
        paragraph.setLength(0)
        if (text.isBlank()) return
        if (preformatted > 0) {
            // It keeps its white space; an empty line in it is a gap between paragraphs.
            text.split(EMPTY_LINES).filter { it.isNotBlank() }.forEach { add(EpubBlock.Text(it.trim('\r', '\n').trimEnd())) }
            return
        }
        val lines = text.trim().split('\n').map(String::trim)
        // Books made by hand break whole paragraphs with a single `br`. Verse has no such long lines.
        if (lines.any { it.length > LONGEST_VERSE }) lines.filter(String::isNotEmpty).forEach { add(EpubBlock.Text(it)) }
        else add(EpubBlock.Text(lines.joinToString("\n")))
    }

    private fun add(block: EpubBlock) {
        blocks += block
        headings += heading.takeIf { block is EpubBlock.Text }
    }

    /**
     * Without the headings at the start that only repeat [title], which the app shows itself. Several count
     * together. When nothing else is left, they are the page.
     */
    fun withoutTitle(title: String): EpubText {
        val wanted = title.lettersAndDigits()
        val repeated = LinkedHashSet<Int>()
        val said = StringBuilder()
        var last: Element? = null
        for (at in blocks.indices) {
            val text = (blocks[at] as? EpubBlock.Text)?.text ?: continue
            // A heading counts as a whole, also when it is more than one paragraph.
            if (said.length == wanted.length && headings[at] !== last) break
            val letters = text.lettersAndDigits()
            last = headings[at]
            if (last == null || letters.isEmpty() || !wanted.startsWith(said.append(letters))) return EpubText(blocks, starts)
            repeated += at
        }
        val left = blocks.filterIndexed { at, _ -> at !in repeated }
        if (said.length != wanted.length || left.none { it !is EpubBlock.Separator }) return EpubText(blocks, starts)
        return EpubText(left, starts.mapValuesTo(IdentityHashMap()) { (_, at) -> at - repeated.count { it < at } })
    }
}

/**
 * Finds where the part for [target] begins inside [body]: the outermost ancestor of [target]
 * strictly below [body] that either has class `pg-boilerplate` (always counts, even when it holds
 * the whole body) or is a `<section>` that does not contain all visible text of [body]; without
 * such an ancestor, [target] itself.
 */
internal fun partStart(body: Element, target: Element): Element {
    if (target === body) return body
    val ancestors = generateSequence(target.parent()) { if (it === body) null else it.parent() }
        .takeWhile { it !== body }
        .toList()
        .asReversed()
    var bodyLetters: Int? = null
    for (ancestor in ancestors) {
        if (ancestor.hasClass("pg-boilerplate")) return ancestor
        if (ancestor.localName() == "section") {
            val total = bodyLetters ?: visibleLetters(body, body).also { bodyLetters = it }
            if (total == 0 || visibleLetters(body, ancestor) < total) return ancestor
        }
    }
    return target
}

/**
 * Counts visible letters (non-whitespace UTF-16 units under Part 1 of docs/epub-text.md)
 * inside [root] as seen when walking [body].
 */
internal fun visibleLetters(body: Element, root: Element): Int {
    if (root !== body && generateSequence(root) { if (it === body) null else it.parent() }
            .any { it !== body && (it.localName() == "nav" || it.isHidden()) }
    ) {
        return 0
    }
    var count = 0
    NodeTraversor.filter(
        object : NodeFilter {
            override fun head(node: Node, depth: Int): FilterResult {
                if (node is TextNode) {
                    val text = node.wholeText
                    for (i in text.indices) if (!text[i].isWhitespace()) count++
                    return FilterResult.CONTINUE
                }
                if (node is Element && node !== body && (node.localName() == "nav" || node.isHidden())) {
                    return FilterResult.SKIP_ENTIRELY
                }
                return FilterResult.CONTINUE
            }

            override fun tail(node: Node, depth: Int) = FilterResult.CONTINUE
        },
        root,
    )
    return count
}

/**
 * Counts visible letters (non-whitespace UTF-16 units under Part 1 of docs/epub-text.md)
 * appearing in [root] before [target] in document order. Returns 0 when [target] is [root]
 * or is reached before any visible letter.
 */
internal fun lettersBeforeElement(root: Element, target: Element): Int {
    if (root === target) return 0
    var count = 0
    NodeTraversor.filter(
        object : NodeFilter {
            override fun head(node: Node, depth: Int): FilterResult {
                if (node === target) return FilterResult.STOP
                if (node is TextNode) {
                    val text = node.wholeText
                    for (i in text.indices) if (!text[i].isWhitespace()) count++
                    return FilterResult.CONTINUE
                }
                if (node is Element && node !== root && (node.localName() == "nav" || node.isHidden())) {
                    return FilterResult.SKIP_ENTIRELY
                }
                return FilterResult.CONTINUE
            }

            override fun tail(node: Node, depth: Int) = FilterResult.CONTINUE
        },
        root,
    )
    return count
}

private val HEADINGS = setOf("h1", "h2", "h3", "h4", "h5", "h6")

private val HIDDEN = setOf(
    "script", "style", "noscript", "template", "iframe", "title",
    // Of SVG and MathML.
    "desc", "metadata", "defs", "annotation", "annotation-xml",
)

/** Not shown to a reader. Style sheets are not read, so what only they hide counts as shown. */
internal fun Element.isHidden(): Boolean = localName() in HIDDEN || hasAttr("hidden") || attr("style").split(';').any { declaration ->
    val (property, value) = declaration.lowercase().filterNot(Char::isWhitespace).removeSuffix("!important").split(':', limit = 2)
        .takeIf { it.size == 2 } ?: return@any false
    property == "display" && value == "none" || property == "visibility" && value == "hidden"
}

/** The tag without an XML prefix, in lower case. */
private fun Element.localName(): String = tagName().substringAfterLast(':').lowercase()

/** A row of a table is one paragraph unless a cell holds blocks, and a formula or a drawing stands in its line. */
private fun isBlock(name: String) =
    name !in setOf("td", "th", "svg", "math") && (Tag.valueOf(name).isBlock || name == "summary" || name == "legend")

/** What HTML collapses. A no-break space is not among it. */
private const val HTML_SPACE = " \t\r\n\u000C"
/** Up to the line break before the next text, so that its indentation stays. */
private val EMPTY_LINES = Regex("\\r?\\n([ \\t]*\\r?\\n)+")
private const val LONGEST_VERSE = 120

private fun String.lettersAndDigits() =
    buildString { for (char in this@lettersAndDigits) if (char.isLetterOrDigit()) append(char.lowercaseChar()) }
