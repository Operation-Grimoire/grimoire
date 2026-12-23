package io.grimoire.app.ui.screen.extensions

import io.grimoire.ui.icon.*
import android.content.Intent
import io.grimoire.ui.component.PlainTooltipIconButton
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import io.grimoire.app.ui.tour.TourKey
import io.grimoire.app.ui.tour.tourTarget
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import io.grimoire.app.extension.InstallState
import io.grimoire.app.extension.repo.ExtensionItem
import io.grimoire.app.ui.PendingAddRepo
import io.grimoire.app.ui.component.AppSearchField
import io.grimoire.app.ui.component.ListEmptyState
import io.grimoire.app.ui.component.SourceListSkeleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import io.grimoire.app.R

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ExtensionsScreen(
    onNavigateBack: () -> Unit = {},
    onOpenSourceSettings: (pkg: String) -> Unit = {},
    onConnectGitHub: () -> Unit = {},
    modifier: Modifier = Modifier,
    viewModel: ExtensionsViewModel = hiltViewModel(),
    pendingAddRepo: StateFlow<PendingAddRepo?> = MutableStateFlow(null),
    onAddRepoHandled: () -> Unit = {},
    prefillQuery: String = "",
) {
    val ui by viewModel.ui.collectAsState()
    val repos by viewModel.repos.collectAsState()
    val isFetching by viewModel.isFetching.collectAsState()
    val failedRepos by viewModel.failedRepos.collectAsState()
    val installStates by viewModel.installStates.collectAsState()
    val authRequiredRepos by viewModel.authRequiredRepos.collectAsState()
    val githubLogin by viewModel.githubLogin.collectAsState()
    val rateLimitPrompt by viewModel.rateLimitPrompt.collectAsState()
    val nameFilter by viewModel.nameFilter.collectAsState()
    val languageFilter by viewModel.languageFilter.collectAsState()
    val adultFilter by viewModel.adultFilter.collectAsState()
    val section by viewModel.section.collectAsState()

    val context = LocalContext.current
    val pendingSystemInstall by viewModel.pendingSystemInstall.collectAsState()
    val pendingTofu by viewModel.pendingTofu.collectAsState()
    val pendingSystemUninstalls by viewModel.pendingSystemUninstalls.collectAsState()

    val installLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { viewModel.onInstallResult() }
    LaunchedEffect(pendingSystemInstall) {
        val file = pendingSystemInstall ?: return@LaunchedEffect
        if (viewModel.claimPendingSystemInstall(file)) {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.provider", file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            installLauncher.launch(intent)
        }
    }

    var activeSystemUninstall by rememberSaveable { mutableStateOf<String?>(null) }
    val uninstallLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        val finished = activeSystemUninstall
        activeSystemUninstall = null
        if (finished != null) viewModel.onSystemUninstallResult(finished)
    }
    LaunchedEffect(activeSystemUninstall, pendingSystemUninstalls) {
        if (activeSystemUninstall == null && pendingSystemUninstalls.isNotEmpty()) {
            val pkg = pendingSystemUninstalls.first()
            activeSystemUninstall = pkg
            @Suppress("DEPRECATION")
            val intent = Intent(Intent.ACTION_UNINSTALL_PACKAGE).apply {
                data = android.net.Uri.parse("package:$pkg")
            }
            uninstallLauncher.launch(intent)
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        var wasPaused = false
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> wasPaused = true
                Lifecycle.Event.ON_RESUME -> if (wasPaused) { wasPaused = false; viewModel.refresh() }
                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    var repoPage by remember { mutableStateOf<RepoPage?>(null) }
    var openExtension by remember { mutableStateOf<ExtensionItem?>(null) }
    var pendingRemove by remember { mutableStateOf<ExtensionItem?>(null) }
    var showFilters by remember { mutableStateOf(false) }
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    val searchFocusRequester = remember { FocusRequester() }
    // A query always keeps its field on screen, so the list never looks unfiltered.
    val searchActive = searchOpen || nameFilter.isNotBlank()
    val narrowed = nameFilter.isNotBlank() || languageFilter.isNotEmpty() || adultFilter != AdultFilter.ALL
    val filtersActive = narrowed || section != ExtensionSection.ALL

    val exitSearch = {
        searchOpen = false
        viewModel.setNameFilter("")
    }
    BackHandler(enabled = searchActive) { exitSearch() }
    LaunchedEffect(searchActive) {
        if (searchActive && nameFilter.isBlank()) searchFocusRequester.requestFocus()
    }
    // Deep-linked from a novel whose source is uninstalled: pre-fill the search so
    // that source is easy to find and install. Once only, so clearing it sticks.
    var prefilled by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(prefillQuery) {
        if (prefillQuery.isNotBlank() && !prefilled) {
            prefilled = true
            viewModel.setNameFilter(prefillQuery)
        }
    }

    LaunchedEffect(pendingAddRepo) {
        // Collect the flow directly rather than reacting to a collectAsState
        // value change — when the activity comes back via onNewIntent while
        // Extensions is already on top, the State<T> re-emission isn't
        // reliable across the lifecycle hop and the form would fail to open.
        pendingAddRepo.collect { value ->
            value?.let {
                repoPage = RepoPage.Add(it)
                onAddRepoHandled()
            }
        }
    }

    Scaffold(
        modifier = modifier,
        topBar = {
            Box {
                TopAppBar(
                    navigationIcon = {
                        PlainTooltipIconButton(onClick = onNavigateBack, tooltip = stringResource(R.string.action_back)) {
                            Icon(AppIcons.ArrowBack, contentDescription = stringResource(R.string.action_back))
                        }
                    },
                    title = { Text(stringResource(R.string.extensions_title)) },
                    actions = {
                        // Repos + Search + Filter live in the floating bottom toolbar;
                        // Update-all stays here since it's contextual.
                        if ((ui?.updateCount ?: 0) > 0) {
                            PlainTooltipIconButton(onClick = viewModel::updateAll, tooltip = stringResource(R.string.extensions_update_all)) {
                                Icon(AppIcons.SystemUpdateAlt, contentDescription = stringResource(R.string.extensions_update_all))
                            }
                        }
                    },
                )
                // A search toolbar slides in over the main one when Search is tapped.
                AnimatedVisibility(
                    visible = searchActive,
                    enter = slideInVertically { -it } + fadeIn(),
                    exit = slideOutVertically { -it } + fadeOut(),
                ) {
                    TopAppBar(
                        colors = TopAppBarDefaults.topAppBarColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                        ),
                        navigationIcon = {
                            val label = stringResource(R.string.extensions_close_search)
                            PlainTooltipIconButton(onClick = exitSearch, tooltip = label) {
                                Icon(AppIcons.ArrowBack, contentDescription = label)
                            }
                        },
                        title = {
                            AppSearchField(
                                value = nameFilter,
                                onValueChange = viewModel::setNameFilter,
                                placeholder = stringResource(R.string.extensions_search_placeholder),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .focusRequester(searchFocusRequester),
                                showLeadingIcon = false,
                            )
                        },
                    )
                }
            }
        },
    ) { padding ->
        val loadedUi = ui
        val loadedRepos = repos
        if (loadedUi == null || loadedRepos == null) {
            SourceListSkeleton(Modifier.padding(padding))
            return@Scaffold
        }
        PullToRefreshBox(
            isRefreshing = isFetching,
            onRefresh = viewModel::refresh,
            modifier = Modifier.fillMaxSize().padding(padding),
        ) {
            val list = loadedUi.inSection(section)
            LazyColumn(
                Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 88.dp),
            ) {
                if (authRequiredRepos.isNotEmpty()) {
                    item(key = "__auth__") {
                        AuthRequiredBanner(
                            repoNames = authRequiredRepos.map { it.name },
                            signedIn = githubLogin != null,
                            onConnect = onConnectGitHub,
                        )
                    }
                }
                if (loadedUi.shadowedSharedPackages.isNotEmpty()) {
                    item(key = "__shadowed_shared__") {
                        ShadowedSharedCopiesBanner(
                            onRemoveOldCopies = {
                                viewModel.removeSystemAppCopies(loadedUi.shadowedSharedPackages)
                            },
                        )
                    }
                }
                if (failedRepos.isNotEmpty() && list.isNotEmpty()) {
                    item(key = "__load_failed__") {
                        RepoLoadFailedRow(failedRepos.map { it.name }, onRetry = viewModel::refresh)
                    }
                }

                // The first index is still downloading: rows may yet arrive.
                if (list.isEmpty() && isFetching && !loadedUi.hasAny) {
                    item(key = "__loading__") { SourceListSkeleton() }
                } else if (list.isEmpty() && (loadedUi.hasAny || authRequiredRepos.isEmpty())) {
                    item(key = "__empty__") {
                        // Full height keeps it centered while pull-to-refresh still works.
                        Box(Modifier.fillParentMaxHeight(0.8f), contentAlignment = Alignment.Center) {
                            ExtensionsEmptyState(
                                reason = extensionsEmptyReason(
                                    hasAny = loadedUi.hasAny,
                                    narrowed = narrowed,
                                    section = section,
                                    hasRepositories = loadedRepos.isNotEmpty(),
                                    loadFailed = failedRepos.isNotEmpty(),
                                ),
                                failedRepoNames = failedRepos.map { it.name },
                                onClearFilters = { searchOpen = false; viewModel.clearFilters() },
                                onRetry = viewModel::refresh,
                                onAddRepository = { repoPage = RepoPage.Add() },
                            )
                        }
                    }
                }

                val extensionRow: @Composable (ExtensionItem) -> Unit = { item ->
                    ExtensionRow(
                        item = item,
                        state = installStates[item.packageName],
                        onOpen = { openExtension = item },
                        onInstallOrUpdate = { viewModel.installOrUpdate(item) },
                        onInstallAsAndroidApp = { viewModel.installWithSystemInstaller(item) },
                        onDismissError = { viewModel.dismissInstallError(item.packageName) },
                    )
                }

                if (section == ExtensionSection.ALL) {
                    // "All" surfaces pending updates at the top, then the
                    // labelled Installed (sans-updates) / Available groups.
                    if (loadedUi.updates.isNotEmpty()) {
                        item(key = "__updates_header__") {
                            ExtensionSectionHeader(stringResource(R.string.extensions_updates_count, loadedUi.updates.size))
                        }
                        items(loadedUi.updates, key = { it.packageName }) { extensionRow(it) }
                    }
                    val installedNoUpdates = loadedUi.installed.filterNot { it.hasUpdate }
                    if (installedNoUpdates.isNotEmpty()) {
                        item(key = "__installed_header__") { ExtensionSectionHeader(stringResource(R.string.extensions_installed)) }
                        items(installedNoUpdates, key = { it.packageName }) { extensionRow(it) }
                    }
                    if (loadedUi.available.isNotEmpty()) {
                        item(key = "__available_header__") { ExtensionSectionHeader(stringResource(R.string.extensions_available)) }
                        items(loadedUi.available, key = { it.packageName }) { extensionRow(it) }
                    }
                } else {
                    items(list, key = { it.packageName }) { extensionRow(it) }
                }
            }

            // Floating pill mirroring Browse: Repos + Filter + Search anchored
            // bottom-centre. While searching, the top bar's back arrow closes it.
            if (!searchActive) {
                ExtensionsBottomToolbar(
                    onRepos = { repoPage = RepoPage.List },
                    onFilter = { showFilters = true },
                    onSearch = { searchOpen = true },
                    filterActive = filtersActive,
                    modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 16.dp),
                )
            }
        }
    }

    if (showFilters) {
        ExtensionFilterSheet(
            section = section,
            onSection = viewModel::setSection,
            updateCount = ui?.updateCount ?: 0,
            languages = ui?.languages.orEmpty(),
            selectedLanguages = languageFilter,
            onToggleLanguage = viewModel::toggleLanguage,
            onClearLanguages = viewModel::clearLanguageFilter,
            adultFilter = adultFilter,
            onAdultFilter = viewModel::setAdultFilter,
            onDismiss = { showFilters = false },
        )
    }

    repoPage?.let { page ->
        ExtensionRepositoriesSheet(
            page = page,
            onPage = { repoPage = it },
            repos = repos.orEmpty(),
            onAdd = viewModel::addRepo,
            onUpdate = viewModel::updateRepo,
            onToggle = viewModel::toggleRepo,
            onRemove = viewModel::deleteRepo,
            onDismiss = { repoPage = null },
        )
    }

    openExtension?.let { item ->
        ExtensionDetailSheet(
            item = item,
            busy = installStates[item.packageName].let { it != null && it !is InstallState.Error },
            onInstall = { openExtension = null; viewModel.installOrUpdate(item) },
            onSettings = { openExtension = null; onOpenSourceSettings(item.packageName) },
            onUninstall = { openExtension = null; pendingRemove = item },
            onDismiss = { openExtension = null },
        )
    }

    if (rateLimitPrompt) {
        val notConnected = githubLogin == null
        AlertDialog(
            onDismissRequest = viewModel::dismissRateLimitPrompt,
            title = { Text(stringResource(R.string.extensions_rate_limit_title)) },
            text = {
                Text(
                    if (notConnected) {
                        stringResource(R.string.extensions_rate_limit_anonymous)
                    } else {
                        stringResource(R.string.extensions_rate_limit_connected)
                    }
                )
            },
            confirmButton = {
                if (notConnected) {
                    TextButton(onClick = {
                        viewModel.dismissRateLimitPrompt()
                        onConnectGitHub()
                    }) { Text(stringResource(R.string.extensions_connect_github)) }
                } else {
                    TextButton(onClick = viewModel::dismissRateLimitPrompt) { Text(stringResource(R.string.action_ok)) }
                }
            },
            dismissButton = if (notConnected) {
                { TextButton(onClick = viewModel::dismissRateLimitPrompt) { Text(stringResource(R.string.action_later)) } }
            } else {
                null
            },
        )
    }

    pendingTofu?.let { request ->
        TofuTrustDialog(
            request = request,
            onApprove = viewModel::approveTofu,
            onDecline = viewModel::declineTofu,
        )
    }

    pendingRemove?.let { item ->
        RemoveExtensionDialog(
            item = item,
            onRemoveAll = {
                viewModel.removeExtension(item.packageName)
                pendingRemove = null
            },
            onRemovePrivateOnly = {
                viewModel.removePrivateCopyOnly(item.packageName)
                pendingRemove = null
            },
            onRemoveSystemAppOnly = {
                viewModel.removeSystemAppCopies(listOf(item.packageName))
                pendingRemove = null
            },
            onDismiss = { pendingRemove = null },
        )
    }
}

