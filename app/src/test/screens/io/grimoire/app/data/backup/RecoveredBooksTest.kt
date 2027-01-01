package io.grimoire.app.data.backup

import androidx.room.Room
import io.grimoire.app.data.book.BookFileStore
import io.grimoire.app.data.book.BookImporter
import io.grimoire.app.data.book.LOCAL_SOURCE_ID
import io.grimoire.app.data.download.ChapterImageStore
import io.grimoire.app.data.library.withKnownCategories
import io.grimoire.app.data.local.AppDatabase
import io.grimoire.app.data.local.entity.CategoryEntity
import io.grimoire.app.data.sync.LibraryMirror
import io.grimoire.app.data.sync.RoomSyncDatabase
import io.grimoire.app.data.sync.SYNC_SCHEMA_CALLBACK
import io.grimoire.app.data.sync.SupportSyncSql
import io.grimoire.app.testing.AndroidJvmTest
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.LocalBookFormat
import io.grimoire.reading.sync.SqlSyncStore
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.SyncState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class RecoveredBooksTest : AndroidJvmTest() {
    @Test fun freshLibraryKeepsOriginalsUntilTheLastDamagedCopyIsDeleted() = checkReset(false)
    @Test fun restoreFindsTheOriginalAndMergesProgressAfterStartupCleanup() = checkReset(true)

    @Test fun restoreKeepsHidingFromEitherSideAndWaitsOutsideTheTransaction() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .addCallback(SYNC_SCHEMA_CALLBACK).allowMainThreadQueries().build()
        try {
            val sync = RoomSyncDatabase(db)
            val importer = BookImporter(context, db, ChapterImageStore(context), BookFileStore(context))
            val open = BackupNovel(17, "/open", "Open", favorite = true, categoryName = "Reading")
            val privateHere = open.copy(url = "/private", categoryName = "Saved private")
            val privateThere = open.copy(url = "/removed")
            SqlSyncStore(sync).transaction {
                saveState(SyncState("owner", "device", fullResync = true))
                put(SyncRecord.Novel(SyncIds.novelId(17, privateThere.url), 17, privateThere.url, false, 2,
                    categoryId = "cat_private", seq = 1, hlc = Hlc(1, 0, "dev")), 1)
            }
            val started = CompletableDeferred<Unit>()
            val restored = async {
                db.withKnownCategories {
                    importer.restoreWithOriginals(emptyList()) {
                        val categories = db.categoryDao().restoreCategories(listOf(
                            BackupCategory("Reading", 1, false, false),
                            BackupCategory("Saved private", 2, false, true),
                        ))
                        val sql = SupportSyncSql(db.openHelper.writableDatabase)
                        for (book in listOf(open, privateHere, open.copy(url = privateHere.url), privateThere)) {
                            checkNotNull(db.novelDao().restoreNovel(book, categories, sql))
                            started.complete(Unit)
                        }
                    }
                }
            }
            withTimeout(10_000) {
                started.await()
                // The entire first attempt must roll back before the next pull page can commit.
                sync.transaction { sql ->
                    assertTrue(db.novelDao().getAll().isEmpty())
                    assertTrue(db.categoryDao().getAllOnce().isEmpty())
                    val hidden = db.categoryDao().upsert(CategoryEntity(name = "Account private", isHidden = true))
                    sql.execute("INSERT INTO sync_category_rows (localId, id) VALUES (?, 'cat_private')", listOf(hidden))
                }
                restored.await()
            }
            assertFalse(db.novelDao().catalogBook(17, open.url)!!.hidden)
            assertTrue(db.novelDao().catalogBook(17, privateHere.url)!!.locked(false))
            assertTrue(db.novelDao().catalogBook(17, privateThere.url)!!.locked(false))
        } finally {
            db.close()
        }
    }

    @Test fun unreadableOriginalIsKeptAndOnlyDatabaseErrorsAbortTheRestore() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        try {
            context.noBackupFilesDir.resolve("damaged-copy").mkdirs()
            val files = BookFileStore(context)
            val urls = listOf("First text", "   ", "Last text").map { text ->
                val staged = files.stage(text.byteInputStream(), LocalBookFormat.TXT)
                assertTrue(files.keep(staged))
                staged.novelUrl
            }
            val importer = BookImporter(context, db, ChapterImageStore(context), files)
            val sql = db.openHelper.writableDatabase
            sql.execSQL("CREATE TRIGGER stop BEFORE INSERT ON novels WHEN EXISTS (SELECT 1 FROM novels) " +
                "BEGIN SELECT RAISE(ABORT,'stop'); END")
            assertTrue(runCatching { importer.restoreWithOriginals(urls) {} }.isFailure)
            assertTrue(db.novelDao().getAll().isEmpty())
            sql.execSQL("DROP TRIGGER stop")
            val restored = importer.restoreWithOriginals(urls) {
                db.novelDao().getAll().map { it.url }.toSet()
            }
            assertEquals(setOf(urls.first(), urls.last()), restored)
            assertEquals("   ", files.original(urls[1])!!.readText())
        } finally {
            db.close()
        }
    }

    private fun checkReset(restore: Boolean) = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .addCallback(SYNC_SCHEMA_CALLBACK).allowMainThreadQueries().build()
        try {
            LibraryMirror().install(SupportSyncSql(db.openHelper.writableDatabase))
            val store = BookFileStore(context)
            val urls = (1..3).map { i ->
                val staged = store.stage("Chapter 1\n\nThe tide is rising $i.".byteInputStream(), LocalBookFormat.TXT)
                assertTrue(store.keep(staged))
                staged.novelUrl
            }
            val directory = context.noBackupFilesDir
            val damaged = DamagedLibrary(directory) {}
            val original = context.getDatabasePath("broken.db").apply { parentFile!!.mkdirs(); writeText("damaged") }
            damaged.mark()
            damaged.requestReset(restore)
            damaged.finishReset(original)
            val restarted = BookFileStore(context)
            restarted.reclaim(RoomSyncDatabase(db))
            for (url in urls) assertNotNull(restarted.original(url))
            val returning = if (restore) urls else urls.take(1)
            val importer = BookImporter(context, db, ChapterImageStore(context), restarted)
            importer.restoreWithOriginals(returning) {
                for (url in returning) {
                    val saved = BackupNovel(LOCAL_SOURCE_ID, url, "The tide", favorite = true)
                    val row = db.novelDao().getBySourceUrl(LOCAL_SOURCE_ID, url)
                    val book = requireNotNull(mergeBackupNovel(saved, row, null))
                    db.novelDao().upsert(book)
                    db.restoreChapters(book.id, listOf(BackupChapter("$url/1", "Chapter 1", chapterNumber = 1f, readProgress = .4f)))
                }
            }
            for (url in returning) {
                val book = requireNotNull(db.novelDao().getBySourceUrl(LOCAL_SOURCE_ID, url))
                assertTrue(book.favorite)
                val row = db.chapterDao().getChaptersOnce(book.id).single()
                assertEquals(.4f, row.readProgress)
                assertTrue(db.chapterDao().getContent(row.id)!!.content.contains("The tide is rising"))
            }
            damaged.restored()
            val second = directory.resolve("damaged-second").apply { mkdirs() }
            damagedCopies(directory).single { it != second }.deleteRecursively()
            BookFileStore(context).reclaim(RoomSyncDatabase(db))
            for (url in urls) assertNotNull(restarted.original(url))
            second.deleteRecursively()
            BookFileStore(context).reclaim(RoomSyncDatabase(db))
            for (url in urls) assertEquals(url in returning, restarted.original(url) != null)
        } finally {
            db.close()
        }
    }
}
