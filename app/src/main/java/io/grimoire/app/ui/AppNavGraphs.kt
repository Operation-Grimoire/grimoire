package io.grimoire.app.ui

import io.grimoire.app.data.book.LOCAL_PKG
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.ComposeNavigator
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.navigation
import androidx.navigation.navArgument
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import io.grimoire.app.ui.screen.browse.BrowseScreen
import io.grimoire.app.ui.screen.browse.BrowseViewModel
import io.grimoire.app.ui.screen.browse.GlobalSearchScreen
import io.grimoire.app.ui.screen.browse.KEY_GLOBAL_SEARCH_DRAFT
import io.grimoire.app.ui.screen.browse.NovelDetailScreen
import io.grimoire.app.ui.screen.browse.NovelDetailViewModel
import io.grimoire.app.ui.screen.browse.SourceBrowseScreen
import io.grimoire.app.ui.screen.crash.CrashReportScreen
import io.grimoire.app.ui.screen.downloads.DownloadsScreen
import io.grimoire.app.ui.screen.extensions.ExtensionsScreen
import io.grimoire.app.ui.screen.library.LibraryScreen
import io.grimoire.app.ui.screen.library.ManageCategoriesScreen
import io.grimoire.app.ui.screen.migrate.MigrateScreen
import io.grimoire.app.ui.screen.migrate.MigrateViewModel
import io.grimoire.app.ui.screen.more.MoreScreen
import io.grimoire.app.ui.screen.search.SettingsSearchScreen
import io.grimoire.app.ui.screen.tours.ToursScreen
import io.grimoire.app.ui.screen.more.statistics.StatisticsScreen
import io.grimoire.app.ui.screen.novelupdates.NovelUpdatesBookmarksScreen
import io.grimoire.app.ui.screen.novelupdates.NovelUpdatesBrowserScreen
import io.grimoire.app.ui.screen.novelupdates.NovelUpdatesSearchScreen
import io.grimoire.app.ui.screen.novelupdates.NovelUpdatesSeriesScreen
import io.grimoire.app.ui.screen.reader.ReaderScreen
import io.grimoire.app.ui.screen.reader.ReaderViewModel
import io.grimoire.app.ui.screen.settings.account.AccountSettingsScreen
import io.grimoire.app.ui.screen.settings.account.AccountSettingsViewModel
import io.grimoire.app.ui.screen.settings.SettingsScreen
import io.grimoire.app.ui.screen.settings.SettingsViewModel
import io.grimoire.app.ui.screen.settings.about.AboutSettingsScreen
import io.grimoire.app.ui.screen.settings.appearance.AppearanceSettingsScreen
import io.grimoire.app.ui.screen.settings.backup.BackupSettingsScreen
import io.grimoire.app.ui.screen.settings.browse.BrowseLanguagesScreen
import io.grimoire.app.ui.screen.settings.browse.BrowseSettingsScreen
import io.grimoire.app.ui.screen.settings.connections.ConnectionsSettingsScreen
import io.grimoire.app.ui.screen.settings.data.DataSettingsScreen
import io.grimoire.app.ui.screen.settings.privacy.PrivacySettingsScreen
import io.grimoire.app.ui.screen.settings.github.GitHubAuthScreen
import io.grimoire.app.ui.screen.settings.hidden.HiddenCategoriesSettingsScreen
import io.grimoire.app.ui.screen.settings.languages.LanguagesSettingsScreen
import io.grimoire.app.ui.screen.settings.library.LibrarySettingsScreen
import io.grimoire.app.ui.screen.settings.libraryupdate.LibraryUpdateSettingsScreen
import io.grimoire.app.ui.screen.settings.reader.ReaderSettingsScreen
import io.grimoire.app.ui.screen.settings.source.SourceLanguagesScreen
import io.grimoire.app.ui.screen.settings.source.SourceSettingsScreen
import io.grimoire.app.ui.screen.settings.tts.TtsSettingsScreen
import io.grimoire.app.ui.screen.settings.tts.TtsVoicePickerScreen
import io.grimoire.app.ui.screen.history.HistoryScreen
import io.grimoire.app.ui.screen.updates.LibraryUpdatesScreen
import io.grimoire.app.ui.screen.updates.UpdateIssuesScreen
import io.grimoire.app.ui.screen.updates.UpdateIssuesViewModel
import io.grimoire.app.ui.screen.webview.SOURCE_LOGIN_RESULT_KEY
import io.grimoire.app.ui.screen.webview.SourceLoginScreen
import io.grimoire.app.ui.screen.webview.WebViewScreen
import io.grimoire.app.ui.component.LocalPrivateReading
import io.grimoire.app.ui.settings.SettingHighlightHost
import io.grimoire.app.ui.settings.openSetting

