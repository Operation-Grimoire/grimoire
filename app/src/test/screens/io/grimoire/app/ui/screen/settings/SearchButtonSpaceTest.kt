package io.grimoire.app.ui.screen.settings

import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import io.grimoire.app.R
import io.grimoire.app.testing.ScreenTest
import io.grimoire.app.ui.screen.settings.common.SettingsPageScaffold
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

/** "Search settings" on a short phone: the rows end above it, wherever the list is scrolled. */
@Config(qualifiers = "en-rUS-w360dp-h640dp-xhdpi")
class SearchButtonSpaceTest : ScreenTest() {
    private fun rowsStayAboveTheButton() {
        compose.setContent {
            MaterialTheme {
                SettingsPageScaffold("Settings", {}, onSearch = {}) {
                    repeat(14) { Text("Row $it", Modifier.height(56.dp)) }
                }
            }
        }
        val button = compose.onNodeWithText(context.getString(R.string.settings_search))
        val list = compose.onNode(hasScrollAction())
        fun assertClear() = assertTrue(list.getUnclippedBoundsInRoot().bottom <= button.getUnclippedBoundsInRoot().top)
        button.assertIsDisplayed()
        assertClear()
        compose.onNodeWithText("Row 13").performScrollTo().assertIsDisplayed()
        assertClear()
        assertTrue(compose.onNodeWithText("Row 13").getUnclippedBoundsInRoot().bottom <= button.getUnclippedBoundsInRoot().top)
    }

    @Test fun onAShortPhone() = rowsStayAboveTheButton()

    @Config(fontScale = 1.3f)
    @Test fun withLargerText() = rowsStayAboveTheButton()
}
