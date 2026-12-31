package io.grimoire.app.data.sync

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.grimoire.app.data.local.AppDatabase
import io.grimoire.app.data.local.DOWNLOAD_SCHEMA_CALLBACK
import io.grimoire.app.data.local.MIGRATION_40_41
import io.grimoire.app.data.local.MIGRATION_41_42
import io.grimoire.app.data.local.entity.CategoryEntity
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.local.entity.UpdateIssueEntity
import io.grimoire.reading.sync.EditResult
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.Membership
import io.grimoire.reading.sync.NovelSnapshot
import io.grimoire.reading.sync.PullResponse
import io.grimoire.reading.sync.PushResponse
import io.grimoire.reading.sync.ReadCause
import io.grimoire.reading.sync.ReadIntent
import io.grimoire.reading.sync.Rejection
import io.grimoire.reading.sync.SqlSyncStore
import io.grimoire.reading.sync.StampedEdit
import io.grimoire.reading.sync.SyncDevice
import io.grimoire.reading.sync.SyncEdit
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.SyncRemote
import io.grimoire.reading.sync.SyncSession
import io.grimoire.reading.sync.SyncState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Sync's tables and its store on the app's real database: Room, on the device's SQLite. */
@RunWith(AndroidJUnit4::class)
class SyncStorageTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private var database: AppDatabase? = null

    /** The app's database as the app builds it, with the migrations a version 36 file needs. */
    private fun open(): AppDatabase = Room.databaseBuilder(context, AppDatabase::class.java, NAME)
        .addMigrations(MIGRATION_36_37, MIGRATION_37_38, MIGRATION_38_39, MIGRATION_39_40, MIGRATION_40_41, MIGRATION_41_42, MIGRATION_42_43, MIGRATION_43_44, io.grimoire.app.data.local.MIGRATION_44_45, io.grimoire.app.data.local.MIGRATION_45_46)
        .addCallback(DOWNLOAD_SCHEMA_CALLBACK)
        .addCallback(SYNC_SCHEMA_CALLBACK)
        .build()
        .also { database = it }

    @Before fun setup() {
        context.deleteDatabase(NAME)
    }

    @After fun cleanup() {
        database?.close()
        context.deleteDatabase(NAME)
    }

    /** Puts back the tables that version 41 changed. */
    private fun SQLiteDatabase.beforeVersion41() {
        // The fixture starts at the latest schema and has no events.
        io.grimoire.app.data.local.restoreOldEventTables(this)
        execSQL("DROP TABLE update_issues")
        execSQL(
            "CREATE TABLE update_issues (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, novelId INTEGER NOT NULL, " +
                "sourcePackage TEXT NOT NULL, novelUrl TEXT NOT NULL, novelTitle TEXT NOT NULL, severity INTEGER NOT NULL, " +
                "message TEXT NOT NULL, occurredAt INTEGER NOT NULL, " +
                "FOREIGN KEY(novelId) REFERENCES novels(id) ON UPDATE NO ACTION ON DELETE CASCADE)",
        )
        execSQL("CREATE UNIQUE INDEX index_update_issues_novelId ON update_issues (novelId)")
        execSQL(
            "CREATE TABLE task_log (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, type INTEGER NOT NULL, " +
                "completedAt INTEGER NOT NULL, success INTEGER NOT NULL, summary TEXT NOT NULL)",
        )
    }

    private fun AppDatabase.schema(prefix: String): List<String> =
        openHelper.readableDatabase.query("SELECT name FROM sqlite_master WHERE name LIKE '$prefix%' ORDER BY name").use { rows ->
            buildList { while (rows.moveToNext()) add(rows.getString(0)) }
        }

    private fun AppDatabase.count(table: String): Long =
        openHelper.readableDatabase.query("SELECT COUNT(*) FROM $table").use { it.moveToFirst(); it.getLong(0) }

    private suspend fun AppDatabase.library() =
        Triple(novelDao().getAll(), categoryDao().getAllOnce(), novelDao().getAll().flatMap { chapterDao().getChaptersOnce(it.id) })

    @Test fun theUpgradeFromTheVersionBeforeSyncKeepsTheLibrary() = runBlocking {
        var db = open()
        val category = db.categoryDao().upsert(CategoryEntity(name = "Fantasy", order = 2, isHidden = true))
        val novel = db.novelDao().upsert(
            NovelEntity(
                sourceId = SOURCE, url = "/n/1", title = "One", author = "Author", favorite = true, categoryId = category,
                userRating = 8, overrideTitle = "Mine", lastReadAt = 5, notifyOnNewChapters = true,
            ),
        )
        db.novelDao().upsert(NovelEntity(sourceId = SOURCE, url = "/n/2", title = "Two"))
        db.chapterDao().insertAll(
            listOf(
                ChapterEntity(novelId = novel, url = "/c/1", name = "Chapter 1", read = true, firstReadAt = T, readProgress = 1f),
                ChapterEntity(novelId = novel, url = "/c/2", name = "Chapter 2", wordCount = 900),
            ),
        )
        val library = db.library()
        val tables = db.schema("sync_")
        assertEquals(TABLES + INDEXES, tables.toSet())
        db.close()

        // The file as the version before sync left it: its version number, and no table of sync's.
        SQLiteDatabase.openDatabase(context.getDatabasePath(NAME).path, null, SQLiteDatabase.OPEN_READWRITE).use { old ->
            for (table in TABLES) old.execSQL("DROP TABLE $table")
            old.beforeVersion41()
            old.version = 36
        }

        db = open()
        assertEquals(library, db.library())
        assertEquals(46, db.openHelper.readableDatabase.version)
        assertEquals(tables, db.schema("sync_"))
        for (table in TABLES) assertEquals(table, 0L, db.count(table))
        // Nothing notes a change until sync is set up.
        assertEquals(emptyList<String>(), db.schema(LibraryMirror.PREFIX))
        db.novelDao().setLibraryMembership(SOURCE, "/n/2", true)
        assertEquals(0L, db.count("sync_changes"))
    }

    @Test fun labelsAndResumesComeToADatabaseThatSyncsWithoutThem() = runBlocking {
        var db = open()
        val tables = db.schema("sync_")
        db.close()

        // The file as version 37 left it, with a chapter read and an edit on its way.
        SQLiteDatabase.openDatabase(context.getDatabasePath(NAME).path, null, SQLiteDatabase.OPEN_READWRITE).use { old ->
            old.execSQL("DROP TABLE sync_resumes")
            old.execSQL("DROP TABLE sync_chapter_states")
            old.execSQL(
                "CREATE TABLE sync_chapter_states (id TEXT PRIMARY KEY NOT NULL, novelId TEXT NOT NULL, chapterUrl TEXT NOT NULL, " +
                    "read INTEGER NOT NULL, firstReadAt INTEGER, progress REAL, anchor TEXT, seq INTEGER NOT NULL, " +
                    "hlc TEXT NOT NULL, generation INTEGER NOT NULL)",
            )
            old.execSQL("INSERT INTO sync_chapter_states VALUES ('chp_1', 'nvl_1', '/c/1', 1, $T, NULL, NULL, 3, '$T:0:dev_a', 1)")
            old.execSQL("INSERT INTO sync_outbox (kind, record, edit, hlc) VALUES ('NOVEL', 'nvl_1', '{}', '$T:0:dev_a')")
            old.beforeVersion41()
            old.version = 37
        }

        db = open()
        assertEquals(46, db.openHelper.readableDatabase.version)
        assertEquals(tables, db.schema("sync_"))
        assertEquals(1L, db.count("sync_outbox"))
        assertEquals(1L, db.count("sync_chapter_states WHERE read = 1 AND firstReadAt = $T AND chapterTitle IS NULL AND chapterNumber IS NULL"))
        assertEquals(0L, db.count("sync_resumes"))
    }

    @Test fun updateProblemsFromTheVersionBeforeCountsStay() = runBlocking {
        var db = open()
        val novel = db.novelDao().upsert(NovelEntity(sourceId = SOURCE, url = "/n/1", title = "One", favorite = true))
        db.close()
        SQLiteDatabase.openDatabase(context.getDatabasePath(NAME).path, null, SQLiteDatabase.OPEN_READWRITE).use { old ->
            old.beforeVersion41()
            old.execSQL(
                "INSERT INTO update_issues (novelId, sourcePackage, novelUrl, novelTitle, severity, message, occurredAt) " +
                    "VALUES ($novel, 'pkg', '/n/1', 'One', 1, 'timed_out', $T)",
            )
            old.version = 40
        }

        db = open()
        assertEquals(46, db.openHelper.readableDatabase.version)
        val issue = db.updateIssueDao().getAll(excludeHidden = false).first().single()
        assertEquals(
            UpdateIssueEntity(
                id = issue.id, novelId = novel, sourcePackage = "pkg", novelUrl = "/n/1", novelTitle = "One",
                severity = 1, message = "timed_out", occurredAt = T, failures = 1, dismissed = false,
            ),
            issue,
        )
        assertEquals(emptyList<String>(), db.schema("task_log"))
    }

    @Test fun aSyncTransactionIsARoomTransaction() = runBlocking {
        val db = open()
        val sync = RoomSyncDatabase(db)
        try {
            sync.transaction { sql ->
                sql.execute("INSERT INTO categories (name, `order`, isDefault, isHidden) VALUES (?, ?, 0, ?)", listOf("Gone", 1L, 0L))
                throw IllegalStateException("stop")
            }
            fail("The failure was swallowed")
        } catch (expected: IllegalStateException) {
            assertEquals("stop", expected.message)
        }
        assertEquals(emptyList<CategoryEntity>(), db.categoryDao().getAllOnce())

        val read = sync.transaction { sql ->
            sql.execute(
                "INSERT INTO novels (sourceId, url, title, author, genres, status, favorite, lastUpdated, chapterSortOrder, " +
                    "lastReadAt, lastAccessedAt, rating, readerTextAlign, notifyOnNewChapters, notifyOnNewLockedChapters, " +
                    "autoDownloadNewChapters) VALUES (?, ?, ?, ?, '', 0, 1, 0, 0, 0, 0, ?, 0, 0, 0, 0)",
                listOf(SOURCE, "/n/1", "One", null, 4.5),
            )
            val id = sql.query("SELECT last_insert_rowid()") { it.long(0) }.single()
            sql.execute("UPDATE novels SET title = ? WHERE sourceId = ?", listOf("Renamed", SOURCE))
            val changed = sql.query("SELECT changes()") { it.long(0) }.single()
            sql.query("SELECT id, title, author, rating, userRating FROM novels WHERE url = ?", listOf("/n/1")) {
                listOf(it.long(0) == id, it.text(1), it.text(2), it.double(3), it.long(4), changed)
            }
        }
        assertEquals(listOf(listOf(true, "Renamed", null, 4.5, null, 1L)), read)
        assertEquals("Renamed", db.novelDao().getBySourceUrl(SOURCE, "/n/1")?.title)
    }

    @Test fun whatTheAppWritesIsQueuedAndWhatTheServiceSendsIsShown() = runBlocking {
        val db = open()
        val sync = RoomSyncDatabase(db)
        val mirror = LibraryMirror()
        val store = SqlSyncStore(sync, mirror)
        sync.transaction { mirror.install(it) }
        store.transaction { saveState(SyncState("owner", "dev_a")) }

        // Through the app's own DAOs.
        val novel = db.novelDao().upsert(NovelEntity(sourceId = SOURCE, url = "/n/1", title = "One", author = "Author"))
        db.chapterDao().insertAll((1..3).map { ChapterEntity(novelId = novel, url = "/c/$it", name = "Chapter $it", chapterNumber = it.toFloat()) })
        db.novelDao().setLibraryMembership(SOURCE, "/n/1", true)
        db.novelDao().upsert(db.novelDao().getById(novel)!!.copy(lastUpdated = 9))
        db.chapterDao().markAllBeforeRaw(novel, 2f, true)
        val novelId = SyncIds.novelId(SOURCE, "/n/1")
        val queued = store.transaction { queued(0, 100) }
        val firstRead = db.chapterDao().getChaptersOnce(novel).map { it.firstReadAt }
        assertEquals(
            listOf(
                SyncEdit.PutNovel(novelId, SOURCE, "/n/1", Membership(true, 0), NovelSnapshot("One", "Author")),
                chapter(novelId, 1).copy(read = ReadIntent(true, ReadCause.EXPLICIT), firstReadAt = firstRead[0]),
                chapter(novelId, 2).copy(read = ReadIntent(true, ReadCause.EXPLICIT), firstReadAt = firstRead[1]),
            ),
            queued.map { it.edit },
        )
        assertTrue(firstRead[0] != null && firstRead[2] == null)
        // The store reads its own writes back on the same connection.
        assertEquals(listOf(1L, 2L, 3L), queued.map { it.position })
        store.transaction {
            replace(queued[0].copy(batch = "token"))
            assertEquals("token", queued(0, 1).single().batch)
            dequeue(queued.map { it.position })
        }

        // A record from the service is in the app's tables, and Room tells whoever watches them.
        val favorites = db.novelDao().getFavorites()
        val started = CompletableDeferred<List<NovelEntity>>()
        val watching = async(Dispatchers.IO) {
            withTimeout(10_000) { favorites.onEach { started.complete(it) }.first { it.size == 2 } }
        }
        // The watcher has seen the library as it was before sync writes to it.
        assertEquals(listOf("One"), withTimeout(10_000) { started.await() }.map { it.title })
        val stamp = Hlc(T, 0, "dev_other")
        store.transaction {
            put(SyncRecord.Category("cat_one", "Fantasy", 3, true, 1, stamp), 1)
            put(
                SyncRecord.Novel(
                    SyncIds.novelId(SOURCE, "/n/2"), SOURCE, "/n/2", true, 1, NovelSnapshot("Two"), categoryId = "cat_one",
                    rating = 7, seq = 2, hlc = stamp,
                ),
                1,
            )
            put(SyncRecord.Novel(novelId, SOURCE, "/n/1", true, 1, seq = 3, hlc = stamp), 1)
            put(SyncRecord.ChapterState(SyncIds.chapterId(novelId, "/c/3"), novelId, "/c/3", true, T, seq = 4, hlc = stamp, chapterTitle = "Chapter 3"), 1)
        }
        assertEquals(listOf("One", "Two"), watching.await().map { it.title })
        val category = db.categoryDao().getAllOnce().single()
        assertEquals(CategoryEntity(category.id, "Fantasy", 3, isDefault = false, isHidden = true), category)
        val two = db.novelDao().getBySourceUrl(SOURCE, "/n/2")!!
        assertEquals(NovelEntity(two.id, SOURCE, "/n/2", "Two", favorite = true, categoryId = category.id, userRating = 7), two)
        assertEquals(listOf(true, true, true), db.chapterDao().getChaptersOnce(novel).map { it.read })
        assertEquals(T, db.chapterDao().getByUrl(novel, "/c/3")?.firstReadAt)
        // What sync wrote is not a change to send.
        assertEquals(emptyList<SyncEdit>(), store.transaction { queued(0, 100) }.map { it.edit })
        assertEquals(0L, db.count("sync_changes"))

        // A full pull returns only the first novel: the rest is taken back, and the rows stay.
        store.transaction {
            put(SyncRecord.Novel(novelId, SOURCE, "/n/1", true, 1, seq = 3, hlc = stamp), 2)
            removeOlderThan(2)
        }
        assertEquals(emptyList<CategoryEntity>(), db.categoryDao().getAllOnce())
        assertEquals(listOf("One"), db.novelDao().getFavorites().first().map { it.title })
        assertEquals(two.copy(favorite = false, categoryId = null), db.novelDao().getBySourceUrl(SOURCE, "/n/2"))
        assertEquals(listOf(true, true, false), db.chapterDao().getChaptersOnce(novel).map { it.read })
        assertEquals(null, db.chapterDao().getByUrl(novel, "/c/3")?.firstReadAt)
        assertEquals(emptyList<SyncEdit>(), store.transaction { queued(0, 100) }.map { it.edit })
        assertEquals(0L, db.count("sync_changes"))
    }

    /** The runner on the device's own clock and preferences, with a service that takes nothing. */
    @Test fun signingOutKeepsTheLibraryAndForgetsTheRest() = runBlocking {
        val db = open()
        db.novelDao().upsert(NovelEntity(sourceId = SOURCE, url = "/n/1", title = "One", favorite = true))
        val preferences = context.getSharedPreferences("sync-storage-test", Context.MODE_PRIVATE)
        val anchors = PreferencesAnchorStore(preferences)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val remote = object : SyncRemote {
            override suspend fun register(deviceId: String, device: SyncDevice) = Unit
            override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>) =
                PushResponse(edits.map { EditResult.Rejected(Rejection.OTHER) }, T)
            override suspend fun pull(deviceId: String, cursor: String?, limit: Int) = PullResponse(emptyList(), "c", true, T)
        }
        val clock = AndroidSyncClock(context)
        val runner = SyncRunner(
            RoomSyncDatabase(db), scope, SyncDevice(SyncDevice.Platform.ANDROID, "1"), { remote }, clock = clock, anchors = anchors,
        )
        try {
            runner.start(SyncConnection(SyncSession("first", "https://sync.test") { "token" }))
            withTimeout(10_000) { runner.status.first { it is SyncStatus.Synced } }
            assertEquals(1L, db.count("sync_outbox"))
            runner.stop()
            // The boot count of this device, read by another clock than the runner's.
            assertTrue(clock.generation() > 0)
            assertEquals(AndroidSyncClock(context).generation(), anchors.load()?.generation)
            assertEquals(T, anchors.load()?.serverTime)

            val library = db.library()
            runner.leave()
            assertEquals(library, db.library())
            assertEquals(null, anchors.load())
            for (table in TABLES) assertEquals(table, 0L, db.count(table))
            assertEquals(emptyList<String>(), db.schema(LibraryMirror.PREFIX))
            try {
                runner.start(SyncConnection(SyncSession("second", "https://sync.test") { "token" }))
                fail("Took another account's library unasked")
            } catch (_: LibraryOwnerException) {
            }
        } finally {
            scope.cancel()
            preferences.edit().clear().commit()
        }
    }

    private fun chapter(novelId: String, c: Int) = SyncEdit.PutChapterState(
        SyncIds.chapterId(novelId, "/c/$c"), novelId, "/c/$c", chapterTitle = "Chapter $c", chapterNumber = c.toDouble(),
    )

    private companion object {
        const val NAME = "sync-storage-test.db"
        const val SOURCE = 17L
        const val T = 1_700_000_000_000L
        val INDEXES = setOf("sync_outbox_record", "sync_outbox_sendable", "sync_extension_record", "sync_extension_batch")
        val TABLES = setOf(
            "sync_state", "sync_outbox", "sync_novels", "sync_categories", "sync_chapter_states", "sync_resumes",
            "sync_repos", "sync_sources", "sync_changes",
            "sync_category_rows", "sync_hidden_lock", "sync_hidden_lock_outbox",
            "sync_removed_novels", "sync_removed_places", "sync_pending_reconcile",
            "sync_mark_actions", "sync_mark_action_chapters",
            "sync_extension_answers", "sync_extension_attempt",
            "sync_extension_outbox", "sync_extension_tombstones",
        )
    }
}
