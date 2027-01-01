package io.grimoire.app.ui.screen.reader

import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.KeptPlaceEntity
import io.grimoire.reading.place.PlaceOffer
import io.grimoire.reading.place.PlaceRule
import io.grimoire.reading.place.effectivePlace
import io.grimoire.reading.place.shownPercent
import io.grimoire.reading.place.startsOver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** What the reader is told of the account's other devices, one thing at a time. The page never moves by itself. */
internal sealed interface ReaderOffer {
    /** The chapter opened at a place that just came from another device. Nothing to answer. */
    data object Opened : ReaderOffer

    data class Further(val fraction: Double) : ReaderOffer {
        val percent: Int get() = shownPercent(fraction)
    }

    /**
     * The open chapter was finished on another device.
     * [isImmediateNext] is true only when accepting the offer opens the immediately following chapter.
     */
    data class Finished(val isImmediateNext: Boolean = true) : ReaderOffer

    /** The reader asked to continue, and another device had opened this chapter since. */
    data class OtherChapter(val chapterId: Long, val name: String) : ReaderOffer

    /** The reader opened an earlier chapter than the one they were at before. */
    data class ReturnChapter(val chapterId: Long, val name: String) : ReaderOffer
}

/**
 * When [openedIndex] is strictly earlier than the chapter opened before it ([previousId] or
 * [previousUrl]), returns a [ReaderOffer.ReturnChapter] pointing back to that chapter if it is
 * listed, unlocked, and named. Never offered for Continue openings or in Incognito.
 */
internal fun lookbackReturnChapter(
    chapters: List<ChapterEntity>,
    openedIndex: Int,
    previousId: Long?,
    previousUrl: String?,
    fromContinue: Boolean,
    incognito: Boolean,
): ReaderOffer.ReturnChapter? {
    if (fromContinue || incognito || openedIndex !in chapters.indices) return null
    val previousIndex = previousId?.let { id -> chapters.indexOfFirst { it.id == id } }?.takeIf { it >= 0 }
        ?: previousUrl?.let { url -> chapters.indexOfFirst { it.url == url } }
        ?: return null
    if (previousIndex <= openedIndex) return null
    val previous = chapters[previousIndex]
    val name = previous.name.trim()
    if (previous.locked || name.isEmpty()) return null
    return ReaderOffer.ReturnChapter(previous.id, name)
}

/** Asks for what other devices changed when a chapter opens, and says how long that is worth waiting for. */
internal class LatestPlace(
    private val scope: CoroutineScope,
    private val canFetch: () -> Boolean,
    private val sinceFetch: () -> Long?,
    private val fetch: suspend () -> Unit,
) {
    /** One request. Without a [job] none was needed, or none can be answered. */
    class Asked(private val wait: Long, val job: Job?) {
        /** Waits for the answer, but never longer than what is left of the wait since the request. */
        suspend fun await() {
            val since = System.nanoTime()
            job?.let { withTimeoutOrNull(wait - (since - started) / 1_000_000) { it.join() } }
        }

        private val started = System.nanoTime()
    }

    fun ask(): Asked {
        val wait = PlaceRule.openWait(canFetch(), sinceFetch())
        return Asked(wait, if (wait > 0) scope.launch { fetch() } else null)
    }
}

/**
 * The opening of a chapter by "Continue". Other devices follow the chapter that was opened last, and
 * this device may not know of a newer one yet. So the opening is recorded only once the account was
 * asked. If another chapter was opened elsewhere, it is recorded only when the reader stays with this
 * one: they dismiss the offer, or go on in the chapter while they can see it. The chapter counts as
 * opened then, and as private when Incognito is on by then or was before. All on the main thread.
 */
internal class ContinuedOpening(private val incognito: () -> Boolean, private val record: (private: Boolean) -> Unit) {
    private val openedInIncognito = incognito()

    private enum class State { LOOKING, MOVED_WHILE_LOOKING, OFFERED, SETTLED, LEFT }

    private var state = State.LOOKING
    private var contentShown = false
    private var pendingRecord = false

    /** Text or an image of the chapter is now shown on screen. */
    fun shown() {
        if (contentShown || state == State.LEFT) return
        contentShown = true
        if (pendingRecord) {
            pendingRecord = false
            record(openedInIncognito || incognito())
        }
    }

    /** The account answered, or cannot be asked. */
    fun looked(offered: Boolean) {
        if (state == State.SETTLED || state == State.LEFT) return
        if (offered) state = State.OFFERED else chosen()
    }

    /** The reader moved the page by hand. */
    fun moved() {
        when (state) {
            State.LOOKING -> state = State.MOVED_WHILE_LOOKING
            State.OFFERED -> chosen()
            else -> Unit
        }
    }

    /** The chapter was shown whole for long enough to be read, and left. That is no answer to an offer. */
    fun readWhole() {
        if (state == State.LOOKING) moved()
    }

