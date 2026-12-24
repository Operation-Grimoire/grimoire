package io.grimoire.app.ui.screen.history

import io.grimoire.app.data.local.entity.BrowsingHistoryEntity
import io.grimoire.app.data.local.entity.ReadingHistoryEntity
import io.grimoire.app.ui.component.ChapterSpan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class HistoryGroupsTest {
    private val zone = ZoneId.of("UTC")
    private val noon = LocalDate.of(2026, 12, 24).atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
    private val day = 24 * 60 * 60 * 1000L

    private fun entry(id: Long, novel: String, openedAt: Long = noon + id * 1_000, pkg: String = "pkg") = ReadingHistoryEntity(
        id = id,
        sourcePackage = pkg,
        novelUrl = novel,
        novelTitle = novel,
        novelThumbnailUrl = null,
        chapterUrl = "/$id",
        chapterName = "Chapter $id",
        chapterNumber = id.toFloat(),
        openedAt = openedAt,
    )

    private fun rows(vararg entries: ReadingHistoryEntity) = readingByDay(entries.toList(), zone).sections.map { it.rows }

    @Test
    fun `going back to a novel on the same day adds to its row`() {
        val rows = rows(entry(4, "a"), entry(3, "b"), entry(2, "a"), entry(1, "a")).single()
        assertEquals(listOf(listOf(4L, 2L, 1L), listOf(3L)), rows.map { it.ids })
        assertEquals(noon + 4_000, rows.first().time)
        assertEquals(ChapterSpan.Count(3), rows.first().span)
        assertEquals(ChapterSpan.One(3f), rows.last().span)
    }

    @Test
    fun `a row keeps its key while more chapters are read`() {
        val before = rows(entry(2, "a"), entry(1, "a")).single().single()
        val after = rows(entry(3, "a"), entry(2, "a"), entry(1, "a")).single().single()
        assertEquals(before.key, after.key)
    }

    @Test
    fun `the same address in two sources is two novels`() {
        assertEquals(2, rows(entry(2, "a", pkg = "one"), entry(1, "a", pkg = "two")).single().size)
    }

    @Test
    fun `another day is another row`() {
        val days = rows(entry(3, "a", noon), entry(2, "a", noon - 1_000), entry(1, "a", noon - 2 * day))
        assertEquals(listOf(listOf(listOf(3L, 2L)), listOf(listOf(1L))), days.map { rows -> rows.map { it.ids } })
    }

    @Test
    fun `a browsed novel has a time and no chapters`() {
        val novel = BrowsingHistoryEntity(id = 5, sourcePackage = "pkg", novelUrl = "/a", novelTitle = "A", openedAt = noon)
        val browsing = browsingByDay(listOf(novel), zone)
        val row = browsing.log.sections.single().rows.single()
        assertNull(row.span)
        assertEquals(noon, row.time)
        assertEquals(novel, browsing.novels[row.ids.single()])
    }
}
