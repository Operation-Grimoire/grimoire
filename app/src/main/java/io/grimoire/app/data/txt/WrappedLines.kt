package io.grimoire.app.data.txt

import io.grimoire.app.data.book.LOCAL_SOURCE_ID
import io.grimoire.reading.NovelKey
import java.lang.Character.UnicodeScript

/** An imported plain-text book, also one from before books were keyed by their file. */
internal fun NovelKey.isPlainText(): Boolean = sourceId == LOCAL_SOURCE_ID && url.startsWith("txt:")

/**
 * Plain-text files often end every line at the same column, which breaks sentences on a phone.
 * This puts such lines back together for reading. The stored text stays the file's own, so a
 * place in it, its marks and the book's identity do not change, and a book imported long ago
 * reads like a new one.
 *
 * Only white space changes: a join turns the line break and the spaces around it into one space
 * or into nothing. A place counted in letters is the same before and after.
 *
 * A line was wrapped when the first word of the next one would not have fitted on it. Lines are
 * only joined in a chapter where most lines are like that, so verse, lists and one paragraph per
 * line stay as they are. In doubt a line break stays.
 */
internal object WrappedLines {
    /** [blocks] are the paragraphs of one chapter, each with the line breaks of the file. */
    fun rejoin(blocks: List<String>): List<String> {
        val script = script(blocks) ?: return blocks
        val lines = blocks.map { block -> block.split('\n').map { Line(it, script == Script.IDEOGRAPHIC) } }
        val wrap = Wrap.of(lines, script) ?: return blocks
        return blocks.mapIndexed { index, block -> if (lines[index].size < 2) block else wrap.rejoin(lines[index]) }
    }

    private enum class Script { CASED, UNCASED, IDEOGRAPHIC }

    /** The writing most of the text is in. Null for one whose words are not told apart by spaces or characters. */
    private fun script(blocks: List<String>): Script? {
        val letters = HashMap<UnicodeScript, Int>()
        for (block in blocks) block.codePoints().forEach {
            if (Character.isLetter(it)) letters.merge(UnicodeScript.of(it), 1, Int::plus)
        }
        val ideographs = IDEOGRAPHIC.sumOf { letters[it] ?: 0 }
        val (most, count) = letters.maxByOrNull { it.value } ?: return null
        return when {
            ideographs >= count -> Script.IDEOGRAPHIC
            most in UNSPACED -> null
            most in CASED -> Script.CASED
            else -> Script.UNCASED
        }
    }

    private class Line(val raw: String, wide: Boolean) {
        val text = raw.trim()
        val indent = width(raw.takeWhile { it.isWhitespace() }, wide)
        val edge = indent + width(text, wide)
        /** What would have had to fit on the line before. */
        val firstWord = when {
            text.isEmpty() -> 0
            isIdeographic(text.codePointAt(0)) -> 2
            else -> width(text.takeWhile { !it.isWhitespace() && !isIdeographic(it.code) }, wide)
        }
        val hasWords = text.any { it.isLetterOrDigit() } || text.codePoints().anyMatch(Character::isLetterOrDigit)
        private val firstLetter = text.codePoints().filter(Character::isLetter).findFirst().orElse(0)
        val startsLowercase = Character.isLowerCase(firstLetter)
        val startsUppercase = Character.isUpperCase(firstLetter) || Character.isTitleCase(firstLetter)
        val isCapitals = text.count { it.isUpperCase() } >= 4 && text.none { it.isLowerCase() }
        val isTable = text.startsWith("|") || text.startsWith(">") || '\t' in text || LEADERS.containsMatchIn(text) ||
            COLUMNS.findAll(text).take(2).count() == 2
        val listMarker = LIST_MARKER.find(text)?.value
        val isSpeech = SPEECH.containsMatchIn(text)
        val endsSentence = text.trimEnd { it in CLOSING }.lastOrNull()?.let { it in SENTENCE_END } == true
    }

    private class Wrap(private val column: Int, private val script: Script, private val capitalShare: Double) {
        /** Whether the first word of [next] would have gone over the column. */
        fun fills(line: Line, next: Line): Boolean {
            if (line.edge < column * 6 / 10) return false
            return if (script == Script.IDEOGRAPHIC) line.edge + next.firstWord > column - 4
            else line.edge + 1 + next.firstWord > column - 2
        }

        fun rejoin(lines: List<Line>): String {
            val breaks = lines.zipWithNext()
            val full = breaks.count { (line, next) -> fills(line, next) }
            // A stanza can have a long line or two.
            if (full * 2 < breaks.size || isVerse(lines)) return lines.joinToString("\n") { it.raw }
            // Paragraphs without a blank line between them: any full stop at a line's end may close one.
            val packed = full < breaks.size
            val out = StringBuilder(lines.first().raw)
            var first = lines.first()
            for ((line, next) in breaks) {
                if (joins(first, line, next, packed)) {
                    out.setLength(out.trimEnd().length)
                    if (needsSpace(line.text, next.text)) out.append(' ')
                    out.append(next.text)
                } else {
                    out.append('\n').append(next.raw)
                    first = next
                }
            }
            return out.toString()
        }

        /** Every line starts with a capital, more often than sentences and names would have it. */
        private fun isVerse(lines: List<Line>): Boolean {
            if (script != Script.CASED || lines.size < 4 || !lines.all { it.startsUppercase }) return false
            return Math.pow(capitalShare, lines.size - 1.0) < 0.02
        }

