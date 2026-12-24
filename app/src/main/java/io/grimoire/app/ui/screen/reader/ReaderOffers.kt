package io.grimoire.app.ui.screen.reader

import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.KeptPlaceEntity
import io.grimoire.reading.place.PlaceOffer
import io.grimoire.reading.place.PlaceRule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.roundToInt

/** What the reader is told of the account's other devices, one thing at a time. The page never moves by itself. */
internal sealed interface ReaderOffer {
    /** The chapter opened at a place that just came from another device. Nothing to answer. */
    data object Opened : ReaderOffer

    data class Further(val fraction: Double) : ReaderOffer {
        val percent: Int get() = (fraction * 100).roundToInt()
    }

    /** The open chapter was finished on another device. */
    data object Finished : ReaderOffer

    /** The reader asked to continue, and another device had opened this chapter since. */
    data class OtherChapter(val chapterId: Long, val name: String) : ReaderOffer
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

/** Where a chapter opens: the row as it is read, and what there is to say about it. */
internal class ReaderOpening(val chapter: ChapterEntity, val moved: Boolean = false, val finished: Boolean = false)

/**
 * The chapter was as [before] when the reader opened it, and is as [after] once other devices
 * were [asked]. It opens at the newer place. One that was finished meanwhile does not jump to
 * its end: it opens where this device was.
 */
internal fun readerOpening(before: ChapterEntity, after: ChapterEntity, asked: Boolean): ReaderOpening {
    val finished = asked && after.read && !before.read
    if (finished) {
        val here = after.copy(
            readProgress = before.readProgress,
            readAnchorItemIndex = before.readAnchorItemIndex,
            readAnchorItemOffset = before.readAnchorItemOffset,
        )
        return ReaderOpening(here, finished = true)
    }
    val place = PlaceRule.opensAt(before.readProgress.toDouble(), after.readProgress.toDouble(), hasMoved = false, finishedMeanwhile = false)
    return ReaderOpening(after, moved = asked && place != null)
}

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
): ReaderOffer? {
    if (chapter == null || incognito) return null
    val offer = kept?.takeIf { it.chapterId == chapter.id }?.let {
        if (it.fraction == null) PlaceOffer.Finished(it.keptAt) else PlaceOffer.Further(it.fraction, it.keptAt)
    } ?: if (finished) PlaceOffer.Finished(now) else null
    // A chapter that was finished elsewhere is marked read in the table before the page knows.
    val standing = PlaceRule.moved(offer, chapter.readProgress.toDouble(), chapter.read || offer is PlaceOffer.Finished, now)
    return when {
        standing is PlaceOffer.Finished && hasNext -> ReaderOffer.Finished
        standing is PlaceOffer.Further -> ReaderOffer.Further(standing.fraction)
        other != null && other.chapterId != chapter.id -> other
        opened -> ReaderOffer.Opened
        else -> null
    }
}
