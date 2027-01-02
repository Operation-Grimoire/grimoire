package io.grimoire.app.ui.screen.search

import io.grimoire.app.R
import io.grimoire.app.auth.account.AccountInfo
import io.grimoire.app.auth.account.AccountState
import io.grimoire.app.auth.account.AccountSyncState
import io.grimoire.app.ui.settings.SettingEntry
import io.grimoire.app.ui.settings.SettingNeed
import io.grimoire.app.ui.settings.SettingsPage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** Searches the strings the app ships, so a translation that can't be found shows up here. */
class SettingsSearchTest {
    @Test fun extensionSearchRequiresAMatchingSettledAccount() {
        val current = AccountSyncState(AccountState.SignedIn(AccountInfo("a", null, null)))
        assertTrue(extensionSearchAvailable("a", current))
        assertFalse(extensionSearchAvailable("b", current))
        assertFalse(extensionSearchAvailable("a", current.copy(libraryChoice = true)))
        assertFalse(extensionSearchAvailable(null, AccountSyncState()))
    }

    private val everything = SettingNeed.entries.toSet()

    private fun search(query: String, language: String = "", met: Set<SettingNeed> = everything): List<SettingEntry> =
        checkNotNull(searchSettings(index(language), query, met)) { "\"$query\" counts as blank" }

    private fun assertFinds(entry: SettingEntry, query: String, language: String = "") {
        val found = search(query, language)
        assertTrue("\"$query\" in \"$language\" finds $found", entry in found)
    }

    @Test fun aBlankSearchHasNoAnswerAndAStrangeOneHasNoResults() {
        assertNull(searchSettings(index(""), "  ", everything))
        assertEquals(emptyList<SettingEntry>(), search("xyzzy"))
        assertEquals(emptyList<SettingEntry>(), search("?!"))
    }

    @Test fun titlesComeBeforeOtherWordsAndThoseBeforePages() {
        val index = settingsIndex(
            text = { id ->
                when (id) {
                    SettingEntry.UsageAnalytics.title -> "Moon"
                    SettingEntry.CrashReports.title -> "Halfmoon"
                    SettingEntry.Theme.words -> "sun, moon"
                    SettingsPage.HiddenCategories.title -> "Moon"
                    else -> "-"
                }
            },
            english = { id -> if (id == SettingEntry.Updates.title) "Moon" else "-" },
        )
        val found = searchSettings(index, "moon", everything).orEmpty()
        assertEquals(listOf(SettingEntry.UsageAnalytics, SettingEntry.CrashReports, SettingEntry.Theme), found.take(3))
        assertEquals(setOf(SettingsPage.HiddenCategories), found.drop(3).dropLast(1).map { it.page }.toSet())
        assertEquals(SettingEntry.Updates, found.last())
    }

    @Test fun aPageComesBeforeTheSettingsOnIt() {
        assertEquals(SettingEntry.Reader, search("reader").first())
        assertTrue(SettingEntry.LineHeight in search("reader"))
    }

    @Test fun everyWordMustMatchInAnyOrderAndAnyField() {
        assertEquals(listOf(SettingEntry.BackupOnWifi), search("wifi backup"))
        assertEquals(search("wifi backup"), search("Backup  Wi-Fi"))
        assertEquals(emptyList<SettingEntry>(), search("backup xyzzy"))
    }

    @Test fun otherWordsFindASetting() {
        assertEquals(SettingEntry.ReadAloud, search("text to speech").first())
        assertEquals(SettingEntry.Haptics, search("vibration").first())
        assertEquals(SettingEntry.Theme, search("dark mode").first())
        assertFinds(SettingEntry.Storage, "cache")
        assertFinds(SettingEntry.ContentLanguages, "source language")
    }

    @Test fun aHeadingFindsTheSettingsUnderIt() {
        assertFinds(SettingEntry.NovelUpdatesOnBrowse, "novelupdates")
    }

    @Test fun shortWordsMatchOnlyTheStartOfAWord() {
        assertFalse(SettingEntry.Incognito in search("og"))
        assertFinds(SettingEntry.Incognito, "in")
    }

    @Test fun capitalsAndAccentsDontMatter() {
        assertFinds(SettingEntry.FontSize, "SCHRIFTGROSSE", "de")
        assertFinds(SettingEntry.Statistics, "estadisticas", "es")
        assertFinds(SettingEntry.Library, "thu vien", "vi")
        assertFinds(SettingEntry.Updates, "ОБНОВЛЕНИЯ", "ru")
        assertEquals(search("schriftgröße", "de"), search("SCHRIFTGRÖSSE", "de"))
    }

    @Test fun partOfALongWordMatches() {
        assertFinds(SettingEntry.ContentLanguages, "sprachen", "de")
        // Without the article that Arabic writes onto the word.
        assertFinds(SettingEntry.Library, "مكتبة", "ar")
    }

    @Test fun turkishLettersMatchHoweverTheyAreTyped() {
        for (query in listOf("İstatistikler", "istatistik", "ISTATISTIK", "ıstatıstık")) {
            assertFinds(SettingEntry.Statistics, query, "tr")
        }
        for (query in listOf("yazı", "YAZI", "yazi")) assertFinds(SettingEntry.FontSize, query, "tr")
    }

