package io.grimoire.reading.epub

import io.grimoire.reading.sync.SyncIds
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import java.io.ByteArrayOutputStream
import java.util.IdentityHashMap

// Frozen. This is how Android up to 1.0.6 (beta 425) numbered the chapters of a source EPUB: `EpubParser` with
// `readingOrder()`. Libraries, accounts and backups hold these numbers, so it never changes, mistakes included.

/** The documents Android numbered from 0, each as often as the reading order lists it. */
internal fun numberedPhoneList(archive: EpubArchive): List<NumberedEpubChapter> {
    val zip = PhoneZip(archive)
    val container = zip.readText("META-INF/container.xml") ?: refuse("no META-INF/container.xml")
    val rootfile = Jsoup.parse(container, "", Parser.xmlParser()).selectFirst("rootfile")?.attr("full-path")
        ?.takeIf { it.isNotBlank() } ?: refuse("no rootfile in container.xml")
    val opfPath = percentDecode(rootfile)
    val opfDir = opfPath.substringBeforeLast('/', "")
    val opf = Jsoup.parse(zip.readText(opfPath) ?: refuse("no OPF at $opfPath"), "", Parser.xmlParser())

    class Item(val href: String, val mediaType: String, val properties: String)
    val manifest = opf.firstByLocal("manifest")?.childrenByLocal("item")
        ?.associate { it.attr("id") to Item(it.attr("href"), it.attr("media-type"), it.attr("properties")) }.orEmpty()
    val spine = opf.firstByLocal("spine")
    val references = spine?.childrenByLocal("itemref")?.map { it.attr("idref") }?.filter { it.isNotBlank() }.orEmpty()

    // Whether the contents had an entry it could place. Only then it left out the NCX.
    var placed = false
    fun target(tocPath: String, rawHref: String) {
        val href = rawHref.trim()
        if (!ABSOLUTE.containsMatchIn(href) && canonicalHref(tocPath, if (href.startsWith("#")) "/$tocPath$href" else href) != null) placed = true
    }
    val entries = HashMap<String, MutableList<Pair<String, String?>>>()
    fun entry(href: String, label: String, rawHref: String) {
        entries.getOrPut(href) { ArrayList() } += label to rawHref.trim().substringAfter('#', "").takeIf { it.isNotEmpty() }?.let(::percentDecode)
    }
    // The titles of versions up to 1.0.6: any link of the navigation document, the landmarks too.
    val earlierTitles = HashMap<String, String>()
    val navItem = manifest.values.firstOrNull { "nav" in it.properties.split(BLANKS) }
    navItem?.let { nav ->
        val navPath = zip.path(opfDir, nav.href)
        val navs = zip.readText(navPath)?.let { Jsoup.parse(it) }?.select("nav") ?: return@let
        val navDir = navPath.substringBeforeLast('/', "")
        val tocPath = canonicalHref(rootfile, nav.href)?.substringBefore('#')
        val marked = navs.firstOrNull { "toc" in it.attr("epub:type").split(BLANKS) }
        (marked?.let { listOf(it) } ?: navs).flatMap { it.select("a[href]") }.forEach { a ->
            val raw = a.attr("href")
            if (tocPath != null) target(tocPath, raw)
            val href = zip.path(navDir, raw).ifEmpty { navPath }
            val label = a.text().trim()
            if (href.isNotEmpty() && label.isNotEmpty()) entry(href, label, raw)
        }
        navs.flatMap { it.select("a[href]") }.forEach { a ->
            val href = zip.path(navDir, a.attr("href"))
            val label = a.text().trim()
            if (href.isNotEmpty() && label.isNotEmpty()) earlierTitles.putIfAbsent(href, label)
        }
    }
    if (!placed || earlierTitles.isEmpty()) {
        val titledEarlier = earlierTitles.isNotEmpty()
        val placedByNav = placed
        val ncx = spine?.attr("toc")?.takeIf { it.isNotBlank() }?.let { manifest[it] }
            ?: manifest.values.firstOrNull { it.mediaType == "application/x-dtbncx+xml" }
        ncx?.let {
            val ncxPath = zip.path(opfDir, it.href)
            val ncxDir = ncxPath.substringBeforeLast('/', "")
            zip.readText(ncxPath)?.let { xml -> Jsoup.parse(xml, "", Parser.xmlParser()).select("navPoint") }?.forEach { point ->
                val src = point.selectFirst("content")?.attr("src").orEmpty()
                val href = zip.path(ncxDir, src).substringBefore('#')
                val label = point.selectFirst("navLabel > text")?.text()?.trim().orEmpty()
                if (href.isNotEmpty() && label.isNotEmpty()) {
                    if (!placedByNav) entry(href, label, src)
                    if (!titledEarlier) earlierTitles.putIfAbsent(href, label)
                }
            }
        }
    }

    val chapters = ArrayList<NumberedEpubChapter>()
    var readable = false
    var previousContentsTitle: String? = null
    references.forEachIndexed { index, id ->
        val item = manifest[id] ?: return@forEachIndexed
        val path = zip.path(opfDir, item.href)
        val document = zip.readBytes(path)?.let(::EpubDocument) ?: return@forEachIndexed
        val directory = path.substringBeforeLast('/', "")
        val images = IdentityHashMap<Element, String>()
        fun hasImage(element: Element): Boolean = element in images ||
            EpubDocument.imageAddress(element)?.let { zip.image(zip.path(directory, it)) }?.also { images[element] = it } != null
        val own = entries[path].orEmpty()
        val first = own.firstOrNull()
        val name = document.chapterTitle(first?.first, first?.second, previousContentsTitle, index + 1)
        val earlierName = earlierTitles[path] ?: document.documentTitle ?: "Chapter ${index + 1}"
        val shown = document.text(name, isContents = item === navItem, ::hasImage) != null
        if (shownBefore(document.body, ::hasImage)) {
            // Up to 1.0.6 it had the first name, in beta 415 the last one, and since beta 416 the one between.
            val now = if (shown) listOf(name, document.chapterTitle(first?.first, index + 1)) else emptyList()
            chapters += NumberedEpubChapter(checkNotNull(zip.name(path)), (listOf(earlierName) + now).distinct())
        }
        if (shown) {
            readable = true
            document.continuationTitle(own)?.let { previousContentsTitle = it }
        }
    }
    if (!readable) refuse("no readable chapters")

    // It read the cover too, and refused the book when that was too large.
    val cover = manifest.values.firstOrNull { it.properties.contains("cover-image") }?.href
        ?: opf.allElements.firstOrNull { it.local().equals("meta", ignoreCase = true) && it.attr("name") == "cover" }
            ?.attr("content")?.let { manifest[it]?.href }
        ?: manifest.entries.firstOrNull { it.key.contains("cover", ignoreCase = true) && it.value.mediaType.startsWith("image/") }?.value?.href
    cover?.let { zip.image(zip.path(opfDir, it)) }?.let(archive::imageSize)
    return chapters
}

