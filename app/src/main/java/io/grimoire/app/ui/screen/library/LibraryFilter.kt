package io.grimoire.app.ui.screen.library

import io.grimoire.app.data.local.entity.CategoryEntity
import io.grimoire.app.data.local.entity.NovelChapterStats
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.local.entity.effectiveTotal
import io.grimoire.app.data.book.LOCAL_SOURCE_ID
import io.grimoire.app.data.txt.isPlainText
import io.grimoire.reading.NovelKey
import io.grimoire.app.data.preferences.ALL_TAB_CATEGORY_ID
import io.grimoire.app.data.preferences.AdultFilter
import io.grimoire.app.data.preferences.NovelTypeFilter
import io.grimoire.app.data.preferences.SortDirection
import io.grimoire.app.data.preferences.SortField

internal data class LibraryFilterInputs(
    val novels: List<NovelEntity>?,
    val categories: List<CategoryEntity>,
    /** Null until the counts have loaded. */
    val chapterStats: Map<Long, NovelChapterStats>?,
    val showAllTab: Boolean,
    val sortField: SortField,
    val sortDirection: SortDirection,
    val filterStatuses: Set<Int>,
    val filterStatusesExclude: Set<Int>,
    val filterUnreadOnly: Boolean,
    val filterDownloadedOnly: Boolean,
    val filterNotifyEnabled: Boolean,
    val filterAutoDownloadEnabled: Boolean,
    val filterMinUserRating: Int,
    val filterMaxUserRating: Int,
    val filterType: NovelTypeFilter,
    val epubSourceIds: Set<Long>,
    val filterSourceIds: Set<Long>,
    val filterAdult: AdultFilter,
    /** Source ids whose installed extension declares adult content (PARTIAL/FULL). */
    val adultSourceIds: Set<Long>,
    val isUnlocked: Boolean,
    val hiddenCategoryIds: Set<Long>,
    val includeHiddenInAll: Boolean,
    val includeLockedInTotals: Boolean,
    val searchQuery: String,
)

internal data class LibraryTab(
    val categoryId: Long,
    /** Null for the All tab. */
    val category: CategoryEntity?,
    val novels: List<NovelEntity>?,
    /** False when the tab holds nothing even without a search or filter. */
    val hasNovels: Boolean = true,
)

/** Why a loaded tab shows no novels, which decides what its empty page says and offers. */
internal enum class LibraryEmptyKind { EMPTY_LIBRARY, EMPTY_CATEGORY, NOTHING_TO_SHOW, NO_MATCHES }

internal fun libraryEmptyKind(tab: LibraryTab, libraryHasNovels: Boolean): LibraryEmptyKind = when {
    !libraryHasNovels -> LibraryEmptyKind.EMPTY_LIBRARY
    tab.hasNovels -> LibraryEmptyKind.NO_MATCHES
    // Every novel is in a hidden category.
    tab.categoryId == ALL_TAB_CATEGORY_ID -> LibraryEmptyKind.NOTHING_TO_SHOW
    else -> LibraryEmptyKind.EMPTY_CATEGORY
}

/**
 * Resolves which pager page the last-viewed category should be restored to, or
 * `null` when the decision must wait for more state to load.
 *
 * Returning `null` is essential: the tabs ([tabCategoryIds]) are built by a
 * `combine` that emits after the categories list and the persisted id are already
 * available, so there is a startup window where `categoriesLoaded` is true and
 * [persistedCategoryId] is known but [tabCategoryIds] is still empty. Acting then
 * would fall back to page 0 and latch the restore as done, dropping the user's
 * saved category. Waiting until the tabs exist avoids that race.
 *
 * Once the tabs are present, a saved id that isn't among them — a category hidden
 * because the app started locked — resolves to page 0 without disturbing the
 * persisted id, so it is restored again on a later unlocked reopen.
 */
internal fun resolveRestoreTargetPage(
    categoriesLoaded: Boolean,
    persistedCategoryId: Long?,
    tabCategoryIds: List<Long>,
): Int? {
    if (!categoriesLoaded) return null
    val savedId = persistedCategoryId ?: return null
    if (tabCategoryIds.isEmpty()) return null
    return tabCategoryIds.indexOf(savedId).takeIf { it >= 0 } ?: 0
}

/**
 * Pure projection of all library tabs from a single snapshot of inputs.
 *
 * Returns one [LibraryTab] per visible tab (optionally including the synthetic "All" tab)
 * with novels already filtered, sorted, and search-matched.
 *
 * Returns `null` for tab.novels until the underlying novels list has emitted at least
 * once, and until the chapter counts have when a filter or the sort needs them, so callers
 * can distinguish "still loading" from "no matches".
 */
internal fun buildLibraryTabs(inputs: LibraryFilterInputs): List<LibraryTab> {
    val tabSpecs = buildList {
        if (inputs.showAllTab) {
            add(LibraryTab(categoryId = ALL_TAB_CATEGORY_ID, category = null, novels = null))
        }
        inputs.categories.forEach { cat ->
            add(LibraryTab(categoryId = cat.id, category = cat, novels = null))
        }
    }
    if (tabSpecs.isEmpty()) return emptyList()
    return tabSpecs.mapIndexed { index, spec ->
        spec.copy(
            novels = computeTabNovels(
                tabIndex = index,
                inputs = inputs,
            ),
            hasNovels = novelsInTab(index, inputs)?.isNotEmpty() ?: true,
        )
    }
}

private fun LibraryFilterInputs.needsChapterStats(): Boolean =
    filterUnreadOnly || filterDownloadedOnly || sortField == SortField.UNREAD || sortField == SortField.TOTAL

