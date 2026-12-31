package io.grimoire.app

import android.os.PowerManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.fragment.app.FragmentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.saveable.rememberSaveable
import io.grimoire.app.data.backup.LibraryUpgrade
import io.grimoire.app.ui.screen.settings.backup.UpgradeProgress
import io.grimoire.app.data.preferences.IncognitoManager
import io.grimoire.reading.storage.ReadingPeriod
import io.grimoire.app.ui.component.LocalPrivateReading
import androidx.compose.runtime.setValue
import androidx.activity.viewModels
import androidx.lifecycle.ViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.lifecycleScope
import com.operationleyline.cardea.android.BrowserResult
import com.operationleyline.cardea.android.CardeaBrowserContract
import dagger.hilt.android.AndroidEntryPoint
import io.grimoire.app.auth.account.AccountSync
import io.grimoire.app.data.crash.CrashLogStore
import io.grimoire.app.data.download.DownloadManager
import io.grimoire.app.data.preferences.UiPreferences
import io.grimoire.app.ui.AppNavigation
import io.grimoire.app.ui.screen.extensions.LocalInstallDialogOpen
import io.grimoire.app.ui.screen.extensions.SystemInstallPrompt
import io.grimoire.app.ui.screen.extensions.installDialogs
import io.grimoire.app.ui.NAV_TARGET_CRASH
import io.grimoire.app.ui.NAV_TARGET_EXTENSIONS
import io.grimoire.app.ui.PendingAddRepo
import io.grimoire.app.ui.cloud.isQuietLaunchIntent
import io.grimoire.app.ui.isAddRepoLink
import io.grimoire.app.ui.parseAddRepoLink
import io.grimoire.ui.component.LocalSynopsisRenderLinks
import io.grimoire.app.ui.component.ProvideAppHaptics
import io.grimoire.app.ui.theme.GrimoireTheme
import io.grimoire.app.ui.update.AppUpdateUi
import io.grimoire.app.ui.update.AppUpdateViewModel
import io.grimoire.app.util.AppLocale
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.awaitCancellation
import javax.inject.Inject

/** Survives rotation in the same process only. No SavedStateHandle, Bundle or disk writer. */
internal class PrivateScreenMemory : ViewModel() {
    private var period: ReadingPeriod? = null
    private var restored = mutableMapOf<String, Any?>()
    private var saved = mutableMapOf<String, Any?>()

    // Background saves belong to a successor Activity, never to the live registry.
    fun startActivity() {
        restored = saved
        saved = mutableMapOf()
    }

    fun discardSaved() = saved.clear()

    fun forPeriod(current: ReadingPeriod): PrivateScreenMemory {
        if (current !== period) {
            restored.clear()
            saved.clear()
            period = current
        }
        return this
    }

    fun consume(key: String) = restored.remove(key)
    fun save(key: String, value: Any?) { saved[key] = value }
}

/** The navigation controller serializes its arguments independently of the reader viewport. */
internal class PublicScreenState(
    private val parent: SaveableStateRegistry,
    private val privacy: IncognitoManager,
    private val memory: PrivateScreenMemory,
) : SaveableStateRegistry by parent {
    override fun consumeRestored(key: String): Any? {
        val period = privacy.period.value
        return if (period.incognito) memory.forPeriod(period).consume(key) else parent.consumeRestored(key)
    }

    override fun registerProvider(key: String, valueProvider: () -> Any?): SaveableStateRegistry.Entry =
        parent.registerProvider(key) {
            val period = privacy.period.value
            if (period.incognito) {
                memory.forPeriod(period).save(key, valueProvider())
                null
            } else valueProvider()
        }
}

@AndroidEntryPoint
class MainActivity : FragmentActivity() {

    @Inject lateinit var upgrade: LibraryUpgrade
    @Inject lateinit var privacy: IncognitoManager
    private val memory by viewModels<PrivateScreenMemory>()

    @Inject lateinit var uiPreferences: UiPreferences

    @Inject lateinit var crashLogStore: CrashLogStore

    @Inject lateinit var downloadManager: DownloadManager

    @Inject lateinit var accountSync: AccountSync
    @Inject lateinit var hiddenAuth: io.grimoire.app.domain.auth.HiddenCategoriesAuthManager
    @Inject lateinit var hiddenRelock: io.grimoire.app.domain.auth.HiddenRelock

    @Inject internal lateinit var extensionSync: io.grimoire.app.ui.screen.extensions.AndroidExtensionSync

    @Inject lateinit var installs: io.grimoire.app.extension.ExtensionInstallCoordinator

    /** Destination requested by an inbound intent (e.g. a notification tap); cleared once consumed. */
    private val pendingTarget = MutableStateFlow<String?>(null)

    /** Book URI from an external "Open with" intent; cleared once the import flow picks it up. */
    private val pendingBookUri = MutableStateFlow<Uri?>(null)

