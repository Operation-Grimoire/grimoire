package io.grimoire.app.ui

import android.net.Uri
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavHostController
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import io.grimoire.app.data.crash.CrashContext
import io.grimoire.app.ui.cloud.CloudIntroBottomSheet
import io.grimoire.app.ui.cloud.ExtensionQuestion
import io.grimoire.app.ui.screen.extensions.LocalExtensionSync
import io.grimoire.app.ui.cloud.CloudIntroViewModel
import io.grimoire.app.ui.component.IncognitoBanner
import io.grimoire.app.ui.screen.more.MoreViewModel
import io.grimoire.app.ui.tour.LocalTourRegistry
import io.grimoire.app.ui.tour.TourActionId
import io.grimoire.app.ui.tour.TourKey
import io.grimoire.app.ui.screen.updates.UnseenUpdatesViewModel
import io.grimoire.app.ui.tour.TourOverlay
import io.grimoire.app.ui.tour.TourRegistry
import io.grimoire.app.ui.tour.TourViewModel
import io.grimoire.app.ui.tour.tourById
import io.grimoire.app.ui.tour.tourTarget
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first

private val EmptyNavTarget: StateFlow<String?> = MutableStateFlow(null)
private val EmptyBookUri: StateFlow<Uri?> = MutableStateFlow(null)
private val EmptyAddRepo: StateFlow<PendingAddRepo?> = MutableStateFlow(null)
private val EmptySignInRedirect: StateFlow<Boolean> = MutableStateFlow(false)

internal const val RESTORED_FROM_BROWSE = "restoredFromBrowse"

internal fun NavHostController.openTab(tab: TopLevelDestination, rememberTabs: Boolean) {
    navigate(tab.route) {
        popUpTo(this@openTab.graph.findStartDestination().id) { saveState = rememberTabs }
        launchSingleTop = true
        // Library is the start destination and remains on the stack. Restoring it can
        // put the tab just popped (e.g. More after leaving Incognito) back on top.
        restoreState = rememberTabs && tab != TopLevelDestination.Library
    }
    // A saved Browse stack can still contain a book that locked while another tab was open.
    if (rememberTabs && tab == TopLevelDestination.Browse && currentDestination?.route != ROUTE_BROWSE_HOME) {
        currentBackStackEntry?.savedStateHandle?.set(RESTORED_FROM_BROWSE, true)
    }
}

