package io.grimoire.app.data.reading

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class QuietRetryTest {
    @Test fun `failures are retried ever more slowly and then left alone`() = runTest {
        val at = mutableListOf<Long>()
        lateinit var retry: QuietRetry
        retry = QuietRetry(this, listOf(10, 20)) { at += testScheduler.currentTime; retry.schedule() }
        retry.schedule()
        retry.schedule()
        advanceUntilIdle()
        assertEquals(listOf(10L, 30L), at)
    }

    @Test fun `success starts the delays over`() = runTest {
        var runs = 0
        val retry = QuietRetry(this, listOf(10)) { runs++ }
        retry.schedule(); advanceUntilIdle()
        retry.reset()
        retry.schedule(); advanceUntilIdle()
        assertEquals(2, runs)
    }

    @Test fun `nothing runs after a cancel`() = runTest {
        var runs = 0
        val retry = QuietRetry(this, listOf(10)) { runs++ }
        retry.schedule(); advanceTimeBy(5); retry.cancel(); advanceUntilIdle()
        assertEquals(0, runs)
    }
}
