package io.grimoire.app.ui.settings

import io.grimoire.app.R
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Search can only find what the list has, so the list and the pages must say the same. */
class SettingsListTest {
    /** Which entries the screens use. The search screen handles any entry, so it doesn't count. */
    private val used: Set<SettingEntry> = File("src/main/java/io/grimoire/app/ui/screen").walk()
        .filter { it.extension == "kt" && it.parentFile.name != "search" }
        .flatMap { file -> Regex("""SettingEntry\.(\w+)""").findAll(file.readText()).map { it.groupValues[1] } }
        .mapNotNull(SettingEntry::named)
        .toSet()

    /** A page may still use rows of its own, but one that takes any row from the list takes them all. */
    @Test fun aPageShowsEveryRowTheListGivesIt() {
        for ((page, entries) in SettingEntry.entries.filter { it.hasRow }.groupBy { it.page }) {
            if (entries.none(used::contains)) continue
            assertEquals("Rows of $page that the page doesn't show", emptyList<SettingEntry>(), entries.filterNot(used::contains))
        }
    }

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
