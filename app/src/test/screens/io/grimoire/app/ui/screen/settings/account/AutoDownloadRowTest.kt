package io.grimoire.app.ui.screen.settings.account

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import io.grimoire.app.R
import io.grimoire.app.auth.account.AccountInfo
import io.grimoire.app.auth.account.AccountState
import io.grimoire.app.auth.account.AccountSyncState
import io.grimoire.app.data.sync.AccountBookLocker
import io.grimoire.app.data.sync.BookLockerUsage
import io.grimoire.app.testing.ScreenTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoDownloadRowTest : ScreenTest() {
    private val signedIn = AccountSyncState(AccountState.SignedIn(AccountInfo("reader", "reader@example.org", null)))

    @Test fun theLineIsThereOnlyWhileTheDeviceIsAlmostFull() {
        var full by mutableStateOf(false)
        var on by mutableStateOf<Boolean?>(true)
        val changes = mutableListOf<Boolean>()
        compose.setContent {
            AccountSettingsContent(
                signedIn, BookLockerUsage(0, 500_000_000, false), {}, {}, {}, {}, {}, {}, {}, {},
                autoDownload = on, isAlmostFull = full, onAutoDownload = { changes += it },
            )
        }
        val row = compose.onNodeWithText(context.getString(R.string.book_locker_auto_download))
        val line = compose.onNodeWithText(context.getString(R.string.book_locker_auto_download_full))
        row.performScrollTo().assertIsOn()
        line.assertDoesNotExist()
        compose.runOnIdle { full = true }
        line.assertIsDisplayed()
        row.performClick()
        compose.runOnIdle { assertEquals(listOf(false), changes) }
        compose.runOnIdle { on = null }
        row.assertDoesNotExist()
    }

    @Test fun theRowIsThereUnlessTheServiceSaysThatThereIsNoBookLocker() {
        fun locker(account: String, enabled: Boolean, paused: Boolean = false) =
            AccountBookLocker(account, enabled, usage = null, paused = paused)
        assertFalse(hasBookLocker(AccountSyncState(AccountState.SignedOut), null))
        assertTrue(hasBookLocker(signedIn, null))
        assertTrue(hasBookLocker(signedIn, locker("reader", enabled = true)))
        assertFalse(hasBookLocker(signedIn, locker("reader", enabled = false)))
        assertTrue("An ended plan keeps its books", hasBookLocker(signedIn, locker("reader", enabled = false, paused = true)))
        assertTrue("An answer for another account says nothing", hasBookLocker(signedIn, locker("other", enabled = false)))
    }
}
