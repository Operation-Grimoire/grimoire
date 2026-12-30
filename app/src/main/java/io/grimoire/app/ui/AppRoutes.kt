package io.grimoire.app.ui

import androidx.core.os.bundleOf
import androidx.navigation.NavHostController
import io.grimoire.ui.icon.*
import androidx.annotation.StringRes
import androidx.compose.ui.graphics.vector.ImageVector
import io.grimoire.app.R
import io.grimoire.app.data.local.entity.ChapterEntity

internal enum class TopLevelDestination(
    val route: String,
    val icon: ImageVector,
    @param:StringRes val labelRes: Int,
    /** Filled variant shown while the tab is selected. */
    val selectedIcon: ImageVector = icon,
) {
    // Declaration order is the bottom-nav order: discover on the left,
    // Library in the centre, the utility tab last.
    Browse("browse", AppIcons.Explore, R.string.nav_browse, selectedIcon = AppIcons.ExploreFilled),
    Library("library", AppIcons.LocalLibrary, R.string.nav_library, selectedIcon = AppIcons.LocalLibraryFilled),
    More("more", AppIcons.MoreHoriz, R.string.nav_more),
}

// Subpages nested under a top-level graph that should still hide the bottom navbar.
internal val routesWithoutBottomBar = setOf(
    "nu_browser?mode={mode}",
    "nu_search",
    "nu_series?slug={slug}",
    "nu_bookmarks",
    "global_search",
    "global_search?q={q}",
)

internal const val ROUTE_BROWSE_HOME = "browse_home"
internal const val ROUTE_GLOBAL_SEARCH = "global_search"
internal const val ROUTE_GLOBAL_SEARCH_ARG = "global_search?q={q}"
internal const val ROUTE_NU_BROWSER = "nu_browser?mode={mode}"
internal const val ROUTE_NU_SEARCH = "nu_search"
internal const val ROUTE_NU_SERIES = "nu_series?slug={slug}"
internal const val ROUTE_NU_BOOKMARKS = "nu_bookmarks"
internal const val ROUTE_EXTENSION_MANAGE = "extensions?query={query}"

/**
 * Navigable form of [ROUTE_EXTENSION_MANAGE]. The constant above is the route
 * *pattern* — navigating to it verbatim delivers the literal text "{query}" as
 * the search prefill (the broken-tour bug, #316). Every programmatic
 * navigation goes through this builder instead.
 */
internal fun extensionManageRoute(query: String = ""): String =
    "extensions?query=${android.net.Uri.encode(query)}"
internal const val ROUTE_SOURCE_BROWSE = "browse/{pkg}?q={q}"
internal const val ROUTE_SOURCE_SETTINGS = "settings/source/{pkg}"
internal const val ROUTE_SOURCE_LANGUAGES = "settings/source/{pkg}/languages"
internal const val ROUTE_SOURCE_LOGIN = "login/{pkg}"
internal const val ROUTE_NOVEL_DETAIL = "novel?pkg={pkg}&url={url}&migrateFrom={migrateFrom}&sourceId={sourceId}"
internal const val ROUTE_MIGRATE = "migrate?novelId={novelId}"
internal const val ROUTE_DOWNLOADS = "downloads"
internal const val ROUTE_STATISTICS = "statistics"
internal const val ROUTE_UPDATES = "updates"
internal const val ROUTE_HISTORY = "history"
internal const val ROUTE_MANAGE_CATEGORIES = "library/categories"
internal const val ROUTE_UPDATE_ISSUES = "update_issues"
internal const val ROUTE_CRASH_REPORT = "crash_report"
internal const val ROUTE_SETTINGS_ROOT = "settings"
internal const val ROUTE_SETTINGS_SEARCH = "settings_search"
internal const val ROUTE_SETTINGS_LIBRARY_UPDATE = "settings/library_updates"
internal const val ROUTE_SETTINGS_APPEARANCE = "settings/appearance"
internal const val ROUTE_SETTINGS_LIBRARY = "settings/library"
internal const val ROUTE_SETTINGS_BROWSE = "settings/browse"
internal const val ROUTE_SETTINGS_LANGUAGES = "settings/languages"
internal const val ROUTE_SETTINGS_CONTENT_LANGUAGES = "settings/languages/content"
internal const val ROUTE_SETTINGS_READER = "settings/reader"
internal const val ROUTE_SETTINGS_TTS = "settings/tts"
internal const val ROUTE_SETTINGS_TTS_VOICE = "settings/tts/voice?lang={lang}"
internal const val ROUTE_ABOUT = "about"
internal const val ROUTE_TOURS = "tours"
internal const val ROUTE_SETTINGS_BACKUP = "settings/backup"
internal const val ROUTE_SETTINGS_DATA = "settings/data"
internal const val ROUTE_SETTINGS_PRIVACY = "settings/privacy"
internal const val ROUTE_SETTINGS_HIDDEN = "settings/hidden_categories"
internal const val ROUTE_SETTINGS_ACCOUNT = "settings/account"
internal const val ROUTE_SETTINGS_CONNECTIONS = "settings/connections"
internal const val ROUTE_SETTINGS_GITHUB = "settings/connections/github"
internal const val ROUTE_READER = "reader?pkg={pkg}&novelUrl={novelUrl}&chapterUrl={chapterUrl}&novelId={novelId}&continued={continued}"
internal const val ROUTE_WEBVIEW = "webview?url={url}"

/** Keep the beta 422/423 route unchanged. Navigation restores destinations by the hash of that string. */
internal fun NavHostController.openReader(arguments: android.os.Bundle) {
    navigate(requireNotNull(graph.findNode(ROUTE_READER)).id, arguments)
}

internal fun readerRoute(
    pkg: String, novelUrl: String, chapter: ChapterEntity,
    novelId: Long = chapter.novelId, continued: Boolean = false,
) = bundleOf(
    "pkg" to pkg, "novelUrl" to novelUrl, "chapterUrl" to chapter.url,
    "novelId" to novelId, "chapterId" to chapter.id, "continued" to continued,
)

/** Incognito banner open/close duration. */
internal const val BANNER_MS = 220

/**
 * Routes where the incognito banner is shown: Library, Browse and its sub-screens, and Novel
 * detail, where history would be recorded, plus History itself, where its absence shows. More
 * has the incognito switch, so it needs no banner. The reader, settings and the other tools
 * deliberately don't carry it.
 */
internal val routesWithIncognitoBanner = setOf(
    TopLevelDestination.Library.route,
    ROUTE_HISTORY,
    ROUTE_BROWSE_HOME,
    ROUTE_GLOBAL_SEARCH,
    ROUTE_GLOBAL_SEARCH_ARG,
    ROUTE_NU_BROWSER,
    ROUTE_NU_SEARCH,
    ROUTE_NU_SERIES,
    ROUTE_NU_BOOKMARKS,
    ROUTE_SOURCE_BROWSE,
    ROUTE_NOVEL_DETAIL,
)

/** Stable name for an externally-requested destination (e.g. from a notification tap). */
const val NAV_TARGET_UPDATES = "updates"

/** Stable name for the crash-report screen, surfaced on the first launch after a crash. */
const val NAV_TARGET_CRASH = "crash"

/** Stable name for jumping straight into Extension management (e.g. after onboarding). */
const val NAV_TARGET_EXTENSIONS = "extensions"

internal const val SETTINGS_GRAPH_ROUTE = "settings_graph"
