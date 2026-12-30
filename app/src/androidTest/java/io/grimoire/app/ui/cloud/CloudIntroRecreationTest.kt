package io.grimoire.app.ui.cloud

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.room.Room
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.operationleyline.cardea.android.BrowserResult
import io.grimoire.app.auth.account.AccountEvent
import io.grimoire.app.auth.account.AccountException
import io.grimoire.app.auth.account.AccountIdentity
import io.grimoire.app.auth.account.AccountProblem
import io.grimoire.app.auth.account.AccountState
import io.grimoire.app.auth.account.AccountSync
import io.grimoire.app.data.local.AppDatabase
import io.grimoire.app.data.preferences.OnboardingPreferences
import io.grimoire.app.data.preferences.Preference
import io.grimoire.app.data.preferences.PreferenceStore
import io.grimoire.app.data.preferences.TourPreferences
import io.grimoire.app.data.sync.NetworkSnapshot
import io.grimoire.app.data.sync.NetworkState
import io.grimoire.app.data.sync.RoomSyncDatabase
import io.grimoire.app.data.sync.SyncNetwork
import io.grimoire.app.data.sync.SyncRunner
import io.grimoire.app.ui.CloudIntroNavigationEffect
import io.grimoire.app.ui.ROUTE_SETTINGS_ACCOUNT
import io.grimoire.app.ui.TopLevelDestination
import io.grimoire.app.ui.theme.GrimoireTheme
import io.grimoire.app.ui.tour.TourId
import io.grimoire.app.ui.tour.tourById
import io.grimoire.reading.sync.PullResponse
import io.grimoire.reading.sync.PushResponse
import io.grimoire.reading.sync.StampedEdit
import io.grimoire.reading.sync.SyncDevice
import io.grimoire.reading.sync.SyncRemote
import io.grimoire.ui.theme.ThemeMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Instrumented lifecycle tests for [CloudIntroNavigationEffect] through a real Compose [NavHost]
 * and real [ActivityScenario.recreate] (rotation / theme change / process-death route restoration),
 * verifying that frame-1 `currentRoute == null` neither dismisses an open popup nor misroutes an
 * orphan sign-in redirect returning to Account & sync.
 */
@RunWith(AndroidJUnit4::class)
class CloudIntroRecreationTest {

