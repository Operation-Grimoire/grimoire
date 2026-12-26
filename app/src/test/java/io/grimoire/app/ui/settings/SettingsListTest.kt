package io.grimoire.app.ui.settings

import io.grimoire.app.R
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Search can only find what the list has, so the list and the pages must say the same. */
class SettingsListTest {
    private val screens = File("src/main/java/io/grimoire/app/ui/screen")

    /** Which entries the screens use. The search screen handles any entry, so it doesn't count. */
    private val used: Set<SettingEntry> = screens.kotlinFiles()
        .filter { it.parentFile.name != "search" }
        .flatMap { file -> Regex("""SettingEntry\.(\w+)""").findAll(file.readText()).map { it.groupValues[1] } }
        .mapNotNull(SettingEntry::named)
        .toSet()

    @Test fun everyRowOfTheListIsOnAPage() {
        assertEquals(emptyList<SettingEntry>(), SettingEntry.entries.filter { it.hasRow && it !in used })
    }

    /** A setting named by a string instead of an entry is one that search can't find. */
    @Test fun aPageNamesItsSettingsFromTheList() {
        val named = Regex("""(?:headlineContent = \{\s*Text\(|Settings\w+Row\(\s*(?:title = )?|SheetSwitchRow\(\s*|StepperRow\(\s*(?:label = )?)stringResource\(\s*R\.string\.(\w+)""")
        val names = settingsPages().flatMap { file -> named.findAll(file.readText()).map { it.groupValues[1] } }
        assertEquals(notSettings, names.toSet())
    }

    /** These rows take any name. They are for names the user or a source gave, and for languages. */
    @Test fun onlyRowsWithoutAnEntryUseTheRowsThatTakeAnyName() {
        val rows = Regex("""import io\.grimoire\.app\.ui\.screen\.settings\.common\.Settings(?:Nav|Switch)Row""")
        val files = screens.kotlinFiles().filter { rows.containsMatchIn(it.readText()) }.map { it.name }
        assertEquals(setOf("HiddenCategoriesSettingsScreen.kt", "SourceSettingsScreen.kt"), files.toSet())
    }

    /** The pages the list describes. Sources and the GitHub sign-in have pages of their own that search opens as a whole. */
    private fun settingsPages() = File(screens, "settings").kotlinFiles()
        .filter { it.parentFile.name !in setOf("common", "source", "connections", "github") }

    /** Rows that show or explain something, and what a switch above them reveals. */
    private val notSettings = setOf(
        "about_version", "account_what_syncs", "book_locker_title", "hidden_locked", "hidden_setup_benefit", "tts_install_voices",
        "schedule_every", "schedule_time_of_day", "reader_mark_at", "reader_settings_within_last",
    )

    private fun File.kotlinFiles() = walk().filter { it.extension == "kt" }

    @Test fun everyPageCanBeOpenedFromTheList() {
        val opened = SettingEntry.entries.mapNotNull { it.opens }.toSet()
        assertEquals(listOf(SettingsPage.More), SettingsPage.entries.filter { it.route !in opened })
    }

    @Test fun aHiddenRowPointsAtARowOfItsOwnPage() {
        for (entry in SettingEntry.entries) {
            val under = generateSequence(entry) { it.shownUnder }.take(5).toList()
            assertTrue("$entry", under.size < 5 && under.all { it.page == entry.page })
        }
    }

    @Test fun rowsOfAPageHaveNamesOfTheirOwn() {
        for ((page, entries) in SettingEntry.entries.groupBy { it.page }) {
            assertEquals("$page", entries.size, entries.distinctBy { it.title }.size)
        }
    }

    @Test fun everySearchWordStringIsUsed() {
        val words = R.string::class.java.fields.filter { it.name.startsWith("search_words_") }.associate { it.getInt(null) to it.name }
        val unused = words - SettingEntry.entries.mapNotNull { it.words }.toSet()
        assertEquals(emptyList<String>(), unused.values.toList())
    }
}