/** What the tab holds before the search and filters apply. */
private fun novelsInTab(tabIndex: Int, inputs: LibraryFilterInputs): List<NovelEntity>? = with(inputs) {
    val loaded = novels ?: return null
    val allTabOffset = if (showAllTab) 1 else 0
    val isAllTab = showAllTab && tabIndex == 0
    val excludeHidden = !isUnlocked || (isAllTab && !includeHiddenInAll)
    val baseFiltered = if (excludeHidden) {
        loaded.filter { it.categoryId !in hiddenCategoryIds }
    } else loaded
    when {
        isAllTab -> baseFiltered
        else -> {
            val catIndex = tabIndex - allTabOffset
            val cat = categories.getOrNull(catIndex)
            when {
                cat == null -> baseFiltered
                cat.isDefault -> baseFiltered.filter { it.categoryId == null }
                else -> baseFiltered.filter { it.categoryId == cat.id }
            }
        }
    }
}

internal fun computeTabNovels(
    tabIndex: Int,
    inputs: LibraryFilterInputs,
): List<NovelEntity>? = with(inputs) {
    val tabNovels = novelsInTab(tabIndex, inputs) ?: return null
    if (chapterStats == null && needsChapterStats()) return null
    val stats = chapterStats.orEmpty()
    // Build an ASC comparator for the field, then flip when the user wants DESC.
    // Centralizing the flip keeps the per-field branch from having to spell out
    // both directions and guarantees every field supports both ASC and DESC.
    val ascComparator: Comparator<NovelEntity> = when (sortField) {
        SortField.TITLE -> Comparator { a, b ->
            String.CASE_INSENSITIVE_ORDER.compare(a.effectiveTitle, b.effectiveTitle)
        }
        SortField.LAST_UPDATED -> compareBy { it.lastUpdated }
        SortField.UNREAD -> compareBy {
            stats[it.id]?.let { s -> s.effectiveTotal(includeLockedInTotals) - s.readCount } ?: 0
        }
        SortField.TOTAL -> compareBy {
            stats[it.id]?.effectiveTotal(includeLockedInTotals) ?: 0
        }
        SortField.LAST_READ -> compareBy { it.lastReadAt }
        // Unrated (null) counts as 0, so it lands with the lowest scores — bottom of a
        // DESC (highest-first) sort — matching how UNREAD/TOTAL treat a missing count.
        SortField.USER_RATING -> compareBy { it.userRating ?: 0 }
    }
    val comparator = if (sortDirection == SortDirection.DESC) ascComparator.reversed() else ascComparator
    val trimmedQuery = searchQuery.trim()
    return tabNovels
        .filter { novel ->
            (filterStatuses.isEmpty() || novel.effectiveStatus in filterStatuses) &&
            novel.effectiveStatus !in filterStatusesExclude &&
            (!filterUnreadOnly || (stats[novel.id]?.let { it.effectiveTotal(includeLockedInTotals) - it.readCount > 0 } == true)) &&
            (!filterDownloadedOnly || (stats[novel.id]?.downloadedCount ?: 0) > 0) &&
            (!filterNotifyEnabled || novel.notifyOnNewChapters || novel.notifyOnNewLockedChapters) &&
            (!filterAutoDownloadEnabled || novel.autoDownloadNewChapters) &&
            // Full 1..10 range = off; once narrowed, keep only rated novels inside it.
            ((filterMinUserRating <= 1 && filterMaxUserRating >= 10) ||
                (novel.userRating != null && novel.userRating in filterMinUserRating..filterMaxUserRating)) &&
            (when (filterType) {
                NovelTypeFilter.ALL -> true
                NovelTypeFilter.EPUB -> novel.isEpubType(epubSourceIds)
                NovelTypeFilter.TXT -> novel.isTxtType()
                NovelTypeFilter.WEB ->
                    novel.sourceId != LOCAL_SOURCE_ID && novel.sourceId !in epubSourceIds
            }) &&
            (filterSourceIds.isEmpty() || novel.sourceId in filterSourceIds) &&
            (when (filterAdult) {
                AdultFilter.ANY -> true
                AdultFilter.ONLY_ADULT -> novel.sourceId in adultSourceIds
                AdultFilter.HIDE_ADULT -> novel.sourceId !in adultSourceIds
            }) &&
            (trimmedQuery.isEmpty() ||
                novel.effectiveTitle.contains(trimmedQuery, ignoreCase = true) ||
                (novel.effectiveAuthor?.contains(trimmedQuery, ignoreCase = true) == true))
        }
        .sortedWith(comparator)
}

/**
 * True for a local EPUB identity or a novel from an installed EPUB-source extension.
 * The local URL scheme distinguishes EPUB from TXT without adding a database field.
 */
internal fun NovelEntity.isEpubType(epubSourceIds: Set<Long>): Boolean =
    (sourceId == LOCAL_SOURCE_ID && url.startsWith("epub:")) || sourceId in epubSourceIds

internal fun NovelEntity.isTxtType(): Boolean = NovelKey(sourceId, url).isPlainText()

/** Selection spans tabs and filters, but never spans a loss of access. */
internal fun visibleSelection(
    ids: Set<Long>,
    favorites: List<NovelEntity>?,
    categories: List<CategoryEntity>?,
    unlocked: Boolean,
): Set<Long> {
    if (categories == null || favorites == null) return emptySet()
    val hidden = categories.filter { it.isHidden }.mapTo(hashSetOf()) { it.id }
    return favorites.filter { it.id in ids && (unlocked || it.categoryId !in hidden) }.mapTo(mutableSetOf()) { it.id }
}
