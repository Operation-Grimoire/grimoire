package io.grimoire.reading.epub

import io.grimoire.reading.sync.SyncIds
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.parser.Parser
import org.jsoup.select.NodeFilter
import org.jsoup.select.NodeFilter.FilterResult
import org.jsoup.select.NodeTraversor
import java.io.ByteArrayInputStream
import java.net.URLDecoder
import java.util.Locale

// Frozen. This is how Desktop up to 1.0.0-alpha.32 numbered the chapters of a source EPUB: `readLegacySourceEpub`.
// Libraries, accounts and backups hold these numbers, so it never changes, mistakes included.

private const val INLINE_IMAGES = 32 * 1024 * 1024

/** The documents Desktop numbered from 0: each once, by the path the package spells. */
internal fun numberedComputerList(archive: EpubArchive): List<NumberedEpubChapter> {
    fun read(path: String): ByteArray? = archive.find(path)?.let(archive::read)
    fun xml(path: String) = markup(read(path) ?: refuse("EPUB is missing $path"), Parser.xmlParser())
    val rootFile = xml("META-INF/container.xml").local("rootfile").firstOrNull()
        ?.attr("full-path")?.takeIf(String::isNotBlank) ?: refuse("EPUB has no package document")
    val book = xml(rootFile)
    val manifest = book.local("manifest").firstOrNull()?.local("item").orEmpty()
    val items = manifest.associateBy { it.attr("id") }
    val spine = book.local("spine").firstOrNull()

    val labels = HashMap<String, String>()
    fun entry(from: String, link: String, label: String) {
        val href = link.trim().let { if (it.startsWith("#")) archiveHref(from.substringAfterLast('/')) + it else it }
        val page = archivePath(from, href) ?: return
        if (labels[page].isNullOrEmpty()) labels[page] = label
    }
    manifest.firstOrNull { "nav" in it.attr("properties").split(BLANKS) }?.let { item ->
        val path = archivePath(rootFile, item.attr("href")) ?: return@let
        val nav = markup(read(path) ?: return@let)
        val marked = nav.select("nav").firstOrNull { "toc" in it.attr("epub:type").split(BLANKS) }
        (marked?.select("a[href]") ?: nav.select("nav a[href]")).forEach { entry(path, it.attr("href"), it.text().trim()) }
    }
    if (labels.isEmpty()) {
        val ncx = items[spine?.attr("toc")] ?: manifest.firstOrNull { it.attr("media-type") == "application/x-dtbncx+xml" }
        ncx?.let { archivePath(rootFile, it.attr("href")) }?.let { path ->
            markup(read(path) ?: return@let, Parser.xmlParser()).local("navPoint").forEach { point ->
                val src = point.child("content")?.attr("src")?.takeIf(String::isNotBlank) ?: return@forEach
                entry(path, src, point.child("navLabel")?.text()?.trim().orEmpty())
            }
        }
    }

    // What each picture is as a `data:` address. A chapter holds its own copy of each it shows.
    val inlined = HashMap<String, Int>()
    fun picture(path: String): Int? = inlined[path] ?: run {
        val mime = when (path.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            else -> return null
        }
        val size = archive.find(path)?.let(archive::imageSize) ?: return null
        archive.count(size)
        ("data:$mime;base64,".length + (size.toInt() + 2) / 3 * 4).also { inlined[path] = it }
    }
    var budget = INLINE_IMAGES
    val seen = HashSet<String>()
    val chapters = spine?.local("itemref").orEmpty().mapIndexedNotNull { index, reference ->
        val item = items[reference.attr("idref")] ?: return@mapIndexedNotNull null
        val path = archivePath(rootFile, item.attr("href")) ?: return@mapIndexedNotNull null
        if (!seen.add(path)) return@mapIndexedNotNull null
        val document = markup(read(path) ?: return@mapIndexedNotNull null)
        document.select("script,style,noscript").remove()
        val heading = document.selectFirst("h1,h2,h3")
        val title = labels[path]?.takeIf(String::isNotEmpty) ?: heading?.text()?.takeIf(String::isNotBlank)
            ?: document.title().ifBlank { "Chapter ${index + 1}" }
        val readable = shows(document, heading, title) { source ->
            val size = archivePath(path, source)?.let(::picture) ?: return@shows false
            budget -= size
            if (budget < 0) refuse("EPUB illustrations exceed 32 MB")
            true
        }
        if (readable) NumberedEpubChapter(checkNotNull(archive.find(path)), listOf(title)) else null
    }
    if (chapters.isEmpty()) refuse("The book contains no readable chapters")

    // It read the cover too, and refused the book when that was too large.
    val metadata = book.local("metadata").firstOrNull()
    val coverId = metadata?.local("meta")?.firstOrNull { it.attr("name") == "cover" }?.attr("content")
    val cover = manifest.firstOrNull { "cover-image" in it.attr("properties").split(BLANKS) } ?: items[coverId]
    cover?.let { archivePath(rootFile, it.attr("href")) }?.let(::picture)
    return chapters
}

/** Whether anything but separators is left of [document] without the [heading] at its start that says the [title]. */
private fun shows(document: Document, heading: Element?, title: String, picture: (String) -> Boolean): Boolean {
    var something = false
    var readable = false
    var text = false
    fun endParagraph() {
        if (text) { something = true; readable = true }
        text = false
    }
    NodeTraversor.filter(object : NodeFilter {
        override fun head(node: Node, depth: Int): FilterResult {
            if (node is TextNode) text = text || node.wholeText.isNotBlank()
            if (node !is Element) return FilterResult.CONTINUE
            if (node === heading && node.text() == title && !something && !text && node.selectFirst("img") == null) return FilterResult.SKIP_ENTIRELY
            if (node.isBlock) endParagraph()
            when (node.normalName()) {
                "img" -> if (picture(node.attr("src"))) { endParagraph(); something = true; readable = true }
                "hr" -> something = true
            }
            return FilterResult.CONTINUE
        }

        override fun tail(node: Node, depth: Int): FilterResult {
            if (node is Element && node.isBlock) endParagraph()
            return FilterResult.CONTINUE
        }
    }, document.body())
    endParagraph()
    return readable
}

private fun refuse(detail: String): Nothing = throw UnreadableEpubException(detail)

private fun markup(bytes: ByteArray, parser: Parser = Parser.htmlParser()): Document = Jsoup.parse(ByteArrayInputStream(bytes), null, "", parser)

private val BLANKS = Regex("\\s+")
private val SCHEME = Regex("^[A-Za-z][A-Za-z0-9+.-]*:")

private fun Element.local(name: String): List<Element> = allElements.filter { it.tagName().substringAfterLast(':').equals(name, ignoreCase = true) }
private fun Element.child(name: String): Element? = children().firstOrNull { it.tagName().substringAfterLast(':').equals(name, ignoreCase = true) }

private fun archiveHref(path: String) = path.replace("%", "%25").replace("#", "%23").replace("?", "%3F").replace(" ", "%20")

private fun archivePath(from: String, href: String): String? {
    val path = href.trim().substringBefore('#').substringBefore('?')
    if (path.isEmpty() || path.startsWith("//") || SCHEME.containsMatchIn(path)) return null
    val canonical = try {
        SyncIds.normalizeEpubChapterHref(archiveHref(from), path)
    } catch (_: IllegalArgumentException) {
        return null
    }
    return URLDecoder.decode(canonical, "UTF-8")
}
