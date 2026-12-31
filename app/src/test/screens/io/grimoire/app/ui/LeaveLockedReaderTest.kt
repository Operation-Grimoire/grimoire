package io.grimoire.app.ui

import androidx.compose.material3.Text
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import io.grimoire.app.data.book.LOCAL_PKG
import io.grimoire.app.testing.ScreenTest
import org.junit.Test

/** Cancel in the reader's PIN dialog, after it locked over a hidden book. */
class LeaveLockedReaderTest : ScreenTest() {
    private lateinit var nav: NavHostController

    private fun openReaderOver(pkg: String) {
        compose.setContent {
            nav = rememberNavController()
            NavHost(nav, startDestination = "library") {
                composable("library") { Text("Library") }
                composable(ROUTE_NOVEL_DETAIL) { Text("Book page") }
                composable(ROUTE_READER) { Text("Reader") }
            }
        }
        compose.runOnIdle {
            nav.navigate("novel?pkg=$pkg&url=book&sourceId=1")
            nav.navigate("reader?pkg=$pkg&novelUrl=book&chapterUrl=c&novelId=1&continued=false")
        }
        compose.onNodeWithText("Reader").assertIsDisplayed()
    }

    private fun cancel(pkg: String) = compose.runOnIdle { nav.leaveLockedReader(pkg, "book") }

    @Test fun anImportedBooksPageWouldOnlyAskForThePinAgainSoItClosesToo() {
        openReaderOver(LOCAL_PKG)
        cancel(LOCAL_PKG)
        compose.onNodeWithText("Library").assertIsDisplayed()
    }

    @Test fun aBookPageFromASourceStays() {
        openReaderOver("source")
        cancel("source")
        compose.onNodeWithText("Book page").assertIsDisplayed()
    }
}
