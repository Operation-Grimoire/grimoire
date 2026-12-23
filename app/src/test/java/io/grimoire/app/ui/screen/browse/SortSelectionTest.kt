package io.grimoire.app.ui.screen.browse

import io.grimoire.api.model.filter.Filter
import org.junit.Assert.assertEquals
import org.junit.Test

class SortSelectionTest {

    @Test
    fun `choosing another order starts descending`() {
        assertEquals(Filter.Sort.Selection(1, false), nextSortSelection(null, 1))
        assertEquals(Filter.Sort.Selection(1, false), nextSortSelection(Filter.Sort.Selection(0, true), 1))
    }

    @Test
    fun `choosing the same order again reverses it`() {
        val descending = nextSortSelection(null, 2)
        val ascending = nextSortSelection(descending, 2)
        assertEquals(Filter.Sort.Selection(2, true), ascending)
        assertEquals(descending, nextSortSelection(ascending, 2))
    }
}
