package io.grimoire.app.ui.screen.more

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import io.grimoire.app.R
import io.grimoire.app.testing.ScreenTest
import io.grimoire.app.ui.settings.listHeight
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

/**
 * More on a short phone. Between the status bar and the bottom bar a 640 dp phone leaves 512 dp with
 * gesture navigation and 488 dp with three buttons.
 */
@Config(qualifiers = "en-rUS-w360dp-h640dp-xhdpi")
class MoreShortPhoneTest : ScreenTest() {
    private fun show(height: Int) = compose.setContent {
        MaterialTheme {
            Box(Modifier.height(height.dp)) {
                MoreContent(null, null, false, {}, {}, {}, {}, {}, {}, {}, {}, {})
            }
        }
    }

    private fun bounds(text: Int) = compose.onNodeWithText(context.getString(text)).getUnclippedBoundsInRoot()

    private fun aboutStandsFree(height: Int) {
        show(height)
        compose.onNodeWithText(context.getString(R.string.more_about)).assertIsDisplayed()
        val about = bounds(R.string.more_about)
        assertTrue(about.bottom <= compose.onNode(hasScrollAction()).getUnclippedBoundsInRoot().bottom)
        assertTrue(about.bottom - about.top >= 48.dp)
    }

    /** The list's lower edge goes through the middle of a row: it is seen that there is more. */
    private fun aRowIsVisiblyCut(height: Int) {
        show(height)
        compose.waitForIdle()
        val edge = compose.onNode(hasScrollAction()).fetchSemanticsNode().boundsInRoot.bottom
        val rows = compose.onAllNodes(hasClickAction() and hasAnyAncestor(hasScrollAction())).fetchSemanticsNodes()
        assertTrue(rows.any { edge - it.positionInRoot.y in it.size.height * 0.25f..it.size.height * 0.75f })
    }

    @Test fun aboutStandsFreeWithGestures() = aboutStandsFree(512)
    @Test fun aboutStandsFreeWithThreeButtons() = aboutStandsFree(488)

    @Config(fontScale = 1.3f) @Test fun largerTextWithGestures() = aRowIsVisiblyCut(512)
    @Config(fontScale = 1.3f) @Test fun largerTextWithThreeButtons() = aRowIsVisiblyCut(488)
    @Config(fontScale = 2f) @Test fun largestTextWithGestures() = aRowIsVisiblyCut(512)
    @Config(fontScale = 2f) @Test fun largestTextWithThreeButtons() = aRowIsVisiblyCut(488)

    @Test fun aListThatGoesOnEndsInsideARow() {
        val rows = listOf(0 until 90, 90 until 180, 180 until 240)
        // All of it has room.
        assertEquals(300, listHeight(rows, 300))
        // The edge is well inside a row already.
        assertEquals(135, listHeight(rows, 135))
        // It would fall between two rows, or just inside one.
        assertEquals(135, listHeight(rows, 180))
        assertEquals(135, listHeight(rows, 185))
        assertEquals(45, listHeight(rows, 92))
    }
}
