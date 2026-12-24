package io.grimoire.reading.place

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
     * - The chapter opened last, when it is not read.
     * - The chapter opened last, when it is read but being read again: opened after it was
     *   first finished, and partly read.
     * - Else the next chapter after it that is not read.
     * - Else the first that is not read, else the last.
     *
     * Locked chapters are passed over, unless every chapter is locked.
     */
    fun select(chapters: List<ContinueChapter>, lastOpened: Int?, openedAt: Long?): Int? {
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

    private fun ContinueChapter.isNext() = !read && !locked
}