    @Test
    fun popupSurvivesRealActivityRecreationThroughNavHost() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val logoutMarker = File(context.cacheDir, "cloud-intro-recreate-${System.nanoTime()}").apply { delete() }
        try {
            val store = InMemoryPreferenceStore()
            val onboardingPrefs = OnboardingPreferences(store)
            val tourPrefs = TourPreferences(store)
            runBlocking {
                onboardingPrefs.done.set(true)
                tourPrefs.completedVersion(TourId.Welcome.key).set(tourById(TourId.Welcome).version)
            }
            val accountSync = makeAccountSync(db, scope, logoutMarker, StubIdentity(AccountState.SignedOut))
            accountSync.start()
            val network = StaticNetwork(NetworkState.USABLE)
            val savedState = SavedStateHandle()
            val vm = CloudIntroViewModel(onboardingPrefs, tourPrefs, accountSync, network, { false }, savedState)

            fun mount(activity: ComponentActivity, activeVm: CloudIntroViewModel) {
                activity.setContent {
                    GrimoireTheme(themeMode = ThemeMode.SYSTEM, dynamicColor = false) {
                        val navController = rememberNavController()
                        val backStack by navController.currentBackStackEntryAsState()
                        val currentRoute = backStack?.destination?.route
                        val visible by activeVm.visible.collectAsStateWithLifecycle()

                        CloudIntroNavigationEffect(
                            cloudIntroVm = activeVm,
                            currentRoute = currentRoute,
                            launchedQuietly = true,
                            tourRunning = false,
                            otherDialogVisible = false,
                            updateCheckFinished = true,
                            signInRedirectPending = false,
                            onSignInRedirectHandled = {},
                            onCloudIntroVisibleChange = {},
                            onNavigateToAccount = {},
                            settleMillis = 50L,
                        )
                        Surface(Modifier.fillMaxSize()) {
                            Box(Modifier.fillMaxSize()) {
                                NavHost(
                                    navController = navController,
                                    startDestination = TopLevelDestination.Library.route,
                                ) {
                                    composable(TopLevelDestination.Library.route) { Text("Library") }
                                }
                                if (visible) {
                                    CloudIntroBottomSheet(
                                        onSignIn = activeVm::signIn,
                                        onDismiss = activeVm::dismiss,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
                scenario.onActivity { mount(it, vm) }
                awaitUntil("popup to appear on Library") { vm.visible.value }

                // Real Android Activity recreation (rotation / theme switch): NavHost starts frame 1
                // with currentRoute == null before settling back to Library.
                scenario.recreate()
                scenario.onActivity { mount(it, vm) }
                Thread.sleep(600)
                assertTrue("Popup must stay open after activity recreation", vm.visible.value)

                // Process death while open: a fresh VM receiving the restored SavedStateHandle keeps
                // the sheet open through frame-1 currentRoute == null as well.
                val restoredHandle = SavedStateHandle(savedState.keys().associateWith { savedState.get<Any?>(it) })
                val restoredVm = CloudIntroViewModel(onboardingPrefs, tourPrefs, accountSync, network, { false }, restoredHandle)
                scenario.recreate()
                scenario.onActivity { mount(it, restoredVm) }
                Thread.sleep(600)
                assertTrue("Popup must survive process-death recreation while open", restoredVm.visible.value)

                // Dismissing closes it permanently; subsequent fresh launch never repeats it.
                scenario.onActivity { restoredVm.dismiss() }
                assertFalse(restoredVm.visible.value)
                val freshVm = CloudIntroViewModel(onboardingPrefs, tourPrefs, accountSync, network, { false }, SavedStateHandle())
                scenario.recreate()
                scenario.onActivity { mount(it, freshVm) }
                Thread.sleep(600)
                assertFalse("Dismissed popup must never repeat on a fresh launch", freshVm.visible.value)
            }
        } finally {
            scope.cancel()
            db.close()
            logoutMarker.delete()
        }
    }

    @Test
    fun orphanSignInRedirectOnAccountRouteDoesNotClearAccountProblem() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val logoutMarker = File(context.cacheDir, "cloud-intro-orphan-${System.nanoTime()}").apply { delete() }
        try {
            val store = InMemoryPreferenceStore()
            val onboardingPrefs = OnboardingPreferences(store)
            val tourPrefs = TourPreferences(store)
            runBlocking { onboardingPrefs.done.set(true) }
            val identity = StubIdentity(AccountState.SignedOut, completeFailure = AccountProblem.INVALID_GRANT)
            val accountSync = makeAccountSync(db, scope, logoutMarker, identity)
            accountSync.start()
            awaitUntil("account restore") { accountSync.state.value.account == AccountState.SignedOut }
            runBlocking {
                accountSync.finishSignIn(BrowserResult.Redirect("grimoire://auth?code=expired"))
            }
            // finishSignIn updates one input. The combined account state is published asynchronously.
            awaitUntil("sign-in error published") { accountSync.state.value.problem == AccountProblem.INVALID_GRANT }

            val vm = CloudIntroViewModel(
                onboardingPrefs,
                tourPrefs,
                accountSync,
                StaticNetwork(NetworkState.USABLE),
                { false },
                SavedStateHandle(),
            )
            val handled = AtomicBoolean(false)

            ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    activity.setContent {
                        GrimoireTheme(themeMode = ThemeMode.LIGHT, dynamicColor = false) {
                            val navController = rememberNavController()
                            val backStack by navController.currentBackStackEntryAsState()
                            val currentRoute = backStack?.destination?.route

                            CloudIntroNavigationEffect(
                                cloudIntroVm = vm,
                                currentRoute = currentRoute,
                                launchedQuietly = false,
                                tourRunning = false,
                                otherDialogVisible = false,
                                updateCheckFinished = true,
                                signInRedirectPending = !handled.get(),
                                onSignInRedirectHandled = { handled.set(true) },
                                onCloudIntroVisibleChange = {},
                                onNavigateToAccount = {},
                            )
                            NavHost(
                                navController = navController,
                                startDestination = ROUTE_SETTINGS_ACCOUNT,
                            ) {
                                composable(ROUTE_SETTINGS_ACCOUNT) { Text("Account & sync") }
                            }
                        }
                    }
                }
                awaitUntil("redirect handled once route settled") { handled.get() }
                Thread.sleep(400)
                assertNull("CloudIntroViewModel must not steal feedback on Account & sync", vm.feedbackMessageRes.value)
                assertEquals(
                    "AccountSettingsScreen's ProblemCard error must remain intact",
                    AccountProblem.INVALID_GRANT,
                    accountSync.state.value.problem,
                )
            }
        } finally {
            scope.cancel()
            db.close()
            logoutMarker.delete()
        }
    }

    private fun awaitUntil(what: String, timeoutMs: Long = 5_000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!predicate()) {
            if (System.currentTimeMillis() >= deadline) {
                throw AssertionError("Timed out waiting for $what")
            }
            Thread.sleep(25)
        }
    }

    private fun makeAccountSync(
        db: AppDatabase,
        scope: CoroutineScope,
        logoutMarker: File,
        identity: AccountIdentity,
    ): AccountSync {
        val remote = object : SyncRemote {
            override suspend fun register(deviceId: String, device: SyncDevice) = Unit
            override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>) =
                PushResponse(emptyList(), 1L)
            override suspend fun pull(deviceId: String, cursor: String?, limit: Int) =
                PullResponse(emptyList(), "c", true, 1L)
        }
        val runner = SyncRunner(
            database = RoomSyncDatabase(db),
            scope = scope,
            device = SyncDevice(SyncDevice.Platform.ANDROID, "1.0"),
            remoteFor = { remote },
            changes = emptyFlow(),
        )
        return AccountSync(
            identity = identity,
            runner = runner,
            endpoint = "https://api.grimoireapp.org",
            scope = scope,
            logoutMarker = logoutMarker,
        )
    }

