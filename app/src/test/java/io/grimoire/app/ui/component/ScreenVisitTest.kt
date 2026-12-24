package io.grimoire.app.ui.component

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import androidx.compose.runtime.saveable.SaverScope
import androidx.lifecycle.Lifecycle.Event

class ScreenVisitTest {
    private val enter = listOf(Event.ON_CREATE, Event.ON_START, Event.ON_RESUME)
    private val leave = listOf(Event.ON_PAUSE, Event.ON_STOP)

    /** Which of [events] count as coming back. */
    private fun ScreenVisit.returns(events: List<Event>) = events.filter(::isReturn)

    /** What navigating away and back does to it: the screen is saved, thrown away and built again. */
    private fun ScreenVisit.rebuilt(): ScreenVisit {
        val saved = with(ScreenVisit.Saver) { SaverScope { true }.save(this@rebuilt) }
        return requireNotNull(ScreenVisit.Saver.restore(requireNotNull(saved)))
    }

    @Test
    fun `entering a screen is not coming back`() {
        assertEquals(emptyList<Event>(), ScreenVisit().returns(enter))
        assertFalse(ScreenVisit().rebuilt().isReturn(Event.ON_RESUME))
    }

    @Test
    fun `coming back from another page of the app counts although the screen is built again`() {
        val visit = ScreenVisit()
        visit.returns(enter + leave)
        assertEquals(listOf(Event.ON_RESUME), visit.rebuilt().returns(enter))
    }

    @Test
    fun `coming back from another app counts every time and only once`() {
        val visit = ScreenVisit()
        visit.returns(enter + leave)
        assertTrue(visit.isReturn(Event.ON_RESUME))
        assertFalse(visit.isReturn(Event.ON_RESUME))
        visit.returns(leave)
        assertTrue(visit.isReturn(Event.ON_RESUME))
    }
}
