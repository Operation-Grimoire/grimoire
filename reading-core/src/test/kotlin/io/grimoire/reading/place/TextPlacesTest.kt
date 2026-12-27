package io.grimoire.reading.place

import io.grimoire.api.model.novel.NovelPage
import io.grimoire.api.model.novel.PageContent
import io.grimoire.reading.anchor.AnchorBlock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** The worked examples of the rule for reading places, part 2. Every app has to agree with them. */
class TextPlacesTest {
    @Test fun openingDoesNotChangeThePlaceUsedForContinueOrPercentages() {
        assertTrue(startsOver(1.0))
        assertTrue(startsOver(1.1))
        assertFalse(startsOver(TextPlaces.UNFINISHED_END))
        assertFalse(startsOver(0.45))
        assertEquals(1.0, effectivePlace(read = true, 1.0), 0.0)
        assertEquals(100, shownPercent(read = true, 1.0))
    }

    private fun text(letters: Int) = AnchorBlock.Text("x".repeat(letters))
    private val image = AnchorBlock.Image("i")

    /** Chapter A: 100 letters, 300 letters, an image, a separator, 100 letters. */
    private val a = TextPlaces(listOf(text(100), text(300), image, AnchorBlock.Separator, text(100)))

    @Test fun aPlaceIsTheTextAboveTheTopOfThePage() {
        assertEquals(1000, a.total)
        assertEquals(0.0, a.placeAt(TopOfPage.Start), 0.0)
        assertEquals(0.0, a.placeAt(TopOfPage.Text(0, 0)), 0.0)
        assertEquals(0.15, a.placeAt(TopOfPage.Text(1, 50)), 0.0)
        assertEquals(0.4, a.placeAt(TopOfPage.Image(2)), 0.0)
        assertEquals(0.65, a.placeAt(TopOfPage.Image(2, 0.5)), 0.0)
        // Two letters of a separator: it has none.
        assertEquals(0.9, a.placeAt(TopOfPage.Text(3, 2)), 0.0)
        assertEquals(0.94, a.placeAt(TopOfPage.Text(4, 40)), 0.0)
        assertEquals(1.0, a.placeAt(TopOfPage.End), 0.0)
        // Only the end is the end.
        assertTrue(a.placeAt(TopOfPage.Text(4, 100)) < 1)
    }

    @Test fun aPlaceOpensWithTheSameTextAtTheTop() {
        assertEquals(TopOfPage.Start, a.topFor(0.0))
        assertEquals(TopOfPage.Text(1, 50), a.topFor(0.15))
        assertEquals(TopOfPage.Text(1, 277), a.topFor(0.377))
        assertEquals(TopOfPage.Image(2, 0.0), a.topFor(0.4))
        assertEquals(TopOfPage.Image(2, 0.5), a.topFor(0.65))
        assertEquals(TopOfPage.Text(4, 0), a.topFor(0.9))
        assertEquals(TopOfPage.Text(4, 99), a.topFor(0.99999))
        assertEquals(TopOfPage.End, a.topFor(1.0))
        assertEquals(TopOfPage.Start, a.topFor(-0.2))
        assertEquals(TopOfPage.End, a.topFor(1.7))
        assertNull(a.topFor(Double.NaN))
    }

    @Test fun whiteSpaceDoesNotCount() {
        for (text in listOf("The cat sat.", "The cat\n  sat.", "  The cat\u00a0sat. ")) {
            assertEquals(10, lettersBefore(text, text.length))
            assertEquals(6, lettersBefore(text, text.indexOf("sat")))
            assertEquals(text.indexOf("sat"), offsetOfLetter(text, 6))
            assertEquals(text.indexOf('.'), offsetOfLetter(text, 99))
        }
        // A zero-width space is a letter.
        assertEquals(11, lettersBefore("The cat\u200b sat.", 99))
        assertEquals(7, lettersBefore("The cat\u200b sat.", 9))
        assertEquals(0, offsetOfLetter("", 3))
        // One character in two halves.
        assertEquals(1, offsetOfLetter("a\uD83D\uDE00b", 2))
    }

    @Test fun aWiderPageStartsNoLater() {
        // Lines of 30 letters on the phone, of 80 on the computer.
        val place = a.placeAt(TopOfPage.Text(1, 150))
        assertEquals(0.25, place, 0.0)
        val top = a.topFor(place) as TopOfPage.Text
        assertEquals(80, top.letter / 80 * 80)
    }