internal fun NavGraphBuilder.libraryDestination(
    navController: NavHostController,
    onSelectionActiveChange: (Boolean) -> Unit,
    onOverlayActiveChange: (Boolean) -> Unit = {},
    pendingBookUri: StateFlow<Uri?>,
    onBookUriHandled: () -> Unit,
    scrollToTopSignal: () -> Int,
) {
    composable(route = TopLevelDestination.Library.route) {
        val incognito = LocalPrivateReading.current
        LibraryScreen(
            onNovelClick = { pkg, url, sourceId ->
                navController.navigate(
                    "novel?pkg=${Uri.encode(pkg)}&url=${Uri.encode(url)}&sourceId=$sourceId"
                )
            },
            onBrowse = {
                navController.openTab(TopLevelDestination.Browse, rememberTabs = !incognito)
            },
            onSelectionActiveChange = onSelectionActiveChange,
            onOverlayActiveChange = onOverlayActiveChange,
            pendingBookUri = pendingBookUri,
            onBookUriHandled = onBookUriHandled,
            onManageCategories = { navController.navigate(ROUTE_MANAGE_CATEGORIES) },
            scrollToTopSignal = scrollToTopSignal(),
        )
    }
    composable(route = ROUTE_MANAGE_CATEGORIES) {
        ManageCategoriesScreen(
            onNavigateBack = { navController.back(it) },
            onSetPin = { navController.navigate(ROUTE_SETTINGS_HIDDEN) },
        )
    }
}

