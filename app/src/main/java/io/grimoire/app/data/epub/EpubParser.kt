package io.grimoire.app.data.epub

import io.grimoire.app.data.book.BookChapter
import io.grimoire.app.data.book.BookCover
import io.grimoire.app.data.book.BookImportFailure
import io.grimoire.app.data.book.BookPage
import io.grimoire.app.data.book.BookParser
import io.grimoire.app.data.book.ListedChapter
import io.grimoire.app.data.book.ParsedBook
import io.grimoire.app.data.book.UnreadableBookException
import io.grimoire.app.data.book.bookTitleFromFileName
import io.grimoire.reading.epub.EpubBlock
import io.grimoire.reading.epub.EpubDocument
import io.grimoire.reading.sync.SyncIds
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.IdentityHashMap
import java.util.zip.ZipFile

/**
 * Minimal, dependency-free EPUB reader: an EPUB is a ZIP containing an OPF
 * package document. We resolve the OPF via META-INF/container.xml, read its
 * metadata/manifest/spine, name chapters from the TOC (EPUB3 nav or EPUB2 ncx),
 * and extract each spine document's text. Jsoup (already on the classpath via
 * the extensions API) parses both the XML and the XHTML.
 */
object EpubParser : BookParser {

    override fun parse(file: File, originalName: String?): ParsedBook = ZipFile(file).use { zip ->
        val containerXml = zip.readText("META-INF/container.xml")
            ?: invalid("no META-INF/container.xml")
        val rootfile = Jsoup.parse(containerXml, "", Parser.xmlParser())
            .selectFirst("rootfile")
            ?.attr("full-path")
            ?.takeIf { it.isNotBlank() }
            ?: invalid("no rootfile in container.xml")
        val opfPath = percentDecode(rootfile)

        val opfDir = opfPath.substringBeforeLast('/', "")
        val opf = Jsoup.parse(
            zip.readText(opfPath) ?: invalid("no OPF at $opfPath"),
            "",
            Parser.xmlParser(),
        )

        val title = opf.firstText("dc:title", "title").orEmpty().ifBlank {
            bookTitleFromFileName(originalName) ?: file.nameWithoutExtension
        }
        val author = opf.firstText("dc:creator", "creator")
        val description = opf.firstText("dc:description", "description")
        val language = opf.firstText("dc:language", "language")?.trim()?.takeIf { it.isNotEmpty() }
        val genres = (opf.getElementsByTag("dc:subject") + opf.getElementsByTag("subject"))
            .map { it.text().trim() }
            .filter { it.isNotEmpty() }
            .distinct()

        // Manifest: item id -> (href, mediaType, properties). Selected by local
        // name so a namespace-prefixed package (<opf:manifest><opf:item/>) is
        // handled too — CSS tag selectors would miss the prefixed tags.
        data class Item(val href: String, val mediaType: String, val properties: String)
        val manifest = opf.firstByLocal("manifest")
            ?.childrenByLocal("item")
            ?.associate { el ->
                el.attr("id") to Item(
                    href = el.attr("href"),
                    mediaType = el.attr("media-type"),
                    properties = el.attr("properties"),
                )
            }
            .orEmpty()

        val spineEl = opf.firstByLocal("spine")
        val spineRefs = spineEl?.childrenByLocal("itemref")
            ?.map { it.attr("idref") }
            ?.filter { it.isNotBlank() }
            .orEmpty()

        // Where the table of contents first enters each document: canonical path -> canonical href.
        val tocTargets = HashMap<String, String>()
        fun tocTarget(tocPath: String, rawHref: String) {
            val href = rawHref.trim()
            if (ABSOLUTE.containsMatchIn(href)) return
            // `#section` points into the document that holds the link.
            val target = canonicalHref(tocPath, if (href.startsWith("#")) "/$tocPath$href" else href)
            if (target != null) tocTargets.putIfAbsent(target.substringBefore('#'), target)
        }
        val navItem = manifest.values.firstOrNull { "nav" in it.properties.split(WHITESPACE) }
        navItem?.let { nav ->
            val tocPath = canonicalHref(rootfile, nav.href)?.substringBefore('#') ?: return@let
            val navs = zip.readText(resolvePath(opfDir, nav.href))?.let { Jsoup.parse(it) }?.select("nav") ?: return@let
            // The table of contents and not the landmarks or the page list, when the document marks it.
            val marked = navs.firstOrNull { "toc" in it.attr("epub:type").split(WHITESPACE) }
            (marked?.let { listOf(it) } ?: navs).forEach { el -> el.select("a[href]").forEach { tocTarget(tocPath, it.attr("href")) } }
        }

        // Build href -> chapter title map from the navigation document.
        val tocTitles = HashMap<String, String>()
        // The titles earlier versions gave: any link of the navigation document, the landmarks too.
        val earlierTitles = HashMap<String, String>()
        // EPUB3 nav document.
        navItem?.let { nav ->
            val navPath = resolvePath(opfDir, nav.href)
            zip.readText(navPath)?.let { html ->
                val navDir = navPath.substringBeforeLast('/', "")
                val navs = Jsoup.parse(html).select("nav")
                val marked = navs.firstOrNull { "toc" in it.attr("epub:type").split(WHITESPACE) }
                fun titles(from: List<Element>, into: MutableMap<String, String>, own: String) = from.flatMap { it.select("a[href]") }.forEach { a ->
                    val href = resolvePath(navDir, a.attr("href")).ifEmpty { own }
                    val t = a.text().trim()
                    if (href.isNotEmpty() && t.isNotEmpty()) into.putIfAbsent(href, t)
                }
                titles(marked?.let { listOf(it) } ?: navs, tocTitles, own = navPath)
                titles(navs, earlierTitles, own = "")
            }
        }
        // EPUB2 NCX (referenced by spine `toc` attribute), only for a book whose navigation document has no entry.
        if (tocTargets.isEmpty() || earlierTitles.isEmpty()) {
            val titledEarlier = earlierTitles.isNotEmpty()
            val placed = tocTargets.isNotEmpty()
            val ncxId = spineEl?.attr("toc")?.takeIf { it.isNotBlank() }
            val ncxItem = ncxId?.let { manifest[it] }
                ?: manifest.values.firstOrNull { it.mediaType == "application/x-dtbncx+xml" }
            ncxItem?.let {
                val ncxPath = resolvePath(opfDir, it.href)
                zip.readText(ncxPath)?.let { xml ->
                    val ncxDir = ncxPath.substringBeforeLast('/', "")
                    val tocPath = canonicalHref(rootfile, it.href)?.substringBefore('#')
                    Jsoup.parse(xml, "", Parser.xmlParser()).select("navPoint").forEach { np ->
                        val src = np.selectFirst("content")?.attr("src").orEmpty()
                        val href = resolvePath(ncxDir, src).substringBefore('#')
                        val t = np.selectFirst("navLabel > text")?.text()?.trim().orEmpty()
                        if (!placed && href.isNotEmpty() && t.isNotEmpty()) tocTitles.putIfAbsent(href, t)
                        if (!titledEarlier && href.isNotEmpty() && t.isNotEmpty()) earlierTitles.putIfAbsent(href, t)
                        if (!placed && tocPath != null && src.isNotBlank()) tocTarget(tocPath, src)
                    }
                }
            }
        }

        val chapters = ArrayList<BookChapter>()
        val listed = ArrayList<ListedChapter>()
        spineRefs.forEachIndexed { index, idref ->
            val item = manifest[idref] ?: return@forEachIndexed
            val path = resolvePath(opfDir, item.href)
            val document = zip.readBytes(path)?.let(::EpubDocument) ?: return@forEachIndexed
            val spineDir = path.substringBeforeLast('/', "")
            // An illustration's file is resolved against the spine document's directory and read from
            // the EPUB's own ZIP, so it is stored in the chapter at its place in the text.
            val images = IdentityHashMap<Element, ByteArray>()
            fun image(element: Element): ByteArray? =
                images[element] ?: EpubDocument.imageAddress(element)?.let { zip.readBytes(resolvePath(spineDir, it)) }?.also { images[element] = it }
            val name = document.chapterTitle(tocTitles[path], index + 1)
            val earlierName = earlierTitles[path] ?: document.documentTitle ?: "Chapter ${index + 1}"
            val text = document.text(name, isContents = item === navItem) { image(it) != null }
            val earlier = earlierText(earlierName, document.body, { image(it) != null }) { text?.startOf(it) }
            if (earlier != null) listed += ListedChapter(earlier.title, chapters.size.takeIf { text != null }, earlier.words)
            // Earlier versions made a chapter of some documents that show nothing.
            if (text == null) return@forEachIndexed
            val pages = text.blocks.map { block ->
                when (block) {
                    is EpubBlock.Text -> BookPage.Text(block.text)
                    is EpubBlock.Image -> BookPage.Image(image(block.element)!!)
                    EpubBlock.Separator -> BookPage.Separator
                }
            }
            val place = canonicalHref(rootfile, item.href)?.substringBefore('#')
            chapters += BookChapter(name, pages, place?.let { tocTargets[it] ?: it }, earlier)
        }
        if (chapters.isEmpty()) throw UnreadableBookException(BookImportFailure.NO_TEXT, "EPUB without readable chapters")

        // Cover: EPUB3 properties="cover-image", else EPUB2 <meta name="cover">,
        // else any image whose id mentions "cover".
        val coverHref = manifest.values.firstOrNull { it.properties.contains("cover-image") }?.href
            ?: opf.getAllElements().firstOrNull {
                it.local().equals("meta", ignoreCase = true) && it.attr("name") == "cover"
            }?.attr("content")?.let { manifest[it]?.href }
            ?: manifest.entries.firstOrNull {
                it.key.contains("cover", ignoreCase = true) && it.value.mediaType.startsWith("image/")
            }?.value?.href
        val cover = coverHref?.let { href ->
            zip.readBytes(resolvePath(opfDir, href))?.let { bytes ->
                BookCover(bytes, href.substringAfterLast('.', "jpg").lowercase())
            }
        }

        ParsedBook(
            title = title.trim(),
            author = author?.trim()?.takeIf { it.isNotEmpty() },
            description = description?.trim()?.takeIf { it.isNotEmpty() },
            genres = genres,
            language = language,
            cover = cover,
            chapters = chapters,
            listed = listed.takeIf { it.map(ListedChapter::chapter) != chapters.indices.toList() },
        )
    }

