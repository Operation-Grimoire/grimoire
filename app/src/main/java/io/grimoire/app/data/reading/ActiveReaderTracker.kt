package io.grimoire.app.data.reading

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * A deferred remote progress reconciliation emitted once an active chapter closes. When [reset] is true, a remote tombstone cleared the chapter
 * state while the chapter was open and its local progress/checkpoint should be cleared if no
 * newer stored state replaced it.
 */
data class DeferredChapterRelease(
    val chapterId: Long,
    val reset: Boolean = false,
)

/**
 * Tracks chapter rows currently open in the active reader so background sync does not
 * clobber an active chapter's live position or invalidate its checkpoint session mid-read.
 *
 * [deferIfActive] atomically checks active state and records a deferred update or tombstone
 * reset; once all active references for that chapter finish flushing and leave, [releasedDeferred] emits a [DeferredChapterRelease] so sync can
 * reconcile it.
 */
@Singleton
class ActiveReaderTracker @Inject constructor() {
    private val lock = Any()
    private val counts = HashMap<Long, Int>()
    private val books = HashMap<String, Int>()

    /** Covers the initial load and gaps while changing chapters, including a paused reader. */
    fun openBook(url: String) = synchronized(lock) { books[url] = (books[url] ?: 0) + 1 }

    fun closeBook(url: String) = synchronized(lock) {
        val remaining = (books[url] ?: 0) - 1
        if (remaining > 0) books[url] = remaining else books.remove(url)
        Unit
    }

    fun bookIsOpen(url: String): Boolean = readersOf(url) > 0

    /** How many readers have the book open, one that is only opening included. */
    fun readersOf(url: String): Int = synchronized(lock) { books[url] ?: 0 }
    private val deferred = HashMap<Long, Boolean>()
    private val _releasedDeferred = MutableSharedFlow<DeferredChapterRelease>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val releasedDeferred: SharedFlow<DeferredChapterRelease> = _releasedDeferred.asSharedFlow()

    fun enter(chapterId: Long) {
        synchronized(lock) {
            counts[chapterId] = (counts[chapterId] ?: 0) + 1
        }
    }

    /**
     * Atomically checks whether [chapterId] is currently active and, if so, registers a deferred
     * reconciliation ([reset] = true for a tombstone removal, false for a stored progress update).
     * A later call while active supersedes any earlier pending mode for that chapter.
     */
    fun deferIfActive(chapterId: Long, reset: Boolean = false): Boolean = synchronized(lock) {
        if ((counts[chapterId] ?: 0) <= 0) return false
        deferred[chapterId] = reset
        true
    }

    /** Always releases what was put off. A place set here since then waits to be sent, which the mirror respects. */
    fun leave(chapterId: Long) {
        val release = synchronized(lock) {
            val next = (counts[chapterId] ?: 0) - 1
            if (next <= 0) {
                counts.remove(chapterId)
                val reset = deferred.remove(chapterId)
                reset?.let { DeferredChapterRelease(chapterId, it) }
            } else {
                counts[chapterId] = next
                null
            }
        }
        if (release != null) _releasedDeferred.tryEmit(release)
    }

    fun isActive(chapterId: Long): Boolean = synchronized(lock) {
        (counts[chapterId] ?: 0) > 0
    }
}

/**
 * Coordinates [ActiveReaderTracker] membership across chapter switches and teardown so an
 * outgoing chapter stays protected until all pending position and checkpoint writes finish.
 */
internal class ActiveChapterGuard(
    private val tracker: ActiveReaderTracker,
    private val scope: CoroutineScope,
    private val awaitPendingWrites: suspend () -> Unit,
) {
    private val lock = Any()
    private var currentChapterId: Long? = null
    fun switchTo(nextChapterId: Long?) {
        val previous = synchronized(lock) {
            val prev = currentChapterId
            if (prev == nextChapterId) return
            currentChapterId = nextChapterId
            prev
        }
        if (nextChapterId != null) tracker.enter(nextChapterId)
        if (previous != null) {
            scope.launch {
                try {
                    awaitPendingWrites()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                } finally {
                    tracker.leave(previous)
                }
            }
        }
    }
}