internal fun NavGraphBuilder.browseGraph(
    navController: NavHostController,
    onSelectionActiveChange: (Boolean) -> Unit = {},
    scrollToTopSignal: () -> Int,
) {
    navigation(
        startDestination = ROUTE_BROWSE_HOME,
        route = TopLevelDestination.Browse.route,
    ) {
        composable(route = ROUTE_BROWSE_HOME) { entry ->
            val graphEntry = remember(entry) {
                navController.getBackStackEntry(TopLevelDestination.Browse.route)
            }
            val vm: BrowseViewModel = hiltViewModel(graphEntry)
            // A new key starts the screen's scroll over; the ViewModel stays.
            key(scrollToTopSignal()) {
                BrowseScreen(
                    onNavigateToManage = { navController.navigate("extensions") },
                    onNavigateToSource = { pkg -> navController.navigate("browse/$pkg") },
                    onNavigateToGlobalSearch = { navController.navigate(ROUTE_GLOBAL_SEARCH) },
                    onNavigateToNovelUpdatesSearch = { navController.navigate(ROUTE_NU_SEARCH) },
                    onNavigateToNovelUpdatesRankings = {
                        navController.navigate("nu_browser?mode=RANKINGS")
                    },
                    onNavigateToNovelUpdatesLatest = {
                        navController.navigate("nu_browser?mode=LATEST")
                    },
                    onNavigateToNovelUpdatesBookmarks = {
                        navController.navigate(ROUTE_NU_BOOKMARKS)
                    },
                    onOpenSourceSettings = { pkg ->
                        navController.navigate("settings/source/${Uri.encode(pkg)}")
                    },
                    onSelectionActiveChange = onSelectionActiveChange,
                    viewModel = vm,
                )
            }
        }
        composable(
            route = ROUTE_GLOBAL_SEARCH_ARG,
            arguments = listOf(
                navArgument("q") {
                    type = NavType.StringType; nullable = true; defaultValue = null
                },
            ),
        ) { entry ->
            if (!navController.canShowBook(entry)) return@composable
            // A search seeded by a linked series must not overwrite the ordinary Browse query.
            val isLinkedBook = remember(entry) { navController.bookOwner(entry) != null }
            val searchOwner = remember(entry, isLinkedBook) {
                if (isLinkedBook) entry
                else navController.getBackStackEntry(TopLevelDestination.Browse.route)
            }
            val vm: BrowseViewModel = hiltViewModel(searchOwner)
            val isPrivateSearch by vm.isPrivateSearch.collectAsState()
            val allowDraftSave = !isPrivateSearch && !isLinkedBook
            val q = entry.arguments?.getString("q")
            LaunchedEffect(entry.id, q) {
                vm.search.attachEntry(entry.id, entry.savedStateHandle, q, allowDraftSave)
            }
            LaunchedEffect(allowDraftSave) {
                if (!allowDraftSave) entry.savedStateHandle.remove<String>(KEY_GLOBAL_SEARCH_DRAFT)
            }
            GlobalSearchScreen(
                onNavigateBack = { navController.back(entry) },
                onNovelClick = { novel, pkg ->
                    navController.navigate(
                        "novel?pkg=${Uri.encode(pkg)}&url=${Uri.encode(novel.url)}"
                    )
                },
                onChapterClick = { pkg, novelUrl, chapter ->
                    navController.openReader(readerRoute(pkg, novelUrl, chapter))
                },
                onNavigateToSourceSearch = { pkg, query ->
                    navController.navigate("browse/$pkg?q=${Uri.encode(query)}")
                },
                savedStateHandle = entry.savedStateHandle,
                allowDraftSave = allowDraftSave,
                viewModel = vm,
            )
        }
        composable(
            route = ROUTE_NU_BROWSER,
            arguments = listOf(
                navArgument("mode") {
                    type = NavType.StringType; nullable = true; defaultValue = null
                },
            ),
        ) {
            NovelUpdatesBrowserScreen(
                onNavigateBack = { navController.back(it) },
                onSeriesClick = { slug ->
                    navController.navigate("nu_series?slug=${Uri.encode(slug)}")
                },
                onOpenWebView = { url ->
                    navController.navigate("webview?url=${Uri.encode(url)}")
                },
            )
        }
        composable(route = ROUTE_NU_BOOKMARKS) {
            NovelUpdatesBookmarksScreen(
                onNavigateBack = { navController.back(it) },
                onSeriesClick = { slug ->
                    navController.navigate("nu_series?slug=${Uri.encode(slug)}")
                },
            )
        }
        composable(route = ROUTE_NU_SEARCH) {
            NovelUpdatesSearchScreen(
                onNavigateBack = { navController.back(it) },
                onSeriesClick = { slug ->
                    navController.navigate("nu_series?slug=${Uri.encode(slug)}")
                },
                onOpenWebView = { url ->
                    navController.navigate("webview?url=${Uri.encode(url)}")
                },
            )
        }
        composable(
            route = ROUTE_NU_SERIES,
            arguments = listOf(navArgument("slug") { type = NavType.StringType }),
        ) { entry ->
            if (!navController.canShowBook(entry)) return@composable
            NovelUpdatesSeriesScreen(
                onNavigateBack = { navController.back(entry) },
                onFindInSources = { title ->
                    navController.navigate("global_search?q=${Uri.encode(title)}")
                },
                onOpenSeries = { slug ->
                    navController.navigate("nu_series?slug=${Uri.encode(slug)}")
                },
                onOpenWebView = { url ->
                    navController.navigate("webview?url=${Uri.encode(url)}")
                },
                onOpenSource = { pkg, query ->
                    navController.navigate("browse/${Uri.encode(pkg)}?q=${Uri.encode(query)}")
                },
            )
        }
    }
}

