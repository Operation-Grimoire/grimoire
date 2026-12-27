package io.grimoire.app.ui.screen.settings.account

import io.grimoire.app.R
import io.grimoire.app.auth.account.AccountInfo
import io.grimoire.app.auth.account.AccountState
import io.grimoire.app.auth.account.AccountSyncState
import io.grimoire.app.data.sync.AccountBookLocker
import io.grimoire.app.data.sync.BookLockerUsage
import io.grimoire.app.data.sync.SyncStatus
import io.grimoire.reading.sync.RemoteFailure
import io.grimoire.reading.sync.SyncReport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountScreenStateTest {
    @Test fun bookLockerFilesOpenTheAccountPage() {
        assertEquals("https://cloud.grimoireapp.org/account", BOOK_LOCKER_ACCOUNT)
    }

    @Test fun manageAccountOpensOnlyThePortalRoot() {
        val opened = mutableListOf<String>()
        manageAccount { opened.add(it) }
        assertEquals(listOf("https://cloud.grimoireapp.org"), opened)
    }

    private fun failed(failure: RemoteFailure?, next: Long? = null, quotaCode: String? = null) =
        SyncStatus.Failed(failure, "message", at = 1, next = next, quotaCode = quotaCode)

    @Test fun eachAccountStateHasItsScreen() {
        assertEquals(AccountScreenMode.LOADING, AccountSyncState().mode())
        assertEquals(AccountScreenMode.RESTORE_FAILED, AccountSyncState(restoreFailed = true).mode())
        assertEquals(AccountScreenMode.SIGNED_OUT, AccountSyncState(AccountState.SignedOut).mode())
        assertEquals(AccountScreenMode.EXPIRED, AccountSyncState(AccountState.Expired).mode())
        assertEquals(
            AccountScreenMode.SIGNED_IN,
            AccountSyncState(AccountState.SignedIn(AccountInfo("sub", "a@example.com", null))).mode(),
        )
    }

    @Test fun theRunnersStatusReadsAsALine() {
        assertEquals(SyncLine.Off, syncLineOf(SyncStatus.Off))
        assertEquals(SyncLine.Syncing, syncLineOf(SyncStatus.Syncing))
        assertEquals(SyncLine.Offline, syncLineOf(SyncStatus.Offline(waiting = true)))
        assertFalse(SyncLine.Offline.isProblem)
        assertFalse(SyncLine.Offline.showManageAccount)
        assertEquals(SyncLine.Rejected(2), syncLineOf(SyncStatus.Synced(SyncReport(rejected = 2), at = 5, next = 10)))
        assertEquals(SyncLine.Synced(5), syncLineOf(SyncStatus.Synced(SyncReport(), at = 5, next = 10)))
        // At the daily limit "Last synced" alone would hide that changes still wait.
        val waiting = syncLineOf(SyncStatus.Synced(SyncReport(), at = 5, next = 10, sendsAt = 60))
        assertEquals(SyncLine.Waiting(60), waiting)
        assertFalse(waiting.isProblem)
        assertFalse(waiting.showManageAccount)
        // Unsent edits after a sync/fetch must not show "Syncing..." (spinner/disabled Sync now) or "Last synced".
        val unsent = syncLineOf(SyncStatus.Synced(SyncReport(unsent = true), at = 5, next = 10))
        assertEquals(SyncLine.Waiting(10), unsent)
        assertFalse(unsent == SyncLine.Syncing)
        assertFalse(unsent.isProblem)
    }

    @Test fun anOutageIsARetryNotAProblem() {
        val offline = syncLineOf(failed(RemoteFailure.UNAVAILABLE, next = 30))
        assertEquals(SyncLine.Retrying(30), offline)
        assertFalse(offline.isProblem)
        assertEquals(SyncLine.Retrying(40), syncLineOf(failed(RemoteFailure.REQUEST_IN_FLIGHT, next = 40)))
    }

    @Test fun accountRefusalsHaveTheirOwnLines() {
        assertEquals(SyncLine.NotAccepted, syncLineOf(failed(RemoteFailure.SIGNED_OUT)))
        assertEquals(SyncLine.NotProvisioned, syncLineOf(failed(RemoteFailure.ACCOUNT_NOT_PROVISIONED)))
        assertEquals(SyncLine.Deleting, syncLineOf(failed(RemoteFailure.ACCOUNT_DELETING)))
        assertEquals(SyncLine.AccountUnavailable, syncLineOf(failed(RemoteFailure.ACCOUNT_UNAVAILABLE)))
        for (line in listOf(SyncLine.NotAccepted, SyncLine.NotProvisioned, SyncLine.Deleting, SyncLine.AccountUnavailable)) {
            assertTrue(line.isProblem)
        }
    }

    @Test fun aQuotaNamesItsLimit() {
        assertEquals(SyncLine.Quota("novels", 99), syncLineOf(failed(RemoteFailure.QUOTA_EXCEEDED, next = 99, quotaCode = "novels")))
        assertEquals(SyncLine.Quota(null, null), syncLineOf(failed(RemoteFailure.QUOTA_EXCEEDED, quotaCode = " ")))
        assertTrue(SyncLine.Quota(null, null).isProblem)
        assertTrue(SyncLine.Quota(null, null).showManageAccount)
        val deviceLimit = syncLineOf(failed(RemoteFailure.QUOTA_EXCEEDED, quotaCode = "device_limit")) as SyncLine.Quota
        assertTrue(deviceLimit.isDeviceLimit)
        assertFalse(deviceLimit.isBookStorageLimit)
        assertTrue(deviceLimit.isProblem)
        assertTrue(deviceLimit.showManageAccount)
        val devicesQuota = syncLineOf(failed(RemoteFailure.QUOTA_EXCEEDED, quotaCode = "devices")) as SyncLine.Quota
        assertTrue(devicesQuota.isDeviceLimit)
        assertFalse(devicesQuota.isBookStorageLimit)
        assertTrue(devicesQuota.isProblem)
        assertTrue(devicesQuota.showManageAccount)
        val bookStorage = syncLineOf(failed(RemoteFailure.QUOTA_EXCEEDED, quotaCode = "book_storage")) as SyncLine.Quota
        assertTrue(bookStorage.isBookStorageLimit)
        assertFalse(bookStorage.isDeviceLimit)
        assertTrue(bookStorage.showManageAccount)
        assertFalse(SyncLine.Synced(1).showManageAccount)
    }

    @Test fun anyOtherFailureSaysWhenItRunsAgain() {
        assertEquals(SyncLine.Failed(7), syncLineOf(failed(null, next = 7)))
        assertEquals(SyncLine.Failed(null), syncLineOf(failed(RemoteFailure.INVALID)))
        // An outage the runner does not retry by itself waits for "Sync now".
        assertEquals(SyncLine.Failed(null), syncLineOf(failed(RemoteFailure.UNAVAILABLE)))
    }

    @Test fun everyLimitTheServiceNamesHasItsOwnHeadline() {
        val codes = listOf("novels", "chapter_states", "categories", "sources", "devices", "book_storage")
        val headlines = codes.map(::quotaHeadline)
        assertEquals(codes.size, headlines.toSet().size)
        assertFalse(R.string.sync_status_quota in headlines)
        assertEquals(quotaHeadline("devices"), quotaHeadline("device_limit"))
        assertEquals(R.string.sync_status_quota, quotaHeadline("storage"))
        assertEquals(R.string.sync_status_quota, quotaHeadline(null))
    }

    private val signedIn = AccountState.SignedIn(AccountInfo("sub", "a@example.com", null))

    @Test fun theSettingsRowTellsAnEndedSignInFromNeverSignedIn() {
        assertEquals(AccountRowLine.LOADING, accountRowLine(AccountSyncState()))
        assertEquals(AccountRowLine.SIGNED_OUT, accountRowLine(AccountSyncState(AccountState.SignedOut)))
        assertEquals(AccountRowLine.EXPIRED, accountRowLine(AccountSyncState(AccountState.Expired)))
        assertEquals(AccountRowLine.RESTORE_FAILED, accountRowLine(AccountSyncState(restoreFailed = true)))
    }

    @Test fun theSettingsRowShowsWhySyncIsBlocked() {
        fun line(status: SyncStatus) = accountRowLine(AccountSyncState(signedIn, status))
        assertEquals(AccountRowLine.LIMIT, line(failed(RemoteFailure.QUOTA_EXCEEDED, quotaCode = "novels")))
        assertEquals(AccountRowLine.SYNC_FAILED, line(failed(null)))
        assertEquals(AccountRowLine.SYNC_FAILED, line(failed(RemoteFailure.SIGNED_OUT)))
        assertEquals(AccountRowLine.REJECTED, line(SyncStatus.Synced(SyncReport(rejected = 2), at = 5, next = 10)))
        assertEquals(AccountRowLine.LIBRARY_CHOICE, accountRowLine(AccountSyncState(signedIn, libraryChoice = true)))
    }

    @Test fun theSettingsRowStaysQuietWhenNothingNeedsDoing() {
        fun line(status: SyncStatus) = accountRowLine(AccountSyncState(signedIn, status))
        assertEquals(AccountRowLine.SIGNED_IN, line(SyncStatus.Synced(SyncReport(), at = 5, next = 10)))
        assertEquals(AccountRowLine.SIGNED_IN, line(SyncStatus.Syncing))
        assertEquals(AccountRowLine.SIGNED_IN, line(SyncStatus.Offline(waiting = true)))
        assertEquals(AccountRowLine.SIGNED_IN, line(SyncStatus.Synced(SyncReport(unsent = true), at = 5, next = 10)))
        assertEquals(SyncLine.Waiting(10), syncLineOf(SyncStatus.Synced(SyncReport(unsent = true), at = 5, next = 10)))
        assertEquals(SyncLine.Waiting(20), syncLineOf(SyncStatus.Synced(SyncReport(unsent = true), at = 5, next = 10, sendsAt = 20)))
        // A retry on its own needs no action.
        assertEquals(AccountRowLine.SIGNED_IN, line(failed(RemoteFailure.UNAVAILABLE, next = 30)))
        assertEquals(AccountRowLine.SIGNED_IN, line(failed(RemoteFailure.ACCOUNT_NOT_PROVISIONED)))
    }

    @Test fun bookLockerStorageShowsOnlyWhenSignedInAndEnabledWithKnownUsage() {
        val usage = BookLockerUsage(389_000L, 500_000_000L)
        val locker = AccountBookLocker("sub", enabled = true, usage = usage)

        // Signed in + enabled + matching account -> shown
        assertEquals(usage, bookLockerStorageLine(AccountSyncState(signedIn), locker))

        // Offline after fetching -> keeps last known value
        assertEquals(usage, bookLockerStorageLine(AccountSyncState(signedIn, SyncStatus.Offline()), locker))

        // Signed out or expired -> hidden
        assertNull(bookLockerStorageLine(AccountSyncState(AccountState.SignedOut), locker))
        assertNull(bookLockerStorageLine(AccountSyncState(AccountState.Expired), locker))

        // Offline before ever fetched (null) -> hidden, never a wrong 0
        assertNull(bookLockerStorageLine(AccountSyncState(signedIn, SyncStatus.Offline()), null))

        // Account does not have Book Locker -> hidden
        assertNull(bookLockerStorageLine(AccountSyncState(signedIn), AccountBookLocker("sub", enabled = false, usage = usage)))

        // Cached figure from another account -> hidden
        assertNull(bookLockerStorageLine(AccountSyncState(signedIn), AccountBookLocker("other", enabled = true, usage = usage)))

        // Genuine zero usage when enabled and reported by server -> shown
        val empty = BookLockerUsage(0L, 500_000_000L)
        assertEquals(empty, bookLockerStorageLine(AccountSyncState(signedIn), AccountBookLocker("sub", enabled = true, usage = empty)))

        // Invalid bounds -> hidden
        assertNull(bookLockerStorageLine(AccountSyncState(signedIn), AccountBookLocker("sub", enabled = true, usage = BookLockerUsage(-1L, 500L))))
        assertNull(bookLockerStorageLine(AccountSyncState(signedIn), AccountBookLocker("sub", enabled = true, usage = BookLockerUsage(0L, 0L))))
    }
}
