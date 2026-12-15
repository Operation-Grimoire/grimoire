package io.grimoire.reading.sync

/**
 * The text the service takes. It refuses a whole push that holds a value outside
 * these limits, so a mirror fits what it reads from the app's rows before it
 * compares it with sync or queues it. A length is a count of code points, as the
 * service counts it.
 */
object SyncLimits {
    /** The longest title, author, category name or source name. */
    const val TEXT = 500

    /** The longest address of a novel, a chapter or a cover. */
    const val URL = 2048

    /** [value] as the service takes it: cut to [TEXT], and null when it is empty. */
    fun text(value: String?): String? = value?.takeIf { it.isNotEmpty() }?.short(TEXT)

    /**
     * [value] when the service takes it as an address, or null. An address that is
     * too long is not cut: the start of one names something else, or nothing.
     */
    fun url(value: String?): String? = value?.takeIf { it.isNotEmpty() && it.codePointCount(0, it.length) <= URL }
}

/** The first [max] code points. A cut never falls inside a character that takes two `Char`s. */
internal fun String.short(max: Int): String =
    if (codePointCount(0, length) <= max) this else substring(0, offsetByCodePoints(0, max))
