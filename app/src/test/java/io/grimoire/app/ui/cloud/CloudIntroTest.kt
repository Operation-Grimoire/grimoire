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
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.preferences.OnboardingPreferences
import io.grimoire.app.data.preferences.ExtensionChoices
import io.grimoire.app.ui.screen.extensions.ExtensionSyncState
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
import java.io.File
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
        isResumed = true,
        updateCheckFinished = true,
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
        assertFalse(shouldShowCloudIntro(base.copy(isResumed = false)))
        assertFalse(shouldShowCloudIntro(base.copy(updateCheckFinished = false)))
    }

    @Test
    fun extensionQuestionRequiresSignedInAndAllQuietStartGates() {
        val base = eligible().copy(accountState = AccountState.SignedIn(AccountInfo("sub", null, null)))
        assertTrue(shouldAskExtensionSync(base))
        assertFalse(shouldAskExtensionSync(base.copy(onboardingDone = false)))
        assertFalse(shouldAskExtensionSync(base.copy(alreadySeen = true)))
        assertFalse(shouldAskExtensionSync(base.copy(accountState = AccountState.Loading)))
        assertFalse(shouldAskExtensionSync(base.copy(accountState = AccountState.Expired)))
        assertFalse(
            shouldAskExtensionSync(
                base.copy(accountState = AccountState.SignedOut),
            ),
        )
        assertFalse(shouldAskExtensionSync(base.copy(restoreFailed = true)))
        assertFalse(shouldAskExtensionSync(base.copy(networkState = NetworkState.OFFLINE)))
        assertFalse(shouldAskExtensionSync(base.copy(networkState = NetworkState.UNVALIDATED)))
        assertFalse(shouldAskExtensionSync(base.copy(isOnFirstScreen = false)))
        assertFalse(shouldAskExtensionSync(base.copy(launchedQuietly = false)))
        assertFalse(shouldAskExtensionSync(base.copy(tourRunningOrDue = true)))
        assertFalse(shouldAskExtensionSync(base.copy(otherDialogVisible = true)))
        assertFalse(shouldAskExtensionSync(base.copy(readAloudActive = true)))
        assertFalse(shouldAskExtensionSync(base.copy(isResumed = false)))
        assertFalse(shouldAskExtensionSync(base.copy(updateCheckFinished = false)))
    }

    @Test
    fun existingAccountGetsOneQuestionButAnAbsentOrStaleAdapterCannotAsk() = runTest(mainDispatcher) {
        val store = InMemoryPreferenceStore()
        val onboarding = OnboardingPreferences(store).apply { done.set(true); cloudIntroSeen.set(true) }
        val tours = TourPreferences(store).apply {
            completedVersion(TourId.Welcome.key).set(tourById(TourId.Welcome).version)
        }
        val user = AccountInfo("current", null, null)
        val sync = makeAccountSync(FakeIdentity(AccountState.SignedIn(user)))
        sync.start()
        runCurrent()
        fun vm() = CloudIntroViewModel(
            onboarding, tours, sync, MutableNetwork(NetworkState.USABLE), { false }, SavedStateHandle(),
        )
        val question = vm()
        val adapter = ExtensionSyncState(user.subject, ExtensionChoices())
        fun CloudIntroViewModel.check(state: ExtensionSyncState?) {
            evaluate(true, true, false, false, settleMillis = 0L, extensionState = state)
            runCurrent()
        }
        val interrupted = vm()
        interrupted.check(adapter)
        assertEquals(user.subject, interrupted.questionAccount.value)
        interrupted.evaluate(true, true, false, true, settleMillis = 0L, extensionState = adapter)
        assertNull(interrupted.questionAccount.value)
        interrupted.check(adapter)
        assertNull(interrupted.questionAccount.value)
        question.check(null)
        assertNull(question.questionAccount.value)
        question.check(adapter.copy(account = "previous"))
        assertNull(question.questionAccount.value)
        question.check(adapter)
        assertEquals(user.subject, question.questionAccount.value)
        assertFalse(question.visible.value)
        val answers = mutableListOf<Boolean>()
        question.answerExtensions({ answers.add(it) }, false)
        question.answerExtensions({ answers.add(it) }, true)
        question.check(adapter)
        assertEquals(listOf(false), answers)
        assertNull(question.questionAccount.value)
        val fresh = vm()
        fresh.check(adapter.copy(choices = ExtensionChoices(answered = true)))
        assertNull(fresh.questionAccount.value)
        fresh.check(adapter.copy(choices = ExtensionChoices(enabled = true, answered = true)))
        assertNull(fresh.questionAccount.value)
    }

    @Test
    fun launchIntentAllowsOnlyQuietLauncherStart() {
        // Only ACTION_MAIN + CATEGORY_LAUNCHER with no nav target, data, or redirect is quiet.
        assertTrue(
            isQuietLaunch(
                action = Intent.ACTION_MAIN,
                hasLauncherCategory = true,
                hasNavTarget = false,
                hasData = false,
                hasRedirect = false,
            ),
        )
        // Notification intents (Download, AppUpdate, LibraryUpdate, Read-Aloud) carry action = null
        // and no CATEGORY_LAUNCHER -> must NOT be quiet.
        assertFalse(
            isQuietLaunch(
                action = null,
                hasLauncherCategory = false,
                hasNavTarget = false,
                hasData = false,
                hasRedirect = false,
            ),
        )
        // ACTION_MAIN without CATEGORY_LAUNCHER is not a launcher start.
        assertFalse(
            isQuietLaunch(
                action = Intent.ACTION_MAIN,
                hasLauncherCategory = false,
                hasNavTarget = false,
                hasData = false,
                hasRedirect = false,
            ),
        )
        assertFalse(isQuietLaunch(Intent.ACTION_VIEW, false, hasNavTarget = false, hasData = true, hasRedirect = false))
        assertFalse(isQuietLaunch(Intent.ACTION_SEND, false, hasNavTarget = false, hasData = false, hasRedirect = false))
        assertFalse(isQuietLaunch(Intent.ACTION_SEND_MULTIPLE, false, hasNavTarget = false, hasData = false, hasRedirect = false))
        assertFalse(isQuietLaunch(Intent.ACTION_MAIN, true, hasNavTarget = true, hasData = false, hasRedirect = false))
        assertFalse(isQuietLaunch(Intent.ACTION_MAIN, true, hasNavTarget = false, hasData = true, hasRedirect = false))
        assertFalse(isQuietLaunch(Intent.ACTION_MAIN, true, hasNavTarget = false, hasData = false, hasRedirect = true))
    }

    @Test
    fun backgroundingDuringSettleDoesNotShowOrConsumeSeenMark() = runTest(mainDispatcher) {
        val store = InMemoryPreferenceStore()
        val onboardingPrefs = OnboardingPreferences(store).apply { done.set(true) }
        val tourPrefs = TourPreferences(store).apply {
            completedVersion(TourId.Welcome.key).set(tourById(TourId.Welcome).version)
        }
        val sync = makeAccountSync(FakeIdentity(AccountState.SignedOut))
        sync.start()
        runCurrent()

        val vm = CloudIntroViewModel(onboardingPrefs, tourPrefs, sync, MutableNetwork(NetworkState.USABLE), { false }, SavedStateHandle())
        vm.evaluate(isOnFirstScreen = true, launchedQuietly = true, tourRunning = false, otherDialogVisible = false, isResumed = true, updateCheckFinished = true, settleMillis = 1_200L)
        advanceTimeBy(600L)
        runCurrent()
        // User switches apps / locks screen before settle finishes.
        vm.evaluate(isOnFirstScreen = true, launchedQuietly = true, tourRunning = false, otherDialogVisible = false, isResumed = false, updateCheckFinished = true, settleMillis = 1_200L)
        advanceTimeBy(2_000L)
        runCurrent()

        assertFalse(vm.visible.value)
        assertFalse(onboardingPrefs.cloudIntroSeen.changes().first())
    }

    @Test
    fun waitsForUpdateCheckAndDefersToNextQuietStartWhenDialogOrTourShown() = runTest(mainDispatcher) {
        val store = InMemoryPreferenceStore()
        val onboardingPrefs = OnboardingPreferences(store).apply { done.set(true) }
        val tourPrefs = TourPreferences(store).apply {
            completedVersion(TourId.Welcome.key).set(tourById(TourId.Welcome).version)
        }
        val sync = makeAccountSync(FakeIdentity(AccountState.SignedOut))
        sync.start()
        runCurrent()
        val network = MutableNetwork(NetworkState.USABLE)

        // While startup update check is still running, popup must NOT open even past settleMillis.
        val vmUpdate = CloudIntroViewModel(onboardingPrefs, tourPrefs, sync, network, { false }, SavedStateHandle())
        vmUpdate.evaluate(isOnFirstScreen = true, launchedQuietly = true, tourRunning = false, otherDialogVisible = false, isResumed = true, updateCheckFinished = false, settleMillis = 500L)
        advanceTimeBy(3_000L)
        runCurrent()
        assertFalse(vmUpdate.visible.value)
        assertFalse(onboardingPrefs.cloudIntroSeen.changes().first())

        // Update check completes and shows UpdateDialog -> popup must wait for the NEXT quiet start
        // even after the user dismisses UpdateDialog in the same session.
        vmUpdate.evaluate(isOnFirstScreen = true, launchedQuietly = true, tourRunning = false, otherDialogVisible = true, isResumed = true, updateCheckFinished = true, settleMillis = 500L)
        runCurrent()
        vmUpdate.evaluate(isOnFirstScreen = true, launchedQuietly = true, tourRunning = false, otherDialogVisible = false, isResumed = true, updateCheckFinished = true, settleMillis = 500L)
        advanceTimeBy(3_000L)
        runCurrent()
        assertFalse(vmUpdate.visible.value)
        assertFalse(onboardingPrefs.cloudIntroSeen.changes().first())

        // Same for a tour running and finishing in this start.
        val vmTour = CloudIntroViewModel(onboardingPrefs, tourPrefs, sync, network, { false }, SavedStateHandle())
        vmTour.evaluate(isOnFirstScreen = true, launchedQuietly = true, tourRunning = true, otherDialogVisible = false, isResumed = true, updateCheckFinished = true, settleMillis = 500L)
        runCurrent()
        vmTour.evaluate(isOnFirstScreen = true, launchedQuietly = true, tourRunning = false, otherDialogVisible = false, isResumed = true, updateCheckFinished = true, settleMillis = 500L)
        advanceTimeBy(3_000L)
        runCurrent()
        assertFalse(vmTour.visible.value)
        assertFalse(onboardingPrefs.cloudIntroSeen.changes().first())

        // Next quiet start where update check finishes with no dialog -> popup appears!
        val vmQuiet = CloudIntroViewModel(onboardingPrefs, tourPrefs, sync, network, { false }, SavedStateHandle())
        vmQuiet.evaluate(isOnFirstScreen = true, launchedQuietly = true, tourRunning = false, otherDialogVisible = false, isResumed = true, updateCheckFinished = false, settleMillis = 500L)
        advanceTimeBy(1_000L)
        runCurrent()
        assertFalse(vmQuiet.visible.value)
        vmQuiet.evaluate(isOnFirstScreen = true, launchedQuietly = true, tourRunning = false, otherDialogVisible = false, isResumed = true, updateCheckFinished = true, settleMillis = 500L)
        advanceTimeBy(501L)
        runCurrent()
        assertTrue(vmQuiet.visible.value)
        assertTrue(onboardingPrefs.cloudIntroSeen.changes().first())
    }

    @Test
    fun slowUpdateCheckExceedingFiveSecondsSkipsThisStartWithoutConsumingMark() = runTest(mainDispatcher) {
        val store = InMemoryPreferenceStore()
        val onboardingPrefs = OnboardingPreferences(store).apply { done.set(true) }
        val tourPrefs = TourPreferences(store).apply {
            completedVersion(TourId.Welcome.key).set(tourById(TourId.Welcome).version)
        }
        val sync = makeAccountSync(FakeIdentity(AccountState.SignedOut))
        sync.start()
        runCurrent()
        val network = MutableNetwork(NetworkState.USABLE)

        val vmSlow = CloudIntroViewModel(onboardingPrefs, tourPrefs, sync, network, { false }, SavedStateHandle())
        vmSlow.evaluate(
            isOnFirstScreen = true,
            launchedQuietly = true,
            tourRunning = false,
            otherDialogVisible = false,
            isResumed = true,
            updateCheckFinished = false,
            settleMillis = 500L,
            updateCheckTimeoutMillis = 5_000L,
        )
        advanceTimeBy(5_001L)
        runCurrent()
        assertFalse(vmSlow.visible.value)
        assertFalse(onboardingPrefs.cloudIntroSeen.changes().first())

        // Even if the hanging check finally finishes at 6s, no popup in this start.
        vmSlow.evaluate(
            isOnFirstScreen = true,
            launchedQuietly = true,
            tourRunning = false,
            otherDialogVisible = false,
            isResumed = true,
            updateCheckFinished = true,
            settleMillis = 500L,
            updateCheckTimeoutMillis = 5_000L,
        )
        advanceTimeBy(2_000L)
        runCurrent()
        assertFalse(vmSlow.visible.value)
        assertFalse(onboardingPrefs.cloudIntroSeen.changes().first())

        // Next quiet start still shows the popup because cloud_intro_seen was not consumed.
        val vmNext = CloudIntroViewModel(onboardingPrefs, tourPrefs, sync, network, { false }, SavedStateHandle())
        vmNext.evaluate(isOnFirstScreen = true, launchedQuietly = true, tourRunning = false, otherDialogVisible = false, isResumed = true, updateCheckFinished = true, settleMillis = 0L)
        runCurrent()
        assertTrue(vmNext.visible.value)
        assertTrue(onboardingPrefs.cloudIntroSeen.changes().first())
    }

    @Test
    fun inboundLinkOrNotificationClosesOpenPopup() = runTest(mainDispatcher) {
        val store = InMemoryPreferenceStore()
        val onboardingPrefs = OnboardingPreferences(store).apply { done.set(true) }
        val tourPrefs = TourPreferences(store).apply {
            completedVersion(TourId.Welcome.key).set(tourById(TourId.Welcome).version)
        }
        val sync = makeAccountSync(FakeIdentity(AccountState.SignedOut))
        sync.start()
        runCurrent()

        val vm = CloudIntroViewModel(onboardingPrefs, tourPrefs, sync, MutableNetwork(NetworkState.USABLE), { false }, SavedStateHandle())
        vm.evaluate(isOnFirstScreen = true, launchedQuietly = true, tourRunning = false, otherDialogVisible = false, settleMillis = 0L)
        runCurrent()
        assertTrue(vm.visible.value)

        // Link / notification arrives via onNewIntent -> launchedQuietly flips false -> sheet closes.
        vm.evaluate(isOnFirstScreen = true, launchedQuietly = false, tourRunning = false, otherDialogVisible = false, settleMillis = 0L)
        runCurrent()
        assertFalse(vm.visible.value)
    }

    @Test
    fun processDeathWhileOpenRestoresPopupOnceWithoutRepeatingOnFreshLaunch() = runTest(mainDispatcher) {
        val store = InMemoryPreferenceStore()
        val onboardingPrefs = OnboardingPreferences(store).apply { done.set(true) }
        val tourPrefs = TourPreferences(store).apply {
            completedVersion(TourId.Welcome.key).set(tourById(TourId.Welcome).version)
        }
        val sync = makeAccountSync(FakeIdentity(AccountState.SignedOut))
        sync.start()
        runCurrent()

        val network = MutableNetwork(NetworkState.USABLE)
        val saved = SavedStateHandle()

        // First quiet start -> opens sheet and persists cloud_intro_seen = true.
        val vm1 = CloudIntroViewModel(onboardingPrefs, tourPrefs, sync, network, { false }, saved)
        vm1.evaluate(isOnFirstScreen = true, launchedQuietly = true, tourRunning = false, otherDialogVisible = false, settleMillis = 0L)
        runCurrent()
        assertTrue(vm1.visible.value)
        assertTrue(onboardingPrefs.cloudIntroSeen.changes().first())

        // Process dies while sheet is still open; Android restores SavedStateHandle into a new VM.
        val restoredState = SavedStateHandle(saved.keys().associateWith { saved.get<Any?>(it) })
        val vmRestored = CloudIntroViewModel(onboardingPrefs, tourPrefs, sync, network, { false }, restoredState)
        assertTrue("Popup must come back once after process death while open", vmRestored.visible.value)
        vmRestored.evaluate(isOnFirstScreen = true, launchedQuietly = true, tourRunning = false, otherDialogVisible = false, settleMillis = 0L)
        runCurrent()
        assertTrue(vmRestored.visible.value)

        // User dismisses -> fresh launch with new empty SavedStateHandle never repeats it.
        vmRestored.dismiss()
        assertFalse(vmRestored.visible.value)

        val vmFreshLaunch = CloudIntroViewModel(onboardingPrefs, tourPrefs, sync, network, { false }, SavedStateHandle())
        vmFreshLaunch.evaluate(isOnFirstScreen = true, launchedQuietly = true, tourRunning = false, otherDialogVisible = false, settleMillis = 0L)
        runCurrent()
        assertFalse(vmFreshLaunch.visible.value)
    }

    @Test
    fun signInFromSheetNavigatesToAccountOnLibraryChoiceAndShowsMessageOnOrphanFailure() = runTest(mainDispatcher) {
        val store = InMemoryPreferenceStore()
        val onboardingPrefs = OnboardingPreferences(store).apply { done.set(true) }
        val tourPrefs = TourPreferences(store).apply {
            completedVersion(TourId.Welcome.key).set(tourById(TourId.Welcome).version)
        }
        val network = MutableNetwork(NetworkState.USABLE)

        // 6A: Library previously synced with Account A, then signed out -> signing in as Account B
        // from the popup triggers libraryChoice and navigates to Account & sync.
        val install = LibraryInstall(StandInRemote(), Random(1), Random(2))
        install.save(NovelEntity(sourceId = 17, url = "/n/1", title = "Novel 1", favorite = true))
        val accountA = AccountInfo("account-a", "a@example.com", "A")
        val accountB = AccountInfo("account-b", "b@example.com", "B")
        val identity = FakeIdentity(AccountState.SignedIn(accountA)).apply {
            next = accountB
        }
        val sync = makeAccountSync(identity, install = install)
        sync.start()
        runCurrent()
        sync.signOut()
        runCurrent()
        assertEquals(AccountState.SignedOut, sync.state.value.account)

        val vm = CloudIntroViewModel(onboardingPrefs, tourPrefs, sync, network, { false }, SavedStateHandle())
        vm.evaluate(isOnFirstScreen = true, launchedQuietly = true, tourRunning = false, otherDialogVisible = false, settleMillis = 0L)
        runCurrent()
        vm.signIn()
        runCurrent()
        sync.finishSignIn(BrowserResult.Redirect("grimoire://auth?code=ok"))
        runCurrent()
        assertTrue("Expected libraryChoice in AccountSync", sync.state.value.libraryChoice)
        val waiting = CloudIntroViewModel(onboardingPrefs, tourPrefs, sync, network, { false }, SavedStateHandle())
        waiting.evaluate(true, true, false, false, settleMillis = 0L,
            extensionState = ExtensionSyncState(accountB.subject, ExtensionChoices()))
        runCurrent()
        assertNull(waiting.questionAccount.value)
        assertTrue("Expected popup sign-in to navigate to Account & sync for libraryChoice", vm.navigateToAccount.value)
        vm.consumeNavigateToAccount()
        assertFalse(vm.navigateToAccount.value)

        // 6B: Orphan sign-in redirect after process death that fails -> fresh VM still shows short error message.
        val identityFail = FakeIdentity(AccountState.SignedOut).apply { signInFailure = AccountProblem.INVALID_GRANT }
        val syncFail = makeAccountSync(identityFail)
        syncFail.start()
        runCurrent()
        syncFail.finishSignIn(BrowserResult.Redirect("grimoire://auth?code=expired"))
        runCurrent()

        val vmFreshAfterDeath = CloudIntroViewModel(onboardingPrefs, tourPrefs, syncFail, network, { false }, SavedStateHandle())
        vmFreshAfterDeath.onOrphanSignInRedirect()
        runCurrent()
        assertEquals(R.string.account_problem_invalid_grant, vmFreshAfterDeath.feedbackMessageRes.value)
    }

    @Test
    fun signInFromSheetSurfacesCancelledOrFailedMessageAndDoesNotReturn() = runTest(mainDispatcher) {
        val store = InMemoryPreferenceStore()
        val onboardingPrefs = OnboardingPreferences(store).apply { done.set(true) }
        val tourPrefs = TourPreferences(store).apply {
            completedVersion(TourId.Welcome.key).set(tourById(TourId.Welcome).version)
        }
        val identity = FakeIdentity(AccountState.SignedOut).apply {
            next = AccountInfo("account-b", "b@example.com", "B")
        }
        val sync = makeAccountSync(identity)
        sync.start()
        runCurrent()

        val network = MutableNetwork(NetworkState.USABLE)
        val vm = CloudIntroViewModel(onboardingPrefs, tourPrefs, sync, network, { false }, SavedStateHandle())
        vm.evaluate(isOnFirstScreen = true, launchedQuietly = true, tourRunning = false, otherDialogVisible = false, settleMillis = 0L)
        runCurrent()
        assertTrue(vm.visible.value)

        vm.signIn()
        runCurrent()
        assertFalse(vm.visible.value)
        assertTrue(sync.state.value.signingIn)

        sync.finishSignIn(BrowserResult.Cancelled)
        runCurrent()
        assertEquals(R.string.onboarding_cloud_cancelled, vm.feedbackMessageRes.value)
        assertFalse(vm.visible.value)
        vm.consumeFeedback()
        assertNull(vm.feedbackMessageRes.value)

        vm.evaluate(isOnFirstScreen = true, launchedQuietly = true, tourRunning = false, otherDialogVisible = false, settleMillis = 0L)
        runCurrent()
        assertFalse(vm.visible.value)

        val store2 = InMemoryPreferenceStore()
        val onboardingPrefs2 = OnboardingPreferences(store2).apply { done.set(true) }
        val tourPrefs2 = TourPreferences(store2).apply {
            completedVersion(TourId.Welcome.key).set(tourById(TourId.Welcome).version)
        }
        val identity2 = FakeIdentity(AccountState.SignedOut).apply { signInFailure = AccountProblem.NETWORK }
        val sync2 = makeAccountSync(identity2)
        sync2.start()
        runCurrent()
        val vm2 = CloudIntroViewModel(onboardingPrefs2, tourPrefs2, sync2, network, { false }, SavedStateHandle())
        vm2.evaluate(isOnFirstScreen = true, launchedQuietly = true, tourRunning = false, otherDialogVisible = false, settleMillis = 0L)
        runCurrent()
        vm2.signIn()
        runCurrent()
        assertEquals(R.string.account_problem_network, vm2.feedbackMessageRes.value)
        assertFalse(vm2.visible.value)
    }

    @Test
    fun arabicFindLaterUsesLogicalForwardChevronForBidiMirroring() {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null && !File(dir, "app/src/main/res/values-ar/account_strings.xml").isFile) {
            dir = dir.parentFile
        }
        val arFile = File(dir!!, "app/src/main/res/values-ar/account_strings.xml")
        val line = arFile.readLines().first { it.contains("cloud_intro_find_later") }
        assertTrue("Expected U+203A (›) so Android BiDi mirrors it cleanly in RTL", line.contains('\u203A'))
        assertFalse("Must not use U+2039 (‹) which double-mirrors backwards in RTL", line.contains('\u2039'))
    }

    private fun TestScope.makeAccountSync(
        identity: FakeIdentity,
        install: LibraryInstall = LibraryInstall(StandInRemote(), Random(1), Random(2)),
    ): AccountSync {
        val remote = StandInRemote()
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
