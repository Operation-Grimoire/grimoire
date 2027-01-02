package io.grimoire.app.ui.screen.browse

import androidx.lifecycle.SavedStateHandle
import io.grimoire.api.model.filter.Filter
import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.source.feature.SearchSource
import io.grimoire.app.data.preferences.Preference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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

    @Test fun unsearchablePinsStayEmptyOnPinnedUntilUserOpensWiderTab() = runTest {
        val search = search()
        pins.set(setOf("not-searchable"))
        search.setQuery("Dracula")
        search.submitSearch(pinnedOnly = true)
        runCurrent()
        // Never leak the query to unselected sources while on the Pinned tab.
        assertEquals(emptyList<String>(), requests)
        assertFalse(search.searchedAllSources.value)
        assertFalse(search.isSearching.value)

        // Explicitly switching to a wider tab extends the empty pinned search.
        search.selectTab(SearchTab.ALL)
        runCurrent()
        assertEquals(listOf("one: Dracula", "two: Dracula"), requests)
        assertTrue(search.searchedAllSources.value)
        assertFalse(search.isSearching.value)
    }

    @Test fun attachEntrySeedsOncePerEntryAndPreservesEditsAndTabOnLiveReturn() = runTest {
        val search = search()
        pins.set(setOf("one"))
        val entryState = SavedStateHandle()

        // Initial seed from a book or series entry searches pinned sources only on the Pinned tab.
        search.attachEntry("entry-1", entryState, "Series A", allowDraftSave = true)
        runCurrent()
        assertEquals(listOf("one: Series A"), requests)
        assertEquals(SearchTab.PINNED, search.selectedTab.value)
        assertFalse(search.searchedAllSources.value)

        // Reader edits to Series B and explicitly widens to All.
        search.updateDraft("Series B", entryState, allowDraftSave = true)
        search.submitSearch(pinnedOnly = true)
        runCurrent()
        search.selectTab(SearchTab.ALL)
        runCurrent()
        assertEquals(listOf("one: Series A", "one: Series B", "two: Series B"), requests)
        assertEquals(SearchTab.ALL, search.selectedTab.value)

        // Returning from a result re-runs the entry effect: must NOT re-seed Series A or change tab.
        search.attachEntry("entry-1", entryState, "Series A", allowDraftSave = true)
        runCurrent()
        assertEquals("Series B", search.submittedQuery.value)
        assertEquals(SearchTab.ALL, search.selectedTab.value)
        assertEquals(listOf("one: Series A", "one: Series B", "two: Series B"), requests)

        // A brand-new navigation entry seeds fresh on Pinned and never auto-widens to All.
        search.attachEntry("entry-2", SavedStateHandle(), "Series A", allowDraftSave = true)
        runCurrent()
        assertEquals("Series A", search.submittedQuery.value)
        assertEquals(SearchTab.PINNED, search.selectedTab.value)
        assertFalse(search.searchedAllSources.value)
        assertEquals(listOf("one: Series A", "one: Series B", "two: Series B", "one: Series A"), requests)
    }

    @Test fun processRestorationUsesSavedFlagToSkipReseedRestoresOrdinaryDraftAndLeavesPrivateBlank() = runTest {
        pins.set(setOf("one"))

        // Ordinary seeded search edited before Android kills the process.
        val firstOrdinary = search()
        val ordinaryHandle = SavedStateHandle()
        firstOrdinary.attachEntry("entry-ordinary", ordinaryHandle, "Series A", allowDraftSave = true)
        runCurrent()
        firstOrdinary.updateDraft("Series B", ordinaryHandle, allowDraftSave = true)
        assertEquals(listOf("one: Series A"), requests)

        // Simulate Android process death: brand-new GlobalSearch with restored SavedStateHandle copy.
        val restoredOrdinaryHandle = SavedStateHandle(ordinaryHandle.keys().associateWith { ordinaryHandle.get<Any?>(it) })
        val restoredOrdinary = search()
        restoredOrdinary.attachEntry("entry-ordinary", restoredOrdinaryHandle, "Series A", allowDraftSave = true)
        runCurrent()
        assertEquals(listOf("one: Series A"), requests)
        assertNull(restoredOrdinary.submittedQuery.value)
        assertEquals("Series B", restoredOrdinary.searchQuery.value)

        // Private seeded search edited before Android kills the process must restore blank and never re-seed.
        val firstPrivate = search()
        val privateHandle = SavedStateHandle()
        firstPrivate.attachEntry("entry-private", privateHandle, "Hidden Seed", allowDraftSave = false)
        runCurrent()
        firstPrivate.updateDraft("Secret Edit", privateHandle, allowDraftSave = false)
        assertFalse(KEY_GLOBAL_SEARCH_DRAFT in privateHandle.keys())
        assertEquals(listOf("one: Series A", "one: Hidden Seed"), requests)

        val restoredPrivateHandle = SavedStateHandle(privateHandle.keys().associateWith { privateHandle.get<Any?>(it) })
        val restoredPrivate = search()
        restoredPrivate.attachEntry("entry-private", restoredPrivateHandle, "Hidden Seed", allowDraftSave = false)
        runCurrent()
        assertEquals(listOf("one: Series A", "one: Hidden Seed"), requests)
        assertNull(restoredPrivate.submittedQuery.value)
        assertEquals("", restoredPrivate.searchQuery.value)
    }

    private fun scriptedTarget(
        pkg: String,
        handler: suspend (query: String, attempt: Int) -> List<Novel>,
    ): SearchTarget {
        var attempts = 0
        return SearchTarget(pkg, pkg, object : SearchSource {
            override val name = pkg
            override val lang = Language.EN
            override suspend fun getNovelDetails(novel: Novel) = novel
            override suspend fun searchNovels(query: String, page: Int, filters: List<Filter<*>>): List<Novel> {
                val n = ++attempts
                requests += "$pkg#$n: $query"
                return handler(query, n)
            }
        })
    }

    private fun novel(url: String, title: String) = Novel(url = url, title = title, language = Language.EN)

    @Test fun retryingFailedSourceSucceedsWithoutDisturbingLoadedOrRunningSources() = runTest {
        val slowGate = CompletableDeferred<List<Novel>>()
        val retryGate = CompletableDeferred<List<Novel>>()
        val targets = listOf(
            scriptedTarget("loaded") { _, _ -> listOf(novel("/loaded", "Glass Harbor")) },
            scriptedTarget("slow") { _, _ -> slowGate.await() },
            scriptedTarget("flaky") { _, attempt ->
                if (attempt == 1) throw RuntimeException("timeout")
                retryGate.await()
            },
        )
        val search = GlobalSearch(backgroundScope, pins, {}, { targets }, { "Timed out" })
        pins.set(emptySet())
        search.setQuery("Harbor")
        search.submitSearch(pinnedOnly = false)
        runCurrent()

        assertTrue(search.isSearching.value)
        assertEquals(1, search.searchResults.value.first { it.packageName == "loaded" }.novels.size)
        assertEquals("Timed out", search.searchResults.value.first { it.packageName == "flaky" }.error)
        assertTrue(search.searchResults.value.first { it.packageName == "slow" }.isLoading)

        search.retrySource("flaky")
        runCurrent()

        // Only flaky was asked again; loaded keeps its results and slow keeps running.
        assertEquals(listOf("loaded#1: Harbor", "slow#1: Harbor", "flaky#1: Harbor", "flaky#2: Harbor"), requests)
        assertEquals(1, search.searchResults.value.first { it.packageName == "loaded" }.novels.size)
        assertTrue(search.searchResults.value.first { it.packageName == "slow" }.isLoading)
        assertTrue(search.searchResults.value.first { it.packageName == "flaky" }.isLoading)

        retryGate.complete(listOf(novel("/flaky", "Harbor Light")))
        runCurrent()
        assertEquals(listOf("Harbor Light"), search.searchResults.value.first { it.packageName == "flaky" }.novels.map { it.title })
        assertNull(search.searchResults.value.first { it.packageName == "flaky" }.error)
        assertTrue(search.isSearching.value)

        slowGate.complete(listOf(novel("/slow", "Harbor Fog")))
        runCurrent()
        assertFalse(search.isSearching.value)
        assertEquals(listOf("Harbor Fog"), search.searchResults.value.first { it.packageName == "slow" }.novels.map { it.title })
    }

    @Test fun retryingFailedSourceThatFailsAgainRestoresErrorAndAllowsAnotherRetry() = runTest {
        val targets = listOf(
            scriptedTarget("flaky") { _, attempt ->
                if (attempt <= 2) throw RuntimeException("fail-$attempt")
                listOf(novel("/ok", "Harbor Recovered"))
            },
        )
        val search = GlobalSearch(backgroundScope, pins, {}, { targets }, { it.message.orEmpty() })
        pins.set(emptySet())
        search.setQuery("Harbor")
        search.submitSearch(pinnedOnly = false)
        runCurrent()
        assertEquals("fail-1", search.searchResults.value.single().error)

        search.retrySource("flaky")
        runCurrent()
        assertEquals("fail-2", search.searchResults.value.single().error)
        assertFalse(search.isSearching.value)

        search.retrySource("flaky")
        runCurrent()
        assertNull(search.searchResults.value.single().error)
        assertEquals(listOf("Harbor Recovered"), search.searchResults.value.single().novels.map { it.title })
        assertFalse(search.isSearching.value)
    }

    @Test fun doubleTappingRetryStartsOnlyOneRequest() = runTest {
        val retryGate = CompletableDeferred<List<Novel>>()
        val targets = listOf(
            scriptedTarget("flaky") { _, attempt ->
                if (attempt == 1) throw RuntimeException("timeout")
                retryGate.await()
            },
        )
        val search = GlobalSearch(backgroundScope, pins, {}, { targets }, { "Timed out" })
        pins.set(emptySet())
        search.setQuery("Harbor")
        search.submitSearch(pinnedOnly = false)
        runCurrent()

        search.retrySource("flaky")
        search.retrySource("flaky")
        runCurrent()
        search.retrySource("flaky")
        runCurrent()

        assertEquals(listOf("flaky#1: Harbor", "flaky#2: Harbor"), requests)
        retryGate.complete(emptyList())
        runCurrent()
        assertFalse(search.isSearching.value)
    }

    @Test fun newSearchOrClearDuringRetryCancelsAndIgnoresLateAnswers() = runTest {
        val staleGate = CompletableDeferred<List<Novel>>()
        val freshGate = CompletableDeferred<List<Novel>>()
        val targets = listOf(
            scriptedTarget("flaky") { query, attempt ->
                when {
                    query == "Old" && attempt == 1 -> throw RuntimeException("timeout")
                    query == "Old" -> withContext(NonCancellable) { staleGate.await() }
                    else -> freshGate.await()
                }
            },
        )
        val search = GlobalSearch(backgroundScope, pins, {}, { targets }, { "Timed out" })
        pins.set(emptySet())
        search.setQuery("Old")
        search.submitSearch(pinnedOnly = false)
        runCurrent()

        search.retrySource("flaky")
        runCurrent()
        assertTrue(search.isSearching.value)

        // Start a brand-new search while the old retry is still in flight.
        search.setQuery("New")
        search.submitSearch(pinnedOnly = false)
        runCurrent()

        // A late answer from the old retry must not land in the new search or stop its spinner.
        staleGate.complete(listOf(novel("/old", "Old Stale Book")))
        runCurrent()
        assertTrue(search.isSearching.value)
        assertTrue(search.searchResults.value.single().isLoading)
        assertEquals(emptyList<Novel>(), search.searchResults.value.single().novels)

        freshGate.complete(listOf(novel("/new", "New Fresh Book")))
        runCurrent()
        assertFalse(search.isSearching.value)
        assertEquals(listOf("New Fresh Book"), search.searchResults.value.single().novels.map { it.title })

        // Clearing during a retry also stops it cleanly.
        val clearGate = CompletableDeferred<List<Novel>>()
        val clearTargets = listOf(
            scriptedTarget("clearable") { _, attempt ->
                if (attempt == 1) throw RuntimeException("timeout")
                withContext(NonCancellable) { clearGate.await() }
            },
        )
        val clearedSearch = GlobalSearch(backgroundScope, pins, {}, { clearTargets }, { "Timed out" })
        clearedSearch.setQuery("CancelMe")
        clearedSearch.submitSearch(pinnedOnly = false)
        runCurrent()
        clearedSearch.retrySource("clearable")
        runCurrent()
        clearedSearch.clearSearch()
        runCurrent()
        clearGate.complete(listOf(novel("/late", "Late Book")))
        runCurrent()
        assertFalse(clearedSearch.isSearching.value)
        assertEquals(emptyList<GlobalSearchResult>(), clearedSearch.searchResults.value)
    }

    /** On the main thread a retry can end within its own cancel, and then takes itself out of the list of retries. */
    @Test fun aNewSearchOrClearStopsSeveralRetriesThatEndAtOnce() {
        for (stop in listOf<(GlobalSearch) -> Unit>({ it.submitSearch(pinnedOnly = false) }, { it.clearSearch() }, { it.setQuery("") })) {
            val scope = CoroutineScope(Job() + Dispatchers.Unconfined)
            var ended = 0
            val targets = listOf("one", "two", "three").map { pkg ->
                scriptedTarget(pkg) { _, attempt ->
                    if (attempt == 1) throw RuntimeException("timeout")
                    if (attempt > 2) emptyList() else try {
                        awaitCancellation()
                    } finally {
                        ended++
                    }
                }
            }
            saved.tryEmit(emptySet())
            val search = GlobalSearch(scope, pins, {}, { targets }, { "Timed out" })
            search.setQuery("Harbor")
            search.submitSearch(pinnedOnly = false)
            assertEquals(3, search.searchResults.value.count { it.error != null })
            for (target in targets) search.retrySource(target.packageName)
            assertEquals(3, search.searchResults.value.count { it.isLoading })

            stop(search)
            assertEquals(3, ended)
            assertFalse(search.isSearching.value)
            assertTrue(search.searchResults.value.none { it.isLoading || it.error != null })
            scope.cancel()
        }
    }
}
