package io.grimoire.app.ui.screen.library

import io.grimoire.app.R
import io.grimoire.app.data.preferences.SortDirection
import io.grimoire.app.data.preferences.SortField
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class SortDirectionLabelTest {
    @Test
    fun `the direction is named in the words of the field`() {
        assertEquals(R.string.library_sort_newest, sortDirectionLabel(SortField.LAST_READ, SortDirection.DESC))
        assertEquals(R.string.library_sort_a_to_z, sortDirectionLabel(SortField.TITLE, SortDirection.ASC))
        assertEquals(R.string.library_sort_most, sortDirectionLabel(SortField.UNREAD, SortDirection.DESC))
        assertEquals(R.string.library_sort_highest, sortDirectionLabel(SortField.USER_RATING, SortDirection.DESC))
        SortField.entries.forEach {
            assertNotEquals(sortDirectionLabel(it, SortDirection.ASC), sortDirectionLabel(it, SortDirection.DESC))
        }
    }
}
