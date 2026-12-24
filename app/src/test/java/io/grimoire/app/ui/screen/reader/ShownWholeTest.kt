package io.grimoire.app.ui.screen.reader

import io.grimoire.api.model.novel.NovelPage
import io.grimoire.api.model.novel.PageContent
import io.grimoire.app.data.preferences.MarkAsReadStrategy
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.ChapterOrigin
import io.grimoire.reading.LoadedChapter
import io.grimoire.reading.NovelKey
import io.grimoire.reading.state.AndroidViewportV1
import io.grimoire.reading.state.shouldCompleteReading
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShownWholeTest {
    private var now = 1_000L
    private val shown = ShownWhole { now }

    private fun page(url: String) = androidReaderContent(
        1, ChapterKey(NovelKey(17, "/novel"), url), LoadedChapter(listOf(NovelPage(0, PageContent.Text("Title page"))), ChapterOrigin.SAVED),
    ).projection

    private val title = page("/title")

    @Test fun aChapterThatWasShownCountsWhenItIsLeft() {
        shown.update(title, true)
        now += 3_000
        assertTrue(shown.counts(title))
    }

    @Test fun aChapterThatFlashesPastDoesNotCount() {
        shown.update(title, true)
        now += 2_999
        assertFalse(shown.counts(title))
    }

    @Test fun aChapterThatDoesNotFitNeverCounts() {
        shown.update(title, false)
        now += 60_000
        assertFalse(shown.counts(title))
    }

    @Test fun onlyTheTimeInFrontIsCounted() {
        shown.update(title, true)
        now += 2_000
        shown.update(title, false)
        now += 60_000
        assertFalse(shown.counts(title))
        shown.update(title, true)
        now += 1_000
        assertTrue(shown.counts(title))
    }

    @Test fun theNextChapterStartsAgain() {
        val next = page("/next")
        shown.update(title, true)
        now += 60_000
        shown.update(next, true)
        assertFalse(shown.counts(title))
        assertFalse(shown.counts(next))
    }

    @Test fun aChapterMarkedByHandStaysAsMarked() {
        shown.update(title, true)
        now += 60_000
        shown.answer()
        assertFalse(shown.counts(title))
        val again = page("/title")
        shown.update(again, true)
        now += 3_000
        assertTrue("Opened again", shown.counts(again))
    }

    @Test fun aWholeChapterOnTheScreenMeetsEverySetting() {
        val whole = AndroidViewportV1.create(0, title.itemCount - 1, title.itemCount, 1f)!!
        for (strategy in MarkAsReadStrategy.entries) assertTrue("$strategy", shouldCompleteReading(whole, readerAutomaticPolicy(strategy, 100, 1)))
    }
}