    @Test fun aPlaceSurvivesTheWayThroughTheTableOfTheApp() {
        val random = Random(4)
        repeat(200) {
            val blocks = List(random.nextInt(1, 400)) { if (random.nextInt(12) == 0) image else text(random.nextInt(0, 900)) }
            val places = TextPlaces(blocks)
            val ordinal = blocks.indices.random(random)
            val block = blocks[ordinal]
            if (block !is AnchorBlock.Text || block.text.isEmpty()) return@repeat
            val top = TopOfPage.Text(ordinal, random.nextInt(block.text.length))
            // Android keeps a Float, and the service text.
            val stored = places.placeAt(top).toFloat().toString().toDouble()
            val opened = places.topFor(stored)
            assertEquals(if (places.placeAt(top) == 0.0) TopOfPage.Start else top, opened)
        }
    }

    @Test fun aChapterIsCountedAsItWasLoaded() {
        val pages = listOf(PageContent.Text("One two", "<b>One</b> two"), PageContent.Separator(), PageContent.Image("i"), PageContent.Text(" "))
        assertEquals(6L + TextPlaces.IMAGE, TextPlaces.of(pages.map { NovelPage(0, it) }).total)
    }

    @Test fun chaptersWithoutText() {
        val images = TextPlaces(listOf(image, image))
        assertEquals(0.5, images.placeAt(TopOfPage.Image(1)), 0.0)
        assertEquals(TopOfPage.Image(1, 0.0), images.topFor(0.5))
        for (empty in listOf(TextPlaces(emptyList()), TextPlaces(listOf(AnchorBlock.Separator, AnchorBlock.Text("  "))))) {
            assertEquals(0L, empty.total)
            assertEquals(TopOfPage.Start, empty.topFor(0.5))
            assertEquals(TopOfPage.End, empty.topFor(1.0))
            assertEquals(0.0, empty.placeAt(TopOfPage.Start), 0.0)
        }
        assertEquals(0.0, TextPlaces(listOf(AnchorBlock.Separator)).placeAt(TopOfPage.Text(0, 0)), 0.0)
    }

    @Test fun percentsAreRoundedDownAndAHundredIsTheEnd() {
        assertEquals(listOf(0, 0, 0, 29, 93, 99, 100, 100, 0), listOf(-1.0, 0.0, 0.009, 0.29, 0.939, 0.99999, 1.0, 2.0, Double.NaN).map(::shownPercent))
        for (percent in 0..100) assertEquals(percent, shownPercent((percent / 100f).toDouble()))
    }

    @Test fun anUnreadFinishedChapterCountsAsStartWhilePartialPlacesStay() {
        assertEquals(0.0, effectivePlace(read = false, place = 1.0), 0.0)
        assertEquals(0.0, effectivePlace(read = false, place = 1.5), 0.0)
        assertEquals(0.99999, effectivePlace(read = false, place = 0.99999), 0.0)
        assertEquals(0.45, effectivePlace(read = false, place = 0.45), 0.0)
        assertEquals(0.0, effectivePlace(read = false, place = 0.0), 0.0)
        assertTrue(effectivePlace(read = false, place = Double.NaN).isNaN())
        assertEquals(1.0, effectivePlace(read = true, place = 1.0), 0.0)
        assertEquals(0.45, effectivePlace(read = true, place = 0.45), 0.0)

        assertEquals(0, shownPercent(read = false, place = 1.0))
        assertEquals(0, shownPercent(read = false, place = 1.5))
        assertEquals(99, shownPercent(read = false, place = 0.99999))
        assertEquals(45, shownPercent(read = false, place = 0.45))
        assertEquals(100, shownPercent(read = true, place = 1.0))
    }

    @Test fun storedPlaceReservesExactOneForReadChaptersSoUnfinishedEndStaysAtTheLastParagraph() {
        assertEquals(TextPlaces.UNFINISHED_END, storedPlace(read = false, place = 1.0), 0.0)
        assertEquals(TextPlaces.UNFINISHED_END, storedPlace(read = false, place = 1.5), 0.0)
        assertEquals(0.45, storedPlace(read = false, place = 0.45), 0.0)
        assertEquals(1.0, storedPlace(read = true, place = 1.0), 0.0)
        // Stored as Float and reopened: still below 1, shows 99%, and opens at the last paragraph, not 0.
        val storedFloat = storedPlace(read = false, place = 1.0).toFloat().toDouble()
        assertEquals(storedFloat, effectivePlace(read = false, place = storedFloat), 0.0)
        assertEquals(99, shownPercent(read = false, place = storedFloat))
        assertEquals(TopOfPage.Text(4, 99), a.topFor(storedFloat))
    }
}
