package io.grimoire.app.data.libraryupdate

import io.grimoire.api.model.novel.Chapter
import io.grimoire.app.data.download.ChapterDownloadStatus
import io.grimoire.app.data.local.entity.ChapterEntity
import org.junit.Assert.assertNull
import org.junit.Test

/** One chapter that a source lists twice, or that leaves a link it shared. */
class ListedTwiceTest {
    private fun chapter(i: Int, date: Long = 0) =
        Chapter(url = "/b/$i", name = LongNovel.title(i), chapterNumber = i.toFloat(), uploadDate = date)

    private val list = (1..60).map { chapter(it) }

    private fun saved(chapters: List<Chapter>, read: (Chapter) -> Boolean) = chapters.mapIndexed { i, c ->
        ChapterEntity(
            id = i + 1L, novelId = 1, url = c.url, name = c.name, chapterNumber = c.chapterNumber, locked = c.locked,
            uploadDate = c.uploadDate, read = read(c),
            downloadStatus = if (read(c)) ChapterDownloadStatus.DOWNLOADED.ordinal else 0,
        )
    }

    private fun assertTaken(before: List<ChapterEntity>, after: List<Chapter>) {
        assertNull(planChapterRefresh(1, before, after).refusal)
    }

    private val readSome: (Chapter) -> Boolean = { it.chapterNumber < 40 }

    @Test fun `control, a chapter listed twice both times`() =
        assertTaken(saved(list + list[19], readSome), list + list[19] + chapter(61))

    @Test fun `control, an unread chapter comes twice`() =
        assertTaken(saved(list, readSome), list + list[49] + chapter(61))

    @Test fun `a read chapter comes twice`() =
        assertTaken(saved(list, readSome), list + list[19] + chapter(61))

    @Test fun `a read chapter came twice and now comes once`() =
        assertTaken(saved(list + list[19], readSome), list + chapter(61))

    @Test fun `a read chapter comes twice both times and its date moved`() =
        assertTaken(saved(list + list[19], readSome), list.map { it.copy(uploadDate = 5) } + list[19].copy(uploadDate = 5))

    private fun paid(i: Int, name: String = LongNovel.title(i)) =
        Chapter(url = "#", name = name, chapterNumber = i.toFloat(), locked = true)

    @Test fun `control, a paid chapter marked read unlocks with its title`() =
        assertTaken(saved(list + (61..65).map { paid(it) }) { true }, list + chapter(61) + (62..65).map { paid(it) })

    @Test fun `a paid chapter marked read unlocks and its price leaves the title`() =
        assertTaken(
            saved(list + (61..65).map { paid(it, LongNovel.title(it) + " 25") }) { true },
            list + chapter(61) + (62..65).map { paid(it, LongNovel.title(it) + " 25") },
        )

    @Test fun `a paid chapter marked read gets a corrected title`() =
        assertTaken(
            saved(list + (61..65).map { paid(it) }) { true },
            list + paid(61, "A better title") + (62..65).map { paid(it) },
        )
}
