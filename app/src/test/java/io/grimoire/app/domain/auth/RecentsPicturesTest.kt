package io.grimoire.app.domain.auth

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RecentsPicturesTest {
    @Test fun relockRetriesAMissedCommitWithoutAnotherComposition() = runTest {
        val pictures = RecentsPictures<String> { _, _ -> }
        pictures.created("main", showsBooks = true)
        pictures.sessionChanged(true)
        pictures.sessionChanged(false)
        val request = requireNotNull(pictures.frame.value)
        val callbacks = mutableListOf<() -> Unit>()
        val restore = launch {
            pictures.restore("main", request) { committed ->
                callbacks.add(committed)
                return@restore { callbacks.remove(committed) }
            }
        }
        testScheduler.runCurrent()
        // The first commit arrives without focus. Focus returns before Compose
        // sees the loss, so the effect never restarts and the page sits still.
        callbacks.removeAt(0)
        advanceTimeBy(1_000)
        assertFalse(pictures.enabled("main"))
        assertEquals(1, callbacks.size)
        callbacks.single().invoke()
        assertTrue(pictures.enabled("main"))
        advanceTimeBy(1_000)
        assertTrue(restore.isCompleted)
        assertTrue(callbacks.isEmpty())
    }

    @Test fun unlockingStopsRetriesAndRejectsTheOutstandingCommit() = runTest {
        val pictures = RecentsPictures<String> { _, _ -> }
        pictures.created("main", showsBooks = true)
        pictures.sessionChanged(false)
        val request = requireNotNull(pictures.frame.value)
        var pending: (() -> Unit)? = null
        val restore = launch {
            pictures.restore("main", request) { committed ->
                pending = committed
                return@restore { pending = null }
            }
        }
        testScheduler.runCurrent()
        val inFlight = requireNotNull(pending)
        pictures.sessionChanged(true)
        inFlight()
        advanceTimeBy(1_000)
        assertFalse(pictures.enabled("main"))
        assertTrue(restore.isCompleted)
        assertTrue(pending == null)
    }
}
