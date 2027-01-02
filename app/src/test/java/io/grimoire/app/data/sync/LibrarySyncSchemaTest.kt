package io.grimoire.app.data.sync

import io.grimoire.reading.sync.SyncSchema
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The migration that adds sync, on the tables Room makes for the app. */
class LibrarySyncSchemaTest {
    private val database = LibraryDatabase()
    private val added = setOf(
        "sync_state", "sync_outbox", "sync_novels", "sync_categories", "sync_chapter_states", "sync_resumes",
        "sync_repos", "sync_sources", "sync_changes",
        "sync_extension_outbox", "sync_extension_attempt", "sync_extension_answers", "sync_extension_tombstones",
        "extension_pending", "extension_origins",
        "sync_category_rows", "sync_hidden_lock", "sync_hidden_lock_outbox",
        "sync_pending_reconcile", "sync_mark_actions", "sync_mark_action_chapters", "sync_removed_novels", "sync_removed_places",
    )

    private fun tables(schema: Map<String, String?>) =
        schema.keys.filter { it.startsWith("table ") && !it.startsWith("table sqlite_") }.map { it.removePrefix("table ") }

    @Test fun theDatabaseIsTheOneRoomExpects() {
        assertNull(database.roomAccepts())
        assertTrue(tables(database.schema()).containsAll(listOf("novels", "chapters", "categories")))
    }

    @Test fun theMigrationAddsTablesAndTouchesNothingElse() {
        database.sql.execute("INSERT INTO categories (name, `order`, isDefault, isHidden) VALUES ('Fantasy', 3, 0, 1)")
        database.sql.execute(
            "INSERT INTO novels (sourceId, url, title, genres, status, favorite, lastUpdated, chapterSortOrder, categoryId, " +
                "lastReadAt, lastAccessedAt, userRating, readerTextAlign, notifyOnNewChapters, notifyOnNewLockedChapters, " +
                "autoDownloadNewChapters, overrideTitle) VALUES (17, '/n/1', 'One', 'a,b', 1, 1, 5, 2, 2, 6, 7, 8, 1, 1, 0, 1, 'Mine')",
        )
        database.sql.execute(
            "INSERT INTO chapters (novelId, url, name, uploadDate, chapterNumber, read, readProgress, readAnchorItemIndex, " +
                "readAnchorItemOffset, downloadStatus, queueOrder, firstReadAt, wordCount, locked) " +
                "VALUES (1, '/c/1', 'Chapter', 9, 1.5, 1, 0.25, 3, 4, 0, 0, 1700000000000, 120, 0)",
        )
        database.sql.execute("INSERT INTO reading_states (chapterId, state) VALUES (1, 'state')")
        val schema = database.schema()
        val rows = tables(schema).associateWith(database::rows)

        MIGRATION_36_37.migrate(database.support)

        val migrated = database.schema()
        assertEquals(schema, migrated.filterKeys { it in schema })
        assertEquals(added, (tables(migrated) - tables(schema).toSet()).toSet())
        assertEquals(rows, tables(schema).associateWith(database::rows))
        for (table in added) assertEquals(emptyList<String>(), database.rows(table))
        // Nothing notes a change until sync is set up.
        assertTrue(migrated.keys.none { it.startsWith("trigger sync_") })
        assertNull(database.roomAccepts())
    }

    @Test fun aNewInstallGetsTheTablesTheMigrationAdds() {
        val upgraded = LibraryDatabase().also { 
            MIGRATION_36_37.migrate(it.support)
            MIGRATION_37_38.migrate(it.support)
            MIGRATION_38_39.migrate(it.support)
            MIGRATION_39_40.migrate(it.support)
            MIGRATION_42_43.migrate(it.support)
            MIGRATION_43_44.migrate(it.support)
            SYNC_SCHEMA_CALLBACK.onOpen(it.support)
        }
        SYNC_SCHEMA_CALLBACK.onCreate(database.support)
        assertEquals(upgraded.schema(), database.schema())
        assertNull(database.roomAccepts())
    }