@Composable
private fun ExtensionSectionHeader(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
    )
}

@Composable
private fun ExtensionsEmptyState(
    reason: ExtensionsEmpty,
    failedRepoNames: List<String>,
    onClearFilters: () -> Unit,
    onRetry: () -> Unit,
    onAddRepository: () -> Unit,
) {
    val clear = stringResource(R.string.action_clear_filters)
    when (reason) {
        ExtensionsEmpty.NO_MATCHES ->
            ListEmptyState(stringResource(R.string.extensions_none_match), actionLabel = clear, onAction = onClearFilters)
        ExtensionsEmpty.NONE_INSTALLED ->
            ListEmptyState(stringResource(R.string.browse_no_extensions), actionLabel = clear, onAction = onClearFilters)
        ExtensionsEmpty.UP_TO_DATE ->
            ListEmptyState(stringResource(R.string.extensions_empty_updates), actionLabel = clear, onAction = onClearFilters)
        ExtensionsEmpty.LOAD_FAILED -> ListEmptyState(
            stringResource(R.string.extensions_repo_load_failed, failedRepoNames.joinToString(", ")),
            actionLabel = stringResource(R.string.action_retry),
            onAction = onRetry,
        )
        ExtensionsEmpty.NO_REPOSITORIES -> ListEmptyState(
            stringResource(R.string.extensions_no_repositories),
            actionLabel = stringResource(R.string.extensions_add_repository),
            onAction = onAddRepository,
        )
        ExtensionsEmpty.NOTHING_FOUND -> ListEmptyState(stringResource(R.string.extensions_empty_all))
    }
}

