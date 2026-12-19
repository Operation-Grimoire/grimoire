package io.grimoire.app.ui.screen.settings.account

import io.grimoire.app.auth.account.AccountInfo
import io.grimoire.app.auth.account.AccountState
import io.grimoire.app.auth.account.AccountSyncState
import io.grimoire.app.data.sync.SyncStatus
import io.grimoire.reading.sync.RemoteFailure
import io.grimoire.reading.sync.SyncReport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountScreenStateTest {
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
        assertEquals(SyncLine.Rejected(2), syncLineOf(SyncStatus.Synced(SyncReport(rejected = 2), at = 5, next = 10)))
        assertEquals(SyncLine.Synced(5), syncLineOf(SyncStatus.Synced(SyncReport(), at = 5, next = 10)))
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

    @Test fun everyLimitTheServiceNamesHasAName() {
        for (code in listOf("novels", "chapter_states", "categories", "sources", "devices", "device_limit", "book_storage")) {
            assertTrue(code, quotaName(code) != null)
        }
        assertEquals(null, quotaName("storage"))
    }
}
