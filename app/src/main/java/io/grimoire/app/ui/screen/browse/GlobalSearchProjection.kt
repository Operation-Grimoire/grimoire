package io.grimoire.app.ui.screen.browse

import android.util.Log
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.source.feature.SearchSource
import io.grimoire.api.source.sourceIdFor
import io.grimoire.app.extension.LoadedExtension
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

private const val TAG = "SourceSearch"

/** One source a search across sources can ask. */
internal class SearchTarget(val name: String, val packageName: String, val source: SearchSource) {
    fun pending() = GlobalSearchResult(
        sourceName = name,
        packageName = packageName,
        sourceId = sourceIdFor(packageName),
        isLoading = true,
    )
}

/** Every installed source that can be searched. */
internal fun searchTargets(extensions: List<LoadedExtension>): List<SearchTarget> = extensions.mapNotNull { loaded ->
    val source = loaded.source as? SearchSource ?: return@mapNotNull null
    val label = loaded.info.label
    SearchTarget(label.substringAfter(": ", label), loaded.info.packageName, source)
}

/** Asks every target in parallel and reports each answer as it arrives. */
internal suspend fun searchSources(
    query: String,
    targets: List<SearchTarget>,
    errorMessage: (Throwable) -> String,
    onFinished: (GlobalSearchResult) -> Unit,
) = coroutineScope {
    targets.map { target ->
        async {
            val finished = try {
                val novels = target.source.searchNovels(query, 1, emptyList())
                target.pending().copy(novels = renderableNovels(novels), isLoading = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                runCatching { Log.w(TAG, "Search failed [pkg=${target.packageName}]", e) }
                target.pending().copy(isLoading = false, error = errorMessage(e))
            }
            onFinished(finished)
        }
    }.awaitAll()
}

/**
 * A source with rotted selectors can answer with blank entries: invisible cards
 * that still count as results. Keeps only novels that can be drawn and opened,
 * once per address (the row's list key).
 */
internal fun renderableNovels(novels: List<Novel>): List<Novel> =
    novels.filter { it.url.isNotBlank() && it.title.isNotBlank() }.distinctBy { it.url }

/**
 * Puts [finished] after the sources that already answered and before the ones
 * still loading, so a new answer never moves the results already on screen.
 */
internal fun withFinishedSource(
    results: List<GlobalSearchResult>,
    finished: GlobalSearchResult,
): List<GlobalSearchResult> {
    if (results.none { it.packageName == finished.packageName }) return results
    val (loading, answered) = results.filterNot { it.packageName == finished.packageName }.partition { it.isLoading }
    return answered + finished + loading
}

/** "No results" may be said only about a query that was sent and has been answered. */
internal fun searchFoundNothing(query: String, submittedQuery: String?, isSearching: Boolean): Boolean =
    !isSearching && submittedQuery != null && query.trim() == submittedQuery

/**
 * Orders global-search source groups so the useful ones surface first:
 * sources with results (most relevant on top), then the ones still loading,
 * then empty sources, and failures last. Relevance within the results bucket
 * is how many titles actually contain the query (a source can answer a search
 * with unrelated "popular" filler), with total count as the tiebreaker.
 */
internal fun sortGlobalSearchResults(
    results: List<GlobalSearchResult>,
    query: String,
): List<GlobalSearchResult> {
    val q = query.trim()
    fun bucket(r: GlobalSearchResult): Int = when {
        r.novels.isNotEmpty() -> 0
        r.isLoading -> 1
        r.error == null -> 2
        else -> 3
    }

    fun matchCount(r: GlobalSearchResult): Int =
        if (q.isEmpty()) 0 else r.novels.count { it.title.contains(q, ignoreCase = true) }

    return results.sortedWith(
        compareBy<GlobalSearchResult> { bucket(it) }
            .thenByDescending { matchCount(it) }
            .thenByDescending { it.novels.size }
            .thenBy { it.sourceName.lowercase() },
    )
}

/** The "with results" tab: only sources that actually returned novels. */
internal fun withResultsOnly(results: List<GlobalSearchResult>): List<GlobalSearchResult> =
    results.filter { it.novels.isNotEmpty() }

/** Whether the search bar currently holds the query whose results are on screen. */
internal fun queryMatchesSubmission(query: String, submittedQuery: String?): Boolean =
    submittedQuery != null && query.trim() == submittedQuery

/** What a tab of [GlobalSearchScreen] shows once a query has been submitted. */
internal sealed interface GlobalSearchTabContent {
    data object NoResults : GlobalSearchTabContent
    data class ListContent(val results: List<GlobalSearchResult>, val searching: Boolean) : GlobalSearchTabContent
}

/**
 * Decides what one tab of global search shows. A source that failed or was blocked never turns
 * into "No results found": on the "With results" tab, when nothing succeeded with hits, failed
 * sources are listed with their error instead of claiming there were no results.
 */
internal fun resolveGlobalSearchTab(
    tabResults: List<GlobalSearchResult>,
    allResults: List<GlobalSearchResult>,
    withResultsTab: Boolean,
    searching: Boolean,
): GlobalSearchTabContent {
    if (searching) return GlobalSearchTabContent.ListContent(tabResults, searching = true)
    if (tabResults.isNotEmpty()) return GlobalSearchTabContent.ListContent(tabResults, searching = false)
    if (withResultsTab) {
        val failed = allResults.filter { it.error != null }
        if (failed.isNotEmpty()) return GlobalSearchTabContent.ListContent(failed, searching = false)
    }
    return GlobalSearchTabContent.NoResults
}
