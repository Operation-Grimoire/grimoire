package io.grimoire.app.data.libraryupdate

import java.text.Normalizer
import java.util.Locale
import java.util.TreeMap
import java.util.TreeSet
import kotlin.math.abs

/**
 * What a chapter's title says once the punctuation is gone: its [volume] and [number], if it states
 * them, and the [text] that is its own. "C.12 The Storm" and "Chapter 12: The Storm" both read as
 * number 12 and "the storm".
 */
internal data class ChapterTitle(val volume: Float?, val number: Float?, val text: String)

private val APOSTROPHES = Regex("['’‘`´]")
private val THOUSANDS = Regex("(?<=\\d),(?=\\d{3}(?!\\d))")
private val PUNCTUATION = Regex("(?:(?<!\\d)\\.|\\.(?!\\d)|[^\\p{L}\\p{M}\\p{N}.])+")
private const val NUMBER = "(\\d+(?:\\.\\d+)?)"
private const val CHAPTER = "(?:chapter|chap|chp|ch|c|episode|ep)"

/** "Volume 2 Chapter 5 …" and "Chapter 5 …": the word says that the number is the chapter's. */
private val LABELLED = Regex("^(?:(?:volume|vol|v|book|season) ?$NUMBER ?)?$CHAPTER ?$NUMBER(?![\\d.])(.*)$")

/** "5 …", "Capítulo 5 …", "第5章 …": taken for the chapter's number only when it is that number. */
private val UNLABELLED = Regex("^\\p{L}{0,12} ?$NUMBER(?![\\d.]) ?[章话話回화장]?(.*)$")