@Composable
fun AppNavigation(
    modifier: Modifier = Modifier,
    pendingTarget: StateFlow<String?> = EmptyNavTarget,
    onTargetHandled: () -> Unit = {},
    pendingBookUri: StateFlow<Uri?> = EmptyBookUri,
    onBookUriHandled: () -> Unit = {},
    pendingAddRepo: StateFlow<PendingAddRepo?> = EmptyAddRepo,
    onAddRepoHandled: () -> Unit = {},
    pendingSignInRedirect: StateFlow<Boolean> = EmptySignInRedirect,
    onSignInRedirectHandled: () -> Unit = {},
    launchedQuietly: Boolean = false,
    otherDialogVisible: Boolean = false,
    updateCheckFinished: Boolean = true,
    navController: NavHostController = rememberNavController(),
    onCloudIntroVisibleChange: (Boolean) -> Unit = {},
) {
    val moreVm: MoreViewModel = hiltViewModel()
    val incognito by moreVm.incognito.collectAsStateWithLifecycle()
    val backStack by navController.currentBackStackEntryAsState()
    val currentRoute = backStack?.destination?.route

    val target by pendingTarget.collectAsStateWithLifecycle()
    LaunchedEffect(target) {
        val t = target ?: return@LaunchedEffect
        val route = when {
            t == ROUTE_SETTINGS_BACKUP -> ROUTE_SETTINGS_BACKUP
            t == NAV_TARGET_UPDATES -> ROUTE_UPDATES
            t == NAV_TARGET_CRASH -> ROUTE_CRASH_REPORT
            t == NAV_TARGET_EXTENSIONS -> extensionManageRoute()
            // A per-novel notification passes the navigate-ready route directly.
            t.startsWith("novel?") -> t
            else -> null
        }
        if (route != null) {
            // On a cold start the pending target is already set before the
            // NavHost composes its graph, so navigating now throws "graph has
            // not been set". For the saved-crash target that turns a single
            // crash into a relaunch loop: navigate fails → crash handler saves
            // again → relaunch → repeat. Wait for the graph to be ready, and
            // clear the pending target no matter what so a bad target can never
            // re-loop.
            navController.currentBackStackEntryFlow.first()
            runCatching { navController.navigate(route) { launchSingleTop = true } }
        }
        onTargetHandled()
    }

    // A book arriving from an external "Open with" needs the Library tab to be
    // visible so its import-preview dialog has somewhere to render. LibraryScreen
    // is the one that actually consumes the URI and clears the flow.
    val bookUri by pendingBookUri.collectAsStateWithLifecycle()
    LaunchedEffect(bookUri) {
        if (bookUri == null) return@LaunchedEffect
        // Same cold-start hazard as the pending target above: an "Open with"
        // book can arrive before the graph is set. Wait for it before navigating.
        navController.currentBackStackEntryFlow.first()
        navController.openTab(TopLevelDestination.Library, rememberTabs = !incognito)
    }

    // An add-repo magic link needs the Extensions screen to render the
    // pre-filled "Add repository" dialog. Collect the flow directly so the
    // navigation fires on every emission, including when onNewIntent sets
    // the value while the composition is in onStop.
    //
    // Crucially, skip the navigate when Extensions is already on top:
    // launchSingleTop on the same destination still replaces the back-stack
    // entry, which disposes the existing ExtensionsScreen (losing its in-flight
    // collector + addRepoPrefill state) before the new one can read the value.
    LaunchedEffect(pendingAddRepo) {
        pendingAddRepo.collect { value ->
            if (value != null &&
                navController.currentDestination?.route != ROUTE_EXTENSION_MANAGE
            ) {
                navController.navigate(extensionManageRoute()) { launchSingleTop = true }
            }
        }
    }

    val isTopLevel = TopLevelDestination.entries.any { dest ->
        backStack?.destination?.hierarchy?.any { it.route == dest.route } == true
    } && currentRoute !in routesWithoutBottomBar

    // Library and Browse hide the app nav while multi-selecting so their
    // selection action bar can take that space.
    var libraryInSelection by remember { mutableStateOf(false) }
    var browseInSelection by remember { mutableStateOf(false) }
    val hideNavForSelection =
        (libraryInSelection && currentRoute == TopLevelDestination.Library.route) ||
            (browseInSelection && currentRoute == ROUTE_BROWSE_HOME)

    // Counts taps on a tab that is already open; each one scrolls that tab to the top.
    val reselects = remember { mutableStateMapOf<TopLevelDestination, Int>() }
    val activeDownloadCount by moreVm.activeDownloadCount.collectAsStateWithLifecycle()
    val hasUnseenUpdates by hiltViewModel<UnseenUpdatesViewModel>().hasUnseen.collectAsStateWithLifecycle()
    val extensionUpdateCount by moreVm.extensionUpdateCount.collectAsStateWithLifecycle()

    // Tours. The registry collects target bounds; the controller owns which tour
    // is running + the position. AppNavigation is the one place that can both see
    // the current route and drive navigation, so it bridges the two.
    val tourController = hiltViewModel<TourViewModel>().controller
    val tourState by tourController.state.collectAsStateWithLifecycle()
    val tourRegistry = remember { TourRegistry() }
    val tourSteps = tourState.tourId?.let { tourById(it).steps }.orEmpty()

    LaunchedEffect(Unit) { tourController.maybeStartOnLaunch() }
    LaunchedEffect(currentRoute) {
        // Record the active screen so a crash report can show where the user was,
        // not just the (often misleading) allocation site of an OOM.
        CrashContext.setRoute(currentRoute)
        tourController.onRouteChanged(currentRoute)
    }
    // Drive navigation to each non-interactive step's screen as it's entered.
    LaunchedEffect(tourState.running, tourState.index) {
        if (!tourState.running) return@LaunchedEffect
        val step = tourSteps.getOrNull(tourState.index) ?: return@LaunchedEffect
        val route = step.route ?: return@LaunchedEffect
        if (step.advanceOnReach) return@LaunchedEffect // user navigates here themselves
        val onRoute = backStack?.destination?.hierarchy?.any { it.route == route } == true
        if (!onRoute) {
            val isTab = TopLevelDestination.entries.any { it.route == route }
            // Step routes are patterns (for the on-route check above); translate
            // the parameterised one into a navigable value so the placeholder
            // never leaks into the screen as a literal "{query}" prefill (#316).
            val navRoute = if (route == ROUTE_EXTENSION_MANAGE) extensionManageRoute() else route
            navController.navigate(navRoute) {
                // Tour navigation is a *fresh* walk: land each tab on its start
                // state and discard saved stacks, so a detail screen the tour
                // opened (extensions) isn't restored when the user taps the tab
                // again after the tour (#316).
                if (isTab) {
                    popUpTo(navController.graph.findStartDestination().id) { saveState = false }
                    restoreState = false
                }
                launchSingleTop = true
            }
        }
    }
    // Report which targets are on screen, for steps that advance when one appears.
    // Restarting per step makes the first emission the step's starting state.
    LaunchedEffect(tourState.running, tourState.index) {
        if (!tourState.running) return@LaunchedEffect
        snapshotFlow { tourRegistry.bounds.keys.toSet() }.collect(tourController::onTargetsChanged)
    }
    val onTourAction: (TourActionId) -> Unit = { action ->
        when (action) {
            TourActionId.OpenExtensions ->
                navController.navigate(extensionManageRoute()) { launchSingleTop = true }
        }
    }

    // One-time Grimoire Cloud intro sheet on quiet first normal screen.
    val cloudIntroVm: CloudIntroViewModel = hiltViewModel()
    val cloudIntroVisible by cloudIntroVm.visible.collectAsStateWithLifecycle()
    val addRepoPending by pendingAddRepo.collectAsStateWithLifecycle()
    val signInRedirectPending by pendingSignInRedirect.collectAsStateWithLifecycle()
    var libraryOverlayActive by remember { mutableStateOf(false) }
    val blockedByPending = target != null || bookUri != null || addRepoPending != null ||
        otherDialogVisible || libraryOverlayActive

    CloudIntroNavigationEffect(
        cloudIntroVm = cloudIntroVm,
        currentRoute = currentRoute,
        launchedQuietly = launchedQuietly,
        tourRunning = tourState.running,
        otherDialogVisible = blockedByPending,
        updateCheckFinished = updateCheckFinished,
        signInRedirectPending = signInRedirectPending,
        onSignInRedirectHandled = onSignInRedirectHandled,
        onCloudIntroVisibleChange = onCloudIntroVisibleChange,
        onNavigateToAccount = {
            navController.currentBackStackEntryFlow.first()
            runCatching { navController.navigate(ROUTE_SETTINGS_ACCOUNT) { launchSingleTop = true } }
        },
    )

    CompositionLocalProvider(LocalTourRegistry provides tourRegistry) {
        Box(modifier.fillMaxSize()) {
            Scaffold(
        contentWindowInsets = WindowInsets(0),
        bottomBar = {
            if (isTopLevel) {
                AnimatedVisibility(
                    visible = !hideNavForSelection,
                    enter = expandVertically() + fadeIn(),
                    exit = shrinkVertically() + fadeOut(),
                ) {
                NavigationBar {
                    val haptics = LocalHapticFeedback.current
                    TopLevelDestination.entries.forEach { dest ->
                        val label = stringResource(dest.labelRes)
                        val isSelected = backStack?.destination?.hierarchy
                            ?.any { it.route == dest.route } == true
                        val tourKey = when (dest) {
                            TopLevelDestination.Library -> TourKey.LibraryTab
                            TopLevelDestination.Browse -> TourKey.BrowseTab
                            TopLevelDestination.More -> TourKey.MoreTab
                        }
                        NavigationBarItem(
                            modifier = Modifier.tourTarget(tourKey),
                            selected = isSelected,
                            onClick = {
                                if (isSelected) {
                                    reselects[dest] = (reselects[dest] ?: 0) + 1
                                } else {
                                    haptics.performHapticFeedback(HapticFeedbackType.ContextClick)
                                    navController.openTab(dest, rememberTabs = !incognito)
                                }
                            },
                            icon = {
                                val extensionUpdates = dest == TopLevelDestination.Browse &&
                                    extensionUpdateCount > 0
                                // The dot stands for something waiting inside More.
                                val dot = dest == TopLevelDestination.More &&
                                    (hasUnseenUpdates || activeDownloadCount > 0)
                                BadgedBox(
                                    badge = {
                                        if (extensionUpdates) Badge { Text("$extensionUpdateCount") }
                                        else if (dot) Badge()
                                    },
                                ) {
                                    Icon(
                                        if (isSelected) dest.selectedIcon else dest.icon,
                                        contentDescription = null,
                                    )
                                }
                            },
                            label = { Text(label) },
                        )
                    }
                }
                }
            }
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
        // App-wide reminder that history recording is paused. Everything is driven off one
        // animated fraction `p` so the open/close reads as a single smooth slide: the
        // status-bar background block grows by `statusBar * p` while the NavHost gives back
        // exactly that much status-bar inset (`consumeWindowInsets`), and the colored strip
        // expands its own height in sync. Net effect: the whole app pushes down by the strip
        // height with no jump.
        // [routesWithIncognitoBanner] says where; the reader keeps its full height.
        val bannerVisible = incognito && currentRoute in routesWithIncognitoBanner
        val bannerP by animateFloatAsState(
            targetValue = if (bannerVisible) 1f else 0f,
            animationSpec = tween(BANNER_MS),
            label = "incognitoBanner",
        )
        val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
        if (bannerP > 0f) {
            Spacer(
                Modifier
                    .fillMaxWidth()
                    .height(statusBarTop * bannerP)
                    .background(MaterialTheme.colorScheme.tertiaryContainer),
            )
        }
        AnimatedVisibility(
            visible = bannerVisible,
            enter = expandVertically(tween(BANNER_MS)) + fadeIn(tween(BANNER_MS)),
            exit = shrinkVertically(tween(BANNER_MS)) + fadeOut(tween(BANNER_MS)),
        ) {
            // More has the switch that turns incognito off.
            IncognitoBanner(
                onClick = {
                    navController.openTab(TopLevelDestination.More, rememberTabs = false)
                },
            )
        }
        Box(
            modifier = Modifier
                .weight(1f)
                .consumeWindowInsets(PaddingValues(top = statusBarTop * bannerP)),
        ) {
        // Material 3 motion: pushes/pops get a direction-aware shared axis X
        // slide, while hops between the bottom-nav tabs (lateral peers, not
        // hierarchy) get a fade-through instead.
        val slideDistance = with(LocalDensity.current) { 30.dp.roundToPx() }
        NavHost(
            navController = navController,
            startDestination = TopLevelDestination.Library.route,
            modifier = Modifier.fillMaxSize(),
            enterTransition = {
                if (isTabSwitch()) fadeThroughIn() else sharedAxisXIn(forward = true, slideDistance)
            },
            exitTransition = {
                if (isTabSwitch()) fadeThroughOut() else sharedAxisXOut(forward = true, slideDistance)
            },
            popEnterTransition = {
                if (isTabSwitch()) fadeThroughIn() else sharedAxisXIn(forward = false, slideDistance)
            },
            popExitTransition = {
                if (isTabSwitch()) fadeThroughOut() else sharedAxisXOut(forward = false, slideDistance)
            },
        ) {
            libraryDestination(
                navController = navController,
                onSelectionActiveChange = { libraryInSelection = it },
                onOverlayActiveChange = { libraryOverlayActive = it },
                pendingBookUri = pendingBookUri,
                onBookUriHandled = onBookUriHandled,
                scrollToTopSignal = { reselects[TopLevelDestination.Library] ?: 0 },
            )
            browseGraph(
                navController = navController,
                onSelectionActiveChange = { browseInSelection = it },
                scrollToTopSignal = { reselects[TopLevelDestination.Browse] ?: 0 },
            )
            moreDestinations(
                navController = navController,
                scrollToTopSignal = { reselects[TopLevelDestination.More] ?: 0 },
            )
            settingsGraph(navController)
            sourceDestinations(
                navController = navController,
                pendingAddRepo = pendingAddRepo,
                onAddRepoHandled = onAddRepoHandled,
            )
            novelDetailDestinations(navController)
            readerDestinations(navController)
            }
            }
            }
            }

            TourOverlay(
                state = tourState,
                steps = tourSteps,
                registry = tourRegistry,
                onBack = tourController::back,
                onNext = tourController::next,
                onSkip = tourController::skip,
                onAction = onTourAction,
            )

            if (cloudIntroVisible && !otherDialogVisible) {
                CloudIntroBottomSheet(
                    onSignIn = cloudIntroVm::signIn,
                    onDismiss = cloudIntroVm::dismiss,
                )
            }
        }
    }
}