    @Test fun openingAnExisting46AddsThePlaceStampOnceWithoutChangingTheBaseline() {
        SYNC_SCHEMA_CALLBACK.onCreate(database.support)
        database.sql.execute("ALTER TABLE sync_chapter_states DROP COLUMN progressHlc")
        database.sql.execute("INSERT INTO sync_chapter_states(id,novelId,chapterUrl,read,progress,seq,hlc,generation) " +
            "VALUES('chapter','novel','/1',0,0.1,3,'9:0:dev_a',1)")
        repeat(2) { SYNC_SCHEMA_CALLBACK.onOpen(database.support) }
        assertEquals(listOf("9:0:dev_a"), database.sql.query(
            "SELECT hlc FROM sync_chapter_states WHERE progressHlc IS NULL AND progress=0.1",
        ) { it.text(0) })
    }

    @Test fun theMigrationCanRunAgain() {
        MIGRATION_36_37.migrate(database.support)
        val once = database.schema()
        MIGRATION_36_37.migrate(database.support)
        assertEquals(once, database.schema())
    }

    @Test fun labelsAndResumesComeToADatabaseThatSyncsWithoutThem() {
        MIGRATION_36_37.migrate(database.support)
        // As version 37 had it, with a chapter read and an edit on its way.
        database.sql.execute("DROP TABLE sync_resumes")
        for (column in listOf("chapterTitle", "chapterNumber", "readingAt", "progressHlc")) database.sql.execute("ALTER TABLE sync_chapter_states DROP COLUMN $column")
        database.sql.execute("INSERT INTO sync_chapter_states VALUES ('chp_1', 'nvl_1', '/c/1', 1, 9, NULL, NULL, 3, '9:0:dev_a', 1)")
        database.sql.execute("INSERT INTO sync_outbox (kind, record, edit, hlc) VALUES ('NOVEL', 'nvl_1', '{}', '9:0:dev_a')")
        database.sql.execute("INSERT INTO sync_state (id, account, deviceId, cursor, fullResync, generation) VALUES (1, 'owner', 'dev_a', 'c9', 0, 3)")
        val queued = database.rows("sync_outbox")

        MIGRATION_37_38.migrate(database.support)

        assertEquals(listOf("chp_1|nvl_1|/c/1|1|9|null|null|3|9:0:dev_a|1|null|null|null|null"), database.rows("sync_chapter_states"))
        assertEquals(queued, database.rows("sync_outbox"))
        assertEquals(emptyList<String>(), database.rows("sync_resumes"))
        // The resumes and labels the account already has come with a full pull, before anything fills their place.
        assertEquals(listOf("null|1|4"), database.sql.query("SELECT cursor, fullResync, generation FROM sync_state") { "${it.text(0)}|${it.long(1)}|${it.long(2)}" })
        val once = database.schema()
        MIGRATION_37_38.migrate(database.support)
        assertEquals(once, database.schema())
        assertNull(database.roomAccepts())
    }

