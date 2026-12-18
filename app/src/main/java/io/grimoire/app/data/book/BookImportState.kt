package io.grimoire.app.data.book

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.NovelStatus
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.reading.sync.SyncIds

internal fun mergeBookMetadata(
    existing: NovelEntity?,
    parsed: ParsedBook,
    sourceId: Long,
    url: String,
    thumbnailUrl: String?,
    favorite: Boolean,
    markRead: Boolean,
    now: Long,
): NovelEntity {
    val current = existing ?: NovelEntity(sourceId = sourceId, url = url, title = parsed.title, favorite = favorite)
    return current.copy(
        // A book from before books were keyed by their file takes its key now.
        url = url,
        title = parsed.title,
        thumbnailUrl = thumbnailUrl ?: current.thumbnailUrl,
        author = parsed.author,
        description = parsed.description,
        genres = parsed.genres.joinToString(","),
        // Keep the stored language when the book's language tag is absent or unknown.
        language = parsed.language
            ?.let { Language.fromCode(it.substringBefore('-')) }
            ?.takeIf { it != Language.UNKNOWN && it != Language.MULTI }
            ?.displayName ?: current.language,
        status = NovelStatus.COMPLETED.ordinal,
        // Adding a book again brings back one that had left the library.
        favorite = current.favorite || favorite,
        lastUpdated = now,
        lastReadAt = if (markRead) now else current.lastReadAt,
    )
}

/**
 * The chapter URLs of [parsed] under [novelUrl], in document order. With [keyed], for a
 * local EPUB, each is the chapter's place in the book, so every device derives the same
 * one; for a TXT file keyed by its hash, `<url>/<n>` with `n` counted from 1. Otherwise
 * it is the chapter's index.
 */
internal fun bookChapterUrls(novelUrl: String, parsed: ParsedBook, keyed: Boolean): List<String> =
    parsed.chapters.mapIndexed { index, chapter ->
        if (!keyed) return@mapIndexed "$novelUrl/$index"
        if (novelUrl.startsWith("txt:")) return@mapIndexed "$novelUrl/${index + 1}"
        val href = checkNotNull(chapter.href) { "A chapter of an EPUB has a place in it" }
        // The href is from the root of the archive already.
        SyncIds.epubChapterUrl(novelUrl, "", href)
    }

/** A document the reading order lists twice is one chapter: its place is its identity. */
internal fun ParsedBook.withEachPlaceOnce(): ParsedBook {
    val once = chapters.distinctBy { it.href }
    if (once.size == chapters.size) return this
    val places = once.withIndex().associate { (index, chapter) -> chapter.href to index }
    return copy(chapters = once, listed = chapters.map { ListedChapter(it.title, places.getValue(it.href)) })
}

/** The reading order of the file, with a document it lists twice there twice. */
internal fun ParsedBook.readingOrder(): List<ListedChapter> =
    listed ?: chapters.mapIndexed { index, chapter -> ListedChapter(chapter.title, index) }

/**
 * Whether [previous], the stored chapters of a book, are the chapters of [parsed]: the
 * same titles in the same order, with as many words in each. A count of 0 is from before
 * words were counted and says nothing. Such a book has a row for every entry of the
 * reading order, also for a document listed twice.
 */
internal fun isSameBook(previous: List<ChapterEntity>, parsed: ParsedBook, wordCounts: List<Int>): Boolean =
    parsed.readingOrder().let { order ->
        previous.size == order.size && previous.sortedBy { it.chapterNumber }.zip(order).all { (chapter, entry) ->
            chapter.name == entry.title && (chapter.wordCount == 0 || chapter.wordCount == wordCounts[entry.chapter])
        }
    }

/**
 * For each chapter of [parsed], the rows among [previous] that were it, where
 * [isSameBook] holds: more than one for a document the reading order lists twice. The
 * one read furthest comes first.
 */
internal fun previousRows(previous: List<ChapterEntity>, parsed: ParsedBook): List<List<ChapterEntity>> {
    val rows = List(parsed.chapters.size) { ArrayList<ChapterEntity>() }
    previous.sortedBy { it.chapterNumber }.zip(parsed.readingOrder()).forEach { (chapter, entry) -> rows[entry.chapter] += chapter }
    return rows.map { same -> same.sortedWith(compareByDescending<ChapterEntity> { it.read }.thenByDescending { it.readProgress }) }
}

internal fun ChapterEntity.withBookReadingState(previous: ChapterEntity?): ChapterEntity = copy(
    read = previous?.read ?: false,
    readProgress = previous?.readProgress ?: 0f,
    readAnchorItemIndex = previous?.readAnchorItemIndex ?: 0,
    readAnchorItemOffset = previous?.readAnchorItemOffset ?: 0,
    firstReadAt = previous?.firstReadAt,
)