        /** [first] is the line that began the paragraph [line] is in. */
        private fun joins(first: Line, line: Line, next: Line, packed: Boolean): Boolean {
            if (!fills(line, next)) return false
            if (!line.hasWords || !next.hasWords) return false
            if (line.isCapitals || next.isCapitals || line.isTable || next.isTable) return false
            if (next.listMarker != null) return false
            if (line.endsSentence && (next.isSpeech || packed && !next.startsLowercase)) return false
            if (isUnspaced(line.text.codePointBefore(line.text.length)) || isUnspaced(next.text.codePointAt(0))) return false
            val marker = first.listMarker
            return when {
                next.indent > line.indent -> marker != null && line === first && next.indent <= first.indent + marker.length + 2
                // The first line of a paragraph may be indented; after that it is another one.
                next.indent < line.indent -> line === first && marker == null
                else -> true
            }
        }

        companion object {
            fun of(blocks: List<List<Line>>, script: Script): Wrap? {
                val pairs = blocks.flatMap { it.zipWithNext() }.filter { (line, next) -> line.hasWords && next.hasWords }
                if (pairs.size < if (script == Script.CASED) 4 else 8) return null
                val edges = pairs.map { it.first.edge }.sorted()
                val column = edges[(edges.size - 1) * 9 / 10]
                if (column !in (if (script == Script.IDEOGRAPHIC) 36..160 else 55..160)) return null

                val capitals = pairs.count { it.second.startsUppercase }
                val wrap = Wrap(column, script, capitals.toDouble() / pairs.size)
                // A line before an indented one ends its paragraph, however short it is.
                val counted = pairs.filterNot { (line, next) -> next.indent > line.indent }
                val full = counted.filter { (line, next) -> wrap.fills(line, next) }
                val share = full.size.toDouble() / counted.size.coerceAtLeast(1)
                val enough = when {
                    counted.size < 8 -> 1.0
                    script == Script.UNCASED -> 0.85
                    else -> 0.75
                }
                if (share < enough && !wrap.hasSolidProse(blocks, pairs.size)) return null
                if (script == Script.CASED) {
                    val lowercase = full.count { it.second.startsLowercase }
                    if (lowercase * 2 < full.size) return null
                }
                // Lines cut at the same column in the middle of a word: where a space belongs is not known.
                if (script == Script.UNCASED && full.count { it.first.edge >= column - 1 } * 10 > full.size * 8) return null
                return wrap
            }
        }

        /** Among verse or lists, enough paragraphs whose every line is full. */
        private fun hasSolidProse(blocks: List<List<Line>>, breaks: Int): Boolean {
            val solid = blocks.map { it.zipWithNext() }.filter { it.size >= 2 && it.all { (line, next) -> fills(line, next) } }
            return solid.size >= 4 && solid.sumOf { it.size } * 2 >= breaks
        }
    }

    private fun needsSpace(line: String, next: String): Boolean {
        val last = line.codePointBefore(line.length)
        if (isIdeographic(last) || isIdeographic(next.codePointAt(0))) return false
        val beforeLast = line.dropLast(1).lastOrNull() ?: return true
        // "well-" and "suddenly--" were cut after the dash. "word -" was not.
        return !(last.toChar() in DASHES && !beforeLast.isWhitespace())
    }

    /** Columns as a fixed-width font has them. In East Asian text the shared punctuation is wide too. */
    private fun width(text: String, wide: Boolean): Int {
        var width = 0
        text.codePoints().forEach {
            width += when {
                it == '\t'.code -> 4
                Character.getType(it) == Character.NON_SPACING_MARK.toInt() -> 0
                isIdeographic(it) || UnicodeScript.of(it) == UnicodeScript.HANGUL -> 2
                wide && it.toChar() in SHARED_PUNCTUATION -> 2
                else -> 1
            }
        }
        return width
    }

    private fun isIdeographic(codePoint: Int): Boolean =
        UnicodeScript.of(codePoint) in IDEOGRAPHIC || codePoint in 0x3000..0x303F || codePoint in 0xFF01..0xFF60

    private fun isUnspaced(codePoint: Int): Boolean = UnicodeScript.of(codePoint) in UNSPACED

    private val IDEOGRAPHIC = setOf(UnicodeScript.HAN, UnicodeScript.HIRAGANA, UnicodeScript.KATAKANA, UnicodeScript.BOPOMOFO)
    private val UNSPACED = setOf(
        UnicodeScript.THAI, UnicodeScript.LAO, UnicodeScript.KHMER, UnicodeScript.MYANMAR, UnicodeScript.TIBETAN,
        UnicodeScript.JAVANESE, UnicodeScript.BALINESE,
    )
    private val CASED = setOf(
        UnicodeScript.LATIN, UnicodeScript.CYRILLIC, UnicodeScript.GREEK, UnicodeScript.ARMENIAN,
    )
    private const val SHARED_PUNCTUATION = "“”‘’…—"
    private const val CLOSING = "\"'”’»›)]」』）】"
    private const val SENTENCE_END = ".!?…:。！？：؟।"
    private const val DASHES = "-—–\u2010"

    /** "- ", "* ", "1. ", "(2) ", "a) ", "IV. " */
    private val LIST_MARKER = Regex("^(?:[-*•‣◦+–]|\\(?\\d{1,3}[.)、]|\\(?[A-Za-z]\\)|[IVXLC]{1,6}\\.)\\s+")
    /** A line of a script or a dialogue: "HAMLET. ", "Anna: ", "李：", "— Yes". */
    private val SPEECH = Regex("^(?:[—―]|[–-]\\s|\\p{Lu}[\\p{L}\\p{M}'’. -]{0,24}:\\s|\\p{Lu}[\\p{Lu}'’ -]{1,24}\\.\\s|\\p{L}{1,8}：)")
    private val LEADERS = Regex("\\.{4,}|(?:\\. ){3,}|…{2,}\\s*\\d")
    private val COLUMNS = Regex("\\S\\s{3,}(?=\\S)")
}
