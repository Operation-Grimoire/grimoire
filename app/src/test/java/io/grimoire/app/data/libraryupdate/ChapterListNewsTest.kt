package io.grimoire.app.data.libraryupdate

import io.grimoire.api.model.novel.Chapter
import io.grimoire.app.data.libraryupdate.LongNovel.olderSpelling
import io.grimoire.app.data.libraryupdate.LongNovel.saved
import io.grimoire.app.data.local.entity.ChapterEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What a refresh tells the reader about, puts in Updates and downloads by itself. */
class ChapterListNewsTest {
    private fun news(saved: List<ChapterEntity>, fetched: List<Chapter>): List<NewChapter> {
        val plan = planChapterRefresh(1L, saved, fetched)
        assertEquals(null, plan.refusal)
        return plan.newRows(plan.reconcile.inserts.indices.map { 10_000L + it })
    }

    private fun numbers(news: List<NewChapter>) = news.map { it.row.chapterNumber.toInt() }

    @Test fun `only chapters after the last saved one are new when every address changed`() {
        val today = LongNovel.december()
        assertEquals((3_158..3_278).toList(), numbers(news(LongNovel.august().saved(), today)))
        val stuck = LongNovel.august(3_000).map { it.olderSpelling() }.saved()
        assertEquals((3_001..3_278).toList(), numbers(news(stuck, today)))
        // The same list again brings no news.
        assertEquals(emptyList<Int>(), numbers(news(today.saved(), today)))
    }

    @Test fun `the rows told about are the ones in the database`() {
        val saved = LongNovel.august(30).saved { it.copy(locked = it.id == 30L, read = it.id == 30L) }
        val news = news(saved, LongNovel.december(32))
        assertEquals(listOf(30L, 10_000L, 10_001L), news.map { it.row.id })
        assertEquals(LongNovel.december(32).takeLast(3).map { it.url }, news.map { it.row.url })
        assertEquals(listOf(true, false, false), news.map { it.unlocked })
        assertTrue(news.first().row.read)
        assertFalse(news.first().row.locked)
    }

    @Test fun `the first list of a novel is no news`() {
        assertEquals(emptyList<Int>(), numbers(news(emptyList(), LongNovel.december(40))))
    }

    @Test fun `a chapter in the place of one that is gone is not new`() {
        // Chapters 10 to 12 have other titles: not certain to be the same, and still not news.
        fun retitled(count: Int) = LongNovel.december(count).map {
            if (it.chapterNumber in 10f..12f) it.copy(name = "Chapter ${it.chapterNumber.toInt()}: Wholly unlike ${it.chapterNumber.toInt() * 37}") else it
        }
        val saved = LongNovel.august(40).saved { it.copy(read = it.id <= 20) }
        assertEquals(listOf(41, 42), numbers(news(saved, retitled(42))))
        val plan = planChapterRefresh(1L, saved, retitled(42))
        assertEquals(listOf(10L, 11L, 12L), plan.reconcile.deleteIds)
        // Not one of them says it was read.
        assertTrue(plan.reconcile.inserts.none { it.read })
    }

    @Test fun `a chapter added in the middle is new`() {
        val saved = LongNovel.december(40).saved()
        val extra = Chapter(url = "/extra", name = "Side story", chapterNumber = 20.5f)
        assertEquals(listOf("Side story"), news(saved, LongNovel.december(40) + extra).map { it.row.name })
    }

    @Test fun `the real chapter that takes the place of a notice is new`() {
        val notice = Chapter(url = "/notice", name = "Notice: no chapter this week", chapterNumber = 41f)
        val saved = (LongNovel.december(40) + notice).saved()
        assertEquals(listOf(41), numbers(news(saved, LongNovel.december(41))))
    }
}