internal fun NavGraphBuilder.moreDestinations(navController: NavHostController, scrollToTopSignal: () -> Int) {
    settingsPage(route = TopLevelDestination.More.route) {
        key(scrollToTopSignal()) {
            MoreScreen(
                onNavigateToAccount = { navController.navigate(ROUTE_SETTINGS_ACCOUNT) },
                onNavigateToUpdates = { navController.navigate(ROUTE_UPDATES) },
                onNavigateToHistory = { navController.navigate(ROUTE_HISTORY) },
                onNavigateToDownloads = { navController.navigate(ROUTE_DOWNLOADS) },
                onNavigateToStatistics = { navController.navigate(ROUTE_STATISTICS) },
                onNavigateToSettings = { navController.navigate(ROUTE_SETTINGS_ROOT) },
                onNavigateToAbout = { navController.navigate(ROUTE_ABOUT) },
                onSearch = { navController.navigate(ROUTE_SETTINGS_SEARCH) },
            )
        }
    }
    composable(route = ROUTE_TOURS) {
        ToursScreen(onNavigateBack = { navController.back(it) })
    }
    settingsPage(route = ROUTE_DOWNLOADS) {
        DownloadsScreen(
            onNavigateBack = { navController.back(it) },
            onOpenReader = navController::openReader,
        )
    }
    composable(route = ROUTE_STATISTICS) {
        StatisticsScreen(onNavigateBack = { navController.back(it) })
    }
    settingsPage(route = ROUTE_UPDATES) {
        LibraryUpdatesScreen(
            onNavigateBack = { navController.back(it) },
            onOpenReader = { pkg, novelUrl, chapterUrl, novelId, chapterId ->
                navController.openReader(androidx.core.os.bundleOf(
                    "pkg" to pkg, "novelUrl" to novelUrl, "chapterUrl" to chapterUrl,
                    "novelId" to (novelId ?: -1L), "chapterId" to chapterId,
                ))
            },
            onOpenNovel = { pkg, novelUrl ->
                navController.navigate(
                    "novel?pkg=${Uri.encode(pkg)}&url=${Uri.encode(novelUrl)}"
                )
            },
            onOpenProblems = { navController.navigate(ROUTE_UPDATE_ISSUES) },
            onOpenUpdateSettings = { navController.navigate(ROUTE_SETTINGS_LIBRARY_UPDATE) },
        )
    }
    composable(route = ROUTE_HISTORY) {
        HistoryScreen(
            onNavigateBack = { navController.back(it) },
            onOpenReader = { pkg, novelUrl, chapterUrl, novelId, chapterId ->
                navController.openReader(androidx.core.os.bundleOf(
                    "pkg" to pkg, "novelUrl" to novelUrl, "chapterUrl" to chapterUrl,
                    "novelId" to (novelId ?: -1L), "chapterId" to chapterId,
                ))
            },
            onOpenNovel = { pkg, novelUrl ->
                navController.navigate(
                    "novel?pkg=${Uri.encode(pkg)}&url=${Uri.encode(novelUrl)}"
                )
            },
        )
    }
    composable(route = ROUTE_UPDATE_ISSUES) {
        UpdateIssuesScreen(
            onNavigateBack = { navController.back(it) },
            onOpenNovel = { pkg, novelUrl, sourceId ->
                navController.navigate(
                    "novel?pkg=${Uri.encode(pkg)}&url=${Uri.encode(novelUrl)}&sourceId=$sourceId"
                )
            },
            onOpenExtensions = { navController.navigate(extensionManageRoute(it)) },
            onOpenWebView = { url ->
                navController.navigate("webview?url=${Uri.encode(url)}")
            },
        )
    }
    settingsPage(route = ROUTE_ABOUT) {
        AboutSettingsScreen(
            onNavigateBack = { navController.back(it) },
            onNavigateToTours = { navController.navigate(ROUTE_TOURS) },
        )
    }
    composable(route = ROUTE_SETTINGS_SEARCH) {
        SettingsSearchScreen(
            onNavigateBack = { navController.back(it) },
            onOpen = navController::openSetting,
        )
    }
    composable(route = ROUTE_CRASH_REPORT) {
        CrashReportScreen(onNavigateBack = { navController.back(it) })
    }
}

/**
 * A page's own way back. It closes [from] only while that is the page on top. A second tap while it
 * fades out would close the page below as well, down to the Library: an empty screen over the tabs.
 */
internal fun NavHostController.back(from: NavBackStackEntry) {
    if (currentBackStackEntry?.id == from.id) popBackStack()
}

/** A page whose rows search can open and highlight. */
private fun NavGraphBuilder.settingsPage(route: String, content: @Composable (NavBackStackEntry) -> Unit) {
    composable(route = route) { entry -> SettingHighlightHost(entry) { content(entry) } }
}

