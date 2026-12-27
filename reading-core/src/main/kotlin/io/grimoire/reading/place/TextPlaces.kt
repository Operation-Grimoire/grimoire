package io.grimoire.reading.place

import io.grimoire.api.model.novel.NovelPage
import io.grimoire.api.model.novel.PageContent
import io.grimoire.reading.anchor.AnchorBlock

/** What is at the top edge of the page. [ordinal][Text.ordinal] is a block's number in the chapter as it was loaded. */
sealed interface TopOfPage {
    /** The chapter's title, or nothing of the text above the edge. */
    data object Start : TopOfPage

    /** The end of the chapter is on screen, and the reader moved to get there or finished it. */
    data object End : TopOfPage

    /** The first whole line of a paragraph, with this many of the paragraph's [letters][lettersBefore] before it. */
    data class Text(val ordinal: Int, val letter: Int) : TopOfPage

    /** An image that reaches across the edge, with this share of its height above it. */
    data class Image(val ordinal: Int, val scrolledPast: Double = 0.0) : TopOfPage
}

/**
 * What a reading place means, the same on every screen: **how much of the chapter's text is
 * above the top edge of the page.** Paragraphs count by their letters and an image as
 * [IMAGE]; separators, white space and the chapter's title count nothing. A finished
 * chapter is at exactly 1, and nothing else is.
 *
 * The app finds what is at the top of its page and scrolls to it. Everything else is here.
 */
class TextPlaces(private val blocks: List<AnchorBlock>) {
    /** What comes before each block, and after the last one the total. */
    private val before = LongArray(blocks.size + 1).also { sums ->
        blocks.forEachIndexed { ordinal, block -> sums[ordinal + 1] = sums[ordinal] + size(block) }
    }

    /** How much the whole chapter counts. */
    val total: Long get() = before[blocks.size]

    /** The place of a page with [top] at its top edge. */
    fun placeAt(top: TopOfPage): Double {
        val passed = when (top) {
            TopOfPage.Start -> 0
            TopOfPage.End -> return 1.0
            is TopOfPage.Text -> into(top.ordinal, top.letter.toLong())
            is TopOfPage.Image -> into(top.ordinal, (top.scrolledPast.takeIf { it.isFinite() } ?: 0.0).coerceIn(0.0, 1.0).times(IMAGE).toLong())
        }
        // Whatever is at the top, the rest of the page is still to be read.
        return if (total == 0L) 0.0 else passed.coerceAtMost(total - 1).toDouble() / total
    }

    /** What to put at the top edge for [place], or null when it is no number. */
    fun topFor(place: Double): TopOfPage? {
        if (!place.isFinite()) return null
        if (place >= 1) return TopOfPage.End
        val passed = Math.round(place.coerceAtLeast(0.0) * total).coerceAtMost(total - 1)
        if (passed <= 0) return TopOfPage.Start
        // The block that holds it: of several that start there, the one that counts something.
        var ordinal = before.binarySearch(passed).let { if (it >= 0) it else -it - 2 }
        while (before[ordinal + 1] <= passed) ordinal++
        val inside = passed - before[ordinal]
        return when (blocks[ordinal]) {
            is AnchorBlock.Text -> TopOfPage.Text(ordinal, inside.toInt())
            else -> TopOfPage.Image(ordinal, inside.toDouble() / IMAGE)
        }
    }

    private fun into(ordinal: Int, passed: Long): Long {
        require(ordinal in blocks.indices) { "The chapter has no block $ordinal" }
        return before[ordinal] + passed.coerceIn(0, before[ordinal + 1] - before[ordinal])
    }

    companion object {
        /** Of a chapter as it was loaded: every page, also those that are not shown. */
        fun of(pages: List<NovelPage>) = TextPlaces(
            pages.map { page ->
                when (val content = page.content) {
                    is PageContent.Text -> AnchorBlock.Text(content.text)
                    is PageContent.Image -> AnchorBlock.Image(content.url)
                    is PageContent.Separator -> AnchorBlock.Separator
                }
            },
        )

        /** What an image counts, whatever its size on a screen: about half a phone screen of text. */
        const val IMAGE = 500

        /**
         * Stored just below 1 when the end of the text is on screen while the chapter is still
         * unread (for example under an "at the very end" setting before the end-of-chapter footer
         * enters view), so reopening stays at the last paragraph and exact 1.0 with read=false
         * unambiguously means a finished chapter that was marked unread.
         */
        const val UNFINISHED_END = 0.9999

        private fun size(block: AnchorBlock): Int = when (block) {
            is AnchorBlock.Text -> lettersBefore(block.text, block.text.length)
            is AnchorBlock.Image -> IMAGE
            AnchorBlock.Separator -> 0
        }
    }
}

/**
 * How many letters of [text] come before [offset]: UTF-16 units that are not white space, as [isWhitespace]
 * says it. A no-break space is white space, a zero-width space is a letter.
 * An app trims and wraps a paragraph in its own way, and this stays the same.
 */
fun lettersBefore(text: CharSequence, offset: Int): Int = (0 until offset.coerceIn(0, text.length)).count { !text[it].isWhitespace() }

/** Where in [text] the letter with this many before it is. The last letter when there are fewer. */
fun offsetOfLetter(text: CharSequence, letter: Int): Int {
    var left = letter.coerceAtLeast(0)
    var last = 0
    for (offset in text.indices) {
        if (text[offset].isWhitespace()) continue
        last = offset
        if (left-- == 0) break
    }
    // Never between the two halves of one character.
    return if (last > 0 && text[last].isLowSurrogate() && text[last - 1].isHighSurrogate()) last - 1 else last
}

/**
 * The effective reading place of a chapter for Continue and percentages:
 * an unread chapter whose stored place is finished (`>= 1.0`) counts as `0.0` (the start).
 * Any finite place below `1.0`, and any read chapter, stays as it is.
 */
fun effectivePlace(read: Boolean, place: Double): Double =
    if (!read && place.isFinite() && place >= 1.0) 0.0 else place

/** Opening a finished chapter starts a reread, even with a saved end anchor. Keep its mark and stored place. */
fun startsOver(place: Double): Boolean = place.isFinite() && place >= 1.0

/**
 * The reading place to store while scrolling or finishing: exact `1.0` is reserved for a chapter
 * that is read, so an unread chapter stopped at the bottom stores [TextPlaces.UNFINISHED_END]
 * (`0.9999`) until it is marked read and is never mistaken for a finished chapter marked unread.
 */
fun storedPlace(read: Boolean, place: Double): Double =
    if (!read && place.isFinite() && place >= 1.0) TextPlaces.UNFINISHED_END else place

/** [place] in whole percent. 100 is a finished chapter and nothing less. */
fun shownPercent(place: Double): Int = when {
    !place.isFinite() || place <= 0 -> 0
    place >= 1 -> 100
    // 0.29 * 100 is a little less than 29, and more so when 0.29 was kept as a Float.
    else -> Math.floor(place * 100 + 1e-5).toInt().coerceAtMost(99)
}

/** [place] in whole percent, applying [effectivePlace] so an unread finished chapter shows 0. */
fun shownPercent(read: Boolean, place: Double): Int = shownPercent(effectivePlace(read, place))
