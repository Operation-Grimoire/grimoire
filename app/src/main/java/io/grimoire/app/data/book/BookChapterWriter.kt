package io.grimoire.app.data.book

import io.grimoire.app.data.download.ChapterDownloadStatus
import io.grimoire.app.data.download.ChapterImageStore
import io.grimoire.app.data.local.AppDatabase
import io.grimoire.app.data.local.entity.ChapterDownloadStateEntity
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.local.entity.decodeChapterContent
import io.grimoire.app.data.local.entity.encodeChapterContent
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import io.grimoire.reading.storage.decodeReadingCheckpoint
import io.grimoire.reading.storage.encodeReadingCheckpoint
import java.io.IOException
import java.util.UUID
import javax.inject.Inject

/**
 * Stores the chapters of a parsed book. A chapter that is there already keeps its row: its read mark, its
 * history, and what sync and the reader keep under the row's id, the places read in Incognito too. The
 * place saved on this device moves to the same paragraph of the new text.
 */
class BookChapterWriter @Inject constructor(private val database: AppDatabase, private val images: ChapterImageStore) {

    /** Illustrations no row shows any more, once the transaction is through. */
    class Replaced internal constructor(internal val novelId: Long, internal val chapterUrl: String, internal val revision: String?)

    /** For a transaction: when one chapter cannot be stored, all of the book stays as it was. */
    internal suspend fun write(novel: NovelEntity, changes: List<ChapterChange>): List<Replaced> =
        changes.mapNotNull { change -> if (change.row == null) add(novel, change) else update(novel, change.row, change) }

    /** After the transaction of [write]. */
    suspend fun clean(replaced: List<Replaced>) = replaced.forEach { images.deleteOtherRevisions(it.novelId, it.chapterUrl, it.revision) }

    private suspend fun add(novel: NovelEntity, change: ChapterChange): Replaced? {
        val row = ChapterEntity(novelId = novel.id, url = change.url, name = change.chapter.title, chapterNumber = change.number)
        val id = database.chapterDao().insertAll(listOf(row)).single()
        // The illustrations at a reused address stay until the transaction is through.
        if (change.reused) withRevision(id)
        return store(novel, change, id).takeIf { change.reused }
    }

    private suspend fun update(novel: NovelEntity, row: ChapterEntity, change: ChapterChange): Replaced? {
        val chapters = database.chapterDao()
        if (row.url != change.url || row.name != change.chapter.title || row.chapterNumber != change.number) {
            chapters.setIdentity(row.id, change.url, change.chapter.title, change.number)
        }
        val now = change.chapter.novelPages()
        val stored = chapters.getContent(row.id)?.let(::decodeChapterContent)
        val illustrated = change.chapter.pages.any { it is BookPage.Image }
        if (stored == now && !(change.reused && illustrated) && row.downloadStatus in ChapterDownloadStatus.HAS_CONTENT_ORDINALS) {
            // The app may have been closed after this text was stored and before [clean].
            return Replaced(novel.id, change.url, database.chapterDownloadStateDao().find(row.id)?.cacheRevision)
        }
        if (stored != null) {
            val moved = MovedText(stored, now, change.chapter.earlier)
            val place = moved.row(ReaderRow(row.readAnchorItemIndex, row.readAnchorItemOffset))
            chapters.moveReadAnchor(row.id, place.index, place.offset)
            val key = ChapterKey(NovelKey(novel.sourceId, novel.url), change.url)
            val checkpoints = database.readingCheckpointStateDao()
            checkpoints.find(row.id)?.let { saved ->
                val state = runCatching { decodeReadingCheckpoint(saved.state) }.getOrNull() ?: return@let
                val anchor = state.anchor?.takeIf { it.key == key } ?: return@let
                checkpoints.put(saved.copy(state = encodeReadingCheckpoint(state.copy(anchor = moved.anchor(key, anchor)))))
            }
        }
        if (stored != null || change.reused) withRevision(row.id)
        return store(novel, change, row.id)
    }

    /**
     * With a state, new content gets a revision of its own, and its illustrations a directory of their own: the
     * old ones stay until the new text is in place.
     */
    private suspend fun withRevision(id: Long) {
        val states = database.chapterDownloadStateDao()
        if (states.find(id) == null) states.put(ChapterDownloadStateEntity(id, UUID.randomUUID().toString()))
    }

    private suspend fun store(novel: NovelEntity, change: ChapterChange, id: Long): Replaced {
        val content = encodeChapterContent(change.chapter.novelPages())
        database.chapterDao().setDownloadedContent(id, content, ChapterDownloadStatus.DOWNLOADED.ordinal)
        val revision = database.chapterDownloadStateDao().find(id)?.cacheRevision
        val illustrations = change.chapter.illustrations()
        images.saveLocalImages(novel.id, change.url, illustrations, revision)
        if (illustrations.any { (page, _) -> images.localImageFile(novel.id, change.url, page, revision) == null }) {
            throw IOException("The illustrations of a chapter could not be stored")
        }
        return Replaced(novel.id, change.url, revision)
    }
}
