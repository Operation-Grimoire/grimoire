package io.grimoire.app.ui.screen.settings.account

import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import io.grimoire.app.R
import io.grimoire.app.auth.account.AccountInfo
import io.grimoire.app.auth.account.AccountState
import io.grimoire.app.auth.account.AccountSyncState
import io.grimoire.app.data.sync.BookLockerUsage
import io.grimoire.app.testing.ScreenTest
import org.junit.Assert.assertEquals
import org.junit.Test

class BookLockerLinkTest : ScreenTest() {
    @Test fun signedInCanFollowTheBookLockerLinkAndHearTheTrialLabel() {
        val account = AccountState.SignedIn(AccountInfo("reader", "reader@example.org", null))
        val opened = mutableListOf<String>()
        val browser = object : UriHandler {
            override fun openUri(uri: String) { opened += uri }
        }
        compose.setContent {
            CompositionLocalProvider(LocalUriHandler provides browser) {
                val nav = rememberNavController()
                NavHost(nav, startDestination = "settings") {
                    composable("settings") {
                        Button(onClick = { nav.navigate("account") }) { Text("Open account") }
                    }
                    composable("account") {
                        AccountSettingsContent(
                            AccountSyncState(account), BookLockerUsage(0, 500_000_000, true),
                            { nav.popBackStack() }, {}, {}, {}, {}, {}, {}, {},
                        )
                    }
                }
            }
        }
        compose.onNodeWithText("Open account").performClick()
        fun formatted(bytes: Long) = android.text.BidiFormatter.getInstance().unicodeWrap(
            android.text.format.Formatter.formatShortFileSize(context, bytes),
        )
        val trial = context.getString(
            R.string.book_locker_storage_a11y, formatted(0), context.getString(R.string.book_locker_trial, formatted(500_000_000)),
        )
        compose.onNodeWithContentDescription(trial).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.book_locker_manage_files))
            .performScrollTo().assertHasClickAction().performClick()
        assertEquals(listOf("https://cloud.grimoireapp.org/account"), opened)
        compose.onNodeWithContentDescription(context.getString(R.string.action_back)).performClick()
        compose.onNodeWithText("Open account").assertIsDisplayed()
    }
}