    @Test fun japaneseChineseKoreanAndThaiMatchAnyPart() {
        assertFinds(SettingEntry.FontSize, "サイズ", "ja")
        assertFinds(SettingEntry.ContentLanguages, "言語", "ja")
        assertFinds(SettingEntry.ContentLanguages, "语言", "zh")
        assertFinds(SettingEntry.ContentLanguages, "언어", "ko")
        assertFinds(SettingEntry.ContentLanguages, "เนื้อหา", "th")
        assertFinds(SettingEntry.FontSize, "อักษร", "th")
    }

    @Test fun thaiVowelsAreNotAccents() {
        // ปิด (close) and ปัด (swipe) differ only in the vowel above.
        assertFalse(searchWords("ปิด") == searchWords("ปัด"))
    }

    @Test fun theEnglishNameIsFoundInEveryLanguage() {
        for (language in languages) {
            assertFinds(SettingEntry.LineHeight, "line height", language)
            assertFinds(SettingEntry.Haptics, "haptic", language)
        }
    }

    @Test fun everyEntryIsFoundByItsOwnTitle() {
        for (language in languages + "") {
            val texts = strings(language)
            for (entry in SettingEntry.entries.filter { it.inSearch }) {
                assertFinds(entry, texts.getValue(names.getValue(entry.title)), language)
            }
        }
    }

    @Test fun aRowSearchCoversByItsPageIsLeftOut() {
        assertFalse(SettingEntry.ReadAloudSwitch in search("read aloud"))
        assertTrue(SettingEntry.ReadAloud in search("read aloud"))
    }

    @Test fun eachNeedHoldsWhenItsPartOfTheDeviceDoes() {
        fun met(
            dynamicColor: Boolean = false, gitHub: Boolean = false, signedIn: Boolean = false,
            hasPin: Boolean = true, unlocked: Boolean = false,
        ) = metNeeds(dynamicColor, gitHub, signedIn, hasPin, unlocked)
        assertEquals(emptySet<SettingNeed>(), met())
        assertEquals(setOf(SettingNeed.DynamicColor), met(dynamicColor = true))
        assertEquals(setOf(SettingNeed.GitHub), met(gitHub = true))
        assertEquals(setOf(SettingNeed.SignedIn), met(signedIn = true))
        assertEquals(setOf(SettingNeed.NoPin), met(hasPin = false))
        assertEquals(setOf(SettingNeed.HiddenUnlocked), met(unlocked = true))
        assertEquals(
            setOf(SettingNeed.SignedIn, SettingNeed.LockerBooks, SettingNeed.NoPin),
            metNeeds(dynamicColor = false, gitHub = false, signedIn = true, hasPin = false, unlocked = false, lockerBooks = true),
        )
        assertEquals(
            setOf(SettingNeed.NoPin),
            metNeeds(dynamicColor = false, gitHub = false, signedIn = false, hasPin = false, unlocked = false, lockerBooks = true),
        )
        // Without a PIN there is nothing to unlock.
        assertEquals(setOf(SettingNeed.NoPin), met(hasPin = false, unlocked = true))
    }

    @Test fun savingBooksAutomaticallyIsFoundOnlyWhereItsRowIs() {
        fun canFind(signedIn: Boolean, shown: Boolean) = SettingEntry.SaveSourceBooks in search(
            "Save books from sources automatically", met = metNeeds(false, false, signedIn, false, false, sourceBooks = shown),
        )
        assertFalse(canFind(false, true))
        assertFalse(canFind(true, false))
        assertTrue(canFind(true, true))
    }

    @Test fun extensionSwitchRequiresBothASessionAndAnAdapter() {
        fun canFind(signedIn: Boolean, available: Boolean, unlocked: Boolean = false): Boolean {
            val needs = metNeeds(false, false, signedIn, true, unlocked, extensionSyncAvailable = available)
            return SettingEntry.SyncExtensions in search("Repositories and extensions", met = needs)
        }
        assertFalse(canFind(false, true))
        assertFalse(canFind(true, false))
        assertTrue(canFind(true, true))
        assertTrue(canFind(true, true, unlocked = true))
    }

    @Test fun anEntryIsLeftOutUntilItsNeedHolds() {
        for (entry in SettingEntry.entries.filter { it.needs != null }) {
            val title = strings("").getValue(names.getValue(entry.title))
            assertFalse("$entry", entry in search(title, met = everything - entry.needs!!))
            assertTrue("$entry", entry in search(title, met = setOf(entry.needs)))
        }
    }

    private companion object {
        val res = File("src/main/res")
        val languages = res.listFiles { f -> f.name.startsWith("values-") && File(f, "search_strings.xml").exists() }!!
            .map { it.name.removePrefix("values-") }.sorted()

        /** Resource ids to names, to look a string up in its file. */
        val names: Map<Int, String> = R.string::class.java.fields.associate { it.getInt(null) to it.name }
        val stringsByLanguage = mutableMapOf<String, Map<String, String>>()
        val indexes = mutableMapOf<String, List<SearchableSetting>>()

        fun strings(language: String): Map<String, String> = stringsByLanguage.getOrPut(language) {
            File(res, if (language.isEmpty()) "values" else "values-$language")
                .listFiles { f -> f.name.endsWith("strings.xml") }!!
                .flatMap { file ->
                    val nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).getElementsByTagName("string")
                    (0 until nodes.length).map { nodes.item(it) as Element }
                }
                .associate { it.getAttribute("name") to it.textContent.replace("\\'", "'") }
        }

        fun index(language: String): List<SearchableSetting> = indexes.getOrPut(language) {
            settingsIndex(
                text = { strings(language).getValue(names.getValue(it)) },
                english = { strings("").getValue(names.getValue(it)) },
            )
        }
    }
}