    private class StaticNetwork(state: NetworkState) : SyncNetwork {
        override val snapshot: StateFlow<NetworkSnapshot> = MutableStateFlow(NetworkSnapshot(state))
    }

    private class StubIdentity(
        private val initial: AccountState,
        private val completeFailure: AccountProblem? = null,
    ) : AccountIdentity {
        override val state = MutableStateFlow<AccountState>(AccountState.Loading)
        override fun current(): AccountState = state.value
        override fun addListener(listener: (AccountEvent) -> Unit) = AutoCloseable {}
        override suspend fun restore(): AccountState {
            state.value = initial
            return initial
        }
        override suspend fun idToken(subject: String, refused: String?): String? = null
        override suspend fun startSignIn(): String = "https://cloud.grimoireapp.org/connect"
        override suspend fun completeSignIn(result: BrowserResult): Boolean {
            completeFailure?.let { throw AccountException(it) }
            return true
        }
        override suspend fun signOut() {
            state.value = AccountState.SignedOut
        }
    }

    private class InMemoryPreferenceStore : PreferenceStore {
        private val values = mutableMapOf<String, MutableStateFlow<Any?>>()

        @Suppress("UNCHECKED_CAST")
        private fun <T> pref(key: String, defaultValue: T): Preference<T> {
            val flow = values.getOrPut(key) { MutableStateFlow(defaultValue) }
            return object : Preference<T> {
                override fun key(): String = key
                override fun defaultValue(): T = defaultValue
                override fun changes(): Flow<T> = flow as StateFlow<T>
                override suspend fun set(value: T) {
                    flow.value = value
                }
            }
        }

        override fun getBoolean(key: String, defaultValue: Boolean, readErrorValue: Boolean) = pref(key, defaultValue)
        override fun getInt(key: String, defaultValue: Int) = pref(key, defaultValue)
        override fun getLong(key: String, defaultValue: Long) = pref(key, defaultValue)
        override fun getString(key: String, defaultValue: String) = pref(key, defaultValue)
        override fun <T> getObject(
            key: String,
            defaultValue: T,
            serialize: (T) -> String,
            deserialize: (String) -> T?,
        ) = pref(key, defaultValue)
    }
}
