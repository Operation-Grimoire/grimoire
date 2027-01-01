package io.grimoire.app.ui.screen.browse

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.network.CloudflareException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class SourceBrowsePagerTest {
    private val asked = mutableListOf<Int>()

    private fun novels(vararg names: String) = names.map { Novel(url = "/$it", title = it, language = Language.EN) }

    private fun TestScope.pager(request: () -> SourcePageRequest) = SourceBrowsePager(
        scope = CoroutineScope(backgroundScope.coroutineContext + UnconfinedTestDispatcher(testScheduler)),
        errorMessage = { failure, page -> "${failure.javaClass.simpleName} on $page" },
        request = request,
    )

    private fun TestScope.fetching(fetch: suspend (Int) -> List<Novel>) =
        pager { SourcePageRequest.Fetch { asked += it; fetch(it) } }

    private val SourceBrowsePager.titles get() = novels.value.map { it.title }

    @Test fun `a failed next page keeps the list and is asked for again only by retry`() = runTest {
        var broken = true
        val pager = fetching {
            when {
                it == 1 -> novels("a")
                broken -> throw IOException()
                else -> novels("page $it")
            }
        }
        pager.reload()
        pager.loadMore()
        assertEquals("IOException on 2", pager.loadMoreError.value)
        assertNull(pager.error.value)
        assertFalse(pager.isLoadingMore.value)
        assertEquals(listOf("a"), pager.titles)

        // Scrolling does not ask again on its own.
        pager.loadMore()
        assertEquals(listOf(1, 2), asked)

        // A retry that fails too still wants the same page.
        pager.retry()
        assertEquals(listOf(1, 2, 2), asked)
        assertEquals(listOf("a"), pager.titles)

        broken = false
        pager.retry()
        assertNull(pager.loadMoreError.value)
        assertEquals(listOf("a", "page 2"), pager.titles)
        pager.loadMore()
        assertEquals(listOf(1, 2, 2, 2, 3), asked)
        assertEquals(listOf("a", "page 2", "page 3"), pager.titles)
    }

    @Test fun `a Cloudflare challenge on the next page keeps the list`() = runTest {
        val pager = fetching { if (it == 1) novels("a") else throw CloudflareException("https://example.test") }
        pager.reload()
        pager.loadMore()
        assertEquals("CloudflareException on 2", pager.loadMoreError.value)
        assertTrue(pager.cloudflareBlocked.value)
        assertNull(pager.error.value)
        assertEquals(listOf("a"), pager.titles)
    }

    @Test fun `a failed first page starts over on retry`() = runTest {
        var failure: Exception? = IOException()
        val pager = fetching { failure?.let { e -> throw e } ?: novels("a") }
        pager.reload()
        assertEquals("IOException on 1", pager.error.value)
        assertNull(pager.loadMoreError.value)
        assertFalse(pager.isLoading.value)

        // The screen has its own message for a challenge, so there is no error text.
        failure = CloudflareException("https://example.test")
        pager.retry()
        assertTrue(pager.cloudflareBlocked.value)
        assertNull(pager.error.value)

        failure = null
        pager.retry()
        assertFalse(pager.cloudflareBlocked.value)
        assertEquals(listOf("a"), pager.titles)
        assertEquals(listOf(1, 1, 1), asked)
    }

    @Test fun `a page with nothing new ends the list`() = runTest {
        val pager = fetching { novels("a", "a") }
        pager.reload()
        assertTrue(pager.hasMore.value)
        pager.loadMore()
        pager.loadMore()
        assertEquals(listOf("a"), pager.titles)
        assertFalse(pager.hasMore.value)
        assertEquals(listOf(1, 2), asked)
    }

    @Test fun `a source that answers after a reload is ignored`() = runTest {
        val late = CompletableDeferred<List<Novel>>()
        var slow = true
        val pager = fetching { if (slow) withContext(NonCancellable) { late.await() } else novels("new") }
        pager.reload()
        assertTrue(pager.isLoading.value)
        slow = false
        pager.reload()
        late.complete(novels("old"))
        assertEquals(listOf("new"), pager.titles)
        assertFalse(pager.isLoading.value)
    }

    @Test fun `an empty search clears the list and an unusable source says why`() = runTest {
        var next: SourcePageRequest = SourcePageRequest.Fetch { novels("a") }
        val pager = pager { next }
        pager.reload()
        assertTrue(pager.hasLoaded.value)

        next = SourcePageRequest.Nothing
        pager.reload()
        assertTrue(pager.novels.value.isEmpty())
        assertFalse(pager.hasLoaded.value)
        assertFalse(pager.hasMore.value)

        next = SourcePageRequest.Unavailable("gone")
        pager.reload()
        assertEquals("gone", pager.error.value)
        assertFalse(pager.isLoading.value)
    }

    @Test fun `pagination and retry keep using the submitted query after the draft changes`() = runTest {
        var submitted: String? = "Harbor"
        @Suppress("UNUSED_VALUE")
        var draft = "Harbor"
        var failPageTwo = true
        val sent = mutableListOf<Pair<String, Int>>()
        val pager = pager {
            val q = submittedSearchPageQuery(submitted, hasActiveFilters = false)
            if (q == null) SourcePageRequest.Nothing
            else SourcePageRequest.Fetch { page ->
                sent += q to page
                if (page == 2 && failPageTwo) throw IOException()
                novels("$q-$page")
            }
        }

        pager.reload()
        // User types a new draft without submitting; pagination and retry must still ask for "Harbor".
        draft = "Unsubmitted Draft"
        assertEquals("Unsubmitted Draft", draft)
        pager.loadMore()
        failPageTwo = false
        pager.retry()
        assertEquals(listOf("Harbor" to 1, "Harbor" to 2, "Harbor" to 2), sent)
        assertEquals(listOf("Harbor-1", "Harbor-2"), pager.titles)

        // Submitting a new search switches subsequent requests to the new submitted value.
        submitted = "Dracula"
        pager.reload()
        assertEquals(listOf("Harbor" to 1, "Harbor" to 2, "Harbor" to 2, "Dracula" to 1), sent)
    }
}
