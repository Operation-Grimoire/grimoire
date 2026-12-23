package io.grimoire.app.ui.screen.updates

import io.grimoire.app.data.local.entity.LibraryUpdateEntity
import org.junit.Assert.assertEquals
import org.junit.Test

class UpdateGroupsTest {
    private val noon = 1_700_000_000_000L

    private fun entry(id: Long, novelId: Long, foundAt: Long = noon, number: Float = id.toFloat()) = LibraryUpdateEntity(
        id = id,
        novelId = novelId,
        sourcePackage = "pkg",
        novelUrl = "/$novelId",
        novelTitle = "Novel $novelId",
        chapterUrl = "/$novelId/$id",
        chapterName = "Chapter $id",
        chapterNumber = number,
        foundAt = foundAt,
    )

    @Test
    fun `one refresh of one novel is one group in chapter order`() {
        val days = bucketDays(listOf(entry(3, 1, number = 3f), entry(2, 1, number = 2f), entry(1, 2)))
        val groups = days.single().second
        assertEquals(listOf(listOf(2L, 3L), listOf(1L)), groups.map { g -> g.entries.map { it.id } })
        assertEquals(2, groups.map { it.key }.distinct().size)
    }

    @Test
    fun `a later refresh starts its own group`() {
        val groups = bucketDays(listOf(entry(2, 1, foundAt = noon + 1), entry(1, 1))).single().second
        assertEquals(2, groups.size)
    }
}
