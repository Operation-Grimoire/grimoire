package io.grimoire.app.data.download

import androidx.room.Room
import androidx.room.withTransaction
import io.grimoire.app.data.libraryupdate.asStoredRow
import io.grimoire.app.data.local.AppDatabase
import io.grimoire.app.data.local.entity.ChapterAddress
import io.grimoire.app.data.local.entity.ChapterContentEntity
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.local.setAside
import io.grimoire.app.testing.AndroidJvmTest
import io.grimoire.reading.Reason
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class DownloadRemovalTest : AndroidJvmTest() {
    @Test fun deletionCountsOnlySelectedDownloadsAndLeavesReviewTextAlone() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        try {
            val book = NovelEntity(id = 1, sourceId = 9, url = "/book", title = "Book")
            db.novelDao().upsert(book)
            val chapters = db.chapterDao()
            val copies = db.chapterProtectionDao()
            val rows = listOf("/shared", "/shared", "/old", "/normal", "#").mapIndexed { i, url ->
                ChapterEntity(id = i + 1L, novelId = 1, name = "Part $i", url = url, downloadStatus = 3, read = i == 1)
            }
            chapters.insertAll(rows)
            for (row in rows) chapters.upsertContent(ChapterContentEntity(row.id, row.name))
            db.withTransaction {
                for (row in rows.take(2)) db.setAside(book, row, row.asStoredRow(), Reason.SHARED, 1)
            }
            val before = copies.reviewCopies(1).first()
            assertEquals(setOf("TEXT", "COPY"), before.map { it.kind }.toSet())
            val first = chapters.removal(listOf(rows.first(), rows.first()))
            assertEquals(setOf(1L), first.restricted)
            val old = chapters.removal(rows)
            copies.putAddresses(listOf(ChapterAddress(9, "/book", false, "/old", verifying = true)))
            val all = chapters.removal(rows)
            assertEquals(setOf(1L, 2L, 3L, 5L), all.restricted)
            db.removeDownloads(old, rows) { _, _ -> fail() }
            assertNotNull(chapters.getContent(3))
            db.removeDownloads(all, rows) { _, url -> assertNotEquals("/shared", url) }
            for (row in rows) assertNull(chapters.getContent(row.id))
            assertEquals(before, copies.reviewCopies(1).first())
            for (copy in before) {
                assertEquals(rows.single { it.id == copy.chapterId }.name, copies.readBody(1, copy.bodyId!!)?.content)
            }
            assertTrue(chapters.removal(rows).chapters.isEmpty())
        } finally {
            db.close()
        }
    }

    @Test fun interruptedDeletionKeepsPicturesForEveryRemainingText() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        try {
            db.novelDao().upsert(NovelEntity(id = 1, sourceId = 9, url = "/book", title = "Book"))
            val rows = (1L..6L).map { ChapterEntity(it, 1, "/$it", "Part $it", downloadStatus = 3) }
            val pictures = rows.mapTo(mutableSetOf()) { it.url }
            val chapters = db.chapterDao()
            chapters.insertAll(rows)
            for (row in rows) chapters.upsertContent(ChapterContentEntity(row.id, row.name))
            db.openHelper.writableDatabase.execSQL("CREATE TRIGGER interrupt BEFORE DELETE ON chapter_content " +
                "WHEN OLD.chapterId=5 BEGIN SELECT RAISE(ABORT,'stop'); END")
            val result = runCatching {
                db.removeDownloads(chapters.removal(rows), rows) { _, url -> pictures.remove(url) }
            }
            assertTrue(result.isFailure)
            assertEquals(setOf("/5", "/6"), pictures)
            for (row in rows) assertEquals(row.url in pictures, chapters.getContent(row.id) != null)
        } finally {
            db.close()
        }
    }
}
