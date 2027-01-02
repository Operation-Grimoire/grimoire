package io.grimoire.app.data.sync

import io.grimoire.app.data.local.MIGRATION_44_45
import io.grimoire.app.data.local.MIGRATION_45_46
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.reading.resolveResume
import io.grimoire.app.data.reading.selectContinueChapter
import io.grimoire.reading.sync.ChapterBlock
import io.grimoire.reading.sync.ChapterBlockRow
import io.grimoire.reading.sync.ChapterProgress
import io.grimoire.reading.sync.Choice
import io.grimoire.reading.sync.EditResult
import io.grimoire.reading.sync.HiddenLock
import io.grimoire.reading.sync.HiddenPin
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.Membership
import io.grimoire.reading.sync.NovelSnapshot
import io.grimoire.reading.sync.PullResponse
import io.grimoire.reading.sync.PushResponse
import io.grimoire.reading.sync.ReadCause
import io.grimoire.reading.sync.ReadIntent
import io.grimoire.reading.sync.RecordKind
import io.grimoire.reading.sync.RecordRef
import io.grimoire.reading.sync.Rejection
import io.grimoire.reading.sync.SqlSyncStore
import io.grimoire.reading.sync.StampedEdit
import io.grimoire.reading.sync.SyncDevice
import io.grimoire.reading.sync.SyncEdit
import io.grimoire.reading.sync.SyncEngine
import io.grimoire.reading.sync.SyncFeatures
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.SyncRecords
import io.grimoire.reading.sync.SyncRemote
import io.grimoire.reading.sync.SyncSchema
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.util.Random

/**
 * Migration from Android database version 42 (reading-core 0.8.0) to version 43 (reading-core 0.9.0)
 * on a realistic populated database: library, places, Incognito marks, waiting/in-flight/refused edits,
 * hidden-categories lock, mid-sync full pull, interrupted migration, and repeatable full pull.
 */
class SyncV43MigrationTest {
    private fun settledV42(): LibraryDatabase = createV42Database().also { db ->
        seedRealisticV42Data(db)
        for (table in listOf("sync_outbox", "sync_hidden_lock_outbox", "sync_changes", "kept_places")) {
            db.sql.execute("DELETE FROM $table")
        }
        LibraryMirror().install(db.sql)
        db.sql.execute("DELETE FROM sync_changes")
    }

    @Test fun existingImportAndNewStoredNamesSurviveUpgradeAndCleanup() = runBlocking {
        for (version in listOf(42, 43)) {
            val db = if (version == 42) createV42Database() else LibraryDatabase(43).also {
                SYNC_SCHEMA_CALLBACK.onCreate(it.support)
                it.sql.execute("ALTER TABLE sync_chapter_states DROP COLUMN progressHlc")
                it.sql.execute("ALTER TABLE sync_chapter_states DROP COLUMN readingAt")
            }
            val root = java.nio.file.Files.createTempDirectory("editions").toFile()
            try {
                val store = io.grimoire.app.data.book.BookFileStore(root)
                val bytes = "Identical EPUB content".toByteArray()
                val imported = store.stage(bytes.inputStream())
                store.keep(imported)
                fun add(id: Long, source: Long, url: String) = db.sql.execute(
                    "INSERT INTO novels (id, sourceId, url, title, genres, status, favorite, lastUpdated, chapterSortOrder, " +
                        "lastReadAt, lastAccessedAt, readerTextAlign, notifyOnNewChapters, notifyOnNewLockedChapters, autoDownloadNewChapters) " +
                        "VALUES (?, ?, ?, 'Book', '', 0, 1, 0, 0, 0, 0, 0, 0, 0, 0)", listOf(id,source,url))
                add(1, 0, imported.novelUrl)
                if (version == 42) MIGRATION_42_43.migrate(db.support)
                MIGRATION_43_44.migrate(db.support)
                MIGRATION_44_45.migrate(db.support)
                MIGRATION_45_46.migrate(db.support)
                // Room does this before anything else gets the database.
                SYNC_SCHEMA_CALLBACK.onOpen(db.support)
                assertNull(db.roomAccepts())
                val names = (2L..3L).map { id ->
                    add(id, 17, "/book/$id")
                    val name = io.grimoire.app.data.book.newSourceFile()
                    store.keep(store.stage(bytes.inputStream()), name)
                    db.sql.execute("INSERT INTO novel_files(novelId,sha256,size,format,mediaType,autoUpload,storedAs) VALUES(?,?,?,'epub','application/epub+zip',0,?)",
                        listOf(id, imported.sha256, bytes.size.toLong(), name))
                    name
                }
                val orphan = io.grimoire.app.data.book.newSourceFile()
                store.keep(store.stage(bytes.inputStream()), orphan)
                val restart = io.grimoire.app.data.book.BookFileStore(root)
                restart.reclaim(db)
                assertNull(restart.original(orphan))
                assertEquals(2, names.distinct().size)
                for (key in names + imported.novelUrl) assertArrayEquals(bytes, restart.original(key)!!.readBytes())
            } finally { root.deleteRecursively() }
        }
    }

    @Test fun upgradingFrom42Or43KeepsTheUnreadTimeThroughTheNextLabel() = runBlocking {
        for (version in listOf(42, 43)) {
            val db = if (version == 42) settledV42().also {
                it.sql.execute("UPDATE sync_chapter_states SET read=0")
            } else LibraryDatabase(43).also {
                SYNC_SCHEMA_CALLBACK.onCreate(it.support)
                it.sql.execute("ALTER TABLE sync_chapter_states DROP COLUMN progressHlc")
                it.sql.execute("ALTER TABLE sync_chapter_states DROP COLUMN readingAt")
                it.sql.execute("INSERT INTO sync_state(id,account,deviceId,cursor,fullResync,generation) " +
                    "VALUES(1,'owner','here','c1.1.50',0,2)")
                it.sql.execute("INSERT INTO sync_chapter_states VALUES (?, ?, '/c/1', 0, NULL, NULL, NULL, 12, " +
                    "'1700000000000:2:$deviceId', 2, 'Ch 1', 1.0)", listOf(chapter1Id, novelId))
            }
            db.transaction {
                if (version == 42) MIGRATION_42_43.migrate(db.support)
                MIGRATION_43_44.migrate(db.support)
                MIGRATION_44_45.migrate(db.support)
                MIGRATION_45_46.migrate(db.support)
            }
            val records = SyncRecords(db.sql)
            assertEquals(stamp.wallMillis, records.lastUnreadAt(novelId))
            val chapter = checkNotNull(records.chapterState(chapter1Id))
            SqlSyncStore(db).transaction {
                val current = checkNotNull(state())
                if (version == 43) assertEquals("c1.1.50", current.cursor)
                put(chapter.copy(chapterNumber = 1.5, hlc = Hlc(stamp.wallMillis + 1000, 0, "other"), seq = 51),
                    current.generation)
            }
            assertEquals(stamp.wallMillis, records.lastUnreadAt(novelId))
            assertNull(db.roomAccepts())
        }
    }

