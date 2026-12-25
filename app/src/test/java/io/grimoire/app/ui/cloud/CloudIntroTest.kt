package io.grimoire.app.ui.cloud

import android.content.Intent
import androidx.lifecycle.SavedStateHandle
import com.operationleyline.cardea.android.BrowserResult
import io.grimoire.app.R
import io.grimoire.app.auth.account.AccountInfo
import io.grimoire.app.auth.account.AccountProblem
import io.grimoire.app.auth.account.AccountState
import io.grimoire.app.auth.account.AccountSync
import io.grimoire.app.auth.account.FakeIdentity
import io.grimoire.app.data.preferences.OnboardingPreferences
import io.grimoire.app.data.preferences.Preference
import io.grimoire.app.data.preferences.PreferenceStore
import io.grimoire.app.data.preferences.TourPreferences
import io.grimoire.app.data.sync.LibraryInstall
import io.grimoire.app.data.sync.NetworkSnapshot
import io.grimoire.app.data.sync.NetworkState
import io.grimoire.app.data.sync.StandInRemote
import io.grimoire.app.data.sync.SyncNetwork
import io.grimoire.app.data.sync.SyncRunner
import io.grimoire.app.ui.tour.TourId
import io.grimoire.app.ui.tour.tourById
import io.grimoire.reading.sync.SyncClock
import io.grimoire.reading.sync.SyncDevice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Random

@OptIn(ExperimentalCoroutinesApi::class)
class CloudIntroTest {
    @get:Rule val tempDir = TemporaryFolder()

    private val mainDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun eligible() = CloudIntroEligibility(
        onboardingDone = true,
        alreadySeen = false,
        accountState = AccountState.SignedOut,
        restoreFailed = false,
        networkState = NetworkState.USABLE,
        isOnFirstScreen = true,
        launchedQuietly = true,
        tourRunningOrDue = false,
        otherDialogVisible = false,
        readAloudActive = false,
    )

    @Test
    fun policyShowsOnlyWhenEveryGateIsQuietAndEligible() {
        val base = eligible()
        assertTrue(shouldShowCloudIntro(base))
        assertFalse(shouldShowCloudIntro(base.copy(onboardingDone = false)))
        assertFalse(shouldShowCloudIntro(base.copy(alreadySeen = true)))
        assertFalse(shouldShowCloudIntro(base.copy(accountState = AccountState.Loading)))
        assertFalse(shouldShowCloudIntro(base.copy(accountState = AccountState.Expired)))
        assertFalse(
            shouldShowCloudIntro(
                base.copy(accountState = AccountState.SignedIn(AccountInfo("sub", "a@example.com", null))),
            ),
        )
        assertFalse(shouldShowCloudIntro(base.copy(restoreFailed = true)))
        assertFalse(shouldShowCloudIntro(base.copy(networkState = NetworkState.OFFLINE)))
        assertFalse(shouldShowCloudIntro(base.copy(networkState = NetworkState.UNVALIDATED)))
        assertFalse(shouldShowCloudIntro(base.copy(isOnFirstScreen = false)))
        assertFalse(shouldShowCloudIntro(base.copy(launchedQuietly = false)))
        assertFalse(shouldShowCloudIntro(base.copy(tourRunningOrDue = true)))
        assertFalse(shouldShowCloudIntro(base.copy(otherDialogVisible = true)))
        assertFalse(shouldShowCloudIntro(base.copy(readAloudActive = true)))
    }

    @Test
    fun launchIntentExcludesLinksSharesNotificationsAndAuthRedirects() {
        assertTrue(isQuietLaunch(Intent.ACTION_MAIN, hasNavTarget = false, hasData = false, hasRedirect = false))
        assertTrue(isQuietLaunch(null, hasNavTarget = false, hasData = false, hasRedirect = false))
        assertFalse(isQuietLaunch(Intent.ACTION_VIEW, hasNavTarget = false, hasData = true, hasRedirect = false))
        assertFalse(isQuietLaunch(Intent.ACTION_SEND, hasNavTarget = false, hasData = false, hasRedirect = false))
        assertFalse(isQuietLaunch(Intent.ACTION_SEND_MULTIPLE, hasNavTarget = false, hasData = false, hasRedirect = false))
        assertFalse(isQuietLaunch(Intent.ACTION_MAIN, hasNavTarget = true, hasData = false, hasRedirect = false))
        assertFalse(isQuietLaunch(Intent.ACTION_MAIN, hasNavTarget = false, hasData = false, hasRedirect = true))
    }

