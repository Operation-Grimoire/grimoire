package io.grimoire.app.ui.screen.browse

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Novel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test

class GlobalSearchProjectionTest {

    private fun novel(title: String) = Novel(url = "/$title", title = title, language = Language.EN)

    private fun result(
        name: String,
        novels: List<Novel> = emptyList(),
        loading: Boolean = false,
        error: String? = null,
    ) = GlobalSearchResult(
        sourceName = name,
        packageName = "pkg.$name",
        sourceId = name.hashCode().toLong(),
        novels = novels,
        isLoading = loading,
        error = error,
    )

    @Test
    fun `results first, then loading, then empty, then errors`() {
        val sorted = sortGlobalSearchResults(
            listOf(
                result("empty"),
                result("failed", error = "boom"),
                result("loading", loading = true),
                result("hits", novels = listOf(novel("Sword God"))),
            ),
            query = "sword",
        )
        assertEquals(listOf("hits", "loading", "empty", "failed"), sorted.map { it.sourceName })
    }

    @Test
    fun `within results, more query matches rank higher than more filler`() {
        val sorted = sortGlobalSearchResults(
            listOf(
                result("filler", novels = List(10) { novel("Unrelated $it") }),
                result("relevant", novels = listOf(novel("Sword God"), novel("Sword Saint"))),
            ),
            query = "sword",
        )
        assertEquals(listOf("relevant", "filler"), sorted.map { it.sourceName })
    }

    @Test
    fun `equal matches fall back to total count then name`() {
        val sorted = sortGlobalSearchResults(
            listOf(
                result("b", novels = listOf(novel("Sword 1"))),
                result("a", novels = listOf(novel("Sword 1"), novel("Other"))),
            ),
            query = "sword",
        )
        assertEquals(listOf("a", "b"), sorted.map { it.sourceName })
    }

    @Test
    fun `withResultsOnly drops loading, empty, and failed sources`() {
        val filtered = withResultsOnly(
            listOf(
                result("hits", novels = listOf(novel("x"))),
                result("loading", loading = true),
                result("empty"),
                result("failed", error = "boom"),
            ),
        )
        assertEquals(listOf("hits"), filtered.map { it.sourceName })
    }

    @Test
    fun `an answer goes below earlier answers and above sources still loading`() {
        val results = listOf(
            result("first", novels = listOf(novel("A"))),
            result("slow", loading = true),
            result("second", loading = true),
        )
        val updated = withFinishedSource(results, result("second", novels = listOf(novel("B"))))
        assertEquals(listOf("first", "second", "slow"), updated.map { it.sourceName })
        assertFalse(updated[1].isLoading)
    }

    @Test
    fun `an answer to an older search is ignored`() {
        val results = listOf(result("current", loading = true))
        assertEquals(results, withFinishedSource(results, result("gone")))
    }

    @Test
    fun `blank and repeated novels are dropped`() {
        val kept = renderableNovels(
            listOf(novel("A"), novel("A"), novel("B").copy(title = " "), novel("C").copy(url = "")),
        )
        assertEquals(listOf("A"), kept.map { it.title })
    }

    @Test
    fun `no results is said only about the search that was sent`() {
        assertTrue(searchFoundNothing("sword ", submittedQuery = "sword", isSearching = false))
        assertFalse(searchFoundNothing("sword", submittedQuery = null, isSearching = false))
        assertFalse(searchFoundNothing("swords", submittedQuery = "sword", isSearching = false))
        assertFalse(searchFoundNothing("sword", submittedQuery = "sword", isSearching = true))
        assertTrue(queryMatchesSubmission(" sword ", "sword"))
        assertFalse(queryMatchesSubmission("swords", "sword"))
        assertFalse(queryMatchesSubmission("sword", null))
    }

    @Test
    fun `failed or blocked sources never turn into no results found`() {
        val failed = result("libgen", error = "This took too long. Try again.")
        val empty = result("other")
        assertEquals(
            GlobalSearchTabContent.ListContent(listOf(failed), searching = false),
            resolveGlobalSearchTab(
                tabResults = emptyList(),
                allResults = listOf(empty, failed),
                withResultsTab = true,
                searching = false,
            ),
        )
        assertEquals(
            GlobalSearchTabContent.ListContent(emptyList(), searching = true),
            resolveGlobalSearchTab(
                tabResults = emptyList(),
                allResults = listOf(empty),
                withResultsTab = true,
                searching = true,
            ),
        )
        assertEquals(
            GlobalSearchTabContent.NoResults,
            resolveGlobalSearchTab(
                tabResults = emptyList(),
                allResults = listOf(empty),
                withResultsTab = true,
                searching = false,
            ),
        )
    }
}