internal fun NavGraphBuilder.settingsGraph(navController: NavHostController) {
    navigation(
        startDestination = ROUTE_SETTINGS_ROOT,
        route = SETTINGS_GRAPH_ROUTE,
    ) {
        settingsPage(route = ROUTE_SETTINGS_ROOT) { entry ->
            val graphEntry = remember(entry) { navController.getBackStackEntry(SETTINGS_GRAPH_ROUTE) }
            val vm: SettingsViewModel = hiltViewModel(graphEntry)
            val accountVm: AccountSettingsViewModel = hiltViewModel()
            val accountState by accountVm.state.collectAsState()
            SettingsScreen(
                accountState = accountState,
                onNavigateBack = { navController.back(entry) },
                onNavigateToAccount = { navController.navigate(ROUTE_SETTINGS_ACCOUNT) },
                onNavigateToAppearance = { navController.navigate(ROUTE_SETTINGS_APPEARANCE) },
                onNavigateToLibrary = { navController.navigate(ROUTE_SETTINGS_LIBRARY) },
                onNavigateToBrowse = { navController.navigate(ROUTE_SETTINGS_BROWSE) },
                onNavigateToLanguages = { navController.navigate(ROUTE_SETTINGS_LANGUAGES) },
                onNavigateToReader = { navController.navigate(ROUTE_SETTINGS_READER) },
                onNavigateToTts = { navController.navigate(ROUTE_SETTINGS_TTS) },
                onNavigateToLibraryUpdates = { navController.navigate(ROUTE_SETTINGS_LIBRARY_UPDATE) },
                onNavigateToBackup = { navController.navigate(ROUTE_SETTINGS_BACKUP) },
                onNavigateToData = { navController.navigate(ROUTE_SETTINGS_DATA) },
                onNavigateToPrivacy = { navController.navigate(ROUTE_SETTINGS_PRIVACY) },
                onNavigateToConnections = { navController.navigate(ROUTE_SETTINGS_CONNECTIONS) },
                onSearch = { navController.navigate(ROUTE_SETTINGS_SEARCH) },
            )
        }
        settingsPage(route = ROUTE_SETTINGS_ACCOUNT) {
            AccountSettingsScreen(onNavigateBack = { navController.back(it) })
        }
        settingsPage(route = ROUTE_SETTINGS_CONNECTIONS) {
            ConnectionsSettingsScreen(
                onNavigateBack = { navController.back(it) },
                onNavigateToGitHub = { navController.navigate(ROUTE_SETTINGS_GITHUB) },
            )
        }
        settingsPage(route = ROUTE_SETTINGS_GITHUB) {
            GitHubAuthScreen(onNavigateBack = { navController.back(it) })
        }
        settingsPage(route = ROUTE_SETTINGS_APPEARANCE) { entry ->
            val graphEntry = remember(entry) { navController.getBackStackEntry(SETTINGS_GRAPH_ROUTE) }
            val vm: SettingsViewModel = hiltViewModel(graphEntry)
            AppearanceSettingsScreen(viewModel = vm, onNavigateBack = { navController.back(entry) })
        }
        settingsPage(route = ROUTE_SETTINGS_LIBRARY) { entry ->
            val graphEntry = remember(entry) { navController.getBackStackEntry(SETTINGS_GRAPH_ROUTE) }
            val vm: SettingsViewModel = hiltViewModel(graphEntry)
            LibrarySettingsScreen(
                viewModel = vm,
                onNavigateBack = { navController.back(entry) },
                onNavigateToHiddenCategories = { navController.navigate(ROUTE_SETTINGS_HIDDEN) },
            )
        }
        settingsPage(route = ROUTE_SETTINGS_HIDDEN) {
            HiddenCategoriesSettingsScreen(onNavigateBack = { navController.back(it) })
        }
        settingsPage(route = ROUTE_SETTINGS_BROWSE) { entry ->
            val graphEntry = remember(entry) { navController.getBackStackEntry(SETTINGS_GRAPH_ROUTE) }
            val vm: SettingsViewModel = hiltViewModel(graphEntry)
            BrowseSettingsScreen(
                viewModel = vm,
                onNavigateBack = { navController.back(entry) },
            )
        }
        settingsPage(route = ROUTE_SETTINGS_LANGUAGES) {
            LanguagesSettingsScreen(
                onNavigateBack = { navController.back(it) },
                onNavigateToSourceLanguages = {
                    navController.navigate(ROUTE_SETTINGS_CONTENT_LANGUAGES)
                },
            )
        }
        settingsPage(route = ROUTE_SETTINGS_CONTENT_LANGUAGES) {
            BrowseLanguagesScreen(onNavigateBack = { navController.back(it) })
        }
        settingsPage(route = ROUTE_SETTINGS_READER) { entry ->
            val graphEntry = remember(entry) { navController.getBackStackEntry(SETTINGS_GRAPH_ROUTE) }
            val vm: SettingsViewModel = hiltViewModel(graphEntry)
            ReaderSettingsScreen(viewModel = vm, onNavigateBack = { navController.back(entry) })
        }
        settingsPage(route = ROUTE_SETTINGS_TTS) {
            TtsSettingsScreen(
                onNavigateBack = { navController.back(it) },
                onNavigateToVoice = { lang ->
                    navController.navigate("settings/tts/voice?lang=${Uri.encode(lang)}")
                },
            )
        }
        composable(
            route = ROUTE_SETTINGS_TTS_VOICE,
            arguments = listOf(navArgument("lang") { type = NavType.StringType }),
        ) {
            TtsVoicePickerScreen(onNavigateBack = { navController.back(it) })
        }
        settingsPage(route = ROUTE_SETTINGS_BACKUP) {
            BackupSettingsScreen(onNavigateBack = { navController.back(it) })
        }
        settingsPage(route = ROUTE_SETTINGS_DATA) {
            DataSettingsScreen(onNavigateBack = { navController.back(it) })
        }
        settingsPage(route = ROUTE_SETTINGS_PRIVACY) {
            PrivacySettingsScreen(
                onNavigateBack = { navController.back(it) },
                onNavigateToHiddenCategories = { navController.navigate(ROUTE_SETTINGS_HIDDEN) },
            )
        }
        settingsPage(route = ROUTE_SETTINGS_LIBRARY_UPDATE) {
            LibraryUpdateSettingsScreen(onNavigateBack = { navController.back(it) })
        }
    }
}

