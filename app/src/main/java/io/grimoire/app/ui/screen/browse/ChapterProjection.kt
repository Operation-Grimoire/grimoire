package io.grimoire.app.ui.screen.browse

import io.grimoire.api.model.novel.Novel
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.util.NovelShareData

/**
 * Pure projection of the chapter list for the detail screen.
 *
 * Applies the user's sort selection first, then the title search (case-insensitive)
 * if a query is present. Whitespace-only queries are treated as empty so the
 * full sorted list still surfaces while the user is typing.
 */
internal fun projectChapters(
    chapters: List<ChapterEntity>,
    sort: ChapterSort,
    searchQuery: String,
): List<ChapterEntity> {
    val sorted = when (sort) {
        ChapterSort.NUMBER_ASC -> chapters
        ChapterSort.NUMBER_DESC -> chapters.reversed()
        ChapterSort.DATE_ASC -> chapters.sortedBy { it.uploadDate }
        ChapterSort.DATE_DESC -> chapters.sortedByDescending { it.uploadDate }
    }
    val trimmed = searchQuery.trim()
    return if (trimmed.isEmpty()) sorted
    else sorted.filter { it.name.contains(trimmed, ignoreCase = true) }
}

/**
 * How many chapters are read, and out of how many. Locked chapters count toward the
 * total only with [includeLocked].
 */
internal fun readProgress(chapters: List<ChapterEntity>, includeLocked: Boolean): Pair<Int, Int> {
    val counted = if (includeLocked) chapters else chapters.filterNot { it.locked && !it.read }
    return counted.count { it.read } to counted.size
}

/**
 * Where "Jump to chapter [target]" lands in [chapters], or -1. The chapter number decides;
 * only when no chapter has that number does a name that mentions it count, as a whole
 * number, so 5 never lands on "Chapter 195".
 */
internal fun findJumpIndex(chapters: List<ChapterEntity>, target: Int): Int {
    chapters.indexOfFirst { it.chapterNumber == target.toFloat() }.let { if (it >= 0) return it }
    chapters.indexOfFirst { it.chapterNumber >= 0f && it.chapterNumber.toInt() == target }.let { if (it >= 0) return it }
    val mention = Regex("(?<!\\d)$target(?!\\d)")
    return chapters.indexOfFirst { mention.containsMatchIn(it.name) }
}

/**
 * Whether the page counts chapters. Those of an EPUB or an imported book are in its file: without
 * them there is nothing to count, and "0 chapters" would read as an empty book. Without its source
 * ([noListWithoutSource]) a list that is not here cannot be counted either.
 */
internal fun showsChapterCount(inAFile: Boolean, hasChapters: Boolean, noListWithoutSource: Boolean): Boolean =
    (!inAFile || hasChapters) && !noListWithoutSource

/** The rows of the detail page above its chapters, in order. */
internal enum class DetailItem {
    ERROR, HEADER, ACTIONS, GENRES, DESCRIPTION, BOOK_LOCKER, EPUB_DOWNLOAD,
    NOVEL_UPDATES, SOURCE_MISSING, CHAPTERS_NOTE, CHAPTER_CONTROLS, CHAPTERS_ERROR, LOCKED_BANNER,
}

/**
 * The [DetailItem]s to show. The list draws exactly these, so their count is where the
 * chapters start, which "Jump to chapter" and the fast scroller rely on.
 */
internal fun detailItems(
    hasNovel: Boolean,
    hasError: Boolean,
    hasGenres: Boolean,
    hasDescription: Boolean,
    showBookLocker: Boolean,
    showEpubDownload: Boolean,
    showNovelUpdates: Boolean,
    showChapterControls: Boolean,
    hasChaptersError: Boolean,
    showLockedBanner: Boolean,
    showSourceMissing: Boolean = false,
    /** A load that only failed is a note above the chapter controls, where it is seen at once. */
    quietChaptersError: Boolean = false,
): List<DetailItem> = buildList {
    if (hasError) add(DetailItem.ERROR)
    if (!hasNovel) return@buildList
    add(DetailItem.HEADER)
    add(DetailItem.ACTIONS)
    if (hasGenres) add(DetailItem.GENRES)
    if (hasDescription) add(DetailItem.DESCRIPTION)
    if (showBookLocker) add(DetailItem.BOOK_LOCKER)
    if (showEpubDownload) add(DetailItem.EPUB_DOWNLOAD)
    if (showNovelUpdates) add(DetailItem.NOVEL_UPDATES)
    if (showSourceMissing) add(DetailItem.SOURCE_MISSING)
    if (hasChaptersError && quietChaptersError) add(DetailItem.CHAPTERS_NOTE)
    if (showChapterControls) add(DetailItem.CHAPTER_CONTROLS)
    if (hasChaptersError && !quietChaptersError) add(DetailItem.CHAPTERS_ERROR)
    if (showLockedBanner) add(DetailItem.LOCKED_BANNER)
}

/** The same information a chapter carries when it comes from a catalog. */
internal fun ChapterEntity.catalogChapter() = ChapterEntity(
    id = id, novelId = novelId, url = url, name = name, uploadDate = uploadDate,
    chapterNumber = chapterNumber, translator = translator, locked = locked,
)

/** Snapshot only the data displayed on the current page, including its privacy restrictions. */
internal fun shareData(
    novel: Novel,
    cover: Any?,
    rating: Int?,
    chapters: List<ChapterEntity>,
    includeLocked: Boolean,
): NovelShareData {
    val (read, total) = readProgress(chapters, includeLocked)
    return NovelShareData(
        coverModel = cover,
        title = novel.title,
        author = novel.author?.takeIf { it.isNotBlank() },
        userRating = rating,
        readChapters = read,
        totalChapters = total,
        percent = if (total > 0) (read * 100 / total).coerceIn(0, 100) else 0,
        wordsRead = chapters.filter { it.read }.sumOf { it.wordCount },
        totalWords = chapters.sumOf { it.wordCount },
    )
}
