package io.grimoire.reading.place

import io.grimoire.reading.sync.Hlc

/** What decides whether "Continue" goes to a chapter. */
data class ContinueChapter(
    val read: Boolean,
    val locked: Boolean = false,

    /** From 0, the top, to 1, the end. */
    val progress: Double = 0.0,

    /** When it was first finished, in milliseconds. */
    val firstReadAt: Long? = null,
)

/** Which chapter "Continue" opens, the same in every app. */
object ContinueRule {
    /**
     * How much later than its first finish a chapter has to be opened to count as being read
     * again. The time of a finish is cut to whole seconds.
     */
    const val REREAD_AFTER_MILLIS = 1_000L

    /**
     * The place in [chapters] of the chapter to continue with, or null when there is none.
     * [chapters] are in reading order. [lastOpened] is the place in it of the chapter opened
     * last on any device, opened at [openedAt]; null or -1 when none was, or it is gone.
     *
     * - After an explicit reset newer than the opening, the first available chapter,
     *   only if the entire book is unread and has no effective progress. Both times
     *   must use the same clock. A new book simply opened in the middle stays there.
     * - The chapter opened last, when it is not read.
     * - The chapter opened last, when it is read but being read again: opened after it was
     *   first finished, and partly read.
     * - Else the next chapter after it that is not read.
     * - Else the first that is not read, else the last.
     *
     * Locked chapters are passed over, unless every chapter is locked.
     */
    fun select(
        chapters: List<ContinueChapter>, lastOpened: Int?, openedAt: Long?, markedUnreadAt: Long? = null,
    ): Int? {
        if (markedUnreadAt != null && openedAt != null && markedUnreadAt > openedAt &&
            chapters.all { !it.read && effectivePlace(it.read, it.progress) == 0.0 }) {
            return chapters.indexOfFirst { !it.locked }.takeIf { it >= 0 } ?: chapters.lastIndex.takeIf { it >= 0 }
        }
        val last = lastOpened?.takeIf { it in chapters.indices && !chapters[it].locked }
        if (last != null) {
            if (!chapters[last].read || isBeingReread(chapters[last], openedAt)) return last
            for (next in last + 1 until chapters.size) if (chapters[next].isNext()) return next
        }
        return chapters.indexOfFirst { it.isNext() }.takeIf { it >= 0 }
            ?: chapters.indexOfLast { !it.locked }.takeIf { it >= 0 }
            ?: chapters.lastIndex.takeIf { it >= 0 }
    }

    /** A finished [chapter] that was opened again at [openedAt] and is partly read. */
    fun isBeingReread(chapter: ContinueChapter, openedAt: Long?): Boolean {
        val finished = chapter.firstReadAt ?: return false
        return chapter.read && openedAt != null && openedAt >= finished + REREAD_AFTER_MILLIS &&
            chapter.progress > 0 && chapter.progress < 1
    }

    /**
     * The place in [chapters] to jump to when the open chapter at [current] was finished on
     * another device, or null when [current] is the last chapter.
     *
     * - The chapter of the newest resume ([resume]), when it is after [current] and neither read
     *   nor locked.
     * - Otherwise the next chapter after [current] that is neither read nor locked.
     * - Otherwise the plain next chapter ([current] + 1), when one exists.
     */
    fun afterFinishedElsewhere(
        chapters: List<ContinueChapter>,
        current: Int,
        resume: Int?,
    ): Int? {
        if (current !in chapters.indices || current >= chapters.lastIndex) return null
        val resumed = resume?.takeIf { it > current && it in chapters.indices && chapters[it].isNext() }
        if (resumed != null) return resumed
        for (next in current + 1 until chapters.size) if (chapters[next].isNext()) return next
        return current + 1
    }

    private fun ContinueChapter.isNext() = !read && !locked
}

/**
 * How a resume waiting on this device and an arriving remote resume for the same novel are resolved
 * when two devices read apart without knowledge of each other.
 */
enum class ResumeDecision {
    /** Newest wins as usual. */
    NEWEST_WINS,

    /** Drop this device's waiting resume and adopt the arriving remote resume (or suppress an unseen finish). */
    TAKE_ARRIVING,

    /** Keep this device's waiting resume and re-stamp it above the arriving resume, once. */
    KEEP_WAITING_FRESH,
}

/**
 * Inputs to [ResumeRule.resolve]: one resume waiting on this device (not yet accepted by the
 * service) and the remote resume currently stored for the same novel (or null when none exists).
 *
 * [waitingOrder] and [arrivingOrder] are the chapters' 0-based indices in reading order, or null
 * when chapter order is not known on this device.
 */
data class ResumeConflict(
    val waitingChapterId: String,
    val waitingStamp: Hlc,
    val waitingOrder: Int?,
    /** True when the waiting chapter was already known as read on this device when it was opened. */
    val waitingKnownRead: Boolean,
    /** True when the waiting chapter arrived as finished from another device (and was not marked unread here). */
    val waitingArrivedRead: Boolean,

    val arrivingChapterId: String?,
    val arrivingStamp: Hlc?,
    val arrivingOrder: Int?,
    /** True when the arriving chapter's finish is waiting here to be sent and was not yet read on the service. */
    val arrivingFinishWaitingHere: Boolean,
)

/**
 * Shared conflict rule for resumes made while two devices read apart.
 *
 * Newest wins stays the rule (including genuine rereads, where [ResumeConflict.waitingKnownRead] is
 * true). The exception is when the newer resume points to a chapter the other device had finished
 * without the opening device knowing, and the older resume is further on in reading order (or points
 * to the same chapter / no remote resume exists so the unseen finish must not look like a reread).
 * Only the device whose resume waits decides.
 */
object ResumeRule {
    fun resolve(conflict: ResumeConflict): ResumeDecision = with(conflict) {
        if (arrivingChapterId == null || arrivingStamp == null) {
            return if (!waitingKnownRead && waitingArrivedRead) ResumeDecision.TAKE_ARRIVING
            else ResumeDecision.NEWEST_WINS
        }
        val waitingIsNewer = waitingStamp > arrivingStamp
        if (waitingChapterId == arrivingChapterId) {
            return if (waitingIsNewer && !waitingKnownRead && waitingArrivedRead) ResumeDecision.TAKE_ARRIVING
            else ResumeDecision.NEWEST_WINS
        }
        if (waitingOrder == null || arrivingOrder == null) return ResumeDecision.NEWEST_WINS
        return when {
            waitingIsNewer && arrivingOrder > waitingOrder && !waitingKnownRead && waitingArrivedRead ->
                ResumeDecision.TAKE_ARRIVING
            !waitingIsNewer && waitingOrder > arrivingOrder && arrivingFinishWaitingHere ->
                ResumeDecision.KEEP_WAITING_FRESH
            else -> ResumeDecision.NEWEST_WINS
        }
    }
}
