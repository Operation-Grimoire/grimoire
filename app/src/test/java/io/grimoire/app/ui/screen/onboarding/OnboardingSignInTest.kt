package io.grimoire.app.ui.screen.onboarding

import io.grimoire.app.R
import io.grimoire.app.auth.account.AccountInfo
import io.grimoire.app.auth.account.AccountProblem
import io.grimoire.app.auth.account.AccountState
import io.grimoire.app.auth.account.AccountSyncState
import io.grimoire.app.data.sync.NetworkState
import io.grimoire.app.data.sync.SyncStatus
import io.grimoire.app.ui.screen.settings.account.SyncLine
import io.grimoire.reading.sync.RemoteFailure
import io.grimoire.reading.sync.SyncReport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OnboardingSignInTest {

    private val account = AccountInfo("sub-1", "reader@example.com", "Reader")

    @Test
    fun loadingAndIdleStatesMapCleanly() {
        assertEquals(
            OnboardingSignInState.Loading,
            onboardingSignInState(AccountSyncState(), NetworkState.USABLE, offlineAttempted = false),
        )
        assertEquals(
            OnboardingSignInState.Idle,
            onboardingSignInState(AccountSyncState(AccountState.SignedOut), NetworkState.USABLE, offlineAttempted = false),
        )
    }

    @Test
    fun signingInTakesPrecedenceWhileBrowserIsOpen() {
        assertEquals(
            OnboardingSignInState.SigningIn,
            onboardingSignInState(
                AccountSyncState(AccountState.SignedOut, signingIn = true),
                NetworkState.USABLE,
                offlineAttempted = false,
            ),
        )
    }

    @Test
    fun signingOutShowsProgressAndAFailedWriteLeavesTheLibraryChoiceAvailable() {
        val choice = AccountSyncState(AccountState.SignedIn(account), libraryChoice = true)
        assertEquals(
            OnboardingSignInState.SigningOut,
            onboardingSignInState(choice.copy(signingOut = true), NetworkState.USABLE, false),
        )
        assertEquals(
            OnboardingSignInState.LibraryChoice(account, signOutFailed = true),
            onboardingSignInState(choice.copy(problem = AccountProblem.CLEAR_FAILED), NetworkState.USABLE, false),
        )
    }

    @Test
    fun cancelledOfflineAndFailedStatesSurfaceInPlace() {
        assertEquals(
            OnboardingSignInState.Failed(OnboardingSignInFailure.CANCELLED),
            onboardingSignInState(
                AccountSyncState(AccountState.SignedOut, signInCancelled = true),
                NetworkState.USABLE,
                offlineAttempted = false,
            ),
        )
        assertEquals(
            OnboardingSignInState.Failed(OnboardingSignInFailure.OFFLINE),
            onboardingSignInState(
                AccountSyncState(AccountState.SignedOut),
                NetworkState.OFFLINE,
                offlineAttempted = true,
            ),
        )
        // Returning online clears the offline block back to idle until retried.
        assertEquals(
            OnboardingSignInState.Idle,
            onboardingSignInState(
                AccountSyncState(AccountState.SignedOut),
                NetworkState.USABLE,
                offlineAttempted = true,
            ),
        )
        assertEquals(
            OnboardingSignInState.Failed(OnboardingSignInFailure.NETWORK),
            onboardingSignInState(
                AccountSyncState(AccountState.SignedOut, problem = AccountProblem.NETWORK),
                NetworkState.USABLE,
                offlineAttempted = false,
            ),
        )
        assertEquals(
            OnboardingSignInState.Failed(OnboardingSignInFailure.NO_BROWSER),
            onboardingSignInState(
                AccountSyncState(AccountState.SignedOut, problem = AccountProblem.NO_BROWSER),
                NetworkState.USABLE,
                offlineAttempted = false,
            ),
        )
    }

    @Test
    fun expiredAndRestoreFailedSessionsSurfaceRecovery() {
        assertEquals(
            OnboardingSignInState.Failed(OnboardingSignInFailure.EXPIRED),
            onboardingSignInState(
                AccountSyncState(AccountState.Expired),
                NetworkState.USABLE,
                offlineAttempted = false,
            ),
        )
        assertEquals(
            OnboardingSignInState.Failed(OnboardingSignInFailure.RESTORE_FAILED),
            onboardingSignInState(
                AccountSyncState(AccountState.Loading, restoreFailed = true),
                NetworkState.USABLE,
                offlineAttempted = false,
            ),
        )
    }

    @Test
    fun signedInSurfacesSyncingSyncedLibraryChoiceAndAccountLimits() {
        val syncing = onboardingSignInState(
            AccountSyncState(AccountState.SignedIn(account), SyncStatus.Syncing),
            NetworkState.USABLE,
            offlineAttempted = false,
        )
        assertEquals(OnboardingSignInState.SignedIn(account, SyncLine.Syncing), syncing)

        val synced = onboardingSignInState(
            AccountSyncState(
                AccountState.SignedIn(account),
                SyncStatus.Synced(SyncReport(pulled = 12), at = 100L, next = 900L),
            ),
            NetworkState.USABLE,
            offlineAttempted = false,
        )
        assertEquals(OnboardingSignInState.SignedIn(account, SyncLine.Synced(100L)), synced)

        val choice = onboardingSignInState(
            AccountSyncState(AccountState.SignedIn(account), libraryChoice = true),
            NetworkState.USABLE,
            offlineAttempted = false,
        )
        assertEquals(OnboardingSignInState.LibraryChoice(account), choice)

        val quota = onboardingSignInState(
            AccountSyncState(
                AccountState.SignedIn(account),
                SyncStatus.Failed(RemoteFailure.QUOTA_EXCEEDED, "limit", at = 1L, next = null, quotaCode = "novels"),
            ),
            NetworkState.USABLE,
            offlineAttempted = false,
        )
        assertEquals(
            OnboardingSignInState.SignedIn(account, SyncLine.Quota("novels", null)),
            quota,
        )

        val unavailable = onboardingSignInState(
            AccountSyncState(
                AccountState.SignedIn(account),
                SyncStatus.Failed(RemoteFailure.ACCOUNT_UNAVAILABLE, "ended", at = 1L, next = null),
            ),
            NetworkState.USABLE,
            offlineAttempted = false,
        )
        assertEquals(
            OnboardingSignInState.SignedIn(account, SyncLine.AccountUnavailable),
            unavailable,
        )
    }

    @Test
    fun everyFailureReasonHasAMessage() {
        for (reason in OnboardingSignInFailure.entries) {
            assertTrue(reason.messageRes() != 0)
        }
        assertEquals(R.string.onboarding_cloud_cancelled, OnboardingSignInFailure.CANCELLED.messageRes())
        assertEquals(R.string.onboarding_cloud_offline, OnboardingSignInFailure.OFFLINE.messageRes())
    }

    @Test
    fun signedInSummaryShowsAccountPageMessagesAndRecoveryForClearFailedStorageAndPendingSignOut() {
        // CLEAR_FAILED after Sign out: error message from Account & sync + Sign out recovery (never "syncing").
        val clearFailed = signedInPresentation(
            OnboardingSignInState.SignedIn(
                account = account,
                syncLine = SyncLine.Off,
                syncProblem = AccountProblem.CLEAR_FAILED,
                signOutPending = true,
            ),
        )
        assertEquals(SignedInStatusKind.ERROR, clearFailed.kind)
        assertEquals(R.string.account_problem_clear, clearFailed.problemMessageRes)
        assertTrue(clearFailed.showSignOut)
        assertEquals(false, clearFailed.showRetry)

        // STORAGE problem while signed in: account_problem_storage + Sign out recovery.
        val storageFailed = signedInPresentation(
            OnboardingSignInState.SignedIn(
                account = account,
                syncLine = SyncLine.Off,
                syncProblem = AccountProblem.STORAGE,
                signOutPending = false,
            ),
        )
        assertEquals(SignedInStatusKind.ERROR, storageFailed.kind)
        assertEquals(R.string.account_problem_storage, storageFailed.problemMessageRes)
        assertTrue(storageFailed.showSignOut)

        // Interrupted sign-out replaying (signOutPending = true, problem = null): OFF (not SYNCING / not ERROR) + Sign out.
        val signOutPending = signedInPresentation(
            OnboardingSignInState.SignedIn(
                account = account,
                syncLine = SyncLine.Off,
                syncProblem = null,
                signOutPending = true,
            ),
        )
        assertEquals(SignedInStatusKind.OFF, signOutPending.kind)
        assertEquals(null, signOutPending.problemMessageRes)
        assertTrue(signOutPending.showSignOut)
        assertEquals(false, signOutPending.showRetry)

        // SYNC_NOT_STARTED shows error + Sync now + Dismiss; after Dismiss clears the problem while sync stays Off,
        // the card shows OFF (never "syncing") and keeps Sync now enabled so the user can start sync.
        val syncNotStarted = signedInPresentation(
            OnboardingSignInState.SignedIn(
                account = account,
                syncLine = SyncLine.Off,
                syncProblem = AccountProblem.SYNC_NOT_STARTED,
                signOutPending = false,
            ),
        )
        assertEquals(SignedInStatusKind.ERROR, syncNotStarted.kind)
        assertEquals(R.string.account_problem_sync_not_started, syncNotStarted.problemMessageRes)
        assertTrue(syncNotStarted.showRetry)
        assertTrue(syncNotStarted.showDismissProblem)

        val offAfterDismiss = signedInPresentation(
            OnboardingSignInState.SignedIn(
                account = account,
                syncLine = SyncLine.Off,
                syncProblem = null,
                signOutPending = false,
            ),
        )
        assertEquals(SignedInStatusKind.OFF, offAfterDismiss.kind)
        assertEquals(null, offAfterDismiss.problemMessageRes)
        assertTrue(offAfterDismiss.showRetry)
        assertTrue(offAfterDismiss.retryEnabled)
    }

    @Test
    fun restoredBackupHidesStaleSyncedStatusWhileBooksAwaitSync() {
        val staleSynced = AccountSyncState(
            AccountState.SignedIn(account),
            SyncStatus.Synced(SyncReport(pulled = 5), at = 1_000L, next = 5_000L),
        )
        assertEquals(
            OnboardingSignInState.SignedIn(account, SyncLine.Syncing),
            onboardingSignInState(
                account = staleSynced,
                network = NetworkState.USABLE,
                offlineAttempted = false,
                awaitingPostRestoreSync = true,
            ),
        )
        assertEquals(
            OnboardingSignInState.SignedIn(account, SyncLine.Synced(1_000L)),
            onboardingSignInState(
                account = staleSynced,
                network = NetworkState.USABLE,
                offlineAttempted = false,
                awaitingPostRestoreSync = false,
            ),
        )
    }

    @Test
    fun unsentChangesMapToWaitingLineWithOptionalNextTime() {
        val scheduled = onboardingSignInState(
            AccountSyncState(
                AccountState.SignedIn(account),
                SyncStatus.Synced(SyncReport(unsent = true), at = 5L, next = 20L),
            ),
            NetworkState.USABLE,
            offlineAttempted = false,
        ) as OnboardingSignInState.SignedIn
        assertEquals(SyncLine.Waiting(20L), scheduled.syncLine)
        assertEquals(SignedInStatusKind.WAITING, signedInPresentation(scheduled).kind)

        val unscheduled = OnboardingSignInState.SignedIn(account, SyncLine.Waiting(null))
        assertEquals(SignedInStatusKind.WAITING, signedInPresentation(unscheduled).kind)
    }
}
