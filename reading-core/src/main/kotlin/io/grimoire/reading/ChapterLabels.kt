package io.grimoire.reading

import java.text.Normalizer
import java.util.Locale

// Compare just the words left after the chapter number, as in the chapter matcher.
private val apostrophes = Regex("['’‘`´]")
private val thousands = Regex("(?<=\\d),(?=\\d{3}(?!\\d))")
private val punctuation = Regex("(?:(?<!\\d)\\.|\\.(?!\\d)|[^\\p{L}\\p{M}\\p{N}.])+")
private const val NUMBER = "(\\d+(?:\\.\\d+)?)"
private const val CHAPTER = "(?:chapter|chap|chp|ch|c|episode|ep)"
private val labelled = Regex("^(?:(?:volume|vol|v|book|season) ?$NUMBER ?)?$CHAPTER ?$NUMBER(?![\\d.])(.*)$")
private val unlabelled = Regex("^\\p{L}{0,12} ?$NUMBER(?![\\d.]) ?[章话話回화장]?(.*)$")
private val digits = Regex("\\d+(?:\\.\\d+)?")

internal fun Label.words(): String {
    if (title.isNullOrBlank()) return ""
    val plain = Normalizer.normalize(title, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
        .replace(apostrophes, "").replace(thousands, "").replace(punctuation, " ").trim()
    labelled.find(plain)?.let { return it.groupValues[3].trim() }
    unlabelled.find(plain)?.let {
        if (it.groupValues[1].toFloatOrNull() == (known?.toFloat() ?: -1f)) return it.groupValues[2].trim()
    }
    return plain
}

// Some titles keep the chapter number after parsing, for example "Side Story 24".
internal fun Label.sameExceptNumber(other: Label): Boolean {
    fun Label.withoutNumber() = digits.replace(words()) {
        if (it.value.toDoubleOrNull() == known) "#" else it.value
    }
    return withoutNumber() == other.withoutNumber()
}

// Renumbering a book often changes only the digits in "Chapter 12: …".
// For this exact prefix and delimiter the full parser always removes the number.
private fun String.simpleNumberEnd(): Int {
    if (!startsWith("Chapter ")) return -1
    var end = "Chapter ".length
    while (end < length && this[end] in '0'..'9') end++
    if (end == "Chapter ".length || end < length && this[end] != ':') return -1
    return end
}

internal fun Label.compatibleWith(other: Label): Boolean {
    if (this == other || title.isNullOrBlank() || other.title.isNullOrBlank()) return true
    val leftEnd = title.simpleNumberEnd()
    val rightEnd = other.title.simpleNumberEnd()
    if (leftEnd == title.length || rightEnd == other.title.length) return true
    if (leftEnd >= 0 && rightEnd >= 0 && title.length - leftEnd == other.title.length - rightEnd &&
        title.regionMatches(leftEnd, other.title, rightEnd, title.length - leftEnd)) return true
    val a = words()
    if (a.isEmpty()) return true
    val b = other.words()
    if (b.isEmpty() || a == b) return true
    if (digits.findAll(a).map { it.value }.toList() != digits.findAll(b).map { it.value }.toList()) return false

    // At least 60% of adjacent letter pairs must agree, including repeated pairs.
    val left = a.zipWithNext().groupingBy { it }.eachCount()
    val right = b.zipWithNext().groupingBy { it }.eachCount()
    val shared = left.entries.sumOf { (pair, count) -> minOf(count, right[pair] ?: 0) }
    val pairs = a.length + b.length - 2
    return pairs > 0 && shared * 10 >= pairs * 3
}
