package io.grimoire.app.ui.screen.more.statistics

import org.junit.Assert.assertEquals
import org.junit.Test

class WeeklyChartTest {
    @Test
    fun `the tallest week fills the chart and a small week stays visible`() {
        assertEquals(listOf(0f, 50f, 100f, 2f), barHeights(listOf(0, 100, 200, 1), height = 100f, minimum = 2f))
    }

    @Test
    fun `weeks without reading have no bars`() {
        assertEquals(listOf(0f, 0f), barHeights(listOf(0, 0), height = 100f, minimum = 2f))
        assertEquals(emptyList<Float>(), barHeights(emptyList(), height = 100f, minimum = 2f))
    }
}