    /** The reader stays with this chapter, or went on from it. */
    fun chosen() {
        if (state == State.SETTLED || state == State.LEFT) return
        state = State.SETTLED
        if (contentShown) {
            record(openedInIncognito || incognito())
        } else {
            pendingRecord = true
        }
    }

    /** The reader took the other chapter, or left before this one loaded. This one was not read. */
    fun leftForOther() {
        state = State.LEFT
        pendingRecord = false
    }

    /** The reader closed. Without an answer by then, only a chapter that was shown and read in counts. */
    fun closed() {
        if (state == State.MOVED_WHILE_LOOKING && contentShown) chosen()
        pendingRecord = false
    }
}

/** Where a chapter opens: the row as it is read, and what there is to say about it. */
internal class ReaderOpening(
    val chapter: ChapterEntity,
    val moved: Boolean = false,
    val finished: Boolean = false,
    /** Ignore local checkpoints and anchors when reopening a finished chapter. */
    val resetToStart: Boolean = false,
)

/**
 * The chapter was as [before] when the reader opened it, and is as [after] once other devices
 * were [asked]. It opens at the newer place. One that was finished meanwhile does not jump to
 * its end: it opens where this device was.
 */
internal fun readerOpening(before: ChapterEntity, after: ChapterEntity, asked: Boolean): ReaderOpening {
    val beforePlace = effectivePlace(before.read, before.readProgress.toDouble())
    val finished = asked && after.read && !before.read
    if (finished) {
        val resetToStart = startsOver(before.readProgress.toDouble())
        val here = after.copy(
            readProgress = beforePlace.toFloat(),
            readAnchorItemIndex = if (resetToStart) 0 else before.readAnchorItemIndex,
            readAnchorItemOffset = if (resetToStart) 0 else before.readAnchorItemOffset,
        )
        return ReaderOpening(here, finished = true, resetToStart = resetToStart)
    }
    val afterPlace = effectivePlace(after.read, after.readProgress.toDouble())
    val place = PlaceRule.opensAt(beforePlace, afterPlace, hasMoved = false, finishedMeanwhile = false)
    val resetToStart = startsOver(after.readProgress.toDouble())
    return ReaderOpening(after, moved = asked && !resetToStart && place != null, resetToStart = resetToStart)
}

private fun standing(chapter: ChapterEntity, kept: KeptPlaceEntity?, finished: Boolean, now: Long): PlaceOffer? {
    val offer = kept?.takeIf { it.chapterId == chapter.id }?.let {
        if (it.fraction == null) PlaceOffer.Finished(it.keptAt) else PlaceOffer.Further(it.fraction, it.keptAt)
    } ?: if (finished) PlaceOffer.Finished(now) else null
    // A chapter that was finished elsewhere is marked read in the table before the page knows.
    return PlaceRule.moved(offer, chapter.readProgress.toDouble(), chapter.read || offer is PlaceOffer.Finished, now)
}

/** Whether [chapter] is read by now although the page does not know. Also the last one, where nothing is offered. */
internal fun isFinishedElsewhere(chapter: ChapterEntity?, kept: KeptPlaceEntity?, finished: Boolean, incognito: Boolean, now: Long): Boolean =
    chapter != null && !incognito && standing(chapter, kept, finished, now) is PlaceOffer.Finished

/**
 * Whether [chapter] carries a finished-elsewhere signal regardless of its cached `readProgress`,
 * so target-label resolution stays accurate after in-session mark-unread + scroll-up without
 * querying the database on scroll frames.
 */
internal fun hasFinishedElsewhereSignal(
    chapter: ChapterEntity?,
    kept: KeptPlaceEntity?,
    finished: Boolean,
    incognito: Boolean,
): Boolean =
    chapter != null && !incognito &&
        (finished || (kept?.chapterId == chapter.id && kept.fraction == null))

/** The one thing to show for [chapter], as it stands on the page now, or null. */
internal fun readerOffer(
    chapter: ChapterEntity?,
    kept: KeptPlaceEntity?,
    /** It was finished elsewhere while it opened. */
    finished: Boolean,
    /** Opened at a place from another device, and the reader has not moved since. */
    opened: Boolean,
    other: ReaderOffer.OtherChapter?,
    hasNext: Boolean,
    incognito: Boolean,
    now: Long,
    finishedIsImmediateNext: Boolean = true,
    returnTo: ReaderOffer.ReturnChapter? = null,
    hiddenLocked: Boolean = false,
): ReaderOffer? {
    if (chapter == null || incognito) return null
    val standing = standing(chapter, kept, finished, now)
    return when {
        standing is PlaceOffer.Finished && hasNext -> ReaderOffer.Finished(finishedIsImmediateNext)
        standing is PlaceOffer.Further -> ReaderOffer.Further(standing.fraction)
        other != null && other.chapterId != chapter.id -> other
        opened -> ReaderOffer.Opened
        !hiddenLocked && returnTo != null && returnTo.chapterId != chapter.id -> returnTo
        else -> null
    }
}
