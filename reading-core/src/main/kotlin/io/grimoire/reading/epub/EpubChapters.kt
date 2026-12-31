package io.grimoire.reading.epub

import io.grimoire.reading.sync.SyncIds
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException

/**
 * A chapter of an EPUB. [href] is its place in the book in the form of [SyncIds.normalizeEpubChapterHref]:
 * the target of the first entry of the contents that opens its document, else the document itself.
 * [file] is the name of the document in the archive.
 */
class EpubChapter internal constructor(
    val href: String, val title: String, val file: String, val document: EpubDocument, val text: EpubText,
) {
    /** The address of this chapter in the book whose file has the hash [sha256], the same in every app and for every source. */
    fun address(sha256: String): String = SyncIds.epubChapterUrl(SyncIds.epubNovelUrl(sha256), "", href)
}

/**
 * The package of an EPUB, and the one rule for its list of chapters (docs/epub-chapters.md). Every app
 * takes the list from here, for imported books and for those of a source, so that a chapter has the same
 * address and title on every device.
 */
class EpubBook(private val files: EpubFiles) {
    /** The name of the package document in the archive. */
    val packageFile: String
    val packageDocument: Document

    init {
        val container = files.find("META-INF/container.xml") ?: unreadable("no META-INF/container.xml")
        val path = xml(container).named("rootfile").firstNotNullOfOrNull { it.attr("full-path").trim().ifEmpty { null } }
            ?: unreadable("no rootfile in container.xml")
        packageFile = file("", path) ?: unreadable("no package document at $path")
        packageDocument = xml(packageFile)
    }

    /**
     * The file that [href] names in the document [from], or null for one that is not in the book. A slash at the
     * start means the root of the archive; when nothing is there, the folder of [from].
     */
    fun file(from: String, href: String): String? {
        val link = href.trim().substringBefore('#').substringBefore('?')
        if (link.isEmpty() || link.startsWith("//") || SCHEME.containsMatchIn(link)) return null
        val path = percentDecode(link).replace('\\', '/')
        val here = files.find(clean(from.substringBeforeLast('/', "") + "/" + path))
        return if (path.startsWith("/")) files.find(clean(path)) ?: here else here
    }

    /**
     * What [make] makes of each chapter, in the reading order. One document is in memory at a time.
     * The list is empty for a book whose documents show nothing.
     */
    fun <T> chapters(make: (EpubChapter) -> T): List<T> {
        val items = packageDocument.named("manifest").firstOrNull()?.named("item").orEmpty()
        val byId = items.associateBy { it.attr("id") }
        val spine = packageDocument.named("spine").firstOrNull()
        val nav = items.firstOrNull { "nav" in it.attr("properties").split(BLANKS) }
        val contents = contents(nav, byId[spine?.attr("toc").orEmpty()] ?: items.firstOrNull { it.attr("media-type") == NCX })
        val seen = HashSet<String>()
        var previous: String? = null
        return spine?.named("itemref").orEmpty().mapIndexedNotNull { index, reference ->
            val item = byId[reference.attr("idref")] ?: return@mapIndexedNotNull null
            val file = file(packageFile, item.attr("href"))?.takeIf(seen::add) ?: return@mapIndexedNotNull null
            val document = EpubDocument(files.read(file))
            val entries = contents[file].orEmpty()
            val labels = entries.filter { it.label.isNotEmpty() }.map { it.label to it.fragment }
            val first = labels.firstOrNull()
            val title = document.chapterTitle(first?.first, first?.second, previous, index + 1)
            val text = document.text(title, isContents = item === nav) { image ->
                EpubDocument.imageAddress(image)?.let { file(file, it) } != null
            } ?: return@mapIndexedNotNull null
            document.continuationTitle(labels)?.let { previous = it }
            make(EpubChapter(entries.firstOrNull()?.href ?: place(packageFile, item.attr("href"), file), title, file, document, text))
        }
    }

    private class Entry(val href: String, val label: String, val fragment: String?)