internal fun NavGraphBuilder.sourceDestinations(
    navController: NavHostController,
    pendingAddRepo: StateFlow<PendingAddRepo?> = MutableStateFlow(null),
    onAddRepoHandled: () -> Unit = {},
) {
    composable(
        route = ROUTE_EXTENSION_MANAGE,
        arguments = listOf(
            navArgument("query") { type = NavType.StringType; defaultValue = "" },
        ),
    ) { entry ->
        ExtensionsScreen(
            onNavigateBack = { navController.back(entry) },
            onOpenSourceSettings = { pkg ->
                navController.navigate("settings/source/${Uri.encode(pkg)}")
            },
            onConnectGitHub = { navController.navigate(ROUTE_SETTINGS_GITHUB) },
            pendingAddRepo = pendingAddRepo,
            onAddRepoHandled = onAddRepoHandled,
            prefillQuery = entry.arguments?.getString("query").orEmpty(),
        )
    }
    composable(
        route = ROUTE_SOURCE_BROWSE,
        arguments = listOf(
            navArgument("pkg") { type = NavType.StringType },
            navArgument("q") { type = NavType.StringType; nullable = true; defaultValue = null },
        ),
    ) { entry ->
        if (!navController.canShowBook(entry)) return@composable
        val pkg = entry.arguments?.getString("pkg") ?: ""
        SourceBrowseScreen(
            onNavigateBack = { navController.back(entry) },
            onNovelClick = { novel ->
                navController.navigate(
                    "novel?pkg=${Uri.encode(pkg)}&url=${Uri.encode(novel.url)}"
                )
            },
            onChapterClick = { pkg, novelUrl, chapter ->
                navController.openReader(readerRoute(pkg, novelUrl, chapter))
            },
            onOpenWebView = { url ->
                navController.navigate("webview?url=${Uri.encode(url)}")
            },
            onOpenSourceSettings = {
                navController.navigate("settings/source/${Uri.encode(pkg)}")
            },
        )
    }
    composable(
        route = ROUTE_SOURCE_SETTINGS,
        arguments = listOf(navArgument("pkg") { type = NavType.StringType }),
    ) { entry ->
        val pkg = entry.arguments?.getString("pkg") ?: ""
        SourceSettingsScreen(
            onNavigateBack = { navController.back(entry) },
            onNavigateToContentLanguages = {
                navController.navigate("settings/source/${Uri.encode(pkg)}/languages")
            },
            onNavigateToLogin = {
                navController.navigate("login/${Uri.encode(pkg)}")
            },
        )
    }
    composable(
        route = ROUTE_SOURCE_LANGUAGES,
        arguments = listOf(navArgument("pkg") { type = NavType.StringType }),
    ) {
        SourceLanguagesScreen(onNavigateBack = { navController.back(it) })
    }
    composable(
        route = ROUTE_SOURCE_LOGIN,
        arguments = listOf(navArgument("pkg") { type = NavType.StringType }),
    ) {
        SourceLoginScreen(
            onNavigateBack = {
                // Tell the screen that opened login to re-check sign-in state.
                navController.previousBackStackEntry?.savedStateHandle
                    ?.set(SOURCE_LOGIN_RESULT_KEY, true)
                navController.back(it)
            },
        )
    }
}

