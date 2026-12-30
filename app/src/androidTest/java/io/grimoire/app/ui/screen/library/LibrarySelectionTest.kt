package io.grimoire.app.ui.screen.library

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.isSelected
import io.grimoire.app.data.local.entity.NovelEntity
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.Assert.assertTrue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.grimoire.app.R
import io.grimoire.app.data.preferences.AdultFilter
import io.grimoire.app.data.preferences.NovelTypeFilter
import io.grimoire.app.data.preferences.SortDirection
import io.grimoire.app.data.preferences.SortField
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LibrarySelectionTest {
    @get:Rule val compose = createComposeRule()

    @Test fun aSourceFilterCanStillBeClearedAfterRemovingItsLastBook() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        var cleared = false
        compose.setContent {
            MaterialTheme {
                FilterSortContent(
                    sortField = SortField.TITLE, sortDirection = SortDirection.ASC,
                    filterStatuses = emptySet(), filterStatusesExclude = emptySet(),
                    filterUnreadOnly = true, filterDownloadedOnly = false,
                    filterNotifyEnabled = false, filterAutoDownloadEnabled = false,
                    filterMinUserRating = 1, filterMaxUserRating = 10,
                    filterType = NovelTypeFilter.ALL, filterAdult = AdultFilter.ANY,
                    filterSourceIds = setOf(7L), librarySources = listOf(8L to "Remaining"),
                    filterActive = true, onClearFilters = {}, onSortFieldChange = {},
                    onToggleSortDirection = {}, onStatusStateChange = { _, _ -> },
                    onUnreadOnlyChange = {}, onDownloadedOnlyChange = {}, onNotifyEnabledChange = {},
                    onAutoDownloadEnabledChange = {}, onUserRatingRangeChange = { _, _ -> },
                    onFilterTypeChange = {}, onFilterAdultChange = {}, onToggleFilterSource = { cleared = it == null },
                )
            }
        }
        compose.onNodeWithText(context.getString(R.string.library_filter_source)).performScrollTo().performClick()
        compose.onNodeWithText(context.getString(R.string.action_clear)).performClick()
        compose.runOnIdle { assertTrue(cleared) }
    }

    private val book = NovelEntity(id = 1, sourceId = 7, url = "/a", title = "A book")

    @Test fun aSelectedCoverAnnouncesSelection() {
        compose.setContent {
            MaterialTheme {
                NovelCard(book, null, LibraryBadges(), isEpub = false, cloud = null,
                    selected = true, onClick = {}, onLongClick = {})
            }
        }
        compose.onNodeWithText(book.title).assertIsSelected()
        compose.onAllNodes(isSelected(), useUnmergedTree = true).assertCountEquals(1)
    }

    @Test fun aSelectedRowAnnouncesSelection() {
        compose.setContent {
            MaterialTheme {
                NovelRow(book, null, LibraryBadges(), isEpub = false, cloud = null,
                    selected = true, onClick = {}, onLongClick = {})
            }
        }
        compose.onNodeWithText(book.title).assertIsSelected()
        compose.onAllNodes(isSelected(), useUnmergedTree = true).assertCountEquals(1)
    }
}
