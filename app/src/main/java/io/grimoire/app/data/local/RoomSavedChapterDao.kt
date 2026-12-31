package io.grimoire.app.data.local

import androidx.room.withTransaction
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.StoredChapterContent
import io.grimoire.reading.storage.*
import io.grimoire.app.data.local.entity.ChapterDownloadStateEntity
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** Resolves portable identities and reads the version/body chunks in one Room transaction. */
@Singleton
class RoomSavedChapterDao private constructor(
    private val database: AppDatabase,
    private val row: ((ChapterKey) -> Long?)?,
    private val observationScope: String = UUID.randomUUID().toString(),
) : SavedChapterDao {
    @Inject constructor(database: AppDatabase) : this(database, null)

    internal fun forRow(id: Long) = forReader { id }

    internal fun forReader(owner: (ChapterKey) -> Long?) = RoomSavedChapterDao(database, owner, observationScope)

    internal suspend fun resolve(key: ChapterKey) = with(database.chapterDao()) {
        if (row == null) downloadCandidates(key.novel.sourceId, key.novel.url, key.url).singleOrNull()
        else row.invoke(key)?.let { atRow(it, key.novel.sourceId, key.novel.url, key.url) }
    }

    override suspend fun read(key: ChapterKey): StoredChapterContent? = readSnapshot(key)?.content

    override suspend fun readSnapshot(key: ChapterKey): SavedChapterSnapshot? = database.withTransaction {
        val dao = database.chapterDao()
        val chapter = resolve(key)
            ?: return@withTransaction null
        dao.getContent(chapter.id)?.let { content ->
            SavedChapterSnapshot(content, database.chapterDownloadStateDao().find(chapter.id)?.cacheRevision)
        }
    }

    override suspend fun readObserved(key: ChapterKey): ObservedSavedChapter = database.withTransaction {
        val chapters = database.chapterDao()
        val chapter = resolve(key)
            ?: return@withTransaction ObservedSavedChapter(null, null)
        val states = database.chapterDownloadStateDao()
        val previous = states.find(chapter.id)
        val saved = chapters.getContent(chapter.id)?.let { SavedChapterSnapshot(it, previous?.cacheRevision) }
        // Preserve existing access/selection behavior, but never certify a locked subject.
        if (chapter.locked) return@withTransaction ObservedSavedChapter(saved, null)
        currentCoroutineContext().ensureActive()
        val state = previous ?: ChapterDownloadStateEntity(chapter.id, UUID.randomUUID().toString()).also { states.put(it) }
        currentCoroutineContext().ensureActive()
        ObservedSavedChapter(saved, ChapterStorageObservation(key, observationScope, state.revision,
            if (saved == null) ChapterContentPresence.ABSENT else ChapterContentPresence.SAVED))
    }

    override suspend fun isObservationCurrent(observation: ChapterStorageObservation): Boolean {
        if (observation.scope != observationScope || !database.isOpen) return false
        return database.withTransaction {
            val chapters = database.chapterDao()
            val key = observation.key
            val chapter = resolve(key)
                ?: return@withTransaction false
            if (chapter.locked) return@withTransaction false
            val state = database.chapterDownloadStateDao().find(chapter.id) ?: return@withTransaction false
            state.revision == observation.generation &&
                (chapters.getContentVersionToken(chapter.id) != null) == (observation.presence == ChapterContentPresence.SAVED)
        }
    }
}
