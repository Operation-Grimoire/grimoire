package io.grimoire.app.data.libraryupdate

import io.grimoire.api.model.novel.Chapter
import io.grimoire.app.data.download.ChapterDownloadStatus
import io.grimoire.app.data.local.entity.ChapterEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Sources that number chapters by their place in the list. Every chapter has an address of its own, which it
 * keeps, while its number moves with each chapter that comes or goes before it.
 */
class RenumberedListTest {
    private fun list(names: List<String>, locked: (Int) -> Boolean = { false }) = names.mapIndexed { i, name ->
        Chapter(url = "/book/" + name.lowercase().replace(' ', '-'), name = name, chapterNumber = i + 1f, locked = locked(i))
    }

    private fun saved(chapters: List<Chapter>, read: (Int) -> Boolean = { false }) = chapters.mapIndexed { i, c ->
        ChapterEntity(id = i + 1L, novelId = 1, url = c.url, name = c.name, chapterNumber = c.chapterNumber, locked = c.locked, read = read(i),
            downloadStatus = if (read(i)) ChapterDownloadStatus.DOWNLOADED.ordinal else 0)
    }

    private val names = (1..60).map { LongNovel.title(it) }

    /** Every chapter with an address that is still listed keeps its row, and the list is taken. */
    private fun assertTaken(before: List<ChapterEntity>, after: List<Chapter>, news: List<String>) {
        val plan = planChapterRefresh(1, before, after)
        assertNull("The list was refused", plan.refusal)
        val rows = before.associateBy { it.url }
        assertEquals(after.map { rows[it.url]?.id }, plan.merge.priors.map { it?.id })
        assertEquals(news, plan.new.map { after[it].name })
    }

    @Test fun `a notice taken out in the middle leaves every other chapter where it was`() =
        assertTaken(saved(list(names)) { it < 40 }, list(names - names[19] + "The Newest"), listOf("The Newest"))

    @Test fun `a prologue put first leaves every other chapter where it was`() =
        assertTaken(saved(list(names)) { it < 40 }, list(listOf("Prologue") + names), listOf("Prologue"))

    @Test fun `the first chapters taken out leave the rest where it was`() =
        assertTaken(saved(list(names)) { it in 20..39 }, list(names.drop(15) + "The Newest"), listOf("The Newest"))

    @Test fun `one corrected number does not refuse the list`() {
        val old = list(names)
        val new = old.map { if (it.chapterNumber == 60f) it.copy(chapterNumber = 59.5f) else it }
        assertTaken(saved(old) { true }, new, emptyList())
    }

    @Test fun `paid chapters with their own addresses renumber too`() =
        assertTaken(saved(list(names) { it >= 40 }) { it < 45 }, list(names - names[19]) { it >= 39 }, emptyList())

    @Test fun `nothing read, renumbered`() =
        assertTaken(saved(list(names)), list(names - names[19] + "The Newest"), listOf("The Newest"))

    @Test fun `every address changed and a prologue came first`() {
        val old = saved(list(names)) { it < 40 }
        val new = list(listOf("Prologue") + names).map { it.copy(url = "/new" + it.url) }
        val plan = planChapterRefresh(1, old, new)
        assertNull(plan.refusal)
        assertEquals(listOf<Long?>(null) + old.map { it.id }, plan.merge.priors.map { it?.id })
    }

    /** Only two chapters have words of their own, so no row of three shows that the numbers moved. */
    @Test fun `a short book at new addresses with a prologue first`() {
        val old = saved(list(listOf("Dawn", "Dusk"))) { true }
        val new = list(listOf("Prologue", "Dawn", "Dusk")).map { it.copy(url = "/new" + it.url) }
        val plan = planChapterRefresh(1, old, new)
        assertNull(plan.refusal)
        assertEquals(listOf(null, 1L, 2L), plan.merge.priors.map { it?.id })
    }

    @Test fun `every address changed and numbers and titles stayed`() {
        val old = saved(list(names)) { it < 40 }
        val new = list(names + "The Newest").map { it.copy(url = "/new" + it.url) }
        val plan = planChapterRefresh(1, old, new)
        assertNull(plan.refusal)
        assertEquals(old.map { it.id } + null, plan.merge.priors.map { it?.id })
        assertEquals(60, plan.reconcile.moves.size)
    }

    @Test fun `titles and unnumbered chapters change at their own addresses`() {
        val old = saved(list(names).map { it.copy(chapterNumber = -1f) }) { it < 40 }
        assertTaken(old, list(names).map { it.copy(chapterNumber = -1f, name = it.name + " (edited)") }, emptyList())
    }

    @Test fun `repeated titles at their own addresses`() {
        val old = (1..30).map { Chapter(url = "/b/$it", name = "Interlude", chapterNumber = it.toFloat()) }
        assertTaken(saved(old) { it < 20 }, old + Chapter(url = "/b/31", name = "Interlude", chapterNumber = 31f), listOf("Interlude"))
    }

    @Test fun `three thousand chapters renumbered are quick`() {
        val old = list((1..3000).map { "${LongNovel.title(it)} $it" })
        val new = list(old.drop(1).map { it.name })
        val start = System.nanoTime()
        assertTaken(saved(old) { it < 2000 }, new, emptyList())
        assertTrue((System.nanoTime() - start) / 1_000_000 < 5_000)
    }
}
