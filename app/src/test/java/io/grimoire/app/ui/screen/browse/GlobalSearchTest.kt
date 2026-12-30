package io.grimoire.app.ui.screen.browse

import io.grimoire.api.model.filter.Filter
import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.source.feature.SearchSource
import io.grimoire.app.data.preferences.Preference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class GlobalSearchTest {
    private val saved = MutableSharedFlow<Set<String>>(replay = 1)
    private val pins = object : Preference<Set<String>> {
        override fun key() = "browse_pinned_sources"
        override fun defaultValue() = emptySet<String>()
        override fun changes() = saved
        override suspend fun set(value: Set<String>) = saved.emit(value)
    }
    private val requests = mutableListOf<String>()

    private fun target(pkg: String) = SearchTarget(pkg, pkg, object : SearchSource {
        override val name = pkg
        override val lang = Language.EN
        override suspend fun getNovelDetails(novel: Novel) = novel
        override suspend fun searchNovels(query: String, page: Int, filters: List<Filter<*>>): List<Novel> {
            requests += "$pkg: $query"
            return emptyList()
        }
    })

    private fun TestScope.search(awaitReady: suspend () -> Unit = {}) = GlobalSearch(
        backgroundScope, pins, awaitReady, { listOf(target("one"), target("two")) }, { throw AssertionError(it) },
    )

    @Test fun waitsForSavedPinsBeforeSendingTitle() = runTest {
        val search = search()
        search.setQuery("Harbor")
        search.submitSearch(pinnedOnly = true)
        runCurrent()
        assertEquals("Harbor", search.submittedQuery.value)
        assertEquals(emptyList<String>(), requests)
        pins.set(setOf("one"))
        runCurrent()
        assertEquals(listOf("one: Harbor"), requests)
    }

    @Test fun aColdSubmissionWaitsForTheScanAndOnlyWidensOnRequest() = runTest {
        val ready = CompletableDeferred<Unit>()
        val search = search { ready.await() }
        search.setQuery("Harbor")
        search.submitSearch(pinnedOnly = false)
        pins.set(setOf("one"))
        runCurrent()
        search.extendSearchToAllSources()
        runCurrent()
        assertEquals(emptyList<String>(), requests)
        ready.complete(Unit)
        runCurrent()
        assertEquals(listOf("one: Harbor"), requests)
        search.extendSearchToAllSources()
        runCurrent()
        assertEquals(listOf("one: Harbor", "two: Harbor"), requests)
    }

    @Test fun clearingWhileLoadingSendsNothing() = runTest {
        val search = search()
        search.setQuery("Harbor")
        search.submitSearch(pinnedOnly = true)
        runCurrent()
        search.clearSearch()
        pins.set(emptySet())
        runCurrent()
        assertEquals(emptyList<String>(), requests)
    }

    @Test fun noPinsSearchesAllSourcesOnce() = runTest {
        val search = search()
        search.setQuery("Harbor")
        search.submitSearch(pinnedOnly = true)
        runCurrent()
        pins.set(emptySet())
        runCurrent()
        assertEquals(listOf("one: Harbor", "two: Harbor"), requests)
    }

    @Test fun onlyTheLatestSubmissionSurvivesLoading() = runTest {
        val search = search()
        for (title in listOf("First", "Second", "Third")) {
            search.setQuery(title)
            search.submitSearch(pinnedOnly = true)
            runCurrent()
            if (title == "First") search.clearSearch()
        }
        pins.set(setOf("two"))
        runCurrent()
        pins.set(setOf("one"))
        runCurrent()
        assertEquals(listOf("two: Third"), requests)
    }
}