    private fun invalid(detail: String): Nothing = throw UnreadableBookException(BookImportFailure.INVALID_EPUB, detail)

    /** Null for an address that names nothing in the archive. */
    private fun canonicalHref(from: String, href: String): String? = try {
        SyncIds.normalizeEpubChapterHref(from, href)
    } catch (_: IllegalArgumentException) {
        null
    }

    /** An address with a scheme, or with a host: not a place in the archive. */
    private val ABSOLUTE = Regex("^([A-Za-z][A-Za-z0-9+.-]*:|//)")
    private val WHITESPACE = Regex("\\s+")

    private fun ZipFile.entryIgnoreCase(name: String) =
        getEntry(name) ?: entries().toList().firstOrNull { it.name.equals(name, ignoreCase = true) }

    private fun ZipFile.readBytes(name: String): ByteArray? =
        entryIgnoreCase(name)?.let { getInputStream(it).use { s -> s.readBytes() } }

    private fun ZipFile.readText(name: String): String? = readBytes(name)?.toString(Charsets.UTF_8)?.removePrefix("\uFEFF")

    private fun org.jsoup.nodes.Document.firstText(vararg tags: String): String? {
        for (t in tags) {
            val el = getElementsByTag(t).firstOrNull { it.text().isNotBlank() }
            if (el != null) return el.text()
        }
        return null
    }

