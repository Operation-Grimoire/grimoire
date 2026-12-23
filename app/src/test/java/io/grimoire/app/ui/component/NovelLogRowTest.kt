package io.grimoire.app.ui.component

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NovelLogRowTest {
    @Test
    fun `a long group shows five rows until asked for the rest`() {
        assertEquals(5, visibleLogRows(12, showAll = false))
        assertEquals(12, visibleLogRows(12, showAll = true))
    }

    @Test
    fun `one more row is shown instead of a button for it`() {
        assertEquals(6, visibleLogRows(6, showAll = false))
        assertEquals(5, visibleLogRows(7, showAll = false))
    }

    @Test
    fun `closing a group also forgets that it showed every row`() {
        val state = LogGroupState()
        assertFalse(state.isExpanded("a"))
        state.toggle("a")
        state.showAll("a")
        assertTrue(state.isExpanded("a"))
        assertEquals(12, state.visibleRows("a", 12))
        state.toggle("a")
        state.toggle("a")
        assertEquals(5, state.visibleRows("a", 12))
    }
}
