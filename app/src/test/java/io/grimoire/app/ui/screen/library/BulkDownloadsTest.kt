package io.grimoire.app.ui.screen.library

import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.snapshots.Snapshot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BulkDownloadsTest {
    @Test fun rotatingDuringOneConfirmationLeavesEachLaterBatchToShowOnce() {
        val downloads = DownloadConfirmations { 0L }
        downloads.add(2)
        val showing = downloads.pending.value.first()
        downloads.add(2)
        downloads.add(5)
        assertEquals(showing, downloads.pending.value.first())
        downloads.finish(showing)
        val next = downloads.pending.value.first()
        downloads.finish(showing)
        assertEquals(listOf(2, 5), downloads.pending.value.map { it.count })
        downloads.finish(next)
        assertEquals(5, downloads.pending.value.single().count)
        downloads.finish(downloads.pending.value.single())
        assertEquals(emptyList<Any>(), downloads.pending.value)
    }

    @Test fun skippedBooksAreNotCounted() = runBlocking {
        val books = setOf(2L, 3L)
        suspend fun taken(vararg ids: Long) = bulkDownloads(ids.toSet(), inCloud = setOf(3L, 4L)) { it in books }
        assertEquals(setOf(1L, 3L, 4L), taken(1, 2, 3, 4))
        assertEquals(emptySet<Long>(), taken(2))
    }

    @Test fun secondQueuedConfirmationDoesNotDismissTheUndoThatInterruptedTheFirst() = runTest {
        val host = SnackbarHostState()
        val downloads = DownloadConfirmations { 0L }
        downloads.add(1)
        downloads.add(2)
        val first = launch { showBatch(host, downloads, downloads.pending.value.first(), "One") }
        yield()
        assertEquals("One", host.currentSnackbarData?.visuals?.message)
        (host.currentSnackbarData!!.visuals as DownloadSnackbar).shown = true
        // LibraryRemovalHost dismisses the visible message and offers Undo.
        val undo = async {
            host.currentSnackbarData?.dismiss()
            host.showSnackbar("Removed", actionLabel = "Undo")
        }
        first.join()
        assertEquals("Undo", host.currentSnackbarData?.visuals?.actionLabel)
        val second = launch { showBatch(host, downloads, downloads.pending.value.single(), "Two") }
        yield()
        assertEquals("Undo", host.currentSnackbarData?.visuals?.actionLabel)
        host.currentSnackbarData?.performAction()
        runCurrent()
        Snapshot.sendApplyNotifications() // A frame after Undo releases the host.
        runCurrent()
        assertEquals(SnackbarResult.ActionPerformed, undo.await())
        assertEquals("Two", host.currentSnackbarData?.visuals?.message)
        second.cancel()
    }

    @Test fun leavingWhileWaitingForAnotherSnackbarDoesNotConsumeAnUnseenBatch() = runBlocking {
        val host = SnackbarHostState()
        val downloads = DownloadConfirmations { 0L }
        downloads.add(3)
        val previous = launch { host.showSnackbar("First") }
        yield()
        val action = launch { host.showSnackbar("Added", actionLabel = "Open") }
        yield()
        // The batch waits its turn behind Added.
        val effect = launch { showBatch(host, downloads, downloads.pending.value.single(), "Three") }
        yield()
        host.currentSnackbarData?.dismiss()
        previous.join()
        assertEquals("Added", host.currentSnackbarData?.visuals?.message)
        effect.cancelAndJoin()
        action.cancel()
        assertEquals(listOf(3), downloads.pending.value.map { it.count })
    }

    @Test fun aLongRunOfIdenticalBatchesKeepsItsOrderAfterRotation() {
        val downloads = DownloadConfirmations { 0L }
        repeat(500) { downloads.add(2) }
        val original = downloads.pending.value
        for (batch in original) {
            assertEquals(batch, downloads.pending.value.first())
            downloads.finish(batch)
            downloads.finish(batch)
        }
        assertEquals(0, downloads.pending.value.size)
    }

    @Test fun rotatingAfterPlacementDoesNotRepeatTheConfirmation() = runBlocking {
        val host = SnackbarHostState()
        val downloads = DownloadConfirmations { 0L }
        downloads.add(3)
        val effect = launch { showBatch(host, downloads, downloads.pending.value.single(), "Three") }
        yield()
        (host.currentSnackbarData!!.visuals as DownloadSnackbar).shown = true
        effect.cancelAndJoin()
        assertEquals(0, downloads.pending.value.size)
    }

    @Test fun anOldBatchExpiresWithoutInterruptingAnAction() = runTest {
        val host = SnackbarHostState()
        val downloads = DownloadConfirmations { currentTime }
        downloads.add(1)
        val action = launch { host.showSnackbar("Added", actionLabel = "Open") }
        yield()
        showBatch(host, downloads, downloads.pending.value.single(), "One")
        assertEquals(30_000L, currentTime)
        assertEquals("Open", host.currentSnackbarData?.visuals?.actionLabel)
        assertEquals(0, downloads.pending.value.size)
        action.cancel()
    }

    @Test fun anExpiredBatchDoesNotAppearWhenThePhoneWakesAndUndoFinishes() = runTest {
        val host = SnackbarHostState()
        var asleep = 0L
        val downloads = DownloadConfirmations { currentTime + asleep }
        downloads.add(1)
        val action = async { host.showSnackbar("Removed", actionLabel = "Undo") }
        runCurrent()
        val effect = launch { showBatch(host, downloads, downloads.pending.value.single(), "One") }
        runCurrent()
        // Elapsed time includes sleep, while Main's posted timeout has not advanced.
        asleep = 60_000L
        host.currentSnackbarData!!.performAction()
        runCurrent()
        Snapshot.sendApplyNotifications()
        runCurrent()
        assertEquals(SnackbarResult.ActionPerformed, action.await())
        assertEquals(null, host.currentSnackbarData)
        assertEquals(0, downloads.pending.value.size)
        effect.join()
    }

    @Test fun returningBeforeExpiryShowsOnlyTheUnseenMessage() = runTest {
        val host = SnackbarHostState()
        val downloads = DownloadConfirmations { currentTime }
        downloads.add(1)
        downloads.add(1)
        val first = launch { showBatch(host, downloads, downloads.pending.value.first(), "One") }
        runCurrent()
        (host.currentSnackbarData!!.visuals as DownloadSnackbar).shown = true
        first.cancelAndJoin()
        val open = launch { host.showSnackbar("Added", actionLabel = "Open") }
        runCurrent()
        val waiting = launch { showBatch(host, downloads, downloads.pending.value.single(), "One") }
        runCurrent()
        waiting.cancelAndJoin()
        open.cancelAndJoin()
        testScheduler.advanceTimeBy(29_900)
        val back = launch { showBatch(host, downloads, downloads.pending.value.single(), "One") }
        runCurrent()
        val visible = host.currentSnackbarData!!.visuals as DownloadSnackbar
        visible.shown = true
        testScheduler.advanceTimeBy(200)
        assertEquals(visible, host.currentSnackbarData!!.visuals)
        back.cancelAndJoin()
        assertEquals(0, downloads.pending.value.size)
    }
}
