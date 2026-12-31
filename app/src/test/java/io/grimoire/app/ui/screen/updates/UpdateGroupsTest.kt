package io.grimoire.app.ui.screen.updates

import io.grimoire.app.data.book.LOCAL_PKG
import io.grimoire.app.data.download.ChapterDownloadStatus
import io.grimoire.app.data.download.ChapterDownloadStatus.DOWNLOADED
import io.grimoire.app.data.download.ChapterDownloadStatus.DOWNLOADING
import io.grimoire.app.data.download.ChapterDownloadStatus.ERROR
import io.grimoire.app.data.download.ChapterDownloadStatus.NONE
import io.grimoire.app.data.download.ChapterDownloadStatus.QUEUED
import io.grimoire.app.data.download.ChapterDownloadStatus.REDOWNLOADING
import io.grimoire.app.data.download.ChapterDownloadStatus.REDOWNLOAD_ERROR
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.LibraryUpdateEntity
import io.grimoire.app.ui.component.ChapterSpan
import io.grimoire.app.ui.component.LogProgress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class UpdateGroupsTest {
    private val zone = ZoneId.of("UTC")
    private val noon = LocalDate.of(2026, 12, 24).atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
    private val day = 24 * 60 * 60 * 1000L

    private fun entry(
        id: Long, novelId: Long = 1, foundAt: Long = noon, number: Float = id.toFloat(), url: String = "/$novelId/$id",
        pkg: String = "pkg", locked: Boolean = false, unlocked: Boolean = false,
    ) = LibraryUpdateEntity(
        id = id,
        novelId = novelId,
        sourcePackage = pkg,
        novelUrl = "/$novelId",
        novelTitle = "Novel $novelId",
        chapterUrl = url,
        chapterId = if (url == "/story" || url == "/x") 101 else id + 100,
        chapterName = "Chapter $id",
        chapterNumber = number,
        foundAt = foundAt,
        locked = locked,
        unlockedFromLocked = unlocked,
    )

    private fun chapter(entry: LibraryUpdateEntity, status: ChapterDownloadStatus = NONE, read: Boolean = false, locked: Boolean = false) =
        ChapterEntity(id = requireNotNull(entry.chapterId), novelId = entry.novelId, url = entry.chapterUrl, name = entry.chapterName, read = read,
            locked = locked, downloadStatus = status.ordinal)

    private fun log(vararg entries: LibraryUpdateEntity, chapters: List<ChapterEntity> = emptyList()) =
        updatesByDay(entries.toList(), chapters.associateBy { it.id }, zone)

    @Test
    fun `an update keeps its chapter after the list was numbered again`() {
        val found = entry(1)
        val renumbered = chapter(found, read = true).copy(chapterNumber = 7f)
        val line = log(found, chapters = listOf(renumbered)).sections.single().rows.single().lines.single()
        assertEquals(renumbered, line.chapter)
    }

    @Test fun aSinglePublicSnapshotKeepsItsActionsAfterARename() {
        val original = entry(1, url = "/story", number = -1f)
        val live = chapter(original).copy(name = "Revised title")
        assertEquals(live, log(original, chapters = listOf(live)).linesOf(setOf(1L)).single().chapter)
    }

    @Test fun twoPublicSnapshotsAtOneUniqueAddressKeepOneActionableLine() {
        val original = entry(1, url = "/story", number = -1f)
        val again = entry(2, url = "/story", number = -1f, foundAt = noon + 1000)
        val live = chapter(original).copy(name = "Revised title")
        val lines = log(again, original, chapters = listOf(live)).sections.single().rows.single().lines
        assertEquals("Action targets ${lines.map { it.chapter?.id }}", 1, lines.size)
        assertEquals(listOf(2L, 1L), lines.single().ids)
        assertEquals(live, lines.single().chapter)
    }

    @Test fun twoPublicReportsOnDifferentDaysKeepTheLiveChaptersActions() {
        val original = entry(1, url = "/story", number = -1f)
        val again = entry(2, url = "/story", number = -1f, foundAt = noon + day)
        val live = chapter(again)
        val updates = log(again, original, chapters = listOf(live))
        assertEquals(live, updates.linesOf(setOf(1L)).single().chapter)
        assertEquals(live, updates.linesOf(setOf(2L)).single().chapter)
    }

    @Test
    fun `updates of one day share a row in reading order with the latest time`() {
        val row = log(entry(3, foundAt = noon + 60), entry(1), entry(2)).sections.single().rows.single()
        assertEquals(listOf(1L, 2L, 3L), row.lines.map { it.entry.id })
        assertEquals(noon + 60, row.time)
        assertEquals(ChapterSpan.Range(1f, 3f, two = false), row.span)
    }

    @Test
    fun `each day and each novel has its own row`() {
        val sections = log(entry(3, novelId = 2), entry(2), entry(1, foundAt = noon - day)).sections
        assertEquals(listOf(listOf(listOf(3L), listOf(2L)), listOf(listOf(1L))), sections.map { s -> s.rows.map { it.ids } })
    }

    @Test
    fun `a chapter found locked and again unlocked is one chapter with both entries`() {
        val row = log(
            entry(2, number = 7f, url = "/x", foundAt = noon + 60, unlocked = true),
            entry(1, number = 7f, url = "/x", locked = true),
        ).sections.single().rows.single()
        assertEquals(listOf(2L, 1L), row.ids)
        assertEquals(listOf(2L, 1L), requireNotNull(row.single).ids)
        assertEquals(ChapterSpan.One(7f), row.span)
        assertTrue(row.single!!.tag != null)
    }

    @Test
    fun `what is read comes from the library, and a chapter it lost is neither read nor unread`() {
        val read = entry(1)
        val unread = entry(2)
        val lost = entry(3)
        val row = log(read, unread, lost, chapters = listOf(chapter(read, read = true), chapter(unread))).sections.single().rows.single()
        assertEquals(listOf(false, true, false), row.lines.map { it.unread })
        assertEquals(listOf(true, false, false), row.lines.map { it.read })
        assertNull(row.lines[2].chapter)
    }

    private fun state(vararg statuses: ChapterDownloadStatus, locked: Set<Int> = emptySet(), pkg: String = "pkg"): GroupDownload =
        groupDownload(
            statuses.mapIndexed { index, status ->
                val entry = entry(index + 1L, pkg = pkg)
                FoundChapter(listOf(entry), chapter(entry, status, locked = index in locked))
            },
        )

    private fun GroupDownload.missing() = (this as GroupDownload.Missing).chapters.map { it.id - 100 }

    @Test
    fun `a row is done only when every chapter is saved`() {
        assertEquals(GroupDownload.Done, state(DOWNLOADED, DOWNLOADED))
        // Downloading it again failed, but the text is still there.
        assertEquals(GroupDownload.Done, state(DOWNLOADED, REDOWNLOAD_ERROR))
        assertEquals(listOf(2L), state(DOWNLOADED, NONE).missing())
    }

    @Test
    fun `a locked chapter is never asked for`() {
        assertEquals(GroupDownload.Locked, state(NONE, NONE, locked = setOf(0, 1)))
        assertEquals(listOf(1L), state(NONE, NONE, locked = setOf(1)).missing())
        assertEquals(GroupDownload.Locked, state(DOWNLOADED, NONE, locked = setOf(1)))
    }

    @Test
    fun `progress counts saved chapters of those saved or on their way`() {
        val running = state(DOWNLOADED, DOWNLOADING, QUEUED, NONE) as GroupDownload.Running
        assertEquals(LogProgress(1, 3), running.progress)
        assertEquals(listOf(2L, 3L), running.chapters.map { it.id - 100 })
        assertEquals(LogProgress(1, 2), (state(DOWNLOADED, REDOWNLOADING) as GroupDownload.Running).progress)
    }

    @Test
    fun `a failed chapter is asked for again and shows`() {
        val missing = state(ERROR, NONE, DOWNLOADED) as GroupDownload.Missing
        assertTrue(missing.failed)
        assertEquals(listOf(1L, 2L), missing.missing())
    }

    @Test
    fun `an imported book has nothing to download`() {
        assertEquals(GroupDownload.None, state(NONE, DOWNLOADED, pkg = LOCAL_PKG))
        assertEquals(GroupDownload.Done, state(DOWNLOADED, DOWNLOADED, pkg = LOCAL_PKG))
    }

    @Test
    fun `chapters the library lost leave nothing to do`() {
        val lost = listOf(FoundChapter(listOf(entry(1)), null), FoundChapter(listOf(entry(2)), null))
        assertEquals(GroupDownload.None, groupDownload(lost))
    }
}