    @Test fun theLockComesToADatabaseThatSyncsWithoutIt() {
        MIGRATION_36_37.migrate(database.support)
        MIGRATION_37_38.migrate(database.support)
        // As version 38 had it: signed in, a category synced, an edit on its way.
        database.sql.execute("DROP TABLE sync_hidden_lock")
        database.sql.execute("DROP TABLE sync_hidden_lock_outbox")
        database.sql.execute("INSERT INTO sync_categories VALUES ('cat_1', 'Secret', 0, 1, 3, '9:0:dev_a', 1)")
        database.sql.execute("INSERT INTO sync_outbox (kind, record, edit, hlc) VALUES ('NOVEL', 'nvl_1', '{}', '9:0:dev_a')")
        database.sql.execute("INSERT INTO sync_state (id, account, deviceId, cursor, fullResync, generation) VALUES (1, 'owner', 'dev_a', 'c9', 0, 3)")
        val queued = database.rows("sync_outbox")
        val categories = database.rows("sync_categories")

        MIGRATION_38_39.migrate(database.support)

        assertEquals(queued, database.rows("sync_outbox"))
        assertEquals(categories, database.rows("sync_categories"))
        assertEquals(emptyList<String>(), database.rows("sync_hidden_lock"))
        assertEquals(emptyList<String>(), database.rows("sync_hidden_lock_outbox"))
        // A lock another device set is behind the cursor: a full pull brings it.
        assertEquals(listOf("null|1|4"), database.sql.query("SELECT cursor, fullResync, generation FROM sync_state") { "${it.text(0)}|${it.long(1)}|${it.long(2)}" })
        val once = database.schema()
        MIGRATION_38_39.migrate(database.support)
        assertEquals(once, database.schema())
        assertEquals(listOf("null|1|4"), database.sql.query("SELECT cursor, fullResync, generation FROM sync_state") { "${it.text(0)}|${it.long(1)}|${it.long(2)}" })
        assertNull(database.roomAccepts())
    }

    @Test fun bookLockerFilesComeToADatabaseThatSyncsWithoutThem() {
        MIGRATION_36_37.migrate(database.support)
        // As version 39 had it: signed in, a novel synced, an edit on its way.
        for (column in listOf("fileSha256", "fileSize", "fileFormat", "fileMediaType", "fileName")) {
            database.sql.execute("ALTER TABLE sync_novels DROP COLUMN $column")
        }
        database.sql.execute(
            "INSERT INTO sync_novels (id, sourceId, url, inLibrary, membershipRevision, overrides, seq, hlc, generation) " +
                "VALUES ('nvl_1', 17, '/n/1', 1, 1, 0, 3, '9:0:dev_a', 1)",
        )
        database.sql.execute("INSERT INTO sync_outbox (kind, record, edit, hlc) VALUES ('NOVEL', 'nvl_1', '{}', '9:0:dev_a')")
        database.sql.execute("INSERT INTO sync_state (id, account, deviceId, cursor, fullResync, generation) VALUES (1, 'owner', 'dev_a', 'c9', 0, 3)")
        val queued = database.rows("sync_outbox")
        val novels = database.rows("sync_novels")

        MIGRATION_39_40.migrate(database.support)

        assertEquals(queued, database.rows("sync_outbox"))
        // The row stays, with no file.
        assertEquals(novels.map { "$it|null|null|null|null|null" }, database.rows("sync_novels"))
        // Files other devices kept are behind the cursor: a full pull brings them.
        assertEquals(listOf("null|1|4"), database.sql.query("SELECT cursor, fullResync, generation FROM sync_state") { "${it.text(0)}|${it.long(1)}|${it.long(2)}" })
        val once = database.schema()
        MIGRATION_39_40.migrate(database.support)
        assertEquals(once, database.schema())
        assertEquals(listOf("null|1|4"), database.sql.query("SELECT cursor, fullResync, generation FROM sync_state") { "${it.text(0)}|${it.long(1)}|${it.long(2)}" })
        assertNull(database.roomAccepts())
    }

