package io.grimoire.app.data.backup

import androidx.room.Room
import io.grimoire.app.data.libraryupdate.asStoredRow
import io.grimoire.app.data.local.AppDatabase
import io.grimoire.app.data.local.setAside
import io.grimoire.reading.Reason
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.sync.LibraryMirror
import io.grimoire.app.data.sync.SYNC_SCHEMA_CALLBACK
import io.grimoire.app.data.sync.SupportSyncSql
import io.grimoire.app.testing.AndroidJvmTest
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Test

class BackupChapterExchangeTest : AndroidJvmTest() {
    @Test fun ordinaryBackupsKeepEveryFieldAndTheChapterOrder() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .addCallback(SYNC_SCHEMA_CALLBACK).allowMainThreadQueries().build()
        val json = Json { encodeDefaults = true }
        val random = Random(712)
        try {
            LibraryMirror().install(SupportSyncSql(db.openHelper.writableDatabase))
            repeat(20) { book ->
                val id = db.novelDao().upsert(NovelEntity(sourceId = 9, url = "/$book", title = "Book"))
                val chapters = List(25) { index ->
                    val read = random.nextBoolean()
                    val private = random.nextBoolean()
                    BackupChapter(
                        url = "/c/$index", name = "Part $index", uploadDate = index * 1000L, chapterNumber = index.toFloat(),
                        translator = "Chen", read = read, readProgress = random.nextFloat().coerceAtLeast(.01f),
                        readAnchorItemIndex = index, readAnchorItemOffset = index + 10,
                        locked = book % 2 != 0 && random.nextBoolean(),
                        firstReadAt = if (read) 1_700_000_000_000L + index else null,
                        wordCount = 250 + index, privateMark = if (read && private) 2 else 0, privatePlace = private,
                    )
                }
                assertEquals(chapters.size, db.restoreChapters(id, chapters.shuffled(random)))
                val output = db.backupChapters(id) { count -> assertEquals(0, count) }
                assertEquals(json.encodeToString(chapters), json.encodeToString(output))
            }
        } finally {
            db.close()
        }
    }

    @Test fun copiesOfDepartedChaptersAloneNeverMakeABackupIncomplete() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .addCallback(SYNC_SCHEMA_CALLBACK).allowMainThreadQueries().build()
        try {
            LibraryMirror().install(SupportSyncSql(db.openHelper.writableDatabase))
            val book = NovelEntity(id = 1, sourceId = 9, url = "/book", title = "Book")
            db.novelDao().upsert(book)
            val gone = ChapterEntity(id = 1, novelId = 1, url = "/gone", name = "Gone", read = true)
            db.chapterDao().insertAll(listOf(gone))
            db.setAside(book, gone, gone.asStoredRow(), Reason.MARK, 1)
            val place = gone.copy(id = 2, url = "/missing", read = false, readProgress = .4f)
            db.chapterDao().insertAll(listOf(place))
            db.setAside(book, place, place.asStoredRow(), Reason.SAVED, 1)
            db.openHelper.writableDatabase.execSQL("DELETE FROM chapters")
            var skipped = 0
            val output = db.backupChapters(1, { error("no review warning") }) { skipped += it }
            assertEquals(emptyList<BackupChapter>(), output)
            assertEquals(0, skipped)
        } finally {
            db.close()
        }
    }

    @Test fun offlineRestoreKeepsPrivateValuesAndSetsRepeatedLinksAsideOnlyOnce() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .addCallback(SYNC_SCHEMA_CALLBACK).allowMainThreadQueries().build()
        try {
            LibraryMirror().install(SupportSyncSql(db.openHelper.writableDatabase))
            val id = db.novelDao().upsert(NovelEntity(sourceId = 9, url = "/book", title = "Book"))
            val public = BackupChapter("/free", "Day", read = true, locked = false)
            val locked = public.copy(url = "/locked", name = "Night", locked = true)
            val private = public.copy(url = "/private", name = "Sun", privateMark = 2,
                firstReadAt = 1_700_000_000_000L, readProgress = .4f, readAnchorItemIndex = 3,
                readAnchorItemOffset = 4, privatePlace = true)
            val unread = public.copy(url = "/unread", name = "Moon", read = false, privateMark = 1)
            val safe = listOf(public, locked, private, unread)
            val file = safe + public.copy(url = "/gate") + private.copy(url = "/gate")
            repeat(3) {
                val origin = RestoreOrigin("file-$it", index = it, importedAt = it.toLong())
                assertEquals(4, db.restoreChapters(id, if (it == 1) file.reversed() else file, origin))
                val rows = db.chapterDao().getChaptersOnce(id)
                assertEquals(4, rows.size)
                assertEquals(3, rows.count { it.read })
                var skipped = 0
                var review = false
                val out = db.backupChapters(id, { review = true }) { count -> skipped += count }.associateBy { it.url }
                assertEquals(true, review)
                assertEquals(2, skipped)
                assertEquals(safe.map { it.url }.toSet(), out.keys)
                assertEquals(true, out.getValue(locked.url).locked)
                assertEquals(private, out.getValue(private.url))
                assertEquals(1, out.getValue(unread.url).privateMark)
            }
            // Only one of two live owners has a mark. Counting just the selected rows would leak it.
            db.chapterDao().insertAll(listOf(
                ChapterEntity(novelId = id, url = "/pair", name = "First", read = true),
                ChapterEntity(novelId = id, url = "/pair", name = "Second"),
            ))
            var omitted = 0
            assertEquals(4, db.backupChapters(id) { omitted += it }.size)
            assertEquals(3, omitted)
            assertEquals(0, db.restoreChapters(id, listOf(public.copy(url = "/pair"))))
            assertEquals(1, db.chapterDao().getChaptersOnce(id).count { it.url == "/pair" && it.read })
        } finally {
            db.close()
        }
    }
}
