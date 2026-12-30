package io.grimoire.app.data.tts

import io.grimoire.api.model.novel.NovelPage
import io.grimoire.app.util.readableText
import io.grimoire.reading.place.lettersBefore
import java.text.BreakIterator
import java.util.Locale

/**
 * Splits a chapter's pages into speakable [Utterance]s. Each page is one paragraph;
 * short paragraphs become a single utterance, long ones are split on sentence
 * boundaries so no chunk exceeds the TTS input limit. Every utterance keeps its
 * originating [NovelPage.index] so the reader can highlight the spoken paragraph.
 */
object TtsTextChunker {

    /** Safely below [android.speech.tts.TextToSpeech.getMaxSpeechInputLength] (~4000). */
    private const val MAX_CHARS = 3500

    fun chunk(pages: List<NovelPage>, locale: Locale): List<Utterance> {
        val out = ArrayList<Utterance>()
        for ((ordinal, page) in pages.withIndex()) {
            val text = page.readableText().trim()
            if (text.isBlank()) continue
            if (text.length <= MAX_CHARS) {
                out += Utterance(page.index, text, ordinal)
            } else {
                var letter = 0
                for (slice in splitLongParagraph(text, locale)) {
                    out += Utterance(page.index, slice, ordinal, letter)
                    letter += lettersBefore(slice, slice.length)
                }
            }
        }
        return out
    }

    private fun splitLongParagraph(text: String, locale: Locale): List<String> {
        val iterator = BreakIterator.getSentenceInstance(locale).apply { setText(text) }
        val slices = ArrayList<String>()
        var start = iterator.first()
        var sentenceStart = start
        var end = iterator.next()
        while (end != BreakIterator.DONE) {
            if (end - start > MAX_CHARS && sentenceStart > start) {
                slices += text.substring(start, sentenceStart)
                start = sentenceStart
            }
            // Even after a shorter sentence, this one may need several utterances.
            while (end - start > MAX_CHARS) {
                var cut = start + MAX_CHARS
                if (text[cut].isLowSurrogate() && text[cut - 1].isHighSurrogate()) cut--
                slices += text.substring(start, cut)
                start = cut
            }
            sentenceStart = end
            end = iterator.next()
        }
        if (start < text.length) slices += text.substring(start)
        return slices.filter { it.isNotBlank() }
    }
}
