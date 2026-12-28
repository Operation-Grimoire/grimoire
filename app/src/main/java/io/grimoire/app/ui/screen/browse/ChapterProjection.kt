package io.grimoire.app.ui.screen.browse

import io.grimoire.app.data.local.entity.ChapterEntity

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

/** The rows of the detail page above its chapters, in order. */
internal enum class DetailItem {
    ERROR, HEADER, ACTIONS, GENRES, DESCRIPTION, BOOK_LOCKER, EPUB_DOWNLOAD,
    NOVEL_UPDATES, CHAPTER_CONTROLS, CHAPTERS_ERROR, LOCKED_BANNER,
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
    if (showChapterControls) add(DetailItem.CHAPTER_CONTROLS)
    if (hasChaptersError) add(DetailItem.CHAPTERS_ERROR)
    if (showLockedBanner) add(DetailItem.LOCKED_BANNER)
}
