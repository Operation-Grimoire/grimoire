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
        "sync_state", "sync_outbox", "sync_novels", "sync_categories", "sync_chapter_states", "sync_resumes", "sync_changes",
        "sync_category_rows", "sync_hidden_lock", "sync_hidden_lock_outbox",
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
        }
        SYNC_SCHEMA_CALLBACK.onCreate(database.support)
        assertEquals(upgraded.schema(), database.schema())
        assertNull(database.roomAccepts())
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
        for (column in listOf("chapterTitle", "chapterNumber")) database.sql.execute("ALTER TABLE sync_chapter_states DROP COLUMN $column")
        database.sql.execute("INSERT INTO sync_chapter_states VALUES ('chp_1', 'nvl_1', '/c/1', 1, 9, NULL, NULL, 3, '9:0:dev_a', 1)")
        database.sql.execute("INSERT INTO sync_outbox (kind, record, edit, hlc) VALUES ('NOVEL', 'nvl_1', '{}', '9:0:dev_a')")
        database.sql.execute("INSERT INTO sync_state (id, account, deviceId, cursor, fullResync, generation) VALUES (1, 'owner', 'dev_a', 'c9', 0, 3)")
        val queued = database.rows("sync_outbox")

        MIGRATION_37_38.migrate(database.support)

        assertEquals(listOf("chp_1|nvl_1|/c/1|1|9|null|null|3|9:0:dev_a|1|null|null"), database.rows("sync_chapter_states"))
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
