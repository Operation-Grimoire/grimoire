package io.grimoire.app.data.local

import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.grimoire.app.data.backup.BackupFile
import io.grimoire.app.data.backup.RecoveryMigration
import io.grimoire.app.data.backup.RecoverySnapshot
import io.grimoire.app.data.backup.RecoveryStep
import io.grimoire.app.data.local.entity.ChapterContentEntity
import io.grimoire.app.data.libraryupdate.asStoredRow
import io.grimoire.app.data.local.entity.LibraryUpdateEntity
import io.grimoire.app.data.local.entity.ReadingHistoryEntity
import io.grimoire.app.data.sync.SupportSyncSql
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.Fact
import io.grimoire.reading.Ledger
import io.grimoire.reading.NovelKey
import io.grimoire.reading.Reason
import java.io.File
import java.io.IOException
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

private fun createOldTables(db: SQLiteDatabase, only: Set<String>? = null) {
    val assets = InstrumentationRegistry.getInstrumentation().context.assets
    val schema = assets.open("io.grimoire.app.data.local.AppDatabase/44.json").bufferedReader().use { it.readText() }
    val entities = JSONObject(schema).getJSONObject("database").getJSONArray("entities")
    for (i in 0 until entities.length()) {
        val entity = entities.getJSONObject(i)
        val name = entity.getString("tableName")
        if (only != null && name !in only) continue
        fun create(row: JSONObject) = db.execSQL(row.getString("createSql").replace("\${TABLE_NAME}", name))
        create(entity)
        val indices = entity.optJSONArray("indices") ?: continue
        for (j in 0 until indices.length()) create(indices.getJSONObject(j))
    }
}

internal fun restoreOldEventTables(db: SQLiteDatabase) {
    val events = setOf("reading_history", "library_updates")
    for (name in events + setOf("chapter_holds", "chapter_addresses")) db.execSQL("DROP TABLE $name")
    createOldTables(db, events)
}

