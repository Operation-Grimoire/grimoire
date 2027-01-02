package io.grimoire.app.data.tts

import io.grimoire.api.model.novel.NovelPage
import io.grimoire.app.util.isReaderItem
import io.grimoire.reading.place.TextPlaces
import io.grimoire.reading.place.TopOfPage
import io.grimoire.reading.place.effectivePlace
import io.grimoire.reading.place.startsOver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/** Only the latest playback operation may change playback after a suspension. */
internal class TtsPlaybackTask(
    private val scope: CoroutineScope,
    private val onFailure: (Exception) -> Unit,
) {
    private var job: Job? = null

    fun cancel() { job?.cancel() }

    fun launch(block: suspend () -> Unit) {
        cancel()
        job = scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                onFailure(e)
            }
        }
    }
}

/** The utterances of a chapter and its reading place (docs/sync.md): the start of what is spoken next. */
internal class SpokenPlaces(pages: List<NovelPage>, private val utterances: List<Utterance>) {
    private val places = TextPlaces.of(pages)

    /** After [index] was spoken. */
    fun after(index: Int): Double =
        utterances.getOrNull(index + 1)?.let { places.placeAt(TopOfPage.Text(it.ordinal, it.letter)) } ?: 1.0

    /** Older places count visible items from one (zero is the title). Audio has no pixel offsets. */
    fun start(read: Boolean, place: Double, startIndex: Int?, pages: List<NovelPage>, oldItem: Int?): Int {
        if (startIndex != null || oldItem == null) return start(read, place, startIndex)
        var item: Int = oldItem
        for ((ordinal, page) in pages.withIndex()) {
            if (!page.isReaderItem()) continue
            item--
            if (item > 0) continue
            // An image or separator has no speech. Begin at the next spoken paragraph.
            val first = utterances.indexOfFirst { it.ordinal >= ordinal }
            if (first >= 0) return first
            break
        }
        return utterances.lastIndex.coerceAtLeast(0)
    }

    /** Where to begin: at [startIndex], or with what holds [place]. A chapter that is finished begins again. */
    fun start(read: Boolean, place: Double, startIndex: Int?): Int {
        val last = utterances.lastIndex.coerceAtLeast(0)
        if (startIndex != null) return startIndex.coerceIn(0, last)
        if (startsOver(place)) return 0
        return when (val top = places.topFor(effectivePlace(read, place))) {
            null, TopOfPage.Start, TopOfPage.End -> 0
            is TopOfPage.Text -> utterances.indexOfLast { it.ordinal < top.ordinal || it.ordinal == top.ordinal && it.letter <= top.letter }
            is TopOfPage.Image -> utterances.indexOfFirst { it.ordinal > top.ordinal }.let { if (it < 0) last else it }
        }.coerceIn(0, last)
    }
}
