package io.grimoire.app.ui

import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import io.grimoire.app.testing.ScreenTest
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/** A page's Back tapped a second time while the page fades out. */
class BackTwiceTest : ScreenTest() {
    private lateinit var nav: NavHostController
    private lateinit var page: NavBackStackEntry
    private var tabsOver: String? = null

    private fun openPage() {
        compose.setContent {
            nav = rememberNavController()
            // What the bar at the bottom goes by.
            val top by nav.currentBackStackEntryAsState()
            tabsOver = top?.destination?.route
            NavHost(nav, startDestination = "library") {
                composable("library") { Text("Library") }
                composable("page") {
                    page = it
                    Text("Page")
                }
            }
        }
        compose.runOnIdle { nav.navigate("page") }
        compose.onNodeWithText("Page").assertIsDisplayed()
    }

    /** What the app did: the Library goes too, and the tabs stay over an empty screen. */
    @Test fun poppingTwiceEmptiesTheScreenUnderTheTabs() {
        openPage()
        compose.runOnIdle { nav.popBackStack(); nav.popBackStack() }
        compose.onNodeWithText("Library").assertDoesNotExist()
        assertNull(nav.currentBackStackEntry)
        assertEquals("library", tabsOver)
    }

    @Test fun aPagesOwnBackClosesOnlyThatPage() {
        openPage()
        compose.runOnIdle { nav.back(page); nav.back(page) }
        compose.onNodeWithText("Library").assertIsDisplayed()
        assertEquals("library", nav.currentBackStackEntry?.destination?.route)
    }

    @Test fun noPageClosesItselfByPoppingWhateverIsOnTop() {
        val graphs = File("src/main/java/io/grimoire/app/ui/AppNavGraphs.kt").readText()
        assertFalse(graphs.contains("navController.popBackStack("))
    }
}
