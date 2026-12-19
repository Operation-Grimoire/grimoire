package io.grimoire.app.data.reading

import javax.inject.Inject
import javax.inject.Singleton

/**
 * Tracks chapter rows currently open in the active reader so background sync does not
 * clobber an active chapter's live position or invalidate its checkpoint session mid-read.
 */
@Singleton
class ActiveReaderTracker @Inject constructor() {
    private val lock = Any()
    private val counts = HashMap<Long, Int>()

    fun enter(chapterId: Long) {
        synchronized(lock) {
            counts[chapterId] = (counts[chapterId] ?: 0) + 1
        }
    }

    fun leave(chapterId: Long) {
        synchronized(lock) {
            val next = (counts[chapterId] ?: 0) - 1
            if (next <= 0) counts.remove(chapterId) else counts[chapterId] = next
        }
    }

    fun isActive(chapterId: Long): Boolean = synchronized(lock) {
        (counts[chapterId] ?: 0) > 0
    }
}
