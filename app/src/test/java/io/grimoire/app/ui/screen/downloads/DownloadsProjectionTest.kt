package io.grimoire.app.ui.screen.downloads

import io.grimoire.app.R
import io.grimoire.app.data.book.LOCAL_SOURCE_ID
import io.grimoire.app.data.download.ChapterDownloadStatus
import io.grimoire.app.data.download.ChapterDownloadStatus.DOWNLOADED
import io.grimoire.app.data.download.ChapterDownloadStatus.DOWNLOADING
import io.grimoire.app.data.download.ChapterDownloadStatus.ERROR
import io.grimoire.app.data.download.ChapterDownloadStatus.QUEUED
import io.grimoire.app.data.download.ChapterDownloadStatus.REDOWNLOADING
import io.grimoire.app.data.download.ChapterDownloadStatus.REDOWNLOAD_ERROR
import io.grimoire.app.data.download.DownloadProblem
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.ui.component.ChapterSpan
import io.grimoire.app.ui.component.LogProgress
import io.grimoire.app.ui.screen.downloads.DownloadPart.FAILED
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadsProjectionTest {
    private val novels = listOf(1L to "Zebra", 2L to "apple", 3L to "Mango")
        .associate { (id, title) -> id to NovelEntity(id = id, sourceId = 1L, url = "u$id", title = title) }

    private fun chapter(id: Long, novel: Long, status: ChapterDownloadStatus, queueOrder: Long = 0) = ChapterEntity(
        id = id, novelId = novel, url = "c$id", name = "Chapter $id", chapterNumber = id.toFloat(),
        downloadStatus = status.ordinal, queueOrder = queueOrder,
    )

    private fun project(
        vararg chapters: ChapterEntity,
        started: Map<Long, Set<Long>> = emptyMap(),
        problems: Map<Long, DownloadProblem> = emptyMap(),
    ) = downloadsByPart(chapters.toList(), novels, started, problems)

    private fun DownloadsList.titles() = sections.associate { section -> section.heading to section.rows.map { it.title } }
    private fun DownloadsList.rows(part: DownloadPart) = sections.single { it.heading == part }.rows

    @Test
    fun `parts come in their order and only with content`() {
        assertTrue(project().isEmpty)
        assertEquals(listOf(DownloadPart.DOWNLOADED), project(chapter(1, 1, DOWNLOADED)).sections.map { it.heading })
        val all = project(chapter(1, 1, DOWNLOADED), chapter(2, 1, ERROR), chapter(3, 1, QUEUED))
        assertEquals(DownloadPart.entries, all.sections.map { it.heading })
        assertEquals("One novel can be in all three", List(3) { listOf("Zebra") }, all.titles().values.toList())
        assertEquals("Keys differ between the parts", 3, all.sections.flatMap { it.rows }.map { it.key }.distinct().size)
    }

    @Test
    fun `chapters of a novel that is gone are left out`() {
        assertEquals(setOf(1L), project(chapter(1, 1, DOWNLOADED), chapter(2, 99, DOWNLOADED)).ids)
    }

    @Test
    fun `finished and failed novels go by title`() {
        val log = project(
            chapter(1, 1, DOWNLOADED), chapter(2, 2, DOWNLOADED), chapter(3, 3, DOWNLOADED),
            chapter(4, 1, ERROR), chapter(5, 2, ERROR),
        )
        assertEquals(listOf("apple", "Mango", "Zebra"), log.titles()[DownloadPart.DOWNLOADED])
        assertEquals(listOf("apple", "Zebra"), log.titles()[FAILED])
    }

    @Test
    fun `rows and chapters keep their places while downloads run`() {
        // Novel 1 has an older and a much newer chapter, which now come before and after novel 2.
        val before = project(chapter(1, 1, DOWNLOADING), chapter(5, 2, QUEUED), chapter(6, 2, QUEUED), chapter(9, 1, QUEUED))
        val after = project(chapter(1, 1, DOWNLOADED), chapter(5, 2, DOWNLOADING), chapter(6, 2, DOWNLOADING), chapter(9, 1, QUEUED))
        assertEquals(listOf("Zebra", "apple"), before.titles()[DownloadPart.DOWNLOADING])
        assertEquals(listOf("Zebra", "apple"), after.titles()[DownloadPart.DOWNLOADING])
        val swapped = project(chapter(5, 2, QUEUED), chapter(6, 2, DOWNLOADING))
        assertEquals(listOf(5L, 6L), swapped.rows(DownloadPart.DOWNLOADING).single().lines.map { it.chapter.id })
    }

    @Test
    fun `a novel moved to the top of the queue is first`() {
        val log = project(chapter(1, 1, DOWNLOADING), chapter(5, 2, QUEUED, queueOrder = 7))
        assertEquals(listOf("apple", "Zebra"), log.titles()[DownloadPart.DOWNLOADING])
    }

    @Test
    fun `progress counts the chapters of this run only`() {
        val row = project(
            chapter(1, 1, DOWNLOADED), chapter(2, 1, DOWNLOADED), chapter(3, 1, DOWNLOADED), chapter(4, 1, ERROR),
            chapter(5, 1, DOWNLOADING), chapter(6, 1, QUEUED),
            started = mapOf(1L to setOf(2L, 3L, 4L, 5L), 2L to setOf(9L)),
        ).rows(DownloadPart.DOWNLOADING).single()
        assertEquals(LogProgress(done = 2, total = 4), row.progress)
        assertEquals("What is downloading now", ChapterSpan.One(5f), row.span)
        assertEquals(listOf(R.string.downloads_section_downloading, R.string.status_queued), row.lines.map { it.status })
    }

    @Test
    fun `a waiting novel names what waits`() {
        val row = project(chapter(1, 1, QUEUED), chapter(2, 1, QUEUED)).rows(DownloadPart.DOWNLOADING).single()
        assertEquals(ChapterSpan.Range(1f, 2f, two = true), row.span)
        assertEquals(LogProgress(0, 2), row.progress)
    }

    @Test
    fun `finished chapters are counted, even when they are in a row`() {
        assertEquals(ChapterSpan.Count(3), project(*Array(3) { chapter(it + 1L, 1, DOWNLOADED) }).rows(DownloadPart.DOWNLOADED).single().span)
    }

    @Test
    fun `a chapter that is downloaded again stays among the finished`() {
        val log = project(chapter(1, 1, REDOWNLOADING), chapter(2, 1, REDOWNLOAD_ERROR), chapter(3, 1, DOWNLOADED))
        assertEquals(listOf(1L, 2L, 3L), log.rows(DownloadPart.DOWNLOADED).single().ids)
        assertEquals(listOf(1L), log.rows(DownloadPart.DOWNLOADING).single().ids)
        assertEquals(listOf(2L), log.rows(FAILED).single().ids)
    }

    @Test
    fun `a failed chapter says why, if that is known`() {
        val problems = DownloadProblem.entries.mapIndexed { index, problem -> index + 1L to problem }.toMap()
        val chapters = Array(problems.size + 1) { chapter(it + 1L, 1, ERROR) }
        val shown = project(*chapters, problems = problems).rows(FAILED).single().lines.map { it.problem }
        assertEquals("Each has its own words", chapters.size, shown.distinct().size)
        assertEquals(R.string.chapter_download_failed, shown.last())
        assertFalse(project(chapter(1, 1, DOWNLOADED), problems = problems).rows(DownloadPart.DOWNLOADED).single().lines.any { it.problem != null })
    }

    @Test
    fun `chapters of an imported book cannot be changed`() {
        val local = mapOf(1L to NovelEntity(id = 1, sourceId = LOCAL_SOURCE_ID, url = "u", title = "Book"))
        val line = downloadsByPart(listOf(chapter(1, 1, DOWNLOADED)), local, emptyMap(), emptyMap()).sections.single().rows.single().lines.single()
        assertFalse(line.editable)
    }
}