    @Test fun aBookAnOlderVersionPulledUnderTheServicesLocalSourceBecomesTheLocalBook() {
        MIGRATION_36_37.migrate(database.support)
        val a = "epub:sha256:" + "a".repeat(64)
        val b = "txt:sha256:" + "b".repeat(64)
        fun novel(sourceId: Long, url: String, favorite: Int) = database.sql.execute(
            "INSERT INTO novels (sourceId, url, title, genres, status, favorite, lastUpdated, chapterSortOrder, " +
                "lastReadAt, lastAccessedAt, readerTextAlign, notifyOnNewChapters, notifyOnNewLockedChapters, " +
                "autoDownloadNewChapters) VALUES ($sourceId, '$url', 'Book', '', 0, $favorite, 0, 0, 0, 0, 0, 0, 0, 0)",
        )
        novel(0, a, 1) // 1: imported here
        novel(-1, a, 1) // 2: the same book, as a version before 40 pulled it
        novel(-1, b, 1) // 3: a book only pulled
        novel(-1, "/n/odd", 0) // 4: not a local book's key: left alone
        database.sql.execute(
            "INSERT INTO chapters (novelId, url, name, uploadDate, chapterNumber, read, readProgress, readAnchorItemIndex, " +
                "readAnchorItemOffset, downloadStatus, queueOrder, wordCount, locked) " +
                "VALUES (2, '$a/x', 'Stray', 0, 1, 1, 0, 0, 0, 0, 0, 0, 0), (1, '$a/x', 'Mine', 0, 1, 1, 0, 0, 0, 0, 0, 0, 0)",
        )
        database.sql.execute("INSERT INTO reading_states (chapterId, state) VALUES (1, 'stray'), (2, 'mine')")
        database.sql.execute(
            "INSERT INTO sync_changes (kind, localId, field, at, sourceId, url) VALUES ('novel', 2, 'left', 1, -1, '$a'), " +
                "('novel', 2, 'membership', 1, NULL, NULL), " +
                "('novel', 3, 'left', 1, -1, '$b'), " +
                "('novel', 4, 'left', 1, -1, '/n/odd'), " +
                "('novel', 1, 'entered', 1, NULL, NULL)",
        )
        // Simulate an already-syncing pre-40 database with capture triggers installed.
        database.sql.execute(LibraryMirror.INCOGNITO_TABLE)
        database.sql.execute("CREATE TABLE IF NOT EXISTS ${LibraryMirror.INCOGNITO_PROGRESS} (chapterId INTEGER PRIMARY KEY NOT NULL)")
        LibraryMirror.TRIGGERS.forEach { (name, body) -> database.sql.execute("CREATE TRIGGER IF NOT EXISTS $name $body") }

        MIGRATION_39_40.migrate(database.support)

        assertEquals(
            listOf("1|0|$a", "3|0|$b", "4|-1|/n/odd"),
            database.sql.query("SELECT id, sourceId, url FROM novels ORDER BY id") { "${it.long(0)}|${it.long(1)}|${it.text(2)}" },
        )
        assertEquals(listOf("2|1|Mine"), database.sql.query("SELECT id, novelId, name FROM chapters") { "${it.long(0)}|${it.long(1)}|${it.text(2)}" })
        assertEquals(listOf("2|mine"), database.sql.query("SELECT chapterId, state FROM reading_states") { "${it.long(0)}|${it.text(1)}" })
        // Stray notes for both duplicate and pulled-only canonical local books (plus anything triggers emitted) are dropped;
        // the user's own note and unrelated non-canonical rows stay.
        assertEquals(
            listOf("1|entered", "4|left"),
            database.sql.query("SELECT localId, field FROM sync_changes ORDER BY localId") { "${it.long(0)}|${it.text(1)}" },
        )
        assertNull(database.roomAccepts())
    }

    @Test fun aSignedOutDatabaseGainsTheLockAndStaysSignedOut() {
        MIGRATION_36_37.migrate(database.support)
        MIGRATION_37_38.migrate(database.support)
        database.sql.execute("DROP TABLE sync_hidden_lock")
        database.sql.execute("DROP TABLE sync_hidden_lock_outbox")
        MIGRATION_38_39.migrate(database.support)
        assertEquals(emptyList<String>(), database.rows("sync_state"))
        assertTrue("sync_hidden_lock" in tables(database.schema()))
    }

    @Test fun theStoresTablesAreAllThere() {
        MIGRATION_36_37.migrate(database.support)
        // Each statement of the store's schema made its table or index.
        val made = database.schema().values.filterNotNull().map { it.replace(" IF NOT EXISTS", "") }.toSet()
        for (statement in SyncSchema.statements) assertTrue(statement, statement.replace(" IF NOT EXISTS", "") in made)
    }
}
