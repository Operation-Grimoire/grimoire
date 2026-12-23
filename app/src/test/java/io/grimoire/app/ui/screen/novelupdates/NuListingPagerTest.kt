package io.grimoire.app.ui.screen.novelupdates

import io.grimoire.app.data.novelupdates.NuListingPage
import io.grimoire.app.data.novelupdates.NuSearchResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class NuListingPagerTest {

    private val asked = mutableListOf<Int>()

    private fun page(vararg names: String, hasNext: Boolean = true) = NuListingPage(
        results = names.map { NuSearchResult(title = it, slug = it, url = "https://example.test/$it") },
        hasNext = hasNext,
    )

    private fun TestScope.pager(fetch: suspend (Int) -> NuListingPage) = NuListingPager(
        scope = CoroutineScope(backgroundScope.coroutineContext + UnconfinedTestDispatcher(testScheduler)),
        errorMessage = { "failed" },
        fetch = { asked += it; fetch(it) },
    )

    @Test
    fun `a failed next page keeps the results and waits for retry`() = runTest {
        var broken = true
        val pager = pager { if (it == 1) page("a") else if (broken) throw IOException() else page("b", hasNext = false) }
        pager.reload()
        pager.loadMore()
        assertEquals("failed", pager.loadMoreError.value)
        assertNull(pager.error.value)
        assertEquals(listOf("a"), pager.results.value.map { it.title })

        // Scrolling does not ask again on its own.
        pager.loadMore()
        assertEquals(listOf(1, 2), asked)

        broken = false
        pager.retry()
        assertNull(pager.loadMoreError.value)
        assertEquals(listOf("a", "b"), pager.results.value.map { it.title })
        assertFalse(pager.hasMore.value)
        assertEquals(listOf(1, 2, 2), asked)
    }

    @Test
    fun `a failed first page starts over on retry`() = runTest {
        var broken = true
        val pager = pager { if (broken) throw IOException() else page("a") }
        pager.reload()
        assertEquals("failed", pager.error.value)
        assertFalse(pager.isLoading.value)

        broken = false
        pager.retry()
        assertNull(pager.error.value)
        assertEquals(listOf("a"), pager.results.value.map { it.title })
    }

    @Test
    fun `a repeated last page ends the listing`() = runTest {
        val pager = pager { page("a") }
        pager.reload()
        pager.loadMore()
        assertEquals(listOf("a"), pager.results.value.map { it.title })
        assertFalse(pager.hasMore.value)
    }

    @Test
    fun `a reload drops the page still loading`() = runTest {
        var hang = true
        val pager = pager { if (hang) awaitCancellation() else page("new") }
        pager.reload()
        assertTrue(pager.isLoading.value)

        hang = false
        pager.reload()
        assertEquals(listOf("new"), pager.results.value.map { it.title })
        assertFalse(pager.isLoading.value)
        assertNull(pager.error.value)
    }
}
