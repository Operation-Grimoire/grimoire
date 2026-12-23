package io.grimoire.app.ui.screen.extensions

import io.grimoire.api.model.lang.Language
import io.grimoire.app.extension.repo.ExtensionItem

/** Filtered extension lists, plus what the filters can offer. */
data class ExtensionsUi(
    val installed: List<ExtensionItem> = emptyList(),
    val available: List<ExtensionItem> = emptyList(),
    val updates: List<ExtensionItem> = emptyList(),
    val languages: List<String> = emptyList(),
    val updateCount: Int = 0,
    val shadowedSharedPackages: List<String> = emptyList(),
    /** Whether there is anything to list at all, before filtering. */
    val hasAny: Boolean = false,
) {
    fun inSection(section: ExtensionSection): List<ExtensionItem> = when (section) {
        ExtensionSection.ALL -> installed + available
        ExtensionSection.INSTALLED -> installed
        ExtensionSection.AVAILABLE -> available
        ExtensionSection.UPDATES -> updates
    }
}

internal fun projectExtensions(
    all: List<ExtensionItem>,
    query: String,
    languages: Set<String>,
    adultFilter: AdultFilter,
): ExtensionsUi {
    val q = query.trim()
    fun matchesLanguage(code: String): Boolean {
        if (languages.isEmpty() || code.lowercase() in languages) return true
        // Multi-language sources may well cover the chosen language.
        val lang = Language.fromCode(code)
        return lang == Language.MULTI || lang == Language.UNKNOWN
    }
    fun matches(item: ExtensionItem): Boolean =
        (q.isEmpty() || item.name.contains(q, ignoreCase = true)) &&
            matchesLanguage(item.lang) &&
            when (adultFilter) {
                AdultFilter.ALL -> true
                AdultFilter.HIDE -> !item.isAdult
                AdultFilter.ONLY -> item.isAdult
            }

    val (available, installed) = all.partition { it is ExtensionItem.Available }
    val shownInstalled = installed.filter(::matches).sortedBy { it.name.lowercase() }
    return ExtensionsUi(
        installed = shownInstalled,
        available = available.filter(::matches).sortedBy { it.name.lowercase() },
        updates = shownInstalled.filter { it.hasUpdate },
        languages = all.map { it.lang.lowercase() }.filter { it != "all" }.distinct().sorted(),
        updateCount = installed.count { it.hasUpdate },
        shadowedSharedPackages = all.filter { it.hasShadowedSharedCopy }.map { it.packageName },
        hasAny = all.isNotEmpty(),
    )
}

internal val ExtensionItem.hasUpdate: Boolean
    get() = this is ExtensionItem.Installed && hasUpdate

/** Why the extension list is empty, which decides the way out it offers. */
internal enum class ExtensionsEmpty { NO_MATCHES, NONE_INSTALLED, UP_TO_DATE, LOAD_FAILED, NO_REPOSITORIES, NOTHING_FOUND }

internal fun extensionsEmptyReason(
    hasAny: Boolean,
    narrowed: Boolean,
    section: ExtensionSection,
    hasRepositories: Boolean,
    loadFailed: Boolean,
): ExtensionsEmpty = when {
    hasAny && !narrowed && section == ExtensionSection.INSTALLED -> ExtensionsEmpty.NONE_INSTALLED
    hasAny && !narrowed && section == ExtensionSection.UPDATES -> ExtensionsEmpty.UP_TO_DATE
    !hasRepositories && (!hasAny || section == ExtensionSection.AVAILABLE) -> ExtensionsEmpty.NO_REPOSITORIES
    loadFailed && (!hasAny || section == ExtensionSection.AVAILABLE) -> ExtensionsEmpty.LOAD_FAILED
    hasAny -> ExtensionsEmpty.NO_MATCHES
    else -> ExtensionsEmpty.NOTHING_FOUND
}