// These destinations pass on the book that opened them. A new book, reader or
// independent screen starts its own chain, even if another book is farther down.
internal val linkedBookRoutes = setOf(ROUTE_NU_SERIES, ROUTE_WEBVIEW, ROUTE_GLOBAL_SEARCH_ARG, ROUTE_SOURCE_BROWSE)

// Predictive Back also composes the screen underneath. Look only below that screen.
private fun NavHostController.bookOwner(entry: NavBackStackEntry): NavBackStackEntry? {
    val stack = navigatorProvider.getNavigator(ComposeNavigator::class.java).backStack.value
    return stack.asReversed().asSequence().dropWhile { it !== entry }
        .firstOrNull { it.destination.route !in linkedBookRoutes }
        ?.takeIf {
            it.destination.route == ROUTE_NOVEL_DETAIL || it.destination.route == ROUTE_READER ||
                it.destination.route == ROUTE_UPDATE_ISSUES || it.destination.route == ROUTE_MIGRATE
        }
}

// Check at the instant of the ViewModel lookup. A collected lifecycle state
// can still describe the previous frame when navigation has just popped the owner.
private fun NavBackStackEntry.canProvideViewModels(): Boolean =
    lifecycle.currentState != Lifecycle.State.DESTROYED

// Linked pages use the nearest book, reader, migration or Update problems entry
// in their chain. A migration checks the original book itself.
// Omit the outgoing content during the pop animation as well as while restoring access.
@Composable
private fun NavHostController.canShowBook(entry: NavBackStackEntry): Boolean {
    val owner = remember(entry) { bookOwner(entry) } ?: return true
    if (!owner.canProvideViewModels()) return false
    val fromReader = owner.destination.route == ROUTE_READER
    val visible by when (owner.destination.route) {
        ROUTE_MIGRATE -> hiltViewModel<MigrateViewModel>(owner).visible
        ROUTE_READER -> hiltViewModel<ReaderViewModel>(owner).websiteVisible
        ROUTE_UPDATE_ISSUES -> hiltViewModel<UpdateIssuesViewModel>(owner).websiteVisible
        else -> {
            val detail = hiltViewModel<NovelDetailViewModel>(owner)
            // An imported book itself has a PIN prompt. Links opened from it do not.
            if (entry === owner && detail.isLocal) return true
            detail.pageVisible
        }
    }.collectAsState()
    // Predictive Back can compose a locked page before the swipe makes it current.
    val current by currentBackStackEntryAsState()
    if (visible != null) LaunchedEffect(entry, visible, current == entry) {
        if (currentBackStackEntry != entry) return@LaunchedEffect
        val returningToBrowse = entry.savedStateHandle.remove<Boolean>(RESTORED_FROM_BROWSE) == true
        if (visible == false) when {
            returningToBrowse -> openTab(TopLevelDestination.Browse, rememberTabs = false)
            // A reader opened directly from History, Updates or Downloads has its own PIN prompt.
            fromReader -> popBackStack()
            else -> popBackStack(TopLevelDestination.Library.route, inclusive = false)
        }
    }
    return visible == true
}

