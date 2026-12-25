package io.grimoire.app.ui.component

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class NovelLogTest {
    private data class Line(
        override val number: Float,
        override val name: String = "Name",
        override val unread: Boolean = false,
        override val read: Boolean = false,
        val id: Long = number.toLong(),
    ) : LogLine {
        override val ids = listOf(id)
    }

    private fun span(vararg numbers: Float) = chapterSpan(numbers.map { Line(it) })
    private fun row(key: String, vararg lines: Line) = LogRow(key, "Novel", null, lines.flatMap { it.ids }, lines.toList())
    private fun chapters(count: Int, from: Int = 1) = Array(count) { Line((from + it).toFloat()) }

    @Test
    fun `one chapter is called by its number, or by its name without one`() {
        assertEquals(ChapterSpan.One(42f), span(42f))
        assertEquals(ChapterSpan.One(0f), span(0f))
        assertEquals(ChapterSpan.One(42.5f), span(42.5f))
        assertEquals(ChapterSpan.Named("Epilogue"), chapterSpan(listOf(Line(-1f, "Epilogue"))))
        assertEquals(ChapterSpan.Count(1), chapterSpan(listOf(Line(-1f, " "))))
    }

    @Test
    fun `chapters in a row are a range in any order`() {
        assertEquals(ChapterSpan.Range(39f, 42f, two = false), span(42f, 39f, 41f, 40f))
        assertEquals(ChapterSpan.Range(32f, 33f, two = true), span(33f, 32f))
    }

    @Test
    fun `a gap, a half chapter, one twice or one without a number is only counted`() {
        assertEquals(ChapterSpan.Count(3), span(1f, 2f, 4f))
        assertEquals(ChapterSpan.Count(3), span(1f, 1.5f, 2f))
        assertEquals(ChapterSpan.Count(2), span(1.5f, 2.5f))
        assertEquals(ChapterSpan.Count(2), span(7f, 7f))
        assertEquals(ChapterSpan.Count(3), span(-1f, 0f, 1f))
        assertEquals(ChapterSpan.Count(2), span(-1f, -1f))
    }

    @Test
    fun `a row is unread while one chapter is, and read once all are`() {
        val unread = Line(1f, unread = true)
        val read = Line(2f, read = true)
        val unknown = Line(3f)
        assertEquals(true to false, row("a", unread, read).let { it.unread to it.read })
        assertEquals(false to true, row("a", read, read).let { it.unread to it.read })
        assertEquals(false to false, row("a", read, unknown).let { it.unread to it.read })
        assertEquals(false to false, row("a").let { it.unread to it.read })
    }

    @Test
    fun `an open row shows its chapters below it, and five of many`() {
        val log = LogList(
            listOf(
                LogSection("1", "Today", listOf(row("a", *chapters(2)), row("b", Line(9f)))),
                LogSection("2", "Yesterday", listOf(row("c", *chapters(12, from = 20)))),
            ),
        )
        val groups = LogGroupState()
        fun keys() = log.items(groups).map { it.key }
        val closed = listOf("heading-1", "a", "b", "heading-2", "c")
        assertEquals(closed, keys())
        assertSame("Nothing is copied while all are closed", log.items(groups), log.items(groups))

        groups.toggle("a")
        // One chapter is opened by a tap, so there is nothing to unfold.
        groups.toggle("b")
        assertEquals(listOf("heading-1", "a", "a/1", "a/2", "b", "heading-2", "c"), keys())
        groups.toggle("a")
        assertEquals(closed, keys())

        groups.toggle("c")
        assertEquals(closed + (20..24).map { "c/$it" } + "c/more", keys())
        groups.showAll("c")
        assertEquals(closed + (20..31).map { "c/$it" }, keys())
    }

    @Test
    fun `selected ids lead to their chapters, each once`() {
        val twice = object : LogLine {
            override val ids = listOf(1L, 2L)
            override val name = "Chapter"
            override val number = 1f
        }
        val log = LogList(listOf(LogSection("1", Unit, listOf(LogRow("a", "Novel", null, twice.ids, listOf(twice))))))
        assertEquals(setOf(1L, 2L), log.ids)
        assertEquals(listOf(twice), log.linesOf(setOf(1L, 2L, 99L)))
    }

    @Test
    fun `a novel has one row on each of its days`() {
        val zone = ZoneId.of("UTC")
        val midnight = LocalDate.of(2026, 12, 24).atStartOfDay(zone).toInstant().toEpochMilli()
        val entries = listOf("a" to midnight + 9, "b" to midnight + 5, "a" to midnight, "a" to midnight - 1)
        val sections = daySections(entries, zone, { it.second }, { it.first }) { key, own ->
            LogRow<Line>(key, "", null, own.map { it.second - midnight }, emptyList())
        }
        assertEquals(listOf(LocalDate.of(2026, 12, 24), LocalDate.of(2026, 12, 23)), sections.map { it.heading })
        assertEquals(listOf(listOf(9L, 0L), listOf(5L)), sections[0].rows.map { it.ids })
        assertEquals(listOf(listOf(-1L)), sections[1].rows.map { it.ids })
        assertEquals(3, sections.flatMap { it.rows }.map { it.key }.distinct().size)
    }

    @Test
    fun `one more chapter is shown instead of a button for it`() {
        assertEquals(6, visibleLogRows(6, showAll = false))
        assertEquals(5, visibleLogRows(7, showAll = false))
        assertEquals(12, visibleLogRows(12, showAll = true))
    }

    @Test
    fun `closing a row also forgets that it showed every chapter`() {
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