    @Test fun upgradeRecognizesOfflineRemovalAndABaselineWithoutACursor() = runBlocking {
        val db = settledV42()
        db.sql.execute("UPDATE novels SET favorite = 0")
        db.sql.execute("UPDATE sync_state SET cursor = NULL, fullResync = 1")
        db.transaction { MIGRATION_42_43.migrate(db.support) }
        assertTrue(SqlSyncStore(db).transaction { checkNotNull(state()).pullFirst })
        assertEquals(listOf(novelId), db.sql.query("SELECT syncId FROM sync_removed_novels") { it.text(0)!! })
    }

    @Test fun aNovelRemovedOnBeta416TakesTheStoredFieldsOnReturn() = runBlocking {
        val db = settledV42()
        val sql = db.sql
        sql.execute("UPDATE novels SET favorite = 0")
        sql.execute("UPDATE sync_novels SET inLibrary = 0")
        sql.execute("DELETE FROM sync_changes")
        db.transaction { MIGRATION_42_43.migrate(db.support) }
        // Made when the app opens its database, before any sync.
        LockerMarks.install(sql)
        val store = SqlSyncStore(db, LibraryMirror())
        val other = Hlc(1_700_000_045_000L, 0, "dev_other")
        val chapter = SyncRecord.ChapterState(
            chapter2Id, novelId, "/c/2", false, progress = ChapterProgress(0.85), seq = 51, hlc = other,
        )
        val novel = SyncRecord.Novel(
            novelId, 17L, "/n/1", true, 2, NovelSnapshot("One"), categoryId = null, rating = 3, seq = 52, hlc = other,
        )
        store.transaction {
            val generation = checkNotNull(state()).generation
            put(chapter, generation)
            put(novel, generation)
        }
        val edits = store.transaction { queued(0, 100) }
        assertTrue(edits.none { it.edit is SyncEdit.PutNovel })
        val progress = sql.query("SELECT readProgress FROM chapters WHERE id = 2") { it.double(0)!! }.single()
        assertEquals(0.85, progress, 1e-5)
        val values = sql.query("SELECT userRating, categoryId, favorite FROM novels WHERE id = 1") {
            Triple(it.long(0), it.long(1), it.long(2))
        }.single()
        assertEquals(Triple(3L, null, 1L), values)
    }

    @Test fun aLegacyPrivatePlaceSurvivesTheUpgradePullUntilNormalReading() = runBlocking {
        val db = settledV42()
        val sql = db.sql
        sql.execute("INSERT INTO sync_incognito_progress(chapterId) VALUES(2)")
        db.transaction { MIGRATION_42_43.migrate(db.support) }
        val store = SqlSyncStore(db, LibraryMirror())
        val other = Hlc(1_700_000_045_000L, 0, "dev_other")
        val remote = SyncRecord.ChapterState(
            chapter2Id, novelId, "/c/2", false, progress = ChapterProgress(0.12), seq = 51, hlc = other,
        )
        store.transaction { put(remote, checkNotNull(state()).generation) }
        val here = sql.query("SELECT readProgress FROM chapters WHERE id = 2") { it.double(0)!! }.single()
        assertEquals(0.45, here, 1e-5)
        assertEquals(1, db.rows("sync_incognito_progress").size)
        assertEquals(remote, store.transaction { stored(remote.ref)?.record })
        sql.execute("UPDATE chapters SET readProgress = 0.70 WHERE id = 2")
        assertTrue(db.rows("sync_incognito_progress").isEmpty())
        val sent = store.transaction { queued(0, 100) }.mapNotNull { (it.edit as? SyncEdit.PutChapterState)?.progress }
        assertEquals(0.70, sent.single().fraction, 1e-5)
    }

    @Test fun migrationRenewsCaptureBeforeAHandMarkInIncognitoCanBeMissed() = runBlocking {
        val db = settledV42()
        val sql = db.sql
        val name = LibraryMirror.PREFIX + "chapter_read"
        // Beta 416 excluded hand marks while the switch was on.
        val old = LibraryMirror.TRIGGERS.getValue(name).replace(" BEGIN ", " AND NOT EXISTS (SELECT 1 FROM sync_incognito) BEGIN ")
        sql.execute("DROP TRIGGER $name")
        sql.execute("CREATE TRIGGER $name $old")
        db.transaction { MIGRATION_42_43.migrate(db.support) }
        db.transaction {
            SyncIncognito.set(sql, true)
            sql.execute("UPDATE chapters SET read = 1, firstReadAt = 1700000100000 WHERE id = 2")
            sql.execute("INSERT OR REPLACE INTO read_requests (chapterId, read, at) VALUES (2, 1, 1700000100000)")
            SyncIncognito.set(sql, false)
        }
        val notes = sql.query("SELECT localId FROM sync_changes WHERE kind = 'chapter' AND field = 'read'") { it.long(0) }
        assertEquals(listOf(2L), notes)
        val mirror = LibraryMirror()
        mirror.install(sql)
        val edits = SqlSyncStore(db, mirror).transaction { queued(0, 100) }
        val reads = edits.map { it.edit }.filterIsInstance<SyncEdit.PutChapterState>()
        assertEquals(1, reads.count { it.chapterUrl == "/c/2" && it.read?.read == true })
    }

    private val novelId = SyncIds.novelId(17L, "/n/1")
    private val chapter1Id = SyncIds.chapterId(novelId, "/c/1")
    private val chapter2Id = SyncIds.chapterId(novelId, "/c/2")
    private val categoryId = "cat_" + "a".repeat(26)
    private val deviceId = "dev_" + "d".repeat(26)
    private val stamp = Hlc(1_700_000_000_000L, 2, deviceId)

