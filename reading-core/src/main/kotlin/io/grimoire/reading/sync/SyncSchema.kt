package io.grimoire.reading.sync

/**
 * The tables of [SqlSyncStore]. A platform runs [statements] in the migration that
 * adds sync and when it creates a new database. They change nothing that exists.
 *
 * The SQL stays within SQLite 3.18, the oldest version the Android app runs on.
 */
object SyncSchema {
    /** Every table owned by [SqlSyncStore]. Cleared atomically by [SqlSyncStore.clear]. */
    val TABLES: List<String> = listOf(
        "sync_state",
        "sync_outbox",
        "sync_novels",
        "sync_categories",
        "sync_chapter_states",
    )

    val statements: List<String> = listOf(
        // One row: what the device remembers between syncs.
        """
        CREATE TABLE IF NOT EXISTS sync_state (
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
        """,
        // Edits waiting to be sent. AUTOINCREMENT: a position is never used twice.
        """
        CREATE TABLE IF NOT EXISTS sync_outbox (
            position INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
            kind TEXT NOT NULL,
            record TEXT NOT NULL,
            edit TEXT NOT NULL,
            hlc TEXT NOT NULL,
            notBefore TEXT,
            batch TEXT,
            rejection TEXT
        )
        """,
        "CREATE INDEX IF NOT EXISTS sync_outbox_record ON sync_outbox (kind, record, position)",
        "CREATE INDEX IF NOT EXISTS sync_outbox_sendable ON sync_outbox (rejection, position)",
        // Records as the service returned them, each under the generation it was confirmed in.
        """
        CREATE TABLE IF NOT EXISTS sync_novels (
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
            generation INTEGER NOT NULL
        )
        """,
        """
        CREATE TABLE IF NOT EXISTS sync_categories (
            id TEXT PRIMARY KEY NOT NULL,
            name TEXT NOT NULL,
            ordering INTEGER NOT NULL,
            hidden INTEGER NOT NULL,
            seq INTEGER NOT NULL,
            hlc TEXT NOT NULL,
            generation INTEGER NOT NULL
        )
        """,
        """
        CREATE TABLE IF NOT EXISTS sync_chapter_states (
            id TEXT PRIMARY KEY NOT NULL,
            novelId TEXT NOT NULL,
            chapterUrl TEXT NOT NULL,
            read INTEGER NOT NULL,
            firstReadAt INTEGER,
            progress REAL,
            anchor TEXT,
            seq INTEGER NOT NULL,
            hlc TEXT NOT NULL,
            generation INTEGER NOT NULL
        )
        """,
    ).map { it.trimIndent() }
}
