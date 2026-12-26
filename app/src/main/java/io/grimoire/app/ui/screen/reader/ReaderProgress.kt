package io.grimoire.app.ui.screen.reader

import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.tts.SpokenPlace
import io.grimoire.reading.place.TextPlaces
import io.grimoire.reading.place.shownPercent
import io.grimoire.app.data.preferences.MarkAsReadStrategy
import io.grimoire.app.data.preferences.resolveMarkAsReadStrategy
import io.grimoire.reading.anchor.ReadingAnchor
import io.grimoire.reading.anchor.ReaderCheckpointLoad
import io.grimoire.reading.state.AutomaticReadPolicy
import io.grimoire.ui.reader.MARK_AS_READ_PARAGRAPHS
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class ReaderPosition(
    val chapterId: Long,
    val fraction: Float,
    val anchorIndex: Int,
    val anchorOffset: Int,
    /** Canonical observation accompanies compatibility fields; portable writes use the load-bound session. */
    val contentAnchor: ReadingAnchor? = null,
    val checkpoint: ReaderCheckpointLoad? = null,
)

internal fun ChapterEntity.withReaderPosition(position: ReaderPosition?): ChapterEntity =
    if (position?.chapterId == id) copy(
        readProgress = position.fraction,
        readAnchorItemIndex = position.anchorIndex,
        readAnchorItemOffset = position.anchorOffset,
    ) else this

/** As read-aloud saves it: the page has no position of its own then. */
internal fun ChapterEntity.at(place: SpokenPlace): ChapterEntity =
    copy(read = read || place.finished, readProgress = place.fraction, readAnchorItemIndex = 0, readAnchorItemOffset = 0)

/**
 * Chapter percentage for the reader top bar: active scrolling shows the live position directly
 * (so finishing right now never drops to 0% before the read mark arrives); otherwise an unread
 * finished chapter counts as 0%.
 */
internal fun readerChapterPercent(chapter: ChapterEntity?, live: ReaderPosition?): Int {
    if (chapter == null) return 0
    if (live != null && live.chapterId == chapter.id) return shownPercent(live.fraction.toDouble())
    return shownPercent(chapter.read, chapter.readProgress.toDouble())
}

/**
 * True when a chapter just marked read was at the end (clamped to [TextPlaces.UNFINISHED_END] as a
 * [Float] while unread, or finished by advancing to the next chapter) and should now record `1f`.
 */
internal fun shouldPromoteCompletedEnd(currentFraction: Float, isRead: Boolean, isNext: Boolean): Boolean =
    isRead && (isNext || currentFraction >= TextPlaces.UNFINISHED_END.toFloat())

internal fun acceptsReaderProgress(currentId: Long?, loadedId: Long?, reportedId: Long): Boolean =
    currentId == reportedId && loadedId == reportedId

internal fun readerAutomaticPolicy(
    strategy: MarkAsReadStrategy,
    threshold: Int,
    paragraphsFromEnd: Int,
): AutomaticReadPolicy = when (resolveMarkAsReadStrategy(strategy, paragraphsFromEnd)) {
    MarkAsReadStrategy.PERCENT -> AutomaticReadPolicy.Percent(threshold.coerceIn(50, 100))
    MarkAsReadStrategy.PARAGRAPHS_FROM_END -> AutomaticReadPolicy.ItemsFromEnd(paragraphsFromEnd.coerceIn(MARK_AS_READ_PARAGRAPHS))
    MarkAsReadStrategy.AT_END -> AutomaticReadPolicy.AtEnd
}

/** Called on the main thread; writes are serialized even when a flush overlaps an earlier write. */
internal class ReaderProgressWriter(
    private val scope: CoroutineScope,
    private val debounceMillis: Long = 500,
    private val onFailure: (Exception) -> Unit = { throw it },
    private val write: suspend (ReaderPosition) -> Unit,
) {
    private val pending = linkedMapOf<Long, ReaderPosition>()
    private var timer: Job? = null
    private val writes = Mutex()

    fun submit(position: ReaderPosition) {
        if (pending.isNotEmpty() && position.chapterId !in pending) flush()
        pending[position.chapterId] = position
        timer?.cancel()
        timer = scope.launch {
            delay(debounceMillis)
            flush()
        }
    }

    fun flush(): Job? {
        timer?.cancel()
        timer = null
        if (pending.isEmpty()) return null
        return scope.launch { writes.withLock {
            for (position in pending.values.toList()) {
                try { write(position) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) { onFailure(failure); continue }
                if (pending[position.chapterId] === position) pending.remove(position.chapterId)
            }
        } }
    }

    fun hasPending(): Boolean = pending.isNotEmpty()

    /** Flushes any pending position and waits until all in-flight writes finish. */
    suspend fun awaitIdle() {
        flush()?.join()
        writes.withLock {}
    }
}