    /** Inbound "add this extension repo" deep link; cleared once Extensions picks it up. */
    private val pendingAddRepo = MutableStateFlow<PendingAddRepo?>(null)

    /** True only when this launch started quietly from the launcher (not a link, share, notification, or crash). */
    private val quietLaunch = MutableStateFlow(false)

    /** Set when an orphan browser sign-in redirect arrives so the app can report errors or library choice. */
    private val pendingSignInRedirect = MutableStateFlow(false)

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLocale.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        memory.startActivity()
        enableEdgeToEdge()
        val signIn = registerForActivityResult(CardeaBrowserContract()) { accountSync.completeSignIn(it) }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                accountSync.hostedSignIn.collect { url ->
                    if (url != null && accountSync.claimSignIn(url)) signIn.launch(url)
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                downloadManager.restartPendingDownloads()
                awaitCancellation()
            }
        }
        // A recreated activity already handed its launch's sign-in answer on.
        val quiet = isQuietLaunchIntent(intent) && !crashLogStore.hasPendingCrash()
        if (savedInstanceState == null) {
            quietLaunch.value = quiet
            finishOrphanSignIn(intent)
        } else {
            quietLaunch.value = savedInstanceState.getBoolean(STATE_QUIET_LAUNCH, false) && quiet
        }
        pendingTarget.value = consumeNavTarget(intent)
        pendingAddRepo.value = consumeAddRepoLink(intent)
        pendingBookUri.value = consumeBookUri(intent)
        // A crash recorded last session takes the user to the crash-report screen
        // on launch, unless an inbound intent already asked for somewhere specific.
        if (pendingTarget.value == null && crashLogStore.hasPendingCrash()) {
            pendingTarget.value = NAV_TARGET_CRASH
        }
        // Await the persisted theme before composing anything: seeding collectAsState
        // with defaults paints the first frame in the default theme and then snaps to
        // the user's, a visible flash on every cold start for non-default themes. The
        // window background covers the (few-ms) DataStore read, like a splash would.
        val themeState = uiPreferences.themeState()
        lifecycleScope.launch {
            val initialTheme = themeState.first()
            setContent {
                val theme by themeState.collectAsState(initial = initialTheme)
                GrimoireTheme(
                    themeMode = theme.themeMode,
                    dynamicColor = theme.useDynamicColor,
                    colorTheme = theme.colorTheme,
                ) {
                    if (Build.VERSION.SDK_INT >= 33) RestoreRecentsPicture((application as GrimoireApp).recents.get().pictures)
                    else CoverWhileScreenOff()
                    val status by upgrade.state.collectAsState()
                    if (status != LibraryUpgrade.Status.READY) {
                        UpgradeProgress(status, upgrade)
                        return@GrimoireTheme
                    }
                    val dialogs = installDialogs(installs)
                    val period by privacy.period.collectAsState()
                    androidx.compose.runtime.LaunchedEffect(period) { memory.forPeriod(period) }
                    val owner = LocalSaveableStateRegistry.current
                    val screens = remember(owner) { owner?.let { PublicScreenState(it, privacy, memory) } }
                    CompositionLocalProvider(
                        LocalPrivateReading provides period.incognito,
                        LocalSaveableStateRegistry provides screens,
                        LocalInstallDialogOpen provides dialogs.visible,
                        io.grimoire.app.ui.screen.extensions.LocalExtensionSync provides extensionSync,
                        LocalSynopsisRenderLinks provides theme.renderSynopsisLinks,
                        io.grimoire.app.ui.screen.library.LocalHiddenPinChanged provides
                            hiddenAuth.pinChanged.collectAsState(false).value,
                        io.grimoire.app.ui.screen.library.LocalHiddenPinRemoved provides
                            !hiddenAuth.hasPin.collectAsState(true).value,
                    ) {
                        ProvideAppHaptics(enabled = theme.hapticsEnabled) {
                            SystemInstallPrompt(this@MainActivity, installs, dialogs)
                            val onboardingVm: io.grimoire.app.ui.screen.onboarding.OnboardingViewModel =
                                androidx.hilt.navigation.compose.hiltViewModel()
                            val onboardingDone by onboardingVm.done.collectAsState()
                            when (onboardingDone) {
                                // null = still loading the pref; render nothing to avoid a flash.
                                null -> Unit
                                false -> io.grimoire.app.ui.screen.onboarding.OnboardingScreen(
                                    viewModel = onboardingVm,
                                    onOpenExtensions = { pendingTarget.value = NAV_TARGET_EXTENSIONS },
                                    onImportBook = { uri -> pendingBookUri.value = uri },
                                )
                                true -> {
                                    val updateVm: AppUpdateViewModel = androidx.hilt.navigation.compose.hiltViewModel()
                                    val updateRelease by updateVm.availableRelease.collectAsState()
                                    val updateCheckFinished by updateVm.startupCheckFinished.collectAsState()
                                    val isQuietLaunch by quietLaunch.collectAsState()
                                    var cloudIntroOpen by rememberSaveable { mutableStateOf(false) }
                                    AppNavigation(
                                        pendingTarget = pendingTarget.asStateFlow(),
                                        onTargetHandled = { pendingTarget.value = null },
                                        pendingBookUri = pendingBookUri.asStateFlow(),
                                        onBookUriHandled = { pendingBookUri.value = null },
                                        pendingAddRepo = pendingAddRepo.asStateFlow(),
                                        onAddRepoHandled = { pendingAddRepo.value = null },
                                        pendingSignInRedirect = pendingSignInRedirect.asStateFlow(),
                                        onSignInRedirectHandled = { pendingSignInRedirect.value = false },
                                        launchedQuietly = isQuietLaunch,
                                        otherDialogVisible = dialogs.blockCloudIntro(cloudIntroOpen, updateRelease != null),
                                        updateCheckFinished = updateCheckFinished,
                                        onCloudIntroVisibleChange = { cloudIntroOpen = it },
                                    )
                                    if (dialogs.allowUpdate(cloudIntroOpen)) {
                                        AppUpdateUi(viewModel = updateVm)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        memory.discardSaved()
    }

    // Locked before anything can be drawn when the screen comes back. The page saved its
    // reading place and was covered on the pause, which is handled before this.
    override fun onPause() {
        super.onPause()
        if (!getSystemService(PowerManager::class.java).isInteractive) hiddenRelock.screenOff()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        memory.discardSaved()
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_QUIET_LAUNCH, quietLaunch.value)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (!isQuietLaunchIntent(intent)) quietLaunch.value = false
        finishOrphanSignIn(intent)
        consumeNavTarget(intent)?.let { pendingTarget.value = it }
        consumeAddRepoLink(intent)?.let { pendingAddRepo.value = it }
        consumeBookUri(intent)?.let { pendingBookUri.value = it }
    }

    /**
     * The browser came back from an account sign-in after Android had removed the screen
     * that opened it: Cardea starts the app with the answer, which it checks like any other.
     */
    internal var orphanSignInJob: Job? = null
        private set

    private fun finishOrphanSignIn(intent: Intent?) {
        val redirect = intent?.let(CardeaBrowserContract::redirectFrom) ?: return
        pendingSignInRedirect.value = true
        orphanSignInJob = accountSync.completeSignIn(BrowserResult.Redirect(redirect))
    }

    /**
     * Reads a nav-target extra and removes it from the intent so a config-change
     * rebuild doesn't re-navigate the user to the same target on every rotation.
     */
    private fun consumeNavTarget(intent: Intent?): String? {
        if (intent == null) return null
        val target = intent.getStringExtra(EXTRA_NAV_TARGET) ?: return null
        intent.removeExtra(EXTRA_NAV_TARGET)
        return target
    }

    /**
     * Extracts a content:// or file:// URI from a VIEW intent (the schemes our
     * book intent-filters declare) and clears it from the activity intent so a
     * config-change rebuild doesn't re-trigger the import dialog on every
     * rotation. Other schemes (e.g. `grimoire://`) are ignored so they don't
     * get force-fed to the book importer.
     */
    private fun consumeBookUri(intent: Intent?): Uri? {
        if (intent == null || intent.action != Intent.ACTION_VIEW) return null
        val uri = intent.data ?: return null
        if (uri.scheme != "content" && uri.scheme != "file") return null
        intent.data = null
        return uri
    }

    /**
     * Parses an inbound add-repo deep link (https://grimoireapp.org/add-repo
     * or grimoire://add-repo). Any URI matching the scheme/host is consumed
     * (intent.data cleared) even when params don't parse, so a malformed link
     * silently no-ops instead of leaking through to book import.
     */
    private fun consumeAddRepoLink(intent: Intent?): PendingAddRepo? {
        if (intent == null || intent.action != Intent.ACTION_VIEW) return null
        val uri = intent.data ?: return null
        if (!isAddRepoLink(uri.scheme, uri.host, uri.path)) return null
        intent.data = null
        return parseAddRepoLink(
            scheme = uri.scheme,
            host = uri.host,
            path = uri.path,
            urlParam = uri.getQueryParameter("url"),
            nameParam = uri.getQueryParameter("name"),
        )
    }

    companion object {
        /** Intent extra carrying a [io.grimoire.app.ui.NAV_TARGET_*] value to route to on launch. */
        const val EXTRA_NAV_TARGET = "io.grimoire.app.NAV_TARGET"
        private const val STATE_QUIET_LAUNCH = "io.grimoire.app.QUIET_LAUNCH"
    }
}