    /** Element tag name without its XML namespace prefix (`opf:item` -> `item`). */
    private fun Element.local(): String = tagName().substringAfterLast(':')

    /** First element in the tree whose local name is [name] (prefix-insensitive). */
    private fun Element.firstByLocal(name: String): Element? =
        getAllElements().firstOrNull { it.local().equals(name, ignoreCase = true) }

    /** Direct children whose local name is [name] (prefix-insensitive). */
    private fun Element.childrenByLocal(name: String): List<Element> =
        children().filter { it.local().equals(name, ignoreCase = true) }

    /**
     * Percent-decode [s] as UTF-8. OPF/NCX/nav hrefs are URIs, so producers
     * (Calibre, Sigil, …) escape spaces and non-ASCII (`Chapter%201.html`),
     * while the matching ZIP entry is the literal path (`Chapter 1.html`).
     * Unlike [java.net.URLDecoder], `+` is left intact (it is literal in a
     * URI path segment, not a space).
     */
    private fun percentDecode(s: String): String {
        if ('%' !in s) return s
        val out = ByteArrayOutputStream(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            val hi = if (c == '%' && i + 2 < s.length) Character.digit(s[i + 1], 16) else -1
            val lo = if (hi >= 0) Character.digit(s[i + 2], 16) else -1
            if (hi >= 0 && lo >= 0) {
                out.write((hi shl 4) or lo)
                i += 3
            } else {
                out.write(c.toString().toByteArray(Charsets.UTF_8))
                i++
            }
        }
        return out.toString(Charsets.UTF_8.name())
    }

    /** Resolve [href] (which may contain ../ segments) against [baseDir] into a normalized zip path. */
    private fun resolvePath(baseDir: String, href: String): String {
        val raw = percentDecode(href.substringBefore('#').substringBefore('?').trim())
        if (raw.isEmpty()) return raw
        val combined = if (baseDir.isEmpty()) raw else "$baseDir/$raw"
        val stack = ArrayDeque<String>()
        for (part in combined.split('/')) {
            when (part) {
                "", "." -> {}
                ".." -> if (stack.isNotEmpty()) stack.removeLast()
                else -> stack.addLast(part)
            }
        }
        return stack.joinToString("/")
    }
}
