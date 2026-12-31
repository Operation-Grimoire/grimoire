package io.grimoire.app.data.local

import androidx.room.Room
import androidx.room.withTransaction
import io.grimoire.api.model.novel.NovelPage
import io.grimoire.api.model.novel.PageContent
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.LibraryUpdateEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.local.entity.ReadingHistoryEntity
import io.grimoire.app.testing.AndroidJvmTest
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import io.grimoire.reading.anchor.ProjectedPage
import io.grimoire.reading.anchor.ReadingProjection
import io.grimoire.reading.storage.CheckpointCommand
import io.grimoire.reading.storage.CheckpointCommit
import io.grimoire.reading.storage.CheckpointRejection
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LegacyEventTargetTest : AndroidJvmTest() {
    private fun withBook(check: suspend (AppDatabase) -> Unit) = runBlocking<Unit> {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .addCallback(DOWNLOAD_SCHEMA_CALLBACK).allowMainThreadQueries().build()
        try {
            db.novelDao().upsert(NovelEntity(id = 1, sourceId = 9, url = "/book", title = "Book"))
            check(db)
        } finally {
            db.close()
        }
    }

    @Test fun aLockedUpdateCanLoseItsTemporaryTargetWithoutLosingTheBoundOne() = withBook { db ->
        val noon = ChapterEntity(id = 2, novelId = 1, url = "/noon", name = "Noon", chapterNumber = 2f, locked = true)
        db.chapterDao().insertAll(listOf(noon))
        val older = LibraryUpdateEntity(novelId = 1, sourcePackage = "pkg", novelUrl = "/book", novelTitle = "Book",
            chapterUrl = noon.url, chapterName = "Noon", chapterNumber = 2f, foundAt = 1, locked = true, chapterId = noon.id)
        val newer = older.copy(chapterName = "Dawn", chapterNumber = 1f, foundAt = 2, chapterId = null)
        val updates = db.libraryUpdateDao()
        updates.insertAll(listOf(older, newer))
        suspend fun targets() = updates.getAll(false).first().map { it.chapterId }
        assertEquals(listOf(2L, 2L), targets())
        assertEquals(1, updates.count(false).first())
        assertEquals(1, updates.count(false, foundAfter = 1).first())

        db.chapterDao().insertAll(listOf(noon.copy(id = 3, name = "Dawn", chapterNumber = 1f)))
        assertEquals(listOf(null, 2L), targets())
        assertEquals(0, updates.count(false, foundAfter = 1).first())
        assertEquals(1, updates.count(false).first())
    }

    @Test fun aRolledBackCheckpointCannotBindHistoryOrFollowANewSibling() = withBook { db ->
        val chapter = ChapterEntity(id = 1, novelId = 1, url = "/target", name = "Target")
        db.chapterDao().insertAll(listOf(chapter))
        val history = db.readingHistoryDao()
        val event = ReadingHistoryEntity(id = 1, sourcePackage = "pkg", novelId = 1, novelUrl = "/book",
            novelTitle = "Book", chapterUrl = chapter.url, chapterName = chapter.name, openedAt = 1234)
        history.upsert(event)
        assertEquals(listOf(event.copy(chapterId = 1)), history.getAll(false).first())

        val key = ChapterKey(NovelKey(9, "/book"), chapter.url)
        val saved = RoomSavedChapterDao(db)
        val checkpoints = RoomReadingCheckpointDao(db, saved)
        val page = NovelPage(0, PageContent.Text("Chapter text"))
        val view = ReadingProjection.create(key, listOf(page), listOf(ProjectedPage(0, page)))
        val observation = requireNotNull(saved.readObserved(key).observation)
        val session = requireNotNull(checkpoints.register(observation, requireNotNull(view.document)))
        val command = CheckpointCommand(session, 1, requireNotNull(view.capture(0)))
        val before = requireNotNull(db.readingCheckpointStateDao().find(1))
        val failure = runCatching {
            db.withTransaction {
                assertEquals(CheckpointCommit.Committed(command.anchor, 1, false), checkpoints.commit(command))
                assertEquals(command.anchor, checkpoints.read(key))
                error("Interrupt before commit")
            }
        }.exceptionOrNull()
        assertEquals("Interrupt before commit", failure?.message)
        assertEquals(before, db.readingCheckpointStateDao().find(1))
        assertNull(checkpoints.read(key))
        assertEquals(listOf(event.copy(chapterId = 1)), history.getAll(false).first())

        db.chapterDao().insertAll(listOf(chapter.copy(id = 2, name = "Sibling")))
        assertEquals(CheckpointCommit.NotApplied(CheckpointRejection.STALE), checkpoints.commit(command))
        assertEquals(before, db.readingCheckpointStateDao().find(1))
        assertNull(db.readingCheckpointStateDao().find(2))
        assertEquals(listOf(event), history.getAll(false).first())
    }
}
