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
 * Tracks chapter rows currently open in the active reader so background sync does not
 * clobber an active chapter's live position or invalidate its checkpoint session mid-read.
 *
 * If sync skips applying remote progress for an active chapter, [markDeferred] records it;
 * once all active references for that chapter finish flushing and leave without writing
 * newer local progress, [releasedDeferred] emits the chapter id so sync can reconcile it.
 */
@Singleton
class ActiveReaderTracker @Inject constructor() {
    private val lock = Any()
    private val counts = HashMap<Long, Int>()
    private val deferred = HashSet<Long>()
    private val _releasedDeferred = MutableSharedFlow<Long>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val releasedDeferred: SharedFlow<Long> = _releasedDeferred.asSharedFlow()

    fun enter(chapterId: Long) {
        synchronized(lock) {
            counts[chapterId] = (counts[chapterId] ?: 0) + 1
        }
    }

    fun markDeferred(chapterId: Long) {
        synchronized(lock) {
            if ((counts[chapterId] ?: 0) > 0) deferred.add(chapterId)
        }
    }

    fun leave(chapterId: Long, wroteLocalProgress: Boolean = false) {
        val shouldReconcile = synchronized(lock) {
            val next = (counts[chapterId] ?: 0) - 1
            if (next <= 0) {
                counts.remove(chapterId)
                val hadDeferred = deferred.remove(chapterId)
                hadDeferred && !wroteLocalProgress
            } else {
                counts[chapterId] = next
                if (wroteLocalProgress) deferred.remove(chapterId)
                false
            }
        }
        if (shouldReconcile) _releasedDeferred.tryEmit(chapterId)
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
