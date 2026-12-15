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
        "sync_state", "sync_outbox", "sync_novels", "sync_categories", "sync_chapter_states", "sync_changes", "sync_category_rows",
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
        val upgraded = LibraryDatabase().also { MIGRATION_36_37.migrate(it.support) }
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

    @Test fun theStoresTablesAreAllThere() {
        MIGRATION_36_37.migrate(database.support)
        // Each statement of the store's schema made its table or index.
        val made = database.schema().values.filterNotNull().map { it.replace(" IF NOT EXISTS", "") }.toSet()
        for (statement in SyncSchema.statements) assertTrue(statement, statement.replace(" IF NOT EXISTS", "") in made)
    }
}