    @Test
    fun showsOncePersistsAcrossRestartAndSurvivesRecompositionWhileOpen() = runTest(mainDispatcher) {
        val store = InMemoryPreferenceStore()
        val onboardingPrefs = OnboardingPreferences(store).apply { done.set(true) }
        val tourPrefs = TourPreferences(store).apply {
            completedVersion(TourId.Welcome.key).set(tourById(TourId.Welcome).version)
        }
        val identity = FakeIdentity(AccountState.SignedOut)
        val sync = makeAccountSync(identity)
        sync.start()
        runCurrent()

        val network = MutableNetwork(NetworkState.USABLE)
        val readAloud = { false }

        // First quiet start -> shows after settle and persists cloud_intro_seen = true immediately.
        val vm1 = CloudIntroViewModel(onboardingPrefs, tourPrefs, sync, network, readAloud, SavedStateHandle())
        vm1.evaluate(isOnFirstScreen = true, launchedQuietly = true, tourRunning = false, otherDialogVisible = false, settleMillis = 500L)
        advanceTimeBy(499L)
        runCurrent()
        assertFalse(vm1.visible.value)
        assertFalse(onboardingPrefs.cloudIntroSeen.changes().first())

        advanceTimeBy(2L)
        runCurrent()
        assertTrue(vm1.visible.value)
        assertTrue(onboardingPrefs.cloudIntroSeen.changes().first())

        // Re-evaluating (e.g. rotation / dark mode recomposition) does not hide the open sheet.
        vm1.evaluate(isOnFirstScreen = true, launchedQuietly = true, tourRunning = false, otherDialogVisible = false, settleMillis = 0L)
        runCurrent()
        assertTrue(vm1.visible.value)

        // Fresh ViewModel after process kill / restart sees the persisted mark and never repeats.
        val vmAfterRestart = CloudIntroViewModel(onboardingPrefs, tourPrefs, sync, network, readAloud, SavedStateHandle())
        vmAfterRestart.evaluate(isOnFirstScreen = true, launchedQuietly = true, tourRunning = false, otherDialogVisible = false, settleMillis = 0L)
        runCurrent()
        assertFalse(vmAfterRestart.visible.value)
    }

    @Test
    fun offlineOrBlockedStartWaitsForNextQuietStartWithoutConsumingMark() = runTest(mainDispatcher) {
        val store = InMemoryPreferenceStore()
        val onboardingPrefs = OnboardingPreferences(store).apply { done.set(true) }
        val tourPrefs = TourPreferences(store).apply {
            completedVersion(TourId.Welcome.key).set(tourById(TourId.Welcome).version)
        }
        val identity = FakeIdentity(AccountState.SignedOut)
        val sync = makeAccountSync(identity)
        sync.start()
        runCurrent()

        val network = MutableNetwork(NetworkState.OFFLINE)
        var readAloudActive = false

        // Offline start: does not show, does not mark seen.
        val offlineVm = CloudIntroViewModel(onboardingPrefs, tourPrefs, sync, network, { readAloudActive }, SavedStateHandle())
        offlineVm.evaluate(isOnFirstScreen = true, launchedQuietly = true, tourRunning = false, otherDialogVisible = false, settleMillis = 0L)
        runCurrent()
        assertFalse(offlineVm.visible.value)
        assertFalse(onboardingPrefs.cloudIntroSeen.changes().first())

        // Read-aloud active: does not show, does not mark seen.
        network.set(NetworkState.USABLE)
        readAloudActive = true
        val ttsVm = CloudIntroViewModel(onboardingPrefs, tourPrefs, sync, network, { readAloudActive }, SavedStateHandle())
        ttsVm.evaluate(isOnFirstScreen = true, launchedQuietly = true, tourRunning = false, otherDialogVisible = false, settleMillis = 0L)
        runCurrent()
        assertFalse(ttsVm.visible.value)
        assertFalse(onboardingPrefs.cloudIntroSeen.changes().first())
        readAloudActive = false

        // Next start online but with another dialog / non-quiet launch: still waits.
        val busyVm = CloudIntroViewModel(onboardingPrefs, tourPrefs, sync, network, { readAloudActive }, SavedStateHandle())
        busyVm.evaluate(isOnFirstScreen = true, launchedQuietly = false, tourRunning = false, otherDialogVisible = false, settleMillis = 0L)
        runCurrent()
        assertFalse(busyVm.visible.value)
        assertFalse(onboardingPrefs.cloudIntroSeen.changes().first())

        // Next quiet online start -> appears!
        val quietVm = CloudIntroViewModel(onboardingPrefs, tourPrefs, sync, network, { readAloudActive }, SavedStateHandle())
        quietVm.evaluate(isOnFirstScreen = true, launchedQuietly = true, tourRunning = false, otherDialogVisible = false, settleMillis = 0L)
        runCurrent()
        assertTrue(quietVm.visible.value)
        assertTrue(onboardingPrefs.cloudIntroSeen.changes().first())
    }

