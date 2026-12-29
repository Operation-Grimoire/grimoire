package io.grimoire.app.ui.screen.extensions

import io.grimoire.app.extension.ExtensionInfo
import io.grimoire.app.extension.LoadedExtension
import io.grimoire.app.extension.repo.ExtensionItem
import io.grimoire.app.extension.repo.RemoteExtension
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExtensionsProjectionTest {

    private fun remote(name: String, lang: String, adult: String) = RemoteExtension(
        name = name,
        pkg = "io.grimoire.extension.$name",
        lang = lang,
        baseUrl = "https://$name.test",
        versionCode = 2,
        versionName = "1.2",
        apk = "$name.apk",
        url = "https://example.test/$name.apk",
        sha256 = "a".repeat(64),
        adultContent = adult,
    )

    private fun available(name: String, lang: String = "en", adult: String = "NONE") =
        ExtensionItem.Available(remote(name, lang, adult))

    private fun installed(name: String, versionCode: Long, lang: String = "en") = ExtensionItem.Installed(
        LoadedExtension(
            info = ExtensionInfo(
                packageName = "io.grimoire.extension.$name",
                label = name,
                versionName = "1.1",
                versionCode = versionCode,
                sourceClassName = name,
                apkPath = "/data/app/$name.apk",
            ),
            source = null,
        ),
        remote(name, lang, "NONE"),
    )

    private fun List<ExtensionItem>.names() = map { it.name }

    private val all = listOf(
        available("Zeta"),
        available("alpha", lang = "fr"),
        available("Night", adult = "FULL"),
        available("World", lang = "all"),
        installed("Old", versionCode = 1),
        installed("Current", versionCode = 2),
    )

    @Test
    fun `sections are sorted by name and updates come from installed ones`() {
        val ui = projectExtensions(all, "", emptySet(), AdultFilter.ALL)
        assertEquals(listOf("Current", "Old"), ui.inSection(ExtensionSection.INSTALLED).names())
        assertEquals(listOf("alpha", "Night", "World", "Zeta"), ui.inSection(ExtensionSection.AVAILABLE).names())
        assertEquals(listOf("Old"), ui.inSection(ExtensionSection.UPDATES).names())
        assertEquals(listOf("en", "fr"), ui.languages)
        assertEquals(1, ui.updateCount)
    }

    @Test
    fun `a language keeps sources that cover several languages`() {
        val ui = projectExtensions(all, "", setOf("fr"), AdultFilter.ALL)
        assertEquals(listOf("alpha", "World"), ui.available.names())
        // Filtering does not hide that updates exist.
        assertEquals(1, ui.updateCount)
    }

    @Test
    fun `a language leaves installed extensions, updates and search results alone`() {
        val ui = projectExtensions(all, "", setOf("fr"), AdultFilter.ALL)
        assertEquals(listOf("Current", "Old"), ui.installed.names())
        assertEquals(listOf("Old"), ui.updates.names())
        assertEquals(2, ui.hiddenByLanguage)

        val searched = projectExtensions(all, "zeta", setOf("fr"), AdultFilter.ALL)
        assertEquals(listOf("Zeta"), searched.available.names())
        assertEquals(0, searched.hiddenByLanguage)

        // What another filter already leaves out is not blamed on the language.
        assertEquals(1, projectExtensions(all, "", setOf("fr"), AdultFilter.HIDE).hiddenByLanguage)
    }

    @Test
    fun `one language written in two ways is one choice`() {
        assertEquals(languageKey("pt-br"), languageKey("pt-BR"))
        val ui = projectExtensions(listOf(available("A", "pt-BR"), available("B", "pt-br")), "", setOf(languageKey("pt-BR")), AdultFilter.ALL)
        assertEquals(1, ui.languages.size)
        assertEquals(listOf("A", "B"), ui.available.names())
    }

    @Test
    fun `search and the adult filter narrow the list`() {
        assertEquals(listOf("Zeta"), projectExtensions(all, " zeT ", emptySet(), AdultFilter.ALL).available.names())
        assertEquals(listOf("Night"), projectExtensions(all, "", emptySet(), AdultFilter.ONLY).available.names())
        assertFalse("Night" in projectExtensions(all, "", emptySet(), AdultFilter.HIDE).available.names())
        assertTrue(projectExtensions(all, "none", emptySet(), AdultFilter.ALL).hasAny)
    }

    @Test
    fun aRefreshWithoutRepositoriesKeepsTheEmptyPageVisible() {
        val empty = ExtensionsUi()
        assertFalse(empty.showLoadingRows(fetching = false, hasRepositories = false))
        assertFalse(empty.showLoadingRows(fetching = true, hasRepositories = false))
        assertTrue(empty.showLoadingRows(fetching = true, hasRepositories = true))
        assertFalse(ExtensionsUi(hasAny = true).showLoadingRows(fetching = true, hasRepositories = true))
    }

    private fun reason(
        hasAny: Boolean = true,
        narrowed: Boolean = false,
        section: ExtensionSection = ExtensionSection.ALL,
        hasRepositories: Boolean = true,
        loadFailed: Boolean = false,
        hiddenByLanguage: Boolean = false,
    ) = extensionsEmptyReason(hasAny, narrowed, section, hasRepositories, loadFailed, hiddenByLanguage)

    @Test
    fun `an empty list says why`() {
        assertEquals(ExtensionsEmpty.NO_REPOSITORIES, reason(hasAny = false, hasRepositories = false, loadFailed = true))
        assertEquals(ExtensionsEmpty.LOAD_FAILED, reason(hasAny = false, loadFailed = true))
        assertEquals(ExtensionsEmpty.LOAD_FAILED, reason(section = ExtensionSection.AVAILABLE, loadFailed = true))
        assertEquals(ExtensionsEmpty.NOTHING_FOUND, reason(hasAny = false))
        assertEquals(ExtensionsEmpty.NONE_INSTALLED, reason(section = ExtensionSection.INSTALLED))
        assertEquals(ExtensionsEmpty.UP_TO_DATE, reason(section = ExtensionSection.UPDATES))
        assertEquals(ExtensionsEmpty.NO_MATCHES, reason(section = ExtensionSection.UPDATES, narrowed = true))
        assertEquals(ExtensionsEmpty.NO_MATCHES, reason(narrowed = true))
        assertEquals(ExtensionsEmpty.OTHER_LANGUAGES, reason(section = ExtensionSection.AVAILABLE, hiddenByLanguage = true))
        assertEquals(ExtensionsEmpty.NONE_INSTALLED, reason(section = ExtensionSection.INSTALLED, hiddenByLanguage = true))
    }
}
