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
 * A deferred remote progress reconciliation emitted once an active chapter closes without
 * writing newer local progress. When [reset] is true, a remote tombstone cleared the chapter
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
 * reset; once all active references for that chapter finish flushing and leave without writing
 * newer local progress, [releasedDeferred] emits a [DeferredChapterRelease] so sync can
 * reconcile it.
 */
@Singleton
class ActiveReaderTracker @Inject constructor() {
    private val lock = Any()
    private val counts = HashMap<Long, Int>()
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

    fun leave(chapterId: Long, wroteLocalProgress: Boolean = false) {
        val release = synchronized(lock) {
            val next = (counts[chapterId] ?: 0) - 1
            if (next <= 0) {
                counts.remove(chapterId)
                val reset = deferred.remove(chapterId)
                if (reset != null && !wroteLocalProgress) DeferredChapterRelease(chapterId, reset) else null
            } else {
                counts[chapterId] = next
                if (wroteLocalProgress) deferred.remove(chapterId)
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
    private val writtenLocally = HashSet<Long>()

    fun markLocalProgressWritten(chapterId: Long) {
        synchronized(lock) {
            writtenLocally.add(chapterId)
        }
    }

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
                    val wroteLocally = synchronized(lock) { writtenLocally.remove(previous) }
                    tracker.leave(previous, wroteLocalProgress = wroteLocally)
                }
            }
        }
    }
}