/** Takes the title apart. [sourceNumber] is the chapter's number as its source gives it. */
internal fun readChapterTitle(name: String, sourceNumber: Float): ChapterTitle {
    val plain = Normalizer.normalize(name, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
        .replace(APOSTROPHES, "").replace(THOUSANDS, "").replace(PUNCTUATION, " ").trim()
    LABELLED.find(plain)?.destructured?.let { (volume, number, text) ->
        return ChapterTitle(volume.toFloatOrNull(), number.toFloatOrNull(), text.trim())
    }
    UNLABELLED.find(plain)?.destructured?.let { (number, text) ->
        if (number.toFloatOrNull() == sourceNumber) return ChapterTitle(null, sourceNumber, text.trim())
    }
    return ChapterTitle(null, null, plain)
}

/** One chapter of either list, with the number its source gives it or else the one in its title. */
internal class NumberedChapter(name: String, sourceNumber: Float) {
    private val known = sourceNumber.takeIf { it.isFinite() && it >= 0f }
    val title = readChapterTitle(name, known ?: -1f)
    val number: Float? = known ?: title.number
}

/**
 * The last step of [matchChapters]: finds a saved chapter whose address and title both changed.
 * [matched] holds, for each fetched chapter, the index of its saved one or -1, and gets the new
 * matches. Returns how many there are.
 *
 * Two chapters are the same when they have the same words in their title, no other chapter has those
 * words, and their numbers do not differ, or differ as much as those of the chapters next to them:
 * then the list was numbered again. Without the words, the number has to occur once in each
 * list, and nothing may say that the numbers moved:
 *
 * - **Renumbered.** Chapters that are known to be the same show whether a number still names what
 *   it named. A number is trusted only while the nearest known chapters on both sides kept theirs
 *   and no number since then names another title, so a prologue added at the front, or a chapter
 *   taken out in the middle, stops it there.
 * - **Volumes.** Where the numbers start again, a number that happens to occur once says nothing.
 * - **Another title.** Different words are a different chapter, unless the chapters right before and
 *   after it are known and nothing else fits between them. The last chapter is therefore never
 *   matched this way: a notice gives way to the real chapter there.
 */
internal fun matchByNumber(saved: List<NumberedChapter>, fetched: List<NumberedChapter>, matched: IntArray): Int {
    val taken = BooleanArray(saved.size)
    matched.forEach { if (it >= 0) taken[it] = true }
    if (matched.none { it < 0 } || taken.all { it }) return 0

    val savedText = onlyIndexBy(saved) { it.title.text.ifEmpty { null } }
    val fetchedText = onlyIndexBy(fetched) { it.title.text.ifEmpty { null } }

    // For each saved number that is known to be in the new list: did it stay the same?
    val kept = TreeMap<Float, Boolean>()
    fun learn(old: NumberedChapter, new: NumberedChapter) {
        val from = old.number ?: return
        val to = new.number ?: return
        kept[from] = (kept[from] ?: true) && from == to
    }
    matched.forEachIndexed { i, at -> if (at >= 0) learn(saved[at], fetched[i]) }

    var found = 0
    fun match(i: Int, at: Int) {
        matched[i] = at
        taken[at] = true
        found++
    }

    // The same words, once in each list. Under another number, they wait for their neighbours.
    val shifted = TreeMap<Float, Pair<Int, Int>>()
    for ((text, at) in savedText) {
        val i = fetchedText[text] ?: continue
        val old = saved[at]
        val new = fetched[i]
        if (taken[at] || matched[i] >= 0 || otherVolume(old, new)) continue
        learn(old, new)
        if (old.number == null || new.number == null || old.number == new.number) match(i, at)
        else shifted[old.number] = i to at
    }
    if (numbersRestart(saved) || numbersRestart(fetched)) return found
    val savedNumber = onlyIndexBy(saved) { it.number }
    val fetchedNumber = onlyIndexBy(fetched) { it.number }
    val savedNumbers = saved.mapNotNullTo(TreeSet()) { it.number }
    val fetchedNumbers = fetched.mapNotNullTo(TreeSet()) { it.number }

    // Numbered again: chapters in a row, each with words of its own, that all moved by as much.
    val run = ArrayList<Map.Entry<Float, Pair<Int, Int>>>()
    fun shiftOf(entry: Map.Entry<Float, Pair<Int, Int>>) = fetched[entry.value.first].number!! - entry.key
    fun endRun() {
        if (run.size >= SHIFTED_RUN) run.forEach { (_, pair) -> match(pair.first, pair.second) }
        run.clear()
    }
    for (entry in shifted.entries) {
        val last = run.lastOrNull()
        val follows = last != null && abs(shiftOf(last) - shiftOf(entry)) < 0.01f && savedNumbers.higher(last.key) == entry.key &&
            fetchedNumbers.higher(fetched[last.value.first].number!!) == fetched[entry.value.first].number
        if (!follows) endRun()
        run += entry
    }
    endRun()

    // The number alone.
    val pairs = TreeMap<Float, Pair<Int, Int>>()
    for ((number, at) in savedNumber) {
        val i = fetchedNumber[number] ?: continue
        if (matched[i] < 0 && !taken[at]) pairs[number] = i to at
    }
    val alike = pairs.mapValues { (_, pair) -> titlesAgree(saved[pair.second], fetched[pair.first]) }
    // Another novel's chapters have the same numbers and other titles.
    val sameNovel = alike.values.count { !it } <= kept.values.count { it }
    // Did a number come to name another chapter, since the last known one? Then chapters with one
    // title in a row, "Interlude" and "Interlude", may have moved up by one as well.
    var moved = false
    for (number in TreeSet(kept.keys + pairs.keys)) {
        kept[number]?.let { moved = !it }
        val (i, at) = pairs[number] ?: continue
        val trusted = if (alike.getValue(number)) {
            sameNovel && !moved && kept.ceilingEntry(number)?.value != false
        } else {
            if (kept[number] == null) moved = true
            val previous = savedNumbers.lower(number)
            val next = savedNumbers.higher(number)
            previous != null && next != null &&
                kept[previous] == true && kept[next] == true && kept[number] == null &&
                fetchedNumbers.lower(number) == previous && fetchedNumbers.higher(number) == next &&
                !otherVolume(saved[at], fetched[i])
        }
        if (trusted) match(i, at)
    }
    return found
}

/** So many chapters in a row that moved alike are the same ones under other numbers, and no coincidence. */
private const val SHIFTED_RUN = 3

/** Index of each key that occurs once. */
private fun <K : Any> onlyIndexBy(chapters: List<NumberedChapter>, key: (NumberedChapter) -> K?): Map<K, Int> {
    val at = LinkedHashMap<K, Int>(chapters.size * 2)
    chapters.forEachIndexed { i, chapter -> key(chapter)?.let { at[it] = if (it in at) -1 else i } }
    at.values.removeAll { it < 0 }
    return at
}

private fun otherVolume(old: NumberedChapter, new: NumberedChapter): Boolean {
    val from = old.title.volume ?: return false
    val to = new.title.volume ?: return false
    return from != to
}

/** Every volume starts again at its first chapter, so the lowest numbers are the ones that repeat. */
private fun numbersRestart(chapters: List<NumberedChapter>): Boolean {
    val numbers = chapters.mapNotNull { it.number }
    val start = maxOf(1f, numbers.minOrNull() ?: return false)
    val low = numbers.filter { it <= start }
    return low.size > low.toSet().size
}

/** Nothing in the two titles contradicts that they are of one chapter. */
private fun titlesAgree(old: NumberedChapter, new: NumberedChapter): Boolean {
    val a = old.title
    val b = new.title
    if (otherVolume(old, new)) return false
    if (a.number != null && b.number != null && a.number != b.number) return false
    return a.text.isEmpty() || b.text.isEmpty() || alike(a.text, b.text)
}

private val DIGITS = Regex("\\d+(?:\\.\\d+)?")

/** The same words but for a correction: at least 60 % of their pairs of letters, and every number. */
internal fun alike(a: String, b: String): Boolean {
    if (a == b) return true
    if (DIGITS.findAll(a).map { it.value }.toList() != DIGITS.findAll(b).map { it.value }.toList()) return false
    val left = a.zipWithNext().groupingBy { it }.eachCount()
    val right = b.zipWithNext().groupingBy { it }.eachCount()
    val shared = left.entries.sumOf { (pair, count) -> minOf(count, right[pair] ?: 0) }
    // Two titles of one letter have no pairs, and differ in all they have.
    val pairs = a.length + b.length - 2
    return pairs > 0 && shared * 10 >= pairs * 3
}