    @Test
    fun signInFromSheetSurfacesCancelledOrFailedMessageAndDoesNotReturn() = runTest(mainDispatcher) {
        val store = InMemoryPreferenceStore()
        val onboardingPrefs = OnboardingPreferences(store).apply { done.set(true) }
        val tourPrefs = TourPreferences(store).apply {
            completedVersion(TourId.Welcome.key).set(tourById(TourId.Welcome).version)
        }
        val identity = FakeIdentity(AccountState.SignedOut)
        val sync = makeAccountSync(identity)
        sync.start()
        runCurrent()

        val network = MutableNetwork(NetworkState.USABLE)
        val readAloud = { false }
        val vm = CloudIntroViewModel(onboardingPrefs, tourPrefs, sync, network, readAloud, SavedStateHandle())
        vm.evaluate(isOnFirstScreen = true, launchedQuietly = true, tourRunning = false, otherDialogVisible = false, settleMillis = 0L)
        runCurrent()
        assertTrue(vm.visible.value)

        // Tap Sign in -> sheet closes and browser sign-in starts.
        vm.signIn()
        runCurrent()
        assertFalse(vm.visible.value)
        assertTrue(sync.state.value.signingIn)

        // User cancels in browser -> short message surfaced, sheet stays closed.
        sync.finishSignIn(BrowserResult.Cancelled)
        runCurrent()
        assertEquals(R.string.onboarding_cloud_cancelled, vm.feedbackMessageRes.value)
        assertFalse(vm.visible.value)
        vm.consumeFeedback()
        assertNull(vm.feedbackMessageRes.value)

        // Even if evaluated again or on a fresh ViewModel, the popup does not return.
        vm.evaluate(isOnFirstScreen = true, launchedQuietly = true, tourRunning = false, otherDialogVisible = false, settleMillis = 0L)
        runCurrent()
        assertFalse(vm.visible.value)

        // Failure case also surfaces a short message.
        val store2 = InMemoryPreferenceStore()
        val onboardingPrefs2 = OnboardingPreferences(store2).apply { done.set(true) }
        val tourPrefs2 = TourPreferences(store2).apply {
            completedVersion(TourId.Welcome.key).set(tourById(TourId.Welcome).version)
        }
        val identity2 = FakeIdentity(AccountState.SignedOut).apply { signInFailure = AccountProblem.NETWORK }
        val sync2 = makeAccountSync(identity2)
        sync2.start()
        runCurrent()
        val vm2 = CloudIntroViewModel(onboardingPrefs2, tourPrefs2, sync2, network, readAloud, SavedStateHandle())
        vm2.evaluate(isOnFirstScreen = true, launchedQuietly = true, tourRunning = false, otherDialogVisible = false, settleMillis = 0L)
        runCurrent()
        vm2.signIn()
        runCurrent()
        assertEquals(R.string.account_problem_network, vm2.feedbackMessageRes.value)
        assertFalse(vm2.visible.value)
    }

    private fun TestScope.makeAccountSync(identity: FakeIdentity): AccountSync {
        val remote = StandInRemote()
        val install = LibraryInstall(remote, Random(1), Random(2))
        val runner = SyncRunner(
            install.database,
            backgroundScope,
            SyncDevice(SyncDevice.Platform.ANDROID, "1.0"),
            remoteFor = { remote },
            changes = emptyFlow(),
            clock = SyncClock.wallOnly { testScheduler.currentTime },
            random = Random(3),
        )
        return AccountSync(
            identity = identity,
            runner = runner,
            endpoint = "https://api.grimoireapp.org",
            scope = backgroundScope,
            logoutMarker = tempDir.newFile("logout-${System.nanoTime()}").apply { delete() },
        )
    }

    private class MutableNetwork(initial: NetworkState) : SyncNetwork {
        override val snapshot: MutableStateFlow<NetworkSnapshot> = MutableStateFlow(NetworkSnapshot(initial))
        fun set(state: NetworkState) {
            snapshot.value = NetworkSnapshot(state, snapshot.value.generation + 1L)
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