    /** The entries of the table of contents by the file they open, in their order. */
    private fun contents(nav: Element?, ncx: Element?): Map<String, List<Entry>> {
        val entries = HashMap<String, MutableList<Entry>>()
        fun add(from: String, href: String, label: String) {
            val file = (if (href.trim().startsWith("#")) from else file(from, href)) ?: return
            val fragment = href.trim().substringAfter('#', "").ifEmpty { null }?.let(::percentDecode)
            entries.getOrPut(file) { ArrayList() } += Entry(place(from, href, file), label.trim(), fragment)
        }
        nav?.let { file(packageFile, it.attr("href")) }?.let { name ->
            val navs = epubMarkup(files.read(name), Parser.htmlParser()).select("nav")
            // The table of contents and not the landmarks or the page list, when the document marks it.
            val marked = navs.firstOrNull { "toc" in it.attr("epub:type").split(BLANKS) }
            (marked?.let(::listOf) ?: navs).flatMap { it.select("a[href]") }.forEach { add(name, it.attr("href"), it.text()) }
        }
        if (entries.isEmpty()) ncx?.let { file(packageFile, it.attr("href")) }?.let { name ->
            xml(name).named("navPoint").forEach { point ->
                val target = point.child("content")?.attr("src").orEmpty()
                if (target.isNotBlank()) add(name, target, point.child("navLabel")?.text().orEmpty())
            }
        }
        return entries
    }

    /** [href] as the document [from] spells it, without a query. It names [file]. */
    private fun place(from: String, href: String, file: String): String {
        val link = href.trim().replace('\\', '/')
        val path = link.substringBefore('#').substringBefore('?')
        val fragment = if ('#' in link) "#" + link.substringAfter('#') else ""
        return try {
            SyncIds.normalizeEpubChapterHref(literal(from), path.ifEmpty { literal(from.substringAfterLast('/')) } + fragment)
        } catch (_: IllegalArgumentException) {
            SyncIds.normalizeEpubChapterHref("", literal(file) + fragment)
        }
    }

    private fun xml(name: String) = epubMarkup(files.read(name), Parser.xmlParser())

    private companion object {
        const val NCX = "application/x-dtbncx+xml"
        val SCHEME = Regex("^[A-Za-z][A-Za-z0-9+.-]*:")
        val BLANKS = Regex("\\s+")

        fun unreadable(detail: String): Nothing = throw UnreadableEpubException(detail)

        /** The name of a file as an address that means exactly that file. */
        fun literal(path: String) = path.replace("%", "%25").replace("#", "%23").replace("?", "%3F").replace(" ", "%20")

        fun clean(path: String): String {
            val names = ArrayDeque<String>()
            path.split('/').forEach { if (it == "..") names.removeLastOrNull() else if (it.isNotEmpty() && it != ".") names.addLast(it) }
            return names.joinToString("/")
        }
    }
}

/** UTF-8 when the bytes are that, whatever the file says of itself; else the encoding it names. */
private fun epubMarkup(bytes: ByteArray, parser: Parser): Document = try {
    Jsoup.parse(Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString().removePrefix("\uFEFF"), "", parser)
} catch (_: CharacterCodingException) {
    Jsoup.parse(ByteArrayInputStream(bytes), null, "", parser)
}

/** Reads `%XX` as UTF-8. A `+` and a `%` with nothing to read stay. */
private fun percentDecode(text: String): String {
    if ('%' !in text) return text
    val out = ByteArrayOutputStream(text.length)
    var at = 0
    while (at < text.length) {
        val high = if (text[at] == '%' && at + 2 < text.length) Character.digit(text[at + 1], 16) else -1
        val low = if (high >= 0) Character.digit(text[at + 2], 16) else -1
        if (low >= 0) {
            out.write((high shl 4) or low)
            at += 3
        } else {
            val end = text.offsetByCodePoints(at, 1)
            out.write(text.substring(at, end).toByteArray())
            at = end
        }
    }
    return out.toString("UTF-8")
}

/** All elements in the tree with this name, whatever their namespace prefix. */
private fun Element.named(name: String): List<Element> = allElements.filter { it.isNamed(name) }
private fun Element.child(name: String): Element? = children().firstOrNull { it.isNamed(name) }
private fun Element.isNamed(name: String) = tagName().substringAfterLast(':').equals(name, ignoreCase = true)