    /** Builds a real version 42 database with exact 0.8.0 sync tables (before 0.9.0 columns/tables). */
    private fun createV42Database(): LibraryDatabase {
        val db = LibraryDatabase(version = 42)
        db.sql.execute(
            """
            CREATE TABLE sync_state (
                id INTEGER PRIMARY KEY NOT NULL CHECK (id = 1),
                account TEXT NOT NULL,
                deviceId TEXT NOT NULL,
                cursor TEXT,
                fullResync INTEGER NOT NULL,
                generation INTEGER NOT NULL,
                floor TEXT,
                lastQueued TEXT,
                accepted TEXT,
                serverTime INTEGER,
                wallAtServerTime INTEGER
            )
            """.trimIndent(),
        )
        db.sql.execute(
            """
            CREATE TABLE sync_outbox (
                position INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                kind TEXT NOT NULL,
                record TEXT NOT NULL,
                edit TEXT NOT NULL,
                hlc TEXT NOT NULL,
                notBefore TEXT,
                batch TEXT,
                rejection TEXT
            )
            """.trimIndent(),
        )
        db.sql.execute("CREATE INDEX index_sync_outbox_record ON sync_outbox (kind, record, position)")
        db.sql.execute(
            """
            CREATE TABLE sync_novels (
                id TEXT PRIMARY KEY NOT NULL,
                sourceId INTEGER NOT NULL,
                url TEXT NOT NULL,
                inLibrary INTEGER NOT NULL,
                membershipRevision INTEGER NOT NULL,
                title TEXT,
                author TEXT,
                coverUrl TEXT,
                sourceName TEXT,
                overrides INTEGER NOT NULL,
                overrideTitle TEXT,
                overrideAuthor TEXT,
                categoryId TEXT,
                rating INTEGER,
                seq INTEGER NOT NULL,
                hlc TEXT NOT NULL,
                generation INTEGER NOT NULL,
                fileSha256 TEXT,
                fileSize INTEGER,
                fileFormat TEXT,
                fileMediaType TEXT,
                fileName TEXT
            )
            """.trimIndent(),
        )
        db.sql.execute(
            """
            CREATE TABLE sync_categories (
                id TEXT PRIMARY KEY NOT NULL,
                name TEXT NOT NULL,
                ordering INTEGER NOT NULL,
                hidden INTEGER NOT NULL,
                seq INTEGER NOT NULL,
                hlc TEXT NOT NULL,
                generation INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        db.sql.execute(
            """
            CREATE TABLE sync_chapter_states (
                id TEXT PRIMARY KEY NOT NULL,
                novelId TEXT NOT NULL,
                chapterUrl TEXT NOT NULL,
                read INTEGER NOT NULL,
                firstReadAt INTEGER,
                progress REAL,
                anchor TEXT,
                seq INTEGER NOT NULL,
                hlc TEXT NOT NULL,
                generation INTEGER NOT NULL,
                chapterTitle TEXT,
                chapterNumber REAL
            )
            """.trimIndent(),
        )
        db.sql.execute(
            """
            CREATE TABLE sync_resumes (
                id TEXT PRIMARY KEY NOT NULL,
                chapterId TEXT NOT NULL,
                anchor TEXT,
                seq INTEGER NOT NULL,
                hlc TEXT NOT NULL,
                generation INTEGER NOT NULL,
                chapterTitle TEXT,
                chapterNumber REAL
            )
            """.trimIndent(),
        )
        db.sql.execute(
            """
            CREATE TABLE sync_hidden_lock (
                id INTEGER PRIMARY KEY NOT NULL CHECK (id = 1),
                enabled INTEGER NOT NULL,
                pin TEXT,
                seq INTEGER NOT NULL,
                hlc TEXT NOT NULL
            )
            """.trimIndent(),
        )
        db.sql.execute(
            """
            CREATE TABLE sync_hidden_lock_outbox (
                id INTEGER PRIMARY KEY NOT NULL CHECK (id = 1),
                enabled INTEGER NOT NULL,
                pin TEXT,
                hlc TEXT NOT NULL,
                notBefore TEXT,
                batch TEXT,
                rejection TEXT
            )
            """.trimIndent(),
        )
        db.sql.execute(
            """
            CREATE TABLE sync_changes (
                id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                kind TEXT NOT NULL,
                localId INTEGER NOT NULL,
                field TEXT NOT NULL,
                at INTEGER NOT NULL,
                sourceId INTEGER,
                url TEXT
            )
            """.trimIndent(),
        )
        db.sql.execute(
            """
            CREATE TABLE sync_category_rows (
                localId INTEGER PRIMARY KEY NOT NULL,
                id TEXT NOT NULL UNIQUE
            )
            """.trimIndent(),
        )
        db.sql.execute(LibrarySyncSchema.OWNER)
        return db
    }

    private fun seedRealisticV42Data(db: LibraryDatabase, midFullResync: Boolean = false) {
        val sql = db.sql
        // Categories, novels, chapters, reading_history, reading_checkpoints, kept_places, read_requests (normal + Incognito).
        sql.execute("INSERT INTO categories (id, name, `order`, isDefault, isHidden) VALUES (2, 'Fantasy', 1, 0, 1)")
        sql.execute("INSERT INTO sync_category_rows (localId, id) VALUES (2, ?)", listOf(categoryId))
        sql.execute(
            "INSERT INTO novels (id, sourceId, url, title, author, genres, status, favorite, lastUpdated, chapterSortOrder, " +
                "categoryId, lastReadAt, lastAccessedAt, userRating, readerTextAlign, notifyOnNewChapters, notifyOnNewLockedChapters, " +
                "autoDownloadNewChapters, overrideTitle) " +
                "VALUES (1, 17, '/n/1', 'One', 'Author', 'Fantasy', 1, 1, 100, 0, 2, 1700000001000, 1700000002000, 9, 0, 1, 0, 0, 'My One')",
        )
        sql.execute(
            "INSERT INTO chapters (id, novelId, url, name, uploadDate, chapterNumber, read, readProgress, readAnchorItemIndex, " +
                "readAnchorItemOffset, downloadStatus, queueOrder, firstReadAt, wordCount, locked) VALUES " +
                "(1, 1, '/c/1', 'Ch 1', 0, 1.0, 1, 1.0, 0, 0, 0, 0, 1700000000000, 1200, 0), " +
                "(2, 1, '/c/2', 'Ch 2', 0, 2.0, 0, 0.45, 4, 12, 0, 0, NULL, 900, 0), " +
                "(3, 1, '/c/3', 'Ch 3', 0, 3.0, 1, 1.0, 0, 0, 0, 0, 1699000000000, 800, 0)",
        )
        sql.execute(
            "INSERT INTO reading_history (sourcePackage, novelId, novelUrl, novelTitle, chapterUrl, chapterName, chapterNumber, openedAt) " +
                "VALUES ('io.grimoire.ext', 1, '/n/1', 'One', '/c/2', 'Ch 2', 2.0, 1700000001000)",
        )
        sql.execute("INSERT INTO kept_places (chapterId, fraction, keptAt) VALUES (2, 0.80, 1700000000500)")
        sql.execute(
            "INSERT INTO read_requests (chapterId, read, at, onlyHere) VALUES " +
                "(1, 1, 1700000000000, 0), " +
                "(3, 1, 0, 2)", // Private Incognito mark!
        )
        sql.execute("INSERT INTO sync_owner (id, account) VALUES (1, 'owner')")

        // Stored sync records + state (optionally mid-full-pull!).
        val cursor = if (midFullResync) "c1.1.50.100" else "c1.1.50"
        val fullResyncFlag = if (midFullResync) 1L else 0L
        val gen = if (midFullResync) 3L else 2L
        sql.execute(
            "INSERT INTO sync_state (id, account, deviceId, cursor, fullResync, generation, floor, lastQueued, accepted, serverTime, wallAtServerTime) " +
                "VALUES (1, 'owner', ?, ?, ?, ?, '1700000000000:2:$deviceId', '1700000000005:0:$deviceId', '1700000000000:2:$deviceId', 1700000000000, 1700000000000)",
            listOf(deviceId, cursor, fullResyncFlag, gen),
        )
        sql.execute(
            "INSERT INTO sync_categories VALUES (?, 'Fantasy', 1, 1, 10, '1700000000000:1:$deviceId', ?)",
            listOf(categoryId, gen),
        )
        sql.execute(
            "INSERT INTO sync_novels (id, sourceId, url, inLibrary, membershipRevision, title, overrides, categoryId, rating, seq, hlc, generation) " +
                "VALUES (?, 17, '/n/1', 1, 1, 'One', 1, ?, 9, 11, '1700000000000:2:$deviceId', ?)",
            listOf(novelId, categoryId, gen),
        )
        sql.execute(
            "INSERT INTO sync_chapter_states VALUES (?, ?, '/c/1', 1, 1700000000000, 1.0, NULL, 12, '1700000000000:2:$deviceId', ?, 'Ch 1', 1.0)",
            listOf(chapter1Id, novelId, gen),
        )
        sql.execute(
            "INSERT INTO sync_resumes VALUES (?, ?, NULL, 13, '1700000000000:2:$deviceId', ?, 'Ch 2', 2.0)",
            listOf(novelId, chapter2Id, gen),
        )
        val pin = HiddenPin.hash("2468", ByteArray(16) { it.toByte() })
        val encodedPin = "${pin.algorithm}:${pin.iterations}:${pin.salt}:${pin.verifier}"
        sql.execute(
            "INSERT INTO sync_hidden_lock VALUES (1, 1, ?, 14, '1700000000000:2:$deviceId')",
            listOf(encodedPin),
        )
        sql.execute(
            "INSERT INTO sync_hidden_lock_outbox VALUES (1, 0, NULL, '1700000000006:0:$deviceId', '1700000000000:2:$deviceId', NULL, NULL)",
        )
        // Waiting edits in sync_outbox: 1 in-flight (batch != null), 1 unsent (batch == null), 1 rejected!
        val editInFlight = """{"format":1,"type":"chapter","id":"$chapter2Id","novel":"$novelId","url":"/c/2","progress":{"fraction":0.45}}"""
        val editUnsent = """{"format":1,"type":"novel","id":"$novelId","source":17,"url":"/n/1","rating":{"set":10}}"""
        val editRejected = """{"format":1,"type":"category","id":"$categoryId","order":5}"""
        sql.execute(
            "INSERT INTO sync_outbox (kind, record, edit, hlc, notBefore, batch, rejection) VALUES " +
                "('CHAPTER_STATE', ?, ?, '1700000000003:0:$deviceId', '1700000000000:2:$deviceId', 'tok-inflight', NULL), " +
                "('NOVEL', ?, ?, '1700000000004:0:$deviceId', '1700000000000:2:$deviceId', NULL, NULL), " +
                "('CATEGORY', ?, ?, '1700000000005:0:$deviceId', '1700000000000:2:$deviceId', NULL, 'QUOTA_EXCEEDED')",
            listOf(chapter2Id, editInFlight, novelId, editUnsent, categoryId, editRejected),
        )
        sql.execute(
            "INSERT INTO sync_changes (kind, localId, field, at, sourceId, url) VALUES ('chapter', 2, 'progress', 1700000000600, NULL, NULL)",
        )
    }

    @Test fun v42DatabaseWithLibraryPlacesWaitingEditsAndMidSyncUpgradesCleanlyAndIdempotently() = runBlocking {
        for (midSync in listOf(false, true)) {
            val db = createV42Database()
            seedRealisticV42Data(db, midFullResync = midSync)
            val libraryBefore = listOf("novels", "chapters", "categories", "reading_history", "kept_places", "read_requests", "sync_changes", "sync_category_rows", "sync_owner")
                .associateWith(db::rows)

            MIGRATION_42_43.migrate(db.support)

            // Room schema validation passes and all app/places/Incognito rows remain bit-for-bit identical.
            MIGRATION_43_44.migrate(db.support)
            MIGRATION_44_45.migrate(db.support)
            MIGRATION_45_46.migrate(db.support)
            assertNull(db.roomAccepts())
            for ((table, expected) in libraryBefore) {
                val upgraded = when (table) {
                    "read_requests" -> expected.map { "$it|null" }
                    "reading_history" -> expected.map { "$it|2" }
                    else -> expected
                }
                assertEquals("midSync=$midSync table=$table", upgraded, db.rows(table))
            }

            // New 0.9.0 tables and columns are present and existing sync_state + sync_outbox rows read cleanly via SqlSyncStore!
            val tableNames = db.schema().keys.map { it.removePrefix("table ") }
            assertTrue("sync_repos" in tableNames)
            assertTrue("sync_sources" in tableNames)
            assertTrue("sync_pending_reconcile" in tableNames)
            assertTrue("sync_mark_actions" in tableNames)
            assertTrue("sync_mark_action_chapters" in tableNames)
            assertTrue("sync_removed_novels" in tableNames)
            assertTrue("extension_pending" in tableNames)
            assertTrue("extension_origins" in tableNames)
            assertTrue("attempt" in SyncSchema.columns(db.sql, "extension_pending"))
            assertTrue("sync_removed_places" in tableNames)
            assertTrue("extensionsAccepted" in SyncSchema.columns(db.sql, "sync_state"))
            assertTrue("extensionsSeedInFlight" in SyncSchema.columns(db.sql, "sync_state"))
            assertTrue("extensionsSeedSuppressed" in SyncSchema.columns(db.sql, "sync_state"))
            assertTrue("previousCursor" in SyncSchema.columns(db.sql, "sync_state"))
            assertTrue("pullFirst" in SyncSchema.columns(db.sql, "sync_state"))
            assertTrue("scanDirty" in SyncSchema.columns(db.sql, "sync_state"))
            assertFalse("established" in SyncSchema.columns(db.sql, "sync_state"))
            assertTrue("queuedWallMillis" in SyncSchema.columns(db.sql, "sync_outbox"))
            assertTrue("requestEpoch" in SyncSchema.columns(db.sql, "sync_outbox"))
            assertTrue("unchangedIndices" in SyncSchema.columns(db.sql, "sync_outbox"))
            val store = SqlSyncStore(db)
            val state = checkNotNull(store.transaction { state() })
            assertEquals("owner", state.account)
            assertEquals(deviceId, state.deviceId)
            assertEquals(SyncFeatures(), state.features)
            assertFalse(state.extensionsSeeded)
            assertFalse(state.extensionsSeedInFlight)
            assertNull(state.extensionsAccepted)
            assertFalse(state.extensionsSeedSuppressed)
            // Upgrading from 42 triggers one full pull (cursor cleared, fullResync = true, generation bumped once)
            // while preserving the previous cursor's epoch and marking both settled and populated mid-scan
            // devices with pullFirst so waiting places look before pushing.
            assertNull(state.cursor)
            assertTrue(state.fullResync)
            assertEquals(if (midSync) "c1.1.50.100" else "c1.1.50", state.previousCursor)
            assertTrue(state.pullFirst)
            assertFalse(state.scanDirty)
            assertEquals(if (midSync) 4L else 3L, state.generation)

            // Stripped removed repo and uninstalled source store cleanly with nullable metadata columns!
            store.transaction {
                put(SyncRecord.Repo("rep_bowt24kcltoivpdkqkxubj5ho3", added = false, seq = 50, hlc = stamp), state.generation)
                put(SyncRecord.Source("1274264049194160859", "io.grimoire.extension.en.royalroad", installed = false, seq = 51, hlc = stamp), state.generation)
            }
            assertEquals(1, store.transaction { storedRepos() }.size)
            assertEquals(1, store.transaction { storedSources() }.size)

            val outbox = store.transaction { queued(0, 100) }
            assertEquals(3, outbox.size)
            assertEquals("tok-inflight", outbox[0].batch)
            assertFalse(outbox[0].fallback)
            assertEquals(0, outbox[0].batchStart)
            assertEquals(0, outbox[0].batchSize)
            assertTrue(outbox[0].edit is SyncEdit.PutChapterState)
            assertNull(outbox[1].batch)
            assertTrue(outbox[1].edit is SyncEdit.PutNovel)
            assertEquals(Rejection.QUOTA_EXCEEDED, outbox[2].rejection)
            assertNotNull(store.transaction { hiddenLock() })
            assertNotNull(store.transaction { pendingHiddenLock() })

            // Second run of MIGRATION_42_43 is completely idempotent (no schema diff, no extra generation bump).
            val schemaOnce = db.schema()
            val genOnce = state.generation
            MIGRATION_42_43.migrate(db.support)
            assertEquals(schemaOnce, db.schema())
            assertEquals(genOnce, store.transaction { state() }?.generation)
        }
    }

    @Test fun interruptedMigrationRollsBackAndRepeatsCleanlyAndOldQueuePushesAfterUpgrade() = runBlocking {
        val db = createV42Database()
        seedRealisticV42Data(db, midFullResync = true)
        val beforeOutbox = db.rows("sync_outbox")

        // Simulate an interrupted migration inside a transaction (Room wraps every Migration in a transaction).
        db.support.beginTransaction()
        try {
            MIGRATION_42_43.migrate(db.support)
            throw IllegalStateException("Simulated crash before migration commit")
        } catch (expected: IllegalStateException) {
            assertEquals("Simulated crash before migration commit", expected.message)
        } finally {
            db.support.endTransaction()
        }
        // Columns rolled back cleanly -> still at v42 shape!
        assertFalse("features" in SyncSchema.columns(db.sql, "sync_state"))
        assertTrue(SyncSchema.columns(db.sql, "sync_repos").isEmpty())
        assertTrue(SyncSchema.columns(db.sql, "sync_sources").isEmpty())
        val newTables = listOf(
            "sync_extension_outbox", "sync_extension_attempt", "sync_extension_answers", "sync_extension_tombstones",
            "extension_pending", "extension_origins", "sync_removed_novels", "sync_removed_places",
            "sync_pending_reconcile", "sync_mark_actions", "sync_mark_action_chapters",
        )
        for (table in newTables) assertTrue(table, SyncSchema.columns(db.sql, table).isEmpty())
        assertEquals(beforeOutbox, db.rows("sync_outbox"))

        // Re-running migration succeeds cleanly!
        db.support.beginTransaction()
        MIGRATION_42_43.migrate(db.support)
        db.support.setTransactionSuccessful()
        db.support.endTransaction()
        assertTrue("features" in SyncSchema.columns(db.sql, "sync_state"))
        assertTrue(SyncSchema.columns(db.sql, "sync_repos").isNotEmpty())
        assertTrue(SyncSchema.columns(db.sql, "sync_sources").isNotEmpty())
        for (table in newTables) assertTrue(table, SyncSchema.columns(db.sql, table).isNotEmpty())
        assertTrue(SyncSchema.columns(db.sql, "sync_state").containsAll(listOf("extensionsActive", "pullFirst")))
        MIGRATION_43_44.migrate(db.support)
        MIGRATION_44_45.migrate(db.support)
        MIGRATION_45_46.migrate(db.support)
        assertNull(db.roomAccepts())

        // Old queued edits push cleanly AND an interrupted full pull repeats safely to completion!
        val store = SqlSyncStore(db)
        var failPullOnce = true
        var seq = 100L
        val remote = object : SyncRemote {
            override suspend fun register(deviceId: String, device: SyncDevice) = Unit
            override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>): PushResponse {
                val results = edits.map { stamped ->
                    val rec: SyncRecord = when (val e = stamped.edit) {
                        is SyncEdit.PutChapterState -> SyncRecord.ChapterState(e.chapterId, e.novelId, e.chapterUrl, false, progress = e.progress, seq = ++seq, hlc = stamped.hlc)
                        is SyncEdit.PutNovel -> SyncRecord.Novel(e.novelId, e.sourceId, e.novelUrl, true, 1, rating = (e.rating as? Choice.Set)?.value, seq = ++seq, hlc = stamped.hlc)
                        else -> error("Unexpected $e")
                    }
                    EditResult.Accepted(EditResult.Outcome.APPLIED, rec)
                }
                return PushResponse(results, 1_700_000_010_000L, features = SyncFeatures(chapterMarks = true))
            }
            override suspend fun pull(deviceId: String, cursor: String?, limit: Int): PullResponse {
                if (failPullOnce) {
                    failPullOnce = false
                    throw IllegalStateException("Interrupted mid full pull")
                }
                val novelRec = SyncRecord.Novel(novelId, 17L, "/n/1", true, 1, NovelSnapshot("One"), categoryId = categoryId, rating = 10, seq = ++seq, hlc = stamp)
                return PullResponse(listOf(novelRec), "c1.1.$seq", upToDate = true, serverTime = 1_700_000_010_000L, features = SyncFeatures(chapterMarks = true))
            }
        }
        val engine = SyncEngine("owner", SyncDevice(SyncDevice.Platform.ANDROID, "0.9.0"), store, remote, { 1_700_000_010_000L }, Random(7))
        try {
            engine.sync()
            fail("Expected interrupted full pull")
        } catch (expected: IllegalStateException) {
            assertEquals("Interrupted mid full pull", expected.message)
        }
        // Full pull is still in progress after interruption.
        assertTrue(store.transaction { state() }!!.fullResync)
        // Repeating sync completes the full pull cleanly!
        val report = engine.sync()
        assertTrue(report.fullResync)
        val after = store.transaction { state() }!!
        assertFalse(after.fullResync)
        assertTrue(after.features.chapterMarks)
        // Only the pre-existing rejected edit remains in outbox; in-flight & unsent old edits settled cleanly!
        val remaining = store.transaction { queued(0, 100) }
        assertEquals(1, remaining.size)
        assertEquals(Rejection.QUOTA_EXCEEDED, remaining.single().rejection)
    }

    @Test fun downloadFrom416StillBelongsToForestAfterAnUpgradeAndPull() = runBlocking {
        val db = createV42Database()
        db.sql.execute(
            "INSERT INTO novels (id, sourceId, url, title, genres, status, favorite, lastUpdated, chapterSortOrder, " +
                "lastReadAt, lastAccessedAt, readerTextAlign, notifyOnNewChapters, notifyOnNewLockedChapters, autoDownloadNewChapters) " +
                "VALUES (1, 17, '/n/1', 'Book', '', 0, 1, 0, 0, 0, 0, 0, 0, 0, 0)",
        )
        db.sql.execute(
            "INSERT INTO chapters (id, novelId, url, name, uploadDate, chapterNumber, read, readProgress, readAnchorItemIndex, " +
                "readAnchorItemOffset, downloadStatus, queueOrder, firstReadAt, wordCount, locked) " +
                "VALUES (1, 1, '/n/1/0', 'Forest', 0, 1.0, 0, 0.25, 1, 8, 3, 0, NULL, 2, 0)",
        )
        db.sql.execute("INSERT INTO chapter_content(chapterId,content,contentVersion) VALUES(1,'Forest story',1)")
        MIGRATION_42_43.migrate(db.support)
        MIGRATION_43_44.migrate(db.support)
        MIGRATION_44_45.migrate(db.support)
        MIGRATION_45_46.migrate(db.support)
        assertNull(db.roomAccepts())
        val mirror = LibraryMirror()
        mirror.install(db.sql)
        val store = SqlSyncStore(db, mirror)
        store.transaction {
            saveState(io.grimoire.reading.sync.SyncState("owner", deviceId, cursor = "c1.1.1", fullResync = false))
            put(SyncRecord.Novel(novelId, 17, "/n/1", true, 1, seq = 1L, hlc = stamp), 1)
        }
        store.transaction {
            put(SyncRecord.ChapterState(SyncIds.chapterId(novelId, "/n/1/0"), novelId, "/n/1/0", true,
                progress = ChapterProgress(1.0), seq = 2L, hlc = stamp, chapterTitle = "Preface", chapterNumber = 1.0), 1)
        }
        assertEquals("Forest story", db.sql.query("SELECT content FROM chapter_content") { it.text(0) }.single())
        assertEquals("A different chapter displaced the old place", 0L to 0.25,
            db.sql.query("SELECT read, readProgress FROM chapters WHERE id=1") { it.long(0) to it.double(1) }.single())
    }

    @Test fun signedOutV42DatabaseUpgradesWithoutCreatingSyncStateAndKeepsPrivateMarks() {
        val db = createV42Database()
        db.sql.execute(
            "INSERT INTO novels (id, sourceId, url, title, genres, status, favorite, lastUpdated, chapterSortOrder, " +
                "lastReadAt, lastAccessedAt, readerTextAlign, notifyOnNewChapters, notifyOnNewLockedChapters, autoDownloadNewChapters) " +
                "VALUES (1, 17, '/n/1', 'One', '', 0, 1, 0, 0, 0, 0, 0, 0, 0, 0)",
        )
        db.sql.execute(
            "INSERT INTO chapters (id, novelId, url, name, uploadDate, chapterNumber, read, readProgress, readAnchorItemIndex, " +
                "readAnchorItemOffset, downloadStatus, queueOrder, firstReadAt, wordCount, locked) " +
                "VALUES (1, 1, '/c/1', 'Ch 1', 0, 1.0, 1, 1.0, 0, 0, 0, 0, 1699000000000, 100, 0)",
        )
        db.sql.execute("INSERT INTO read_requests (chapterId, read, at, onlyHere) VALUES (1, 1, 0, 2)")
        db.sql.execute("INSERT INTO sync_owner (id, account) VALUES (1, 'owner')")
        // Simulate a v42 database that had Incognito enabled before: legacy sync_private_mark trigger present.
        LibraryMirror.watchPrivately(db.sql)
        db.sql.execute(
            "CREATE TRIGGER sync_private_mark AFTER UPDATE OF read ON chapters BEGIN SELECT 1; END",
        )

        MIGRATION_42_43.migrate(db.support)

        MIGRATION_43_44.migrate(db.support)
        MIGRATION_44_45.migrate(db.support)
        MIGRATION_45_46.migrate(db.support)
        assertNull(db.roomAccepts())
        assertEquals(emptyList<String>(), db.rows("sync_state"))
        assertEquals(listOf("1|1|0|2|null"), db.rows("read_requests"))
        assertEquals(listOf("1|owner"), db.rows("sync_owner"))
        val privateTriggers = db.sql.query(
            "SELECT name FROM sqlite_master WHERE type = 'trigger' AND name LIKE 'sync_private_%' ORDER BY name",
        ) { it.text(0)!! }
        assertEquals(listOf("sync_private_mark_over", "sync_private_passed_over", "sync_private_place", "sync_private_place_over"), privateTriggers)
    }

    @Test fun migratedWaitingPlacePullsBeforePushingAndKeepsFurtherOffer() = runBlocking {
        val db = createV42Database()
        seedRealisticV42Data(db, midFullResync = false)
        // Leave only the unsent waiting place (0.45 on chapter 2) with no in-flight batch or prior offers.
        db.sql.execute("DELETE FROM sync_outbox WHERE record != ?", listOf(chapter2Id))
        db.sql.execute("UPDATE sync_outbox SET batch = NULL")
        db.sql.execute("DELETE FROM sync_hidden_lock_outbox")
        db.sql.execute("DELETE FROM sync_changes")
        db.sql.execute("DELETE FROM kept_places")
        val mirror = LibraryMirror()
        mirror.install(db.sql)
        db.sql.execute("DELETE FROM sync_changes")
        MIGRATION_42_43.migrate(db.support)

        val calls = ArrayList<String>()
        var held = SyncRecord.ChapterState(
            chapter2Id, novelId, "/c/2", read = false,
            progress = ChapterProgress(0.85), seq = 51, hlc = Hlc(1_700_000_000_001L, 0, "dev_other"),
        )
        val remote = object : SyncRemote {
            override suspend fun register(deviceId: String, device: SyncDevice) = Unit
            override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>): PushResponse {
                calls += "push"
                held = held.copy(
                    progress = (edits.single().edit as SyncEdit.PutChapterState).progress,
                    seq = 52,
                    hlc = edits.single().hlc,
                )
                return PushResponse(listOf(EditResult.Accepted(EditResult.Outcome.APPLIED, held)), 1_700_000_000_010L)
            }
            override suspend fun pull(deviceId: String, cursor: String?, limit: Int): PullResponse {
                calls += "pull"
                val novel = SyncRecord.Novel(novelId, 17L, "/n/1", true, 1, NovelSnapshot("One"), seq = 11, hlc = stamp)
                return PullResponse(listOf(novel, held), "c1.1.${held.seq}", true, 1_700_000_000_010L)
            }
        }
        val engine = SyncEngine(
            "owner", SyncDevice(SyncDevice.Platform.ANDROID, "0.9.0"),
            SqlSyncStore(db, mirror), remote, { 1_700_000_000_010L }, Random(7),
        )
        engine.sync()

        assertTrue("Upgrade pull must complete before pushing waiting place: $calls", calls.first() == "pull")
        assertTrue("Waiting place must still be pushed after pull: $calls", "push" in calls)
        assertTrue("Further 85% place must be preserved as a kept_places offer", db.rows("kept_places").isNotEmpty())
        assertEquals(0.85, db.sql.query("SELECT fraction FROM kept_places WHERE chapterId = 2") { it.double(0)!! }.single(), 1e-4)
    }

    @Test fun migratedInterruptedFullPullWithMirrorReconcilesLibraryOffersAndContinue() = runBlocking {
        val db = createV42Database()
        seedRealisticV42Data(db, midFullResync = false)
        // Add chapters 4..250 (1..3 are already seeded by seedRealisticV42Data) so the upgrade block pull spans two 200-row chunks.
        db.sql.execute("BEGIN")
        try {
            for (n in 4..250) {
                db.sql.execute(
                    "INSERT INTO chapters (id, novelId, url, name, uploadDate, chapterNumber, read, readProgress, " +
                        "readAnchorItemIndex, readAnchorItemOffset, downloadStatus, queueOrder, wordCount, locked) " +
                        "VALUES (?, 1, ?, ?, 0, ?, 0, 0.0, 0, 0, 0, 0, 0, 0)",
                    listOf(n.toLong(), "/c/$n", "Ch $n", n.toDouble()),
                )
            }
            db.sql.execute("COMMIT")
        } catch (t: Throwable) {
            db.sql.execute("ROLLBACK")
            throw t
        }
        db.sql.execute("DELETE FROM sync_outbox")
        db.sql.execute("DELETE FROM sync_hidden_lock_outbox")
        db.sql.execute("DELETE FROM sync_changes")
        db.sql.execute("DELETE FROM kept_places")
        val mirror = LibraryMirror()
        mirror.install(db.sql)
        db.sql.execute("DELETE FROM sync_changes")
        MIGRATION_42_43.migrate(db.support)

        MIGRATION_43_44.migrate(db.support)
        MIGRATION_44_45.migrate(db.support)
        MIGRATION_45_46.migrate(db.support)
        SYNC_SCHEMA_CALLBACK.onOpen(db.support)
        assertNull(db.roomAccepts())
        val ch205Id = SyncIds.chapterId(novelId, "/c/205")
        val novelRec = SyncRecord.Novel(novelId, 17L, "/n/1", true, 1, NovelSnapshot("One"), seq = 11, hlc = stamp)
        // First snapshot has chapters 1..250 read (ch 1..200 land in chunk 0); second snapshot after crash removes /c/10
        // (simulating an account restore to epoch 2), sets /c/4 to 0.72 progress, and sets resume to /c/205.
        var snapshotV2 = false
        val remote = object : SyncRemote {
            override suspend fun register(deviceId: String, device: SyncDevice) = Unit
            override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>): PushResponse =
                PushResponse(emptyList(), 1_700_000_010_000L, features = SyncFeatures(blocks = true))
            override suspend fun pull(deviceId: String, cursor: String?, limit: Int): PullResponse =
                pull(deviceId, cursor, limit, blocks = false)
            override suspend fun pull(deviceId: String, cursor: String?, limit: Int, blocks: Boolean): PullResponse {
                val epoch = if (snapshotV2) 2 else 1
                val blockRows = if (!snapshotV2) {
                    (1..250).map { ChapterBlockRow(chapterUrl = "/c/$it") }
                } else {
                    (1..250).filter { it != 10 }.map { n ->
                        ChapterBlockRow(
                            chapterUrl = "/c/$n",
                            read = if (n == 4 || n == 205) false else null,
                            progress = if (n == 4) ChapterProgress(0.72) else null,
                        )
                    }
                }
                val changes = mutableListOf<SyncRecord>(novelRec)
                if (snapshotV2) {
                    changes += SyncRecord.Resume(novelId, ch205Id, null, seq = 301, hlc = Hlc(1_700_000_005_000L, 0, "dev_other"))
                }
                return PullResponse(
                    changes = changes,
                    cursor = "c1.$epoch.301",
                    upToDate = true,
                    serverTime = 1_700_000_010_000L,
                    blocks = listOf(
                        ChapterBlock(novelId, seq = 300, read = true, hlc = Hlc(1_700_000_001_000L, 0, "dev_other"), chapters = blockRows),
                    ),
                    features = SyncFeatures(blocks = true),
                )
            }
        }

        // Crash right after chunk 0 commits (200 rows stored, cursor still null, scanDirty = true).
        var chunkCommits = 0
        val crashStore = object : io.grimoire.reading.sync.SyncStore {
            val inner = SqlSyncStore(db, mirror)
            override suspend fun <T> transaction(block: suspend io.grimoire.reading.sync.SyncTransaction.() -> T): T {
                if (chunkCommits == 1) {
                    chunkCommits++
                    throw IllegalStateException("Crash after chunk 0 commit")
                }
                val result = inner.transaction(block)
                val storedCount = db.sql.query("SELECT COUNT(*) FROM sync_chapter_states") { it.long(0)!! }.single()
                if (chunkCommits == 0 && storedCount >= 190L) chunkCommits = 1
                return result
            }
            override suspend fun clear() = inner.clear()
        }
        val engine1 = SyncEngine(
            "owner", SyncDevice(SyncDevice.Platform.ANDROID, "0.9.0"),
            crashStore, remote, { 1_700_000_010_000L }, Random(8),
        )
        try {
            engine1.sync()
            fail("Expected simulated crash after chunk 0")
        } catch (expected: IllegalStateException) {
            assertEquals("Crash after chunk 0 commit", expected.message)
        }
        assertEquals(1L, db.sql.query("SELECT read FROM chapters WHERE id = 10") { it.long(0)!! }.single())
        assertEquals(1L, db.sql.query("SELECT scanDirty FROM sync_state WHERE id = 1") { it.long(0)!! }.single())

        // Snapshot changes before restart (removing /c/10, setting /c/4 to 0.72 and resume to /c/205).
        // Give chapter 4 a local further place (0.90) before recovery so PlaceRule creates a kept_places offer when 0.72 arrives.
        db.sql.execute("UPDATE chapters SET readProgress = 0.90 WHERE id = 4")
        db.sql.execute("DELETE FROM sync_changes")
        snapshotV2 = true
        val engine2 = SyncEngine(
            "owner", SyncDevice(SyncDevice.Platform.ANDROID, "0.9.0"),
            SqlSyncStore(db, mirror), remote, { 1_700_000_010_000L }, Random(9),
        )
        engine2.sync()

        // Orphaned /c/10 from interrupted chunk 0 must be gone in BOTH sync_chapter_states and chapters!
        assertEquals(0L, db.sql.query("SELECT COUNT(*) FROM sync_chapter_states WHERE chapterUrl = '/c/10'") { it.long(0)!! }.single())
        assertEquals(0L, db.sql.query("SELECT read FROM chapters WHERE id = 10") { it.long(0)!! }.single())
        // /c/4 received 0.72 and kept a kept_places offer for 0.90!
        assertEquals(0.72, db.sql.query("SELECT readProgress FROM chapters WHERE id = 4") { it.double(0)!! }.single(), 1e-3)
        assertEquals(0.90, db.sql.query("SELECT fraction FROM kept_places WHERE chapterId = 4") { it.double(0)!! }.single(), 1e-3)
        // Continue target resolves to /c/205!
        val chapters = db.sql.query(
            "SELECT id, novelId, url, name, chapterNumber, read, readProgress, firstReadAt, locked FROM chapters WHERE novelId = 1",
        ) { r ->
            ChapterEntity(
                id = r.long(0)!!, novelId = r.long(1)!!, url = r.text(2)!!, name = r.text(3)!!,
                chapterNumber = r.double(4)!!.toFloat(), read = r.long(5)!! != 0L,
                readProgress = r.double(6)!!.toFloat(), firstReadAt = r.long(7), locked = r.long(8)!! != 0L,
            )
        }
        val storedResume = io.grimoire.reading.sync.SyncRecords(db.sql).resume(novelId)
        assertEquals(ch205Id, storedResume?.chapterId)
        val resolved = resolveResume(17L, "/n/1", chapters, null, null, storedResume)
        assertEquals("/c/205", selectContinueChapter(chapters, resolved)?.url)
        assertEquals(0L, db.sql.query("SELECT scanDirty FROM sync_state WHERE id = 1") { it.long(0)!! }.single())
    }

    @Test fun migratedMidScanWaitingPlacePullsBeforePushingAndKeepsFurtherOffer() = runBlocking {
        // An established v42 device interrupted mid-full-pull (cursor = c1.1.50.100, fullResync = 1,
        // populated sync baseline) keeps pullFirst = true after upgrade so
        // waiting places look before pushing.
        val db = createV42Database()
        seedRealisticV42Data(db, midFullResync = true)
        db.sql.execute("DELETE FROM sync_outbox WHERE record != ?", listOf(chapter2Id))
        db.sql.execute("UPDATE sync_outbox SET batch = NULL")
        db.sql.execute("DELETE FROM sync_hidden_lock_outbox")
        db.sql.execute("DELETE FROM sync_changes")
        db.sql.execute("DELETE FROM kept_places")
        val mirror = LibraryMirror()
        mirror.install(db.sql)
        db.sql.execute("DELETE FROM sync_changes")
        MIGRATION_42_43.migrate(db.support)

        val calls = ArrayList<String>()
        var held = SyncRecord.ChapterState(
            chapter2Id, novelId, "/c/2", false, progress = ChapterProgress(0.85),
            seq = 51, hlc = Hlc(1_700_000_000_001, 0, "dev_other"),
        )
        val remote = object : SyncRemote {
            override suspend fun register(deviceId: String, device: SyncDevice) = Unit
            override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>): PushResponse {
                calls += "push"
                held = held.copy(progress = (edits.single().edit as SyncEdit.PutChapterState).progress, seq = 52, hlc = edits.single().hlc)
                return PushResponse(listOf(EditResult.Accepted(EditResult.Outcome.APPLIED, held)), 1_700_000_000_010)
            }
            override suspend fun pull(deviceId: String, cursor: String?, limit: Int): PullResponse {
                calls += "pull"
                val novel = SyncRecord.Novel(novelId, 17L, "/n/1", true, 1, NovelSnapshot("One"), seq = 11, hlc = stamp)
                return PullResponse(listOf(novel, held), "c1.1.${held.seq}", true, 1_700_000_000_010)
            }
        }
        val engine = SyncEngine("owner", SyncDevice(SyncDevice.Platform.ANDROID, "1"), SqlSyncStore(db, mirror), remote, { 1_700_000_000_010L }, Random(7))
        engine.sync()
        assertEquals(listOf("pull", "push", "pull"), calls)
        assertTrue("85% offer must be kept when mid-scan v42 upgrades with waiting 45% place", db.rows("kept_places").isNotEmpty())

        // Contrast: a brand-new v42 install with null cursor and empty sync tables stays unestablished (pullFirst = false).
        val freshDb = createV42Database()
        freshDb.sql.execute(
            "INSERT INTO sync_state (id, account, deviceId, cursor, fullResync, generation) VALUES (1, 'owner', ?, NULL, 1, 1)",
            listOf(deviceId),
        )
        MIGRATION_42_43.migrate(freshDb.support)
        val freshState = SqlSyncStore(freshDb).transaction { checkNotNull(state()) }
        assertFalse(freshState.pullFirst)
    }
}
