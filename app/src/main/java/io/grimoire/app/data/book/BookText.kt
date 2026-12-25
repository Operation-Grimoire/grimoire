package io.grimoire.app.data.book

import io.grimoire.api.model.novel.NovelPage
import io.grimoire.api.model.novel.PageContent
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.anchor.AnchorPosition
import io.grimoire.reading.anchor.AnchorPrecision
import io.grimoire.reading.anchor.CanonicalDocument
import io.grimoire.reading.anchor.ReadingAnchor

/**
 * Sentinel URL written into encoded chapter content for an embedded image.
 * The reader replaces it with a `file://` URI from `ChapterImageStore` before
 * rendering, so the placeholder is never loaded over the network. The value is
 * retained for compatibility with existing EPUB imports.
 */
private const val LOCAL_EMBEDDED_IMAGE_URL = "local://epub-image"

/** The pages of a chapter as the app stores them. */
internal fun BookChapter.novelPages(): List<NovelPage> = pages.mapIndexed { index, page ->
    NovelPage(
        index,
        when (page) {
            is BookPage.Text -> PageContent.Text(page.text)
            is BookPage.Image -> PageContent.Image(LOCAL_EMBEDDED_IMAGE_URL)
            BookPage.Separator -> PageContent.Separator()
        },
    )
}

/** The illustrations of a chapter, by the page that shows them. Each is read when it is asked for. */
internal fun BookChapter.illustrations(): List<Pair<Int, () -> ByteArray>> =
    pages.mapIndexedNotNull { index, page -> (page as? BookPage.Image)?.let { index to { it.bytes } } }

/** Whether [stored] is what an earlier version stored of this document. */
internal fun EarlierText.made(stored: List<NovelPage>): Boolean = stored.size == pages.size && stored.zip(pages).all { (page, text) ->
    if (text == null) page.content is PageContent.Image else (page.content as? PageContent.Text)?.text == text
}

/** A place the reader saved: its item [index], where 0 is the title and the one after the last page is the end, and the pixels scrolled into it. */
internal data class ReaderRow(val index: Int, val offset: Int)

/**
 * Finds a place of the [stored] text of a chapter in the text the same document gives [now].
 * [earlier] knows where each page went when [stored] is what an earlier version made of it.
 * Otherwise the place is as far into the letters as it was.
 */
internal class MovedText(private val stored: List<NovelPage>, private val now: List<NovelPage>, earlier: EarlierText?) {
    private val places: List<Int>? = earlier?.takeIf { it.made(stored) }?.places

    fun page(index: Int): Int {
        if (stored == now || now.isEmpty()) return index
        places?.let { return it[index.coerceIn(0, it.lastIndex)] }
        val before = stored.take(index).sumOf(::size)
        val target = before.toDouble() / maxOf(stored.sumOf(::size), 1) * now.sumOf(::size)
        var passed = 0L
        for ((at, page) in now.withIndex()) {
            passed += size(page)
            if (passed > target) return at
        }
        return now.lastIndex
    }

    fun row(row: ReaderRow): ReaderRow {
        if (stored == now || row.index <= 0) return row
        if (row.index > stored.size) return ReaderRow(now.size + 1, 0)
        val page = page(row.index - 1)
        // Pixels into a page say something only when it is the same page.
        val same = stored[row.index - 1].content == now.getOrNull(page)?.content
        return ReaderRow(page + 1, if (same) row.offset else 0)
    }

    /** [anchor] in the text now. It stays as it is when it is not of the [stored] text: the reader resolves it by its paragraph then. */
    fun anchor(key: ChapterKey, anchor: ReadingAnchor): ReadingAnchor {
        if (stored == now || anchor.logicalRevision != CanonicalDocument.fromPages(key, stored).logicalRevision) return anchor
        val document = CanonicalDocument.fromPages(key, now)
        val position = when (val old = anchor.position) {
            is AnchorPosition.Block -> {
                val page = page(old.ordinal)
                val fingerprint = document.blockFingerprint(page)
                if (fingerprint == old.fingerprint) old.copy(ordinal = page)
                else AnchorPosition.Block(page, fingerprint, 0, AnchorPrecision.BLOCK_START)
            }
            else -> old
        }
        return anchor.copy(logicalRevision = document.logicalRevision, position = position)
    }

    /** As a reading place counts it. */
    private fun size(page: NovelPage): Long = when (val content = page.content) {
        is PageContent.Text -> content.text.count { !it.isWhitespace() }.toLong()
        is PageContent.Image -> 500
        is PageContent.Separator -> 0
    }
}

/** [row] gets the text and the title of [chapter], or a new row does when it is null. */
internal data class ChapterChange(val row: ChapterEntity?, val url: String, val number: Float, val chapter: BookChapter)

/**
 * What a book that is keyed by its file does to the [rows] it has. A chapter is known by where the file holds
 * it, so a row stays what it was, whatever its title, its text or its number is now. A row whose document
 * shows nothing any more is not among the changes and stays as it is.
 */
internal fun keyedChanges(novelUrl: String, rows: List<ChapterEntity>, parsed: ParsedBook): List<ChapterChange> {
    val byUrl = rows.associateBy { it.url }
    val urls = bookChapterUrls(novelUrl, parsed, keyed = true)
    // A number changes only when a chapter that was not there comes between the others.
    val renumber = urls.any { it !in byUrl }
    return parsed.chapters.mapIndexed { index, chapter ->
        val row = byUrl[urls[index]]
        ChapterChange(row, urls[index], if (row == null || renumber) index + 1f else row.chapterNumber, chapter)
    }
}

/**
 * What a whole book from a source does to the [rows] it has. Its chapters are known by their number alone, on
 * every device, so another list would hand a read mark to another chapter. The list therefore stays the one
 * earlier versions made: an entry for each document they read, a document the file lists twice there twice.
 *
 * A row gets another text only when it is the same chapter: [stored] is what an earlier version made
 * of the document, or the only chapter with that title. Chapters are added only when all others are the same.
 *
 * [stored] is asked for one row at a time, so that the old text is never in memory as a whole.
 */
internal suspend fun sourceChanges(novelUrl: String, rows: List<ChapterEntity>, parsed: ParsedBook, stored: suspend (Long) -> List<NovelPage>?): List<ChapterChange> {
    val byUrl = rows.associateBy { it.url }
    val order = parsed.readingOrder()
    fun titles(entry: ListedChapter) = setOfNotNull(entry.title, entry.chapter?.let { parsed.chapters[it].title })
    val changes = ArrayList<ChapterChange>()
    val urls = order.indices.map { "$novelUrl/$it" }.toSet()
    var allSame = rows.all { it.url in urls || stored(it.id) == null }
    order.forEachIndexed { index, entry ->
        val url = "$novelUrl/$index"
        val row = byUrl[url]
        // A document that shows nothing any more was a chapter, and its number is taken.
        val chapter = entry.chapter?.let(parsed.chapters::get) ?: BookChapter(entry.title, listOf(BookPage.Text(entry.title)))
        val text = row?.let { stored(it.id) }
        val same = text == null || text == chapter.novelPages() || chapter.earlier?.made(text) == true ||
            rows.count { it.name == row.name } == 1 && order.filter { row.name in titles(it) } == listOf(entry)
        if (!same) allSame = false
        else if (text == null || entry.chapter != null) changes += ChapterChange(row, url, index + 1f, chapter)
    }
    return if (allSame) changes else changes.filter { it.row != null }
}
