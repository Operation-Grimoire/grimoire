package io.grimoire.app.data.tts

import io.grimoire.api.model.novel.NovelPage
import io.grimoire.api.model.novel.PageContent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class TtsTextChunkerTest {
    @Test fun aLongSentenceAfterAShortSentenceStillFitsTheSpeechLimit() {
        val text = "She waited. " + "Then " + "he walked on ".repeat(400) + "home."
        val parts = TtsTextChunker.chunk(listOf(NovelPage(0, PageContent.Text(text))), Locale.ENGLISH)
        assertTrue("Utterance lengths: ${parts.map { it.text.length }}", parts.all { it.text.length <= 3500 })
        assertEquals(text.filterNot(Char::isWhitespace), parts.joinToString("") { it.text }.filterNot(Char::isWhitespace))
    }

    @Test fun aHardSplitKeepsBothHalvesOfAnEmojiInOneUtterance() {
        val text = "x".repeat(3499) + "🌙" + "y".repeat(1000)
        val parts = TtsTextChunker.chunk(listOf(NovelPage(0, PageContent.Text(text))), Locale.ENGLISH)
        assertTrue(parts.all { !it.text.last().isHighSurrogate() && !it.text.first().isLowSurrogate() })
        assertEquals(text, parts.joinToString("") { it.text })
    }

    @Test fun repeatedHardCutsRoundTripEveryLetterAndResumeOnTheSamePage() {
        val text = "Wait. " + ("A".repeat(3499) + "🌙").repeat(3) + " End."
        val pages = listOf(NovelPage(1, PageContent.Image("cover")), NovelPage(42, PageContent.Text(text)))
        val parts = TtsTextChunker.chunk(pages, Locale.ENGLISH)
        val places = SpokenPlaces(pages, parts)
        assertEquals(text, parts.joinToString("") { it.text })
        var letters = 0
        for ((index, part) in parts.withIndex()) {
            assertTrue(part.text.length in 1..3500)
            assertTrue(!part.text.last().isHighSurrogate() && !part.text.first().isLowSurrogate())
            assertEquals(42, part.pageIndex)
            assertEquals(1, part.ordinal)
            assertEquals(letters, part.letter)
            if (index > 0) assertEquals(index, places.start(false, places.after(index - 1).toFloat().toDouble(), null))
            letters += part.text.count { !it.isWhitespace() }
        }
    }

    @Test fun formattedOnlyProseIsSpokenOnceAndOrdinaryProseKeepsItsPlainText() {
        val pages = listOf(NovelPage(5, PageContent.Text("", "<b>Moon &amp; stars</b>")),
            NovelPage(6, PageContent.Text("Near", "<i>Far</i>")))
        assertEquals(listOf(Utterance(5, "Moon & stars", 0), Utterance(6, "Near", 1)),
            TtsTextChunker.chunk(pages, Locale.ENGLISH))
    }

    @Test fun fullReaderPagesKeepImagesAndSeparatorsOutOfSpeechAndPreservePageIndices() {
        val pages = listOf(NovelPage(0, PageContent.Text("First paragraph.")),
            NovelPage(1, PageContent.Image("https://example.invalid/image")),
            NovelPage(2, PageContent.Separator()), NovelPage(3, PageContent.Text("  ")),
            NovelPage(4, PageContent.Text("Last paragraph.")))
        assertEquals(listOf(Utterance(0, "First paragraph.", 0), Utterance(4, "Last paragraph.", 4)),
            TtsTextChunker.chunk(pages, Locale.ENGLISH))
    }

    @Test fun aPartOfALongParagraphKnowsHowMuchOfItCameBefore() {
        val sentence = "Ten letters. ".repeat(300) // 11 letters each, too long for one utterance.
        val parts = TtsTextChunker.chunk(listOf(NovelPage(0, PageContent.Separator()), NovelPage(0, PageContent.Text(" $sentence"))), Locale.ENGLISH)
        assertTrue(parts.size > 1)
        assertTrue(parts.all { it.ordinal == 1 })
        for ((at, part) in parts.withIndex()) assertEquals(parts.take(at).sumOf { it.text.count { c -> c != ' ' } }, part.letter)
    }

    @Test fun illustrationOnlyChapterStillHasNoReadableText() {
        assertTrue(TtsTextChunker.chunk(listOf(NovelPage(0, PageContent.Image("image")),
            NovelPage(1, PageContent.Separator())), Locale.ENGLISH).isEmpty())
    }
}