/** Whether versions up to 1.0.6 made a chapter of [body]: any text but scripts and styles, hidden text too, or a picture. */
private fun shownBefore(body: Element, hasImage: (Element) -> Boolean): Boolean {
    val pictures = body.select("img, image").any { element ->
        val address = if (element.local().lowercase() == "img") listOf("src", "data-src", "data-original") else listOf("xlink:href", "href")
        address.any(element::hasAttr) && hasImage(element)
    }
    return pictures || body.clone().also { it.select("script, style").remove() }.wholeText().isNotBlank()
}

private class PhoneZip(private val archive: EpubArchive) {
    /** A directory counted as a file with nothing in it. */
    fun name(path: String): String? = if (archive.isDirectory(path)) path else archive.find(path)

    fun readText(path: String): String? = readBytes(path)?.toString(Charsets.UTF_8)?.removePrefix("\uFEFF")

    fun readBytes(path: String): ByteArray? = if (archive.isDirectory(path)) ByteArray(0) else archive.find(path)?.let(archive::read)

    /** Null for no picture. One that says it is too large was none. */
    fun image(path: String): String? {
        val name = name(path) ?: return null
        val size = if (archive.isDirectory(path)) 0 else archive.statedSize(name)
        if (size > EpubLimits().image) return null
        archive.count(size.coerceAtLeast(0))
        return name.takeUnless { archive.isDirectory(path) } ?: "$name/"
    }

    fun path(baseDir: String, href: String): String {
        val raw = percentDecode(href.substringBefore('#').substringBefore('?').trim()).replace('\\', '/')
        if (raw.isEmpty()) return raw
        val fromHere = normalized(if (baseDir.isEmpty()) raw else "$baseDir/$raw")
        if (!raw.startsWith("/")) return fromHere
        return normalized(raw).takeIf { name(it) != null || name(fromHere) == null } ?: fromHere
    }

    private fun normalized(path: String): String {
        val stack = ArrayDeque<String>()
        for (part in path.split('/')) when (part) {
            "", "." -> {}
            ".." -> stack.removeLastOrNull()
            else -> stack.addLast(part)
        }
        return stack.joinToString("/")
    }
}

private fun refuse(detail: String): Nothing = throw UnreadableEpubException(detail)

private fun canonicalHref(from: String, href: String): String? = try {
    SyncIds.normalizeEpubChapterHref(from, href)
} catch (_: IllegalArgumentException) {
    null
}

private val ABSOLUTE = Regex("^([A-Za-z][A-Za-z0-9+.-]*:|//)")
private val BLANKS = Regex("\\s+")

private fun Element.local(): String = tagName().substringAfterLast(':')
private fun Document.firstByLocal(name: String): Element? = allElements.firstOrNull { it.local().equals(name, ignoreCase = true) }
private fun Element.childrenByLocal(name: String): List<Element> = children().filter { it.local().equals(name, ignoreCase = true) }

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
            // Half of a character outside the BMP became a question mark.
            out.write(c.toString().toByteArray(Charsets.UTF_8))
            i++
        }
    }
    return out.toString("UTF-8")
}