@RunWith(AndroidJUnit4::class)
class ChapterProtectionTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "chapter-protection-test.db"
    private val file = File(context.cacheDir, "chapter-protection-test.gz")
    private val temp = File(file.path + ".tmp")
    private val path = context.getDatabasePath(name)
    private val key = ChapterKey(NovelKey(99, "/book"), "/gate")
    private var opened: AppDatabase? = null

    @After fun close() {
        opened?.close()
        context.deleteDatabase(name)
        file.delete()
        temp.deleteRecursively()
    }

    private fun seed() {
        close()
        path.parentFile!!.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(path, null).use { db ->
            createOldTables(db)
            db.execSQL("""INSERT INTO novels(id,sourceId,url,title,genres,status,favorite,lastUpdated,chapterSortOrder,
                lastReadAt,lastAccessedAt,readerTextAlign,notifyOnNewChapters,notifyOnNewLockedChapters,autoDownloadNewChapters)
                VALUES (1,99,'/book','Book','',1,1,0,0,456,0,0,1,0,0)""")
            db.execSQL("""INSERT INTO chapters(id,novelId,url,name,uploadDate,chapterNumber,read,readProgress,
                readAnchorItemIndex,readAnchorItemOffset,downloadStatus,queueOrder,firstReadAt,wordCount,locked)
                VALUES (1,1,'/gate','Dawn',0,1,0,0.25,1,9,3,0,NULL,9,0),
                       (2,1,'/gate','Noon',0,2,0,0.5,2,8,3,0,NULL,9,0)""")
            db.execSQL("INSERT INTO chapter_content VALUES(1,'First',1),(2,'Second',1)")
            db.execSQL("INSERT INTO read_requests(chapterId,read,at,onlyHere) VALUES(1,0,0,1)")
            db.execSQL("""INSERT INTO reading_history(sourcePackage,novelId,novelUrl,novelTitle,chapterUrl,chapterName,chapterNumber,openedAt)
                VALUES ('pkg',1,'/book','Book','/gate','Old',1,1)""")
            db.version = 44
        }
    }

    private fun open(step: (RecoveryStep) -> Unit = {}): AppDatabase {
        val migration = RecoveryMigration({ file }, { RecoverySnapshot(SupportSyncSql(it), emptyList(), 1, "test") }, step)
        return Room.databaseBuilder(context, AppDatabase::class.java, name).addMigrations(migration, MIGRATION_45_46).build().also {
            opened = it
            assertEquals(46, it.openHelper.writableDatabase.version)
        }
    }

    private fun copy() = GZIPInputStream(file.inputStream()).bufferedReader().use { Json.decodeFromString<BackupFile>(it.readText()) }

    private fun checkRollback() {
        opened?.close()
        SQLiteDatabase.openDatabase(path.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            assertEquals(44, db.version)
            db.rawQuery("SELECT c.name, t.content, c.readAnchorItemOffset FROM chapters c JOIN chapter_content t ON t.chapterId=c.id ORDER BY c.id", null).use {
                assertEquals(2, it.count)
                assertTrue(it.moveToNext())
                assertEquals("DawnFirst9", it.getString(0) + it.getString(1) + it.getInt(2))
                assertTrue(it.moveToNext())
                assertEquals("NoonSecond8", it.getString(0) + it.getString(1) + it.getInt(2))
            }
            db.rawQuery("SELECT name FROM sqlite_master WHERE name IN ('chapter_addresses','chapter_holds')", null).use {
                assertEquals(0, it.count)
            }
        }
    }

    @Test fun oldEventsBindOnlyToOneOrdinaryOwner() = runBlocking<Unit> {
        seed()
        SQLiteDatabase.openDatabase(path.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.execSQL("UPDATE chapters SET url='/noon', locked=1 WHERE id=2")
            db.execSQL("""INSERT INTO library_updates(novelId,sourcePackage,novelUrl,novelTitle,chapterUrl,
                chapterName,chapterNumber,foundAt,locked,unlockedFromLocked) VALUES
                (1,'pkg','/book','Book','/noon','Noon',2,1,1,0),
                (1,'pkg','/book','Book','/noon','Dawn',1,2,1,0),
                (1,'pkg','/book','Book','/gone','Gone',3,3,1,0)""")
        }
        val db = open()
        val sql = SupportSyncSql(db.openHelper.readableDatabase)
        assertEquals(1L, sql.query("SELECT chapterId FROM reading_history") { it.long(0) }.single())
        assertEquals(1L, db.readingHistoryDao().getAll(false).first().single().chapterId)
        // Migration binds only the matching locked event. The old label stays unbound on disk.
        val stored = sql.query("SELECT chapterName,chapterId FROM library_updates ORDER BY foundAt DESC") {
            it.text(0) to it.long(1)
        }
        assertEquals(listOf("Gone" to null, "Dawn" to null, "Noon" to 2L), stored)
        val shown = db.libraryUpdateDao().getAll(false).first().map { it.chapterName to it.chapterId }
        assertEquals(listOf("Gone" to null, "Dawn" to 2L, "Noon" to 2L), shown)
        assertEquals(1, db.libraryUpdateDao().count(false, foundAfter = 1).first())
    }

    @Test fun rollbackAndRetryEachBoundary() {
        // A device harness can stop the process at a known step on a supplied copy.
        val pause = InstrumentationRegistry.getArguments().getString("pauseAt")
        if (pause != null) {
            open { if (it.name == pause) {
                File(context.cacheDir, "paused").writeText(it.name)
                Thread.sleep(60_000)
                error("Harness did not stop the test process")
            } }
            error("Unknown step")
        }
        for (fault in RecoveryStep.entries) {
            seed()
            val failure = runCatching { open { if (it == fault) throw IOException("interrupted") } }.exceptionOrNull()
            assertNotNull(fault.name, failure)
            checkRollback()
            assertEquals(fault >= RecoveryStep.PUBLISHED, file.exists())
            open()
            val rows = copy().novels.single().chapters
            assertEquals(listOf("Dawn", "Noon"), rows.map { it.name })
            assertEquals(1, rows[0].privateMark)
        }
    }

    @Test fun storageFullOrUnwritableKeepsTheOldDatabase() {
        seed()
        temp.mkdir()
        File(temp, "busy").writeText("busy")
        assertTrue(runCatching { open() }.isFailure)
        checkRollback()
        temp.deleteRecursively()
        val limit = RecoveryMigration({ file }, { db ->
            val pages = db.query("PRAGMA page_count").use { it.moveToFirst(); it.getInt(0) }
            db.query("PRAGMA max_page_count=$pages").use { it.moveToFirst(); check(it.getInt(0) == pages) }
            RecoverySnapshot(SupportSyncSql(db), emptyList(), 1, "test")
        })
        val db = Room.databaseBuilder(context, AppDatabase::class.java, name).addMigrations(limit, MIGRATION_45_46).build()
        val failure = runCatching { db.openHelper.writableDatabase }.exceptionOrNull()
        db.close()
        assertTrue(failure.toString(), generateSequence(failure) { it.cause }.any { it is android.database.sqlite.SQLiteFullException })
        checkRollback()
        assertEquals(2, copy().novels.single().chapters.size)
        open()
    }

    @Test fun returnedOrdinaryChapterReplacesItsOldHistoryLine() = runBlocking<Unit> {
        seed()
        val db = open()
        val sql = db.openHelper.writableDatabase
        val history = db.readingHistoryDao()
        val first = ReadingHistoryEntity(sourcePackage = "pkg", novelId = 1, novelUrl = "/book", novelTitle = "Book",
            chapterUrl = "/ordinary", chapterName = "Sunset", openedAt = 5, chapterId = 3)
        fun insert(id: Int) = sql.execSQL("""INSERT INTO chapters(id,novelId,url,name,uploadDate,chapterNumber,
            read,readProgress,readAnchorItemIndex,readAnchorItemOffset,downloadStatus,queueOrder,wordCount,locked)
            VALUES ($id,1,'/ordinary','Sunset',0,4,0,0,0,0,0,0,0,0)""")
        insert(3)
        history.refresh(first)
        val original = history.getAll(false).first().first().id
        sql.execSQL("DELETE FROM chapters WHERE id=3")
        insert(4)
        history.refresh(first.copy(chapterId = 4, openedAt = 6))
        val again = history.getAll(false).first().single { it.chapterUrl == "/ordinary" }
        assertEquals(original, again.id)
        assertEquals(4L, again.chapterId)
    }

    @Test fun perRowAccessAndEventsSurviveCollisions() = runBlocking<Unit> {
        seed()
        val db = open()
        val saved = RoomSavedChapterDao(db)
        val state = RoomReadingStateDao(db, saved)
        val a = state.forRow(1)
        val b = state.forRow(2)
        assertEquals("First", a.saved.read(key)?.content)
        assertEquals("Second", b.saved.read(key)?.content)
        assertNull(a.saved.read(key.copy(url = "/stale")))
        assertNull(a.saved.read(key.copy(novel = NovelKey(7, "/book"))))
        assertNull(state.forRow(3).state.read(key))
        val observation = requireNotNull(a.saved.readObserved(key).observation)
        assertTrue(a.saved.isObservationCurrent(observation))
        assertFalse(b.saved.isObservationCurrent(observation))

        val history = db.readingHistoryDao()
        val updates = db.libraryUpdateDao()
        val entry = ReadingHistoryEntity(sourcePackage = "pkg", novelId = 1, novelUrl = "/book", novelTitle = "Book",
            chapterUrl = "/gate", chapterName = "Dawn", openedAt = 2, chapterId = 1)
        history.refresh(entry)
        history.refresh(entry.copy(chapterName = "Noon", openedAt = 3, chapterId = 2))
        history.refresh(entry.copy(openedAt = 4))
        history.refresh(entry.copy(chapterUrl = "/stale", openedAt = 5))
        assertEquals(listOf(1L, 2L, null), history.getAll(false).first().map { it.chapterId })
        val news = LibraryUpdateEntity(novelId = 1, sourcePackage = "pkg", novelUrl = "/book", novelTitle = "Book",
            chapterUrl = "/gate", chapterName = "Dawn", foundAt = 2, chapterId = 1)
        updates.insertAll(listOf(news, news, news.copy(chapterName = "Noon", chapterId = 2), news.copy(chapterId = null)))
        assertEquals(2, updates.countBound(false, 0, true).first())
        assertEquals(0, updates.countBound(false, 2, false).first())
        assertEquals(1, history.moveBound(1, 2, "/gate", "/next"))
        assertEquals(1, updates.moveBound(1, 2, "/gate", "/next"))
        assertEquals(1, updates.countBound(false, 0, false).first())
        assertEquals("/gate", history.getAll(false).first().first().chapterUrl)
    }

    @Test fun storedEvidenceAndBodiesOutliveTheRowsAndStaySeparateFromQueuedValues() = runBlocking<Unit> {
        seed()
        val db = open()
        val dao = db.chapterProtectionDao()
        val old = dao.ledger(key.novel)
        assertEquals(Ledger(firstFiltered = true), old)
        val next = Ledger(mapOf("" to Fact(permanent = Reason.PLACEHOLDER),
            key.url to Fact(everLocked = true, doubted = true, verifying = true)), protectedBook = true, retry = true)
        dao.saveChanges(key.novel, old, next)
        assertEquals(next, dao.ledger(key.novel))
        val large = "字".repeat(800_000)
        for (id in 1L..2L) db.chapterDao().upsertContent(ChapterContentEntity(id, large, 2))
        val body = dao.keepBody(1, 1, key.url)
        assertEquals(body, dao.keepBody(1, 2, key.url))
        assertTrue(runCatching { dao.keepBody(1, 1, "/wrong") }.isFailure)
        db.withTransaction {
            val book = requireNotNull(db.novelDao().getById(1))
            val row = db.chapterDao().getChapterMetadataOnce(1).first { it.id == 1L }
            db.setAside(book, row, row.asStoredRow(), Reason.SHARED, 1)
        }
        val local = dao.reviewCopies(1).first().single()
        assertTrue(local.review().copy.place)
        dao.insert(local.copy(id = 0, itemKey = "edit", kind = "READ", account = "user", bodyId = null))
        db.openHelper.writableDatabase.execSQL("DELETE FROM chapters")
        assertEquals(large, dao.readBody(1, body)?.content)
        assertNull(dao.readBody(2, body))
        assertEquals(2_400_000L, dao.bodyBytes(1))
        assertEquals("edit", dao.items(99, "/book", "user").single().itemKey)
        dao.clearAccount("user")
        assertEquals(body, dao.items(99, "/book", null).single().bodyId)
        db.chapterDao().deleteAllDownloads(1)
        assertEquals(2_400_000L, dao.bodyBytes(1))
        assertEquals(body, dao.items(99, "/book", null).single().bodyId)
        assertTrue(dao.reviewCopies(1).first().single().review().copy.place)
        dao.clearBook(1)
        assertTrue(dao.items(99, "/book", null).isEmpty())
    }
}
