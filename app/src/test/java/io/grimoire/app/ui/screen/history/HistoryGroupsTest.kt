package io.grimoire.app.ui.screen.history

import io.grimoire.app.data.local.entity.ReadingHistoryEntity
import org.junit.Assert.assertEquals
import org.junit.Test

class HistoryGroupsTest {
    private val noon = 1_700_000_000_000L

    private fun entry(id: Long, novel: String, openedAt: Long = noon + id * 1_000) = ReadingHistoryEntity(
        id = id,
        sourcePackage = "pkg",
        novelUrl = novel,
        novelTitle = novel,
        novelThumbnailUrl = null,
        chapterUrl = "/$id",
        chapterName = "Chapter $id",
        openedAt = openedAt,
    )

    @Test
    fun `chapters read in a row share a group and a return starts a new one`() {
        val groups = groupConsecutiveByNovel(
            listOf(entry(4, "a"), entry(3, "b"), entry(2, "a"), entry(1, "a")),
        )
        assertEquals(listOf(listOf(4L), listOf(3L), listOf(2L, 1L)), groups.map { g -> g.entries.map { it.id } })
    }

    @Test
    fun `a group keeps its key while more chapters are read`() {
        val before = groupConsecutiveByNovel(listOf(entry(2, "a"), entry(1, "a"))).single()
        val after = groupConsecutiveByNovel(listOf(entry(3, "a"), entry(2, "a"), entry(1, "a"))).single()
        assertEquals(before.key, after.key)
    }

    @Test
    fun `entries keep their order within day buckets`() {
        val day = 24 * 60 * 60 * 1000L
        val entries = listOf(entry(3, "a", noon), entry(2, "a", noon - 1_000), entry(1, "a", noon - 2 * day))
        assertEquals(
            listOf(listOf(3L, 2L), listOf(1L)),
            bucketByDay(entries) { it.openedAt }.map { (_, bucket) -> bucket.map { it.id } },
        )
    }
}
