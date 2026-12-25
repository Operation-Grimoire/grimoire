package io.grimoire.app.ui.screen.library

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.grimoire.ui.library.CloudBookState
import io.grimoire.ui.library.NovelCoverCard
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The mark of a book that is only in the cloud, on a small cover that has every other badge too. */
@RunWith(AndroidJUnit4::class)
class CloudOnlyCoverTest {
    @get:Rule val compose = createComposeRule()

    @Test fun cloudOnlyStandsBelowTheOtherBadges() {
        assumeTrue(InstrumentationRegistry.getInstrumentation().targetContext.resources.configuration.locales[0].language == "en")
        compose.setContent {
            MaterialTheme {
                Box(Modifier.width(100.dp)) {
                    NovelCoverCard(
                        title = "A book", cover = { Box(it) }, stats = null, includeLockedInTotals = false, showUnreadBadge = true,
                        showReadBadge = true, showDownloadedBadge = true, showLockedBadge = true, showRatingBadge = true, showEpubBadge = true,
                        isEpub = true, userRating = 8, selected = false, onClick = {}, onLongClick = {}, cloud = CloudBookState.CLOUD_ONLY,
                    )
                }
            }
        }
        val mark = compose.onNodeWithText("Cloud only", useUnmergedTree = true).assertIsDisplayed().getUnclippedBoundsInRoot()
        val rating = compose.onNodeWithText("8", useUnmergedTree = true).assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue("$mark is not below $rating", mark.top >= rating.bottom)
        assertTrue("$mark is wider than the cover", mark.right <= 100.dp)
    }
}
