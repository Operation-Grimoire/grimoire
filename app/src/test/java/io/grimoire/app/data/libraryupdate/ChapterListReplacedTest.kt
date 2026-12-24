package io.grimoire.app.data.libraryupdate

import io.grimoire.api.model.novel.Chapter
import io.grimoire.app.data.libraryupdate.LongNovel.olderSpelling
import io.grimoire.app.data.libraryupdate.LongNovel.saved
import io.grimoire.app.data.local.entity.ChapterEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The website gave every chapter a new address, and the phone has an old, shorter list. */
class ChapterListReplacedTest {
    private val today = LongNovel.december()

    private fun refresh(saved: List<ChapterEntity>, fetched: List<Chapter>): ChapterReconcilePlan? {
        val plan = buildReconcilePlan(1L, saved, fetched, matchChapters(saved, fetched))
        return plan.takeUnless { shouldKeepExistingList(saved.size, fetched.size, plan.deleteIds.size) }
    }

    private fun assertFollows(saved: List<ChapterEntity>, plan: ChapterReconcilePlan?) {
        requireNotNull(plan) { "The complete list was refused" }
        assertEquals(emptyList<Long>(), plan.deleteIds)
        assertEquals(today.size - saved.size, plan.inserts.size)
        // Each saved row, and with it all the reader has on it, goes to the chapter of the same number.
        val addresses = plan.updates.associate { it.id to it.url }
        assertEquals(saved.map { today[it.id.toInt() - 1].url }, saved.map { addresses[it.id] })
    }

    @Test fun `the August list becomes the list of today`() {
        val saved = LongNovel.august().saved { it.copy(read = it.id <= 3_140) }
        assertFollows(saved, refresh(saved, today))
    }

    @Test fun `a list stuck near 3000 with the older spelling becomes the list of today`() {
        val saved = LongNovel.august(3_000).map { it.olderSpelling() }.saved { it.copy(read = it.id <= 2_900) }
        assertFollows(saved, refresh(saved, today))
    }

    @Test fun `only the colon after the number differs`() {
        val saved = LongNovel.august(3_000).map { it.copy(name = it.name.replaceFirst(": ", " ")) }.saved()
        assertFollows(saved, refresh(saved, today))
    }

    @Test fun `rows saved without a number are matched by the number in their title`() {
        val saved = LongNovel.august(3_000).map { it.olderSpelling().copy(chapterNumber = -1f) }.saved()
        assertFollows(saved, refresh(saved, today))
    }

    @Test fun `titles that say no more than the number`() {
        val saved = LongNovel.august(3_000).map { it.copy(name = "C.${it.chapterNumber.toInt()}") }.saved()
        assertFollows(saved, refresh(saved, today))
    }

    @Test fun `a list that is not shorter is not taken for a cut-off one`() {
        assertFalse(shouldKeepExistingList(existingCount = 100, fetchedCount = 100, deleteCount = 80))
        assertTrue(shouldKeepExistingList(existingCount = 100, fetchedCount = 60, deleteCount = 80))
    }
}
