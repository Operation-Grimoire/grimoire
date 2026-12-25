package io.grimoire.app.ui.screen.reader

import io.grimoire.api.model.novel.NovelPage
import io.grimoire.api.model.novel.PageContent
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.ChapterOrigin
import io.grimoire.reading.LoadedChapter
import io.grimoire.reading.NovelKey
import io.grimoire.reading.place.TopOfPage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The worked examples of docs/sync.md, "What a place means", on a page with lines of 10 letters, each 20 px high. */
class ReaderPageTest {
    private class Lines(override val text: String) : PageLines {
        override val count = (text.length + 9) / 10
        override fun top(line: Int) = line * 20f
        override fun start(line: Int) = line * 10
        override fun lineOf(offset: Int) = offset / 10
    }

    /** Chapter A of the rule: 100 letters, 300 letters, an image (500), a separator, 100 letters. */
    private val content = listOf(
        PageContent.Text("a".repeat(100)), PageContent.Text("b".repeat(300)), PageContent.Image("i"), PageContent.Separator(), PageContent.Text("c".repeat(100)),
    )
    private val projection = androidReaderContent(
        1, ChapterKey(NovelKey(17, "/n"), "/c"), LoadedChapter(content.map { NovelPage(0, it) }, ChapterOrigin.SOURCE),
    ).projection
    private val page = ReaderPage(projection) { ordinal -> (content[ordinal] as? PageContent.Text)?.let { Lines(it.text) } }

    /** The title, the paragraphs, the image, the separator, the last paragraph, the end. */
    private val heights = listOf(50, 200, 600, 300, 30, 200, 80)
    private val top = 8

    /** The page after scrolling [scrolled] pixels, as the list describes it. */
    private fun at(scrolled: Int, height: Int = 400): PagePosition {
        var offset = -scrolled
        val items = heights.mapIndexedNotNull { index, size ->
            PageItem(index, offset, size).also { offset += size }.takeIf { it.offset + size > -top && it.offset < height }
        }
        return page.position(items, -top, height)!!
    }

    private fun startOf(item: Int) = heights.take(item).sum()

    @Test fun thePlaceIsTheTextAboveTheTopOfThePage() {
        assertEquals(PagePosition(TopOfPage.Start, 0.0, 0, 0), at(0))
        assertEquals("Under the title", 0.0, at(startOf(1)).place, 0.0)
        assertEquals(PagePosition(TopOfPage.Text(1, 50), 0.15, 2, 100), at(startOf(2) + 100))
        assertEquals(0.4, at(startOf(3)).place, 0.0)
        assertEquals(PagePosition(TopOfPage.Image(2, 0.5), 0.65, 3, 150), at(startOf(3) + 150, height = 300))
        assertEquals("The separator", 0.9, at(startOf(4), height = 100).place, 0.0)
        assertEquals(0.94, at(startOf(5) + 80, height = 40).place, 0.0)
    }

    @Test fun aLineThatIsCutDoesNotCount() {
        // 8 px of room above the text: a line that only begins there is still whole.
        assertEquals(0.15, at(startOf(2) + 105).place, 0.0)
        assertEquals(0.16, at(startOf(2) + 109).place, 0.0)
        // Nothing but the last line of a paragraph, and it is cut.
        assertEquals(TopOfPage.Text(0, 90), at(startOf(1) + 190, height = 5).top)
    }

    @Test fun onlyTheEndOfTheTextIsAHundredPercent() {
        val end = startOf(6)
        assertTrue(at(end - 400 - 1).place < 1)
        assertEquals(1.0, at(end - 400).place, 0.0)
        // The text at the top is kept for this device all the same.
        assertEquals(3, at(end - 400).index)
        assertEquals("And back up", 0.15, at(startOf(2) + 100).place, 0.0)
    }

    @Test fun aPlaceOpensWithTheSameTextAtTheTop() {
        fun opened(place: Double): Int {
            val target = page.target(place) ?: return 0
            return startOf(target.index) + page.offset(target, heights[target.index])
        }
        assertEquals(0, opened(0.0))
        assertEquals(startOf(2) + 100, opened(0.15))
        assertEquals("The line that holds the letter", startOf(2) + 100, opened(0.157))
        assertEquals(startOf(3), opened(0.4))
        assertEquals(startOf(3) + 150, opened(0.65))
        assertEquals(startOf(5), opened(0.9))
        assertEquals(PageTarget(6), page.target(1.0))
        assertNull(page.target(Double.NaN))
        for (scrolled in 0 until startOf(6) - 500 step 7) {
            val place = at(scrolled).place
            val again = opened(place.toFloat().toDouble())
            // Opened and closed again, whatever is at the top stays there.
            assertEquals("From $scrolled px", place, at(again).place, 0.002)
        }
    }

    @Test fun aParagraphNotLaidOutYetBeginsAtItsStart() {
        val unknown = ReaderPage(projection) { null }
        assertEquals(TopOfPage.Text(1, 0), unknown.position(listOf(PageItem(2, -40, 600)), -top, 400)!!.top)
        assertEquals(0, unknown.offset(PageTarget(2, top = TopOfPage.Text(1, 50)), 600))
        assertNull(unknown.position(emptyList(), -top, 400))
    }
}
