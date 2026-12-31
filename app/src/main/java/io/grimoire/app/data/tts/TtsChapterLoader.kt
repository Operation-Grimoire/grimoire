package io.grimoire.app.data.tts

import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.source.web.PageListSource
import io.grimoire.app.data.book.SourceBookMover
import io.grimoire.app.data.local.dao.ChapterDao
import io.grimoire.app.data.local.dao.NovelDao
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import io.grimoire.reading.ChapterLoader
import io.grimoire.reading.ChapterPageAccess
import io.grimoire.reading.ChapterLoadFailure
import io.grimoire.reading.ChapterLoadException
import io.grimoire.reading.LoadedChapter
import io.grimoire.app.extension.ExtensionManager
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Loads chapter lists and original pages for the TTS service without going through
 * [io.grimoire.app.ui.screen.reader.ReaderViewModel]. Uses the shared reader's
 * saved-first loading: downloaded content is reconstructed from the database,
 * otherwise the extension source is queried. Active reader snapshots are handled
 * separately by TtsPlaybackManager; this loader preserves its immediate source lookup.
 */
@Singleton
class TtsChapterLoader @Inject constructor(
    private val extensionManager: ExtensionManager,
    private val chapterDao: ChapterDao,
    private val novelDao: NovelDao,
    private val chapterLoader: ChapterLoader,
    private val sourceBooks: SourceBookMover,
) {

    suspend fun loadChapterList(novelId: Long): List<ChapterEntity> =
        chapterDao.getChapterMetadataOnce(novelId)

    suspend fun chaptersNow(novelId: Long, chapters: List<ChapterEntity>): List<ChapterEntity> =
        chaptersNow(sourceBooks, chapterDao, novelId, chapters)

    suspend fun resumeInput(chapter: ChapterEntity, input: TtsChapterInput): TtsChapterInput? {
        if (!chapterDao.hasOwnLink(chapter)) return null
        val novel = novelDao.getById(chapter.novelId) ?: return null
        val key = ChapterKey(NovelKey(novel.sourceId, novel.url), chapter.url)
        val observation = chapterLoader.observeCurrent(key, input.loaded) ?: return null
        return TtsChapterInput.fromLoaded(input.loaded.copy(storageObservation = observation))
    }

    suspend fun loadChapter(pkg: String, chapter: ChapterEntity, readOnly: Boolean = false): LoadedChapter {
        // Re-read the row (the passed entity may be a stale snapshot) and serve a
        // downloaded chapter's saved pages instead of hitting the network.
        if (!chapterDao.hasOwnLink(chapter)) throw TtsException(TtsFailure.NOT_AVAILABLE, "Chapter changed")
        val novel = novelDao.getById(chapter.novelId) ?: throw TtsException(TtsFailure.NOT_AVAILABLE, "Book removed")
        val full = chapterDao.atRow(chapter.id, novel.sourceId, novel.url, chapter.url)
            ?: throw TtsException(TtsFailure.NOT_AVAILABLE, "Chapter removed")
        val key = ChapterKey(NovelKey(novel.sourceId, novel.url), full.url)
        return try {
            chapterLoader.load(key, readOnly = readOnly) {
                val source = extensionManager.extensions.value
                    .firstOrNull { it.info.packageName == pkg }?.source
                val pageSource = source as? PageListSource
                when {
                    source == null -> ChapterPageAccess.Unavailable(ChapterLoadFailure.SOURCE_UNAVAILABLE)
                    pageSource == null -> ChapterPageAccess.Unavailable(ChapterLoadFailure.PAGES_UNSUPPORTED)
                    else -> ChapterPageAccess.Available {
                        check(chapterDao.canFetch(full))
                        pageSource.getPageList(full.toChapter())
                    }
                }
            }.also { check(chapterDao.hasOwnLink(full)) }
        } catch (failure: ChapterLoadException) {
            // Without its source, or from one that has no text, a chapter is only here once downloaded.
            throw TtsException(TtsFailure.NOT_AVAILABLE, "No text to load: ${failure.reason}", failure)
        }
    }
}

private fun ChapterEntity.toChapter() = Chapter(
    url = url,
    name = name,
    uploadDate = uploadDate,
    chapterNumber = chapterNumber,
    translator = translator,
)

/**
 * The [chapters] a screen gave to read-aloud, or the list as it is now when the book got other addresses since: it moved
 * between the tap and the start. The caller has the book in use already, so that it does not move after this.
 */
internal suspend fun chaptersNow(books: SourceBookMover, dao: ChapterDao, novelId: Long, chapters: List<ChapterEntity>): List<ChapterEntity> {
    books.awaitMove(novelId)
    val now = dao.getChapterMetadataOnce(novelId)
    val urls = now.associate { it.id to it.url }
    return if (chapters.isEmpty() || chapters.any { chapter -> urls[chapter.id].let { it != null && it != chapter.url } }) now else chapters
}