/**
 * Floating toolbar pill anchored bottom-centre on Extensions, mirroring Browse:
 * Repositories, Filter (tinted when a filter is active), and Search.
 */
@Composable
private fun ExtensionsBottomToolbar(
    onRepos: () -> Unit,
    onFilter: () -> Unit,
    onSearch: () -> Unit,
    filterActive: Boolean,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceContainer,
        shadowElevation = 3.dp,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
        ) {
            val reposLabel = stringResource(R.string.extensions_repositories)
            PlainTooltipIconButton(onClick = onRepos, tooltip = reposLabel) {
                Icon(
                    AppIcons.Storage,
                    contentDescription = reposLabel,
                    modifier = Modifier.tourTarget(TourKey.RepoManager),
                )
            }
            val filterLabel = stringResource(R.string.extensions_filters)
            PlainTooltipIconButton(onClick = onFilter, tooltip = filterLabel) {
                Icon(
                    AppIcons.FilterList,
                    contentDescription = filterLabel,
                    tint = if (filterActive) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        LocalContentColor.current
                    },
                )
            }
            val searchLabel = stringResource(R.string.action_search)
            PlainTooltipIconButton(onClick = onSearch, tooltip = searchLabel) {
                Icon(
                    AppIcons.Search,
                    contentDescription = searchLabel,
                )
            }
        }
    }
}
