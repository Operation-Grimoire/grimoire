package io.grimoire.app.ui.screen.search

import android.content.Context
import android.content.res.Configuration
import androidx.annotation.StringRes
import io.grimoire.app.ui.settings.SettingEntry
import io.grimoire.app.ui.settings.SettingNeed
import java.lang.Character.UnicodeScript
import java.text.Normalizer
import java.util.Locale

/** The texts of one [entry] that a search looks at, the most telling first. */
internal data class SearchableSetting(val entry: SettingEntry, val fields: List<List<String>>)

/** Every entry search can show. [text] and [english] read a string in the app's language and in English. */
internal fun settingsIndex(text: (Int) -> String, english: (Int) -> String): List<SearchableSetting> =
    SettingEntry.entries.filter { it.inSearch }.map { entry ->
        SearchableSetting(
            entry,
            listOf(
                searchWords(text(entry.title)),
                entry.words?.let { searchWords(text(it)) }.orEmpty(),
                searchWords(text(entry.page.title)) + entry.section?.let { searchWords(text(it)) }.orEmpty(),
                searchWords(english(entry.title)),
            ),
        )
    }

/** [settingsIndex] from the strings of [context]. Pass an activity: the app's own context keeps the old language. */
internal fun settingsIndex(context: Context): List<SearchableSetting> {
    val config = Configuration(context.resources.configuration).apply { setLocale(Locale.ENGLISH) }
    val english = context.createConfigurationContext(config)
    fun textIn(from: Context) = { id: Int -> from.getString(id) }
    return settingsIndex(textIn(context), textIn(english))
}

/** The [SettingNeed]s that hold on this device now. */
internal fun metNeeds(
    dynamicColor: Boolean,
    gitHub: Boolean,
    signedIn: Boolean,
    hasPin: Boolean,
    unlocked: Boolean,
    extensionSyncAvailable: Boolean = false,
    sourceBooks: Boolean = false,
    lockerBooks: Boolean = false,
): Set<SettingNeed> = SettingNeed.entries.filterTo(mutableSetOf()) { need ->
    when (need) {
        SettingNeed.DynamicColor -> dynamicColor
        SettingNeed.GitHub -> gitHub
        SettingNeed.SignedIn -> signedIn
        SettingNeed.ExtensionSync -> signedIn && extensionSyncAvailable
        SettingNeed.SourceBooks -> signedIn && sourceBooks
        SettingNeed.LockerBooks -> signedIn && lockerBooks
        SettingNeed.NoPin -> !hasPin
        SettingNeed.HiddenUnlocked -> hasPin && unlocked
    }
}

/**
 * The entries that match every word of [query], or null for a blank one. An entry whose title
 * has all the words comes first; after that, one is as good as its worst word.
 */
internal fun searchSettings(index: List<SearchableSetting>, query: String, met: Set<SettingNeed>): List<SettingEntry>? {
    if (query.isBlank()) return null
    val typed = splitWords(query)
    if (typed.isEmpty()) return emptyList()
    return index
        .filter { it.entry.needs == null || it.entry.needs in met }
        .mapNotNull { setting -> setting.rank(typed)?.let { it to setting.entry } }
        .sortedBy { it.first }
        .map { it.second }
}

private fun SearchableSetting.rank(typed: List<String>): Int? {
    var worst = 0
    for (word in typed) worst = maxOf(worst, rank(word) ?: return null)
    return worst
}

/** Two steps per field: a word that starts with [typed] beats one that only has it inside. */
private fun SearchableSetting.rank(typed: String): Int? {
    val inside = typed.length >= MIN_INSIDE || typed.any(::isWrittenWithoutSpaces)
    fields.forEachIndexed { field, words ->
        if (words.any { it.startsWith(typed) }) return field * 2
        if (inside && words.any { typed in it }) return field * 2 + 1
    }
    return null
}

/** The words of [text], and hyphenated ones joined up as well, so "wifi" finds "Wi-Fi". */
internal fun searchWords(text: String): List<String> =
    (splitWords(text) + splitWords(text.replace(JOINERS, ""))).distinct()

private fun splitWords(text: String): List<String> = plain(text).split(BETWEEN_WORDS).filter { it.isNotEmpty() }

/** [text] without capitals and accents. Thai vowels and Japanese voicing marks stay: they are letters there. */
private fun plain(text: String): String =
    Normalizer.normalize(text.lowercase(Locale.ROOT), Normalizer.Form.NFKD)
        .replace(ACCENTS, "")
        // Letters that Unicode does not take apart. Turkish and English use i, ı, I and İ for each other.
        .replace('ı', 'i').replace('ł', 'l').replace('đ', 'd').replace("ß", "ss")

private fun isWrittenWithoutSpaces(char: Char): Boolean = UnicodeScript.of(char.code) in SCRIPTS_WITHOUT_SPACES

private val SCRIPTS_WITHOUT_SPACES = setOf(
    UnicodeScript.HAN, UnicodeScript.HIRAGANA, UnicodeScript.KATAKANA, UnicodeScript.THAI,
    // Korean has spaces, but one short word often sits inside a longer one.
    UnicodeScript.HANGUL,
)

/** Latin, Greek and Cyrillic accents, Arabic vowel marks and hamzas, and the dot of Hindi letters. */
private val ACCENTS = Regex("[\\u0300-\\u036F\\u0640\\u064B-\\u065F\\u0670\\u093C]")
private val JOINERS = Regex("[-\\u2010\\u2011'\\u2019]")
private val BETWEEN_WORDS = Regex("[^\\p{L}\\p{M}\\p{N}]+")

/** Shorter words match only the start of a word, or "on" would find half the list. */
private const val MIN_INSIDE = 3
