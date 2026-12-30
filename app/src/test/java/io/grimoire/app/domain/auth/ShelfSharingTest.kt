package io.grimoire.app.domain.auth

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** What a page shows when the shelves lock while another page covers it. */
@OptIn(ExperimentalCoroutinesApi::class)
class ShelfSharingTest {
    private val unlocked = MutableStateFlow(true)

    private fun TestScope.rows() = combine(flowOf(listOf("public", "private")), unlocked) { rows, open ->
        if (open) rows else rows - "private"
    }.stateIn(backgroundScope, whileShelvesVisible(unlocked), null)

    /** Opens the page, leaves it, locks after [lockAfter] and comes back after [backAfter]. */
    private fun shownAfter(lockAfter: Long, backAfter: Long, check: (List<String>?) -> Unit) = runTest {
        val rows = rows()
        val first = backgroundScope.launch { rows.collect {} }
        runCurrent()
        assertEquals(listOf("public", "private"), rows.value)
        first.cancel()
        advanceTimeBy(lockAfter)
        unlocked.value = false
        runCurrent()
        advanceTimeBy(backAfter)
        backgroundScope.launch { rows.collect {} }
        runCurrent()
        // Long enough for anything that is only late.
        advanceTimeBy(60_000)
        check(rows.value)
    }

    @Test fun `a page opened again soon after a lock loads its public rows`() =
        shownAfter(lockAfter = 1_000, backAfter = 1_000) { assertEquals(listOf("public"), it) }

    @Test fun `a page opened again later after a lock loads its public rows`() =
        shownAfter(lockAfter = 1_000, backAfter = 10_000) { assertEquals(listOf("public"), it) }

    @Test fun `a page left for long before the lock loads its public rows`() =
        shownAfter(lockAfter = 6_000, backAfter = 1_000) { assertEquals(listOf("public"), it) }

    @Test fun returningExactlyAtTheGracePeriodStillRestarts() =
        shownAfter(lockAfter = 1_000, backAfter = 4_000) { assertEquals(listOf("public"), it) }

    @Test fun lockingBeforeLeavingOrAfterReturningKeepsPublicRows() = runTest {
        val rows = rows()
        var page = backgroundScope.launch { rows.collect {} }
        runCurrent()
        for (beforeLeaving in listOf(true, false)) {
            unlocked.value = true
            runCurrent()
            assertEquals(listOf("public", "private"), rows.value)
            if (beforeLeaving) unlocked.value = false
            runCurrent()
            page.cancel()
            advanceTimeBy(500)
            page = backgroundScope.launch { rows.collect {} }
            runCurrent()
            if (!beforeLeaving) unlocked.value = false
            runCurrent()
            assertEquals(listOf("public"), rows.value)
        }
    }

    @Test fun repeatedLocksWhileAwayResetTheCacheAndRestartJustOnceVisible() = runTest {
        val rows = rows()
        val first = backgroundScope.launch { rows.collect {} }
        runCurrent()
        first.cancel()
        runCurrent()
        repeat(2) {
            unlocked.value = true
            runCurrent()
            unlocked.value = false
            runCurrent()
            assertEquals(null, rows.value)
        }
        backgroundScope.launch { rows.collect {} }
        runCurrent()
        assertEquals(listOf("public"), rows.value)
    }

    @Test fun `a page that stays open loads its public rows`() = runTest {
        val rows = rows()
        backgroundScope.launch { rows.collect {} }
        runCurrent()
        unlocked.value = false
        runCurrent()
        assertEquals(listOf("public"), rows.value)
    }
}
