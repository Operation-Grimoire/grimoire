package io.grimoire.app.ui.screen.reader

import androidx.activity.BackEventCompat
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import io.grimoire.app.testing.ScreenTest
import io.grimoire.app.ui.back
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * A reader whose book is gone closes itself. Under another page it is first seen as the preview of
 * the Back swipe, where it is not yet the page on top.
 */
class LeaveInBackPreviewTest : ScreenTest() {
    @Test fun itClosesOnceTheSwipeArrives() {
        lateinit var nav: NavHostController
        val gone = mutableStateOf(false)
        compose.setContent {
            nav = rememberNavController()
            NavHost(nav, startDestination = "library") {
                composable("library") { Text("Library") }
                composable("reader") { entry ->
                    if (gone.value) LeaveWhenShown { nav.back(entry) } else Text("Reader")
                }
                composable("web") { Text("Web") }
            }
        }
        compose.runOnIdle { nav.navigate("reader") }
        compose.waitForIdle()
        compose.runOnIdle { nav.navigate("web") }
        compose.waitForIdle()
        val back = compose.activity.onBackPressedDispatcher
        compose.runOnIdle {
            gone.value = true
            back.dispatchOnBackStarted(BackEventCompat(0f, 0f, 0f, BackEventCompat.EDGE_LEFT))
            back.dispatchOnBackProgressed(BackEventCompat(100f, 0f, 0.5f, BackEventCompat.EDGE_LEFT))
        }
        compose.waitForIdle()
        compose.runOnIdle { back.onBackPressed() }
        compose.waitForIdle()
        assertEquals("library", nav.currentBackStackEntry?.destination?.route)
        compose.onNodeWithText("Library").assertIsDisplayed()
    }
}
