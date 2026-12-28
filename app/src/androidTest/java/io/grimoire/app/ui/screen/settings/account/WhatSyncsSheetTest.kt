package io.grimoire.app.ui.screen.settings.account

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import io.grimoire.app.data.sync.BookLockerUsage
import androidx.compose.ui.test.performScrollTo
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.grimoire.app.R
import io.grimoire.app.auth.account.AccountInfo
import io.grimoire.app.auth.account.AccountState
import io.grimoire.app.auth.account.AccountSyncState
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WhatSyncsSheetTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    @Test fun signedOutHasNoLinkToPrivateFiles() {
        compose.setContent {
            AccountSettingsContent(AccountSyncState(AccountState.SignedOut), null, {}, {}, {}, {}, {}, {}, {}, {})
        }
        compose.onNodeWithText(compose.activity.getString(R.string.book_locker_manage_files)).assertDoesNotExist()
    }

    @Test fun signedInCanFollowTheBookLockerLinkAndHearTheTrialLabel() {
        val account = AccountState.SignedIn(AccountInfo("reader", "reader@example.org", null))
        val opened = mutableListOf<String>()
        val browser = object : UriHandler {
            override fun openUri(uri: String) { opened += uri }
        }
        compose.setContent {
            CompositionLocalProvider(LocalUriHandler provides browser) {
                AccountSettingsContent(AccountSyncState(account), BookLockerUsage(0, 500_000_000, true), {}, {}, {}, {}, {}, {}, {}, {})
            }
        }
        val context = compose.activity
        fun formatted(bytes: Long) = android.text.BidiFormatter.getInstance().unicodeWrap(
            android.text.format.Formatter.formatShortFileSize(context, bytes),
        )
        val trial = context.getString(
            R.string.book_locker_storage_a11y, formatted(0), context.getString(R.string.book_locker_trial, formatted(500_000_000)),
        )
        compose.onNodeWithContentDescription(trial).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(compose.activity.getString(R.string.book_locker_manage_files))
            .performScrollTo().assertHasClickAction().performClick()
        org.junit.Assert.assertEquals(listOf("https://cloud.grimoireapp.org/account"), opened)
    }

    @Test fun savingBooksAutomaticallyCanBeTurnedOffWithoutUsageAndIsHiddenWithoutSupport() {
        val account = AccountSyncState(AccountState.SignedIn(AccountInfo("reader", "reader@example.org", null)), libraryChoice = true)
        val row = compose.activity.getString(R.string.source_book_auto)
        var supported by mutableStateOf(false)
        var on by mutableStateOf(false)
        compose.setContent {
            AccountSettingsContent(
                account, null, {}, {}, {}, {}, {}, {}, {}, {},
                showSaveSourceBooks = supported || on, autoUpload = on, onAutoUpload = { on = it },
            )
        }
        compose.onNodeWithText(row).assertDoesNotExist()
        supported = true
        compose.onNodeWithText(row).performScrollTo().assertIsOff().assertIsNotEnabled()
        on = true
        compose.onNodeWithText(row).performScrollTo().assertIsOn().assertIsEnabled().performClick()
        compose.onNodeWithText(row).assertIsOff().assertIsNotEnabled()
    }

    @Test fun lastLineCanBeReadAboveNavigation() {
        val account = AccountState.SignedIn(AccountInfo("reader", "reader@example.org", null))
        compose.setContent {
            MaterialTheme {
                AccountSettingsContent(AccountSyncState(account), null, {}, {}, {}, {}, {}, {}, {}, {})
            }
        }
        compose.onNodeWithText(compose.activity.getString(R.string.account_what_syncs)).performScrollTo().performClick()
        val last = compose.onNodeWithText(compose.activity.getString(R.string.account_what_syncs_local))
        last.performScrollTo().assertIsDisplayed()
        compose.waitForIdle()
        val view = compose.activity.window.decorView
        val navigation = requireNotNull(ViewCompat.getRootWindowInsets(view)).getInsets(WindowInsetsCompat.Type.navigationBars())
        val bottom = last.fetchSemanticsNode().boundsInWindow.bottom
        assertTrue("Last line ends at $bottom, navigation begins at ${view.height - navigation.bottom}",
            bottom <= view.height - navigation.bottom)
    }
}