/**
 * Bridges navigation/lifecycle state to [CloudIntroViewModel]. Does nothing while
 * [currentRoute] is null (frame 1 before NavHost sets/restores its graph) so rotation,
 * theme changes, and process death neither dismiss an open popup nor misroute an orphan
 * sign-in redirect returning to Account & sync.
 */
@Composable
internal fun CloudIntroNavigationEffect(
    cloudIntroVm: CloudIntroViewModel,
    currentRoute: String?,
    launchedQuietly: Boolean,
    tourRunning: Boolean,
    otherDialogVisible: Boolean,
    updateCheckFinished: Boolean,
    signInRedirectPending: Boolean,
    onSignInRedirectHandled: () -> Unit,
    onCloudIntroVisibleChange: (Boolean) -> Unit,
    onNavigateToAccount: suspend () -> Unit,
    settleMillis: Long = CloudIntroViewModel.SETTLE_MS,
) {
    val cloudIntroVisible by cloudIntroVm.visible.collectAsStateWithLifecycle()
    val cloudIntroFeedback by cloudIntroVm.feedbackMessageRes.collectAsStateWithLifecycle()
    val cloudIntroNavigateToAccount by cloudIntroVm.navigateToAccount.collectAsStateWithLifecycle()
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val isResumed = lifecycleState.isAtLeast(Lifecycle.State.RESUMED)
    val isFirstScreen = currentRoute == TopLevelDestination.Library.route
    val toastContext = LocalContext.current

    val extensionSync = LocalExtensionSync.current
    val extensionState = extensionSync?.state?.collectAsStateWithLifecycle()?.value
    val question by cloudIntroVm.questionAccount.collectAsStateWithLifecycle()
    val asking = question != null && question == extensionState?.account && isFirstScreen &&
        !otherDialogVisible && !tourRunning && launchedQuietly
    if (asking && extensionSync != null) {
        ExtensionQuestion { cloudIntroVm.answerExtensions(extensionSync::answer, it) }
    }
    LaunchedEffect(cloudIntroVisible, asking) {
        onCloudIntroVisibleChange(cloudIntroVisible || asking)
    }
    LaunchedEffect(
        currentRoute,
        isFirstScreen,
        launchedQuietly,
        tourRunning,
        otherDialogVisible,
        isResumed,
        updateCheckFinished,
        extensionState,
    ) {
        if (currentRoute == null) return@LaunchedEffect
        cloudIntroVm.evaluate(
            isOnFirstScreen = isFirstScreen,
            launchedQuietly = launchedQuietly,
            tourRunning = tourRunning,
            otherDialogVisible = otherDialogVisible,
            isResumed = isResumed,
            updateCheckFinished = updateCheckFinished,
            settleMillis = settleMillis,
            extensionState = extensionState,
        )
    }
    LaunchedEffect(signInRedirectPending, currentRoute) {
        if (!signInRedirectPending || currentRoute == null) return@LaunchedEffect
        if (currentRoute != ROUTE_SETTINGS_ACCOUNT) {
            cloudIntroVm.onOrphanSignInRedirect()
        }
        onSignInRedirectHandled()
    }
    LaunchedEffect(cloudIntroNavigateToAccount) {
        if (!cloudIntroNavigateToAccount) return@LaunchedEffect
        onNavigateToAccount()
        cloudIntroVm.consumeNavigateToAccount()
    }
    LaunchedEffect(cloudIntroFeedback) {
        val resId = cloudIntroFeedback ?: return@LaunchedEffect
        Toast.makeText(toastContext, resId, Toast.LENGTH_LONG).show()
        cloudIntroVm.consumeFeedback()
    }
}

