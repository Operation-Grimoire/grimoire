package io.grimoire.app.ui.screen.reader

import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.ui.text.TextLayoutResult
import io.grimoire.app.util.imageUrl
import io.grimoire.app.util.isSeparator
import io.grimoire.reading.anchor.ReaderViewport
import io.grimoire.reading.anchor.ReadingProjection
import io.grimoire.reading.place.TextPlaces
import io.grimoire.reading.place.TopOfPage
import io.grimoire.reading.place.lettersBefore
import io.grimoire.reading.place.offsetOfLetter
import kotlin.math.roundToInt

/** The lines of a paragraph as they are on the screen. */
internal interface PageLines {
    val count: Int
    val text: CharSequence
    fun top(line: Int): Float
    fun start(line: Int): Int
    fun lineOf(offset: Int): Int
}

internal class LaidOutLines(private val layout: TextLayoutResult) : PageLines {
    override val count get() = layout.lineCount
    override val text: CharSequence get() = layout.layoutInput.text.text
    override fun top(line: Int) = layout.getLineTop(line)
    override fun start(line: Int) = layout.getLineStart(line)
    override fun lineOf(offset: Int) = layout.getLineForOffset(offset)
}

/** An item of the page: [index] in the list, and where it is on the screen. */
internal data class PageItem(val index: Int, val offset: Int, val size: Int)

/** What is at the top edge: [place], and [index] and [offset] to scroll there as long as nothing is laid out anew. */
internal data class PagePosition(val top: TopOfPage, val place: Double, val index: Int, val offset: Int)

/** Where to open: at [offset] pixels in the item, or at the line or share of the image in [top]. */
internal data class PageTarget(val index: Int, val offset: Int = 0, val top: TopOfPage? = null)

/** The reader chose to go to [place], which is at [target]. */
internal data class ReaderJump(val target: PageTarget, val place: Double)

/**
 * The page of the reader and the rule for reading places (docs/sync.md): what is at its top edge, and
 * what to scroll there. [lines] of a paragraph are known once it was on the screen.
 */
internal class ReaderPage(private val projection: ReadingProjection, private val lines: (ordinal: Int) -> PageLines?) {
    private val places = TextPlaces.of(projection.originalPages)
    private val body = projection.body
    private val lastRead = body.indexOfLast { !it.page.isSeparator }

    /** [edge] and [end] are the first and last pixel of the page in the list's own numbers. Null while nothing shows. */
    fun position(items: List<PageItem>, edge: Int, end: Int): PagePosition? {
        val first = items.firstOrNull() ?: return null
        val top = top(items, edge) ?: Triple(TopOfPage.Start, first.index, -first.offset)
        val (what, index, offset) = top
        val place = if (endShows(items, end)) 1.0 else places.placeAt(what)
        return PagePosition(what, place, index, offset.coerceAtLeast(0))
    }

    private fun top(items: List<PageItem>, edge: Int): Triple<TopOfPage, Int, Int>? {
        var cut: Triple<TopOfPage, Int, Int>? = null
        for (item in items) {
            if (item.index == 0) {
                if (item.offset >= edge) return Triple(TopOfPage.Start, 0, 0)
                continue
            }
            val block = body.getOrNull(item.index - 1) ?: continue
            val ordinal = block.canonicalOrdinal
            when {
                block.page.isSeparator -> if (cut == null) cut = Triple(TopOfPage.Text(ordinal, 0), item.index, -item.offset)
                block.page.imageUrl != null -> if (item.offset + item.size > edge) {
                    return Triple(TopOfPage.Image(ordinal, share(-item.offset, item.size)), item.index, -item.offset)
                }
                else -> {
                    val shown = lines(ordinal) ?: return Triple(TopOfPage.Text(ordinal, 0), item.index, -item.offset)
                    val line = (0 until shown.count).firstOrNull { item.offset + shown.top(it) >= edge }
                    if (line != null) return text(ordinal, item.index, shown, line)
                    // Only its last line reaches onto the page, and there may be nothing after it.
                    cut = text(ordinal, item.index, shown, shown.count - 1)
                }
            }
        }
        return cut
    }

    private fun text(ordinal: Int, index: Int, shown: PageLines, line: Int) =
        Triple(TopOfPage.Text(ordinal, lettersBefore(shown.text, shown.start(line))), index, shown.top(line).toInt())

    private fun share(passed: Int, size: Int) = if (size <= 0) 0.0 else (passed.toDouble() / size).coerceIn(0.0, 1.0)

    /** The end of the last paragraph or image is on the page. */
    private fun endShows(items: List<PageItem>, end: Int): Boolean {
        val last = items.lastOrNull { it.index > 0 && it.index <= body.size } ?: return false
        return lastRead >= 0 && (last.index - 1 > lastRead || last.index - 1 == lastRead && last.offset + last.size <= end)
    }

    /** What to scroll to for [place]. Null for the start of the chapter. */
    fun target(place: Double): PageTarget? = when (val top = places.topFor(place)) {
        null, TopOfPage.Start -> null
        TopOfPage.End -> PageTarget(projection.itemCount - 1)
        is TopOfPage.Text -> itemOf(top.ordinal)?.let { PageTarget(it, top = top) }
        is TopOfPage.Image -> itemOf(top.ordinal)?.let { PageTarget(it, top = top) }
    }

    private fun itemOf(ordinal: Int): Int? = body.indexOfFirst { it.canonicalOrdinal == ordinal }.takeIf { it >= 0 }?.plus(1)

    /** How far to scroll into the item of [target], which is on the screen now, [size] high. */
    fun offset(target: PageTarget, size: Int): Int = when (val top = target.top) {
        is TopOfPage.Text -> lines(top.ordinal)?.let { it.top(it.lineOf(offsetOfLetter(it.text, top.letter))).toInt() } ?: 0
        is TopOfPage.Image -> (top.scrolledPast * size).roundToInt()
        else -> target.offset
    }

    companion object {
        /**
         * Where a chapter opens. [own] is what this device kept of it, and chooses the paragraph, for that also holds
         * when the text changed. [place] chooses the line in it, or everything when there is nothing of its own.
         */
        fun opening(projection: ReadingProjection, own: ReaderViewport?, place: Double): PageTarget? {
            val byPlace = ReaderPage(projection) { null }.target(place)
            return if (own == null || own.index == byPlace?.index) byPlace else PageTarget(own.index, own.offset)
        }
    }
}

internal fun LazyListLayoutInfo.pageItems(): List<PageItem> = visibleItemsInfo.map { PageItem(it.index, it.offset, it.size) }
