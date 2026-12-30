package io.grimoire.app.ui.screen.downloads

import io.grimoire.app.data.book.LOCAL_SOURCE_ID
import io.grimoire.app.data.download.ChapterDownloadStatus
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import org.junit.Assert.assertEquals
import org.junit.Test

class DownloadsSelectionTest {
    @Test
    fun lockedFailureOffersNoRetry() {
        val failed = ChapterEntity(
            id = 1, novelId = 1, url = "/chapter", name = "Chapter", locked = true,
            downloadStatus = ChapterDownloadStatus.ERROR.ordinal,
        )
        val novel = NovelEntity(id = 1, sourceId = 42, url = "/novel", title = "Novel")
        val page = downloadsByPart(listOf(failed), mapOf(1L to novel), emptyMap(), emptyMap())
        assertEquals(emptyList<ChapterEntity>(), downloadActions(resolveTargets(page, setOf(1L))).retry)
    }

    @Test
    fun mixedSelectionRetainsLocalSelectionButExcludesItFromDestructiveActions() {
        val groups = downloads(10L to 100, 20L to LOCAL_SOURCE_ID, 30L to 300)
        val target = resolveTargets(groups, setOf(10, 20))
        assertEquals(setOf(10L, 20L), target.novelIds)
        assertEquals(listOf(10L, 20L), target.chapters.map { it.id })
        assertEquals(listOf(10L), target.editableChapters.map { it.id })
    }

    @Test
    fun localOnlySelectionHasNoDestructiveTarget() {
        val target = resolveTargets(downloads(20L to LOCAL_SOURCE_ID), setOf(20))
        assertEquals(1, target.chapters.size)
        assertEquals(emptyList<ChapterEntity>(), target.editableChapters)
    }

    @Test
    fun eachActionTouchesOnlyTheChaptersItFits() {
        val chapters = ChapterDownloadStatus.entries.map {
            ChapterEntity(id = it.ordinal + 1L, novelId = 1, url = it.name, name = it.name, downloadStatus = it.ordinal)
        }
        val actions = downloadActions(SelectionTargets(setOf(1), chapters, chapters))
        fun List<ChapterEntity>.names() = map { it.name }
        assertEquals(true, actions.queued)
        assertEquals(listOf("QUEUED", "DOWNLOADING", "REDOWNLOAD_QUEUED", "REDOWNLOADING"), actions.cancel.names())
        assertEquals(listOf("ERROR", "REDOWNLOAD_ERROR"), actions.retry.names())
        assertEquals(listOf("DOWNLOADED"), actions.delete.names())
        assertEquals(listOf("DOWNLOADED", "REDOWNLOAD_ERROR"), actions.downloadAgain.names())
    }

    /** One novel with one downloaded chapter for each pair of an id and its source. */
    private fun downloads(vararg novels: Pair<Long, Long>) = downloadsByPart(
        chapters = novels.map { (id, _) ->
            ChapterEntity(id = id, novelId = id, url = "chapter-$id", name = "Chapter $id", downloadStatus = ChapterDownloadStatus.DOWNLOADED.ordinal)
        },
        novels = novels.associate { (id, sourceId) -> id to NovelEntity(id = id, sourceId = sourceId, url = "novel-$id", title = "Novel $id") },
        started = emptyMap(),
        problems = emptyMap(),
    )
}
