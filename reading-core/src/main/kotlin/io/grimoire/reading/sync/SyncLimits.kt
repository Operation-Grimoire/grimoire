package io.grimoire.reading.sync

/**
 * What the service takes. It refuses a whole push that holds a value outside
 * these limits, so a mirror fits what it reads from the app's rows before it
 * compares it with sync or queues it. A length is a count of code points, as the
 * service counts it.
 */
object SyncLimits {
    /** The longest title, author, category name or source name. */
    const val TEXT = 500

    /** The longest extension repository name. */
    const val REPO_NAME = 100

    /** The longest BCP-47-like language tag on a synced extension. */
    const val LANGUAGE_TAG = 16

    /** The longest address of a novel, a chapter or a cover. */
    const val URL = 2048

    /** The highest chapter number. The lowest is 0. */
    const val CHAPTER_NUMBER = 1_000_000_000.0

    /** [value] as the service takes it: cut to [TEXT], and null when it is empty. */
    fun text(value: String?): String? = value?.takeIf { it.isNotEmpty() }?.short(TEXT)

    /** A repository display name: trimmed, cut to [REPO_NAME] code points, and null when blank. */
    fun repoName(value: String?): String? = value?.trim()?.takeIf { it.isNotEmpty() }?.short(REPO_NAME)?.trimEnd()?.takeIf { it.isNotEmpty() }

    /** A synced extension language tag (`[a-zA-Z0-9-]{1,16}`), or null when absent/invalid. */
    fun languageTag(value: String?): String? = value?.trim()?.takeIf { SyncRepoUrls.isValidLanguageTag(it) }

    /**
     * [value] when the service takes it as an address, or null. An address that is
     * too long is not cut: the start of one names something else, or nothing.
     */
    fun url(value: String?): String? = value?.takeIf { it.isNotEmpty() && it.codePointCount(0, it.length) <= URL }

    /** A chapter's title as the service takes it: trimmed, cut to [TEXT], and null when it is blank. */
    fun chapterTitle(value: String?): String? = text(value?.trim())?.trimEnd()

    /**
     * A chapter's number as the service takes it, or null for one it would refuse: less
     * than 0, as a source gives for a chapter with no number, more than [CHAPTER_NUMBER],
     * or no number at all.
     */
    fun chapterNumber(value: Double?): Double? = value?.takeIf { it in 0.0..CHAPTER_NUMBER }?.plus(0.0) // -0.0 is 0.0
}

/** The first [max] code points. A cut never falls inside a character that takes two `Char`s. */
internal fun String.short(max: Int): String =
    if (codePointCount(0, length) <= max) this else substring(0, offsetByCodePoints(0, max))