internal fun NavGraphBuilder.novelDetailDestinations(navController: NavHostController) {
    composable(
        route = ROUTE_NOVEL_DETAIL,
        arguments = listOf(
            navArgument("pkg") { type = NavType.StringType },
            navArgument("url") { type = NavType.StringType },
            navArgument("migrateFrom") { type = NavType.LongType; defaultValue = -1L },
            // Fallback source identity for a novel whose extension is uninstalled
            // (so its pkg can't be resolved); 0 = derive from pkg as usual.
            navArgument("sourceId") { type = NavType.LongType; defaultValue = 0L },
        ),
    ) { entry ->
        if (!navController.canShowBook(entry)) return@composable
        NovelDetailScreen(
            onNavigateBack = { navController.back(entry) },
            onChapterClick = { pkg, novelUrl, chapter ->
                navController.openReader(readerRoute(pkg, novelUrl, chapter))
            },
            onContinue = { pkg, novelUrl, chapter ->
                navController.openReader(readerRoute(pkg, novelUrl, chapter, continued = true))
            },
            onOpenWebView = { url ->
                navController.navigate("webview?url=${Uri.encode(url)}")
            },
            onOpenNuSeries = { slug ->
                navController.navigate("nu_series?slug=${Uri.encode(slug)}")
            },
            onNavigateToLogin = { pkg ->
                navController.navigate("login/${Uri.encode(pkg)}")
            },
            onOpenSourceSettings = { pkg ->
                navController.navigate("settings/source/${Uri.encode(pkg)}")
            },
            onOpenExtensions = { query ->
                navController.navigate(extensionManageRoute(query))
            },
            onOpenAccount = { navController.navigate(ROUTE_SETTINGS_ACCOUNT) },
            onMigrate = { novelId ->
                navController.navigate("migrate?novelId=$novelId")
            },
            onMigrationComplete = { pkg, url ->
                navController.navigate(
                    "novel?pkg=${Uri.encode(pkg)}&url=${Uri.encode(url)}"
                ) {
                    popUpTo(TopLevelDestination.Library.route) { inclusive = false }
                }
            },
        )
    }
    composable(
        route = ROUTE_MIGRATE,
        arguments = listOf(navArgument("novelId") { type = NavType.LongType }),
    ) { entry ->
        if (!navController.canShowBook(entry)) return@composable
        val sourceId = entry.arguments?.getLong("novelId") ?: -1L
        MigrateScreen(
            onNavigateBack = { navController.back(entry) },
            onPreviewNovel = { pkg, url ->
                navController.navigate(
                    "novel?pkg=${Uri.encode(pkg)}&url=${Uri.encode(url)}&migrateFrom=$sourceId"
                )
            },
        )
    }
}

/**
 * Leaves the reader of a hidden book that was not unlocked. An imported book has no public page, so
 * its book page under the reader would only ask for the PIN again: that one is left too.
 */
internal fun NavHostController.leaveLockedReader(pkg: String?, novelUrl: String?) {
    popBackStack()
    val under = currentBackStackEntry ?: return
    if (pkg == LOCAL_PKG && under.destination.route == ROUTE_NOVEL_DETAIL &&
        under.arguments?.getString("pkg") == pkg && under.arguments?.getString("url") == novelUrl
    ) {
        popBackStack()
    }
}

internal fun NavGraphBuilder.readerDestinations(navController: NavHostController) {
    composable(
        route = ROUTE_READER,
        arguments = listOf(
            navArgument("pkg") { type = NavType.StringType },
            navArgument("novelUrl") { type = NavType.StringType },
            navArgument("chapterUrl") { type = NavType.StringType },
            navArgument("novelId") { type = NavType.LongType; defaultValue = -1L },
            navArgument("chapterId") { type = NavType.LongType; defaultValue = -1L },
            // Opened to go on where the novel was left, and not for this chapter as such.
            navArgument("continued") { type = NavType.BoolType; defaultValue = false },
        ),
    ) { entry ->
        ReaderScreen(
            onNavigateBack = { navController.back(entry) },
            onCancelLocked = {
                // Once: as it leaves, the page on top is already another one.
                if (navController.currentBackStackEntry?.id == entry.id) navController.leaveLockedReader(
                    entry.arguments?.getString("pkg"), entry.arguments?.getString("novelUrl"),
                )
            },
            onOpenBook = { pkg, url, sourceId ->
                navController.navigate("novel?pkg=${Uri.encode(pkg)}&url=${Uri.encode(url)}&sourceId=$sourceId") {
                    popUpTo(ROUTE_READER) { inclusive = true }
                    launchSingleTop = true
                }
            },
            onOpenWebView = { url ->
                navController.navigate("webview?url=${Uri.encode(url)}")
            },
            onOpenTtsSettings = { navController.navigate(ROUTE_SETTINGS_TTS) },
        )
    }
    composable(
        route = ROUTE_WEBVIEW,
        arguments = listOf(navArgument("url") { type = NavType.StringType }),
    ) { entry ->
        if (!navController.canShowBook(entry)) return@composable
        val url = entry.arguments?.getString("url") ?: ""
        WebViewScreen(url = url, onNavigateBack = { navController.back(entry) })
    }
}

