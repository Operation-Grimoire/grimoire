package io.grimoire.reading.sync

/**
 * The tables of [SqlSyncStore]. A platform runs [statements] in the migration that
 * adds sync and when it creates a new database. They change nothing that exists. A
 * database an older version made needs [upgrade] too.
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
        "sync_resumes",
        "sync_hidden_lock",
        "sync_hidden_lock_outbox",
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
            generation INTEGER NOT NULL,
            fileSha256 TEXT,
            fileSize INTEGER,
            fileFormat TEXT,
            fileMediaType TEXT,
            fileName TEXT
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
            generation INTEGER NOT NULL,
            chapterTitle TEXT,
            chapterNumber REAL
        )
        """,
        // One for each novel: `id` is the novel's.
        """
        CREATE TABLE IF NOT EXISTS sync_resumes (
            id TEXT PRIMARY KEY NOT NULL,
            chapterId TEXT NOT NULL,
            anchor TEXT,
            seq INTEGER NOT NULL,
            hlc TEXT NOT NULL,
            generation INTEGER NOT NULL,
            chapterTitle TEXT,
            chapterNumber REAL
        )
        """,
        // One row: the account's hidden-categories lock, as the service returned it.
        // `pin` is "algorithm:iterations:salt:verifier", and null when the lock is off.
        """
        CREATE TABLE IF NOT EXISTS sync_hidden_lock (
            id INTEGER PRIMARY KEY NOT NULL CHECK (id = 1),
            enabled INTEGER NOT NULL,
            pin TEXT,
            seq INTEGER NOT NULL,
            hlc TEXT NOT NULL
        )
        """,
        // One row: the lock this device set, until the service answers it.
        """
        CREATE TABLE IF NOT EXISTS sync_hidden_lock_outbox (
            id INTEGER PRIMARY KEY NOT NULL CHECK (id = 1),
            enabled INTEGER NOT NULL,
            pin TEXT,
            hlc TEXT NOT NULL,
            notBefore TEXT,
            batch TEXT,
            rejection TEXT
        )
        """,
    ).map { it.trimIndent() }

    /** Columns a later version added to a table, in the order it added them. */
    private val ADDED = listOf(
        Triple("sync_chapter_states", "chapterTitle", "TEXT"),
        Triple("sync_chapter_states", "chapterNumber", "REAL"),
        // A Book Locker file: all five, or none.
        Triple("sync_novels", "fileSha256", "TEXT"),
        Triple("sync_novels", "fileSize", "INTEGER"),
        Triple("sync_novels", "fileFormat", "TEXT"),
        Triple("sync_novels", "fileMediaType", "TEXT"),
        Triple("sync_novels", "fileName", "TEXT"),
    )

    /**
     * Brings the tables of any version before this one up to date: it creates what is
     * missing, adds the columns a table lacks, and keeps every row. A store from before
     * resumes, before the hidden-categories lock, or before Book Locker files, pulls every
     * record again in its next sync, which also brings what it passed over. It may run again.
     */
    fun upgrade(sql: SyncSql) {
        // The engine passed over the resumes it pulled before, the labels, the lock and the files: a full pull fetches them.
        val novels = columns(sql, "sync_novels")
        val unseen = columns(sql, "sync_resumes").isEmpty() || columns(sql, "sync_hidden_lock").isEmpty() ||
            (novels.isNotEmpty() && "fileSha256" !in novels)
        statements.forEach { sql.execute(it) }
        if (unseen) sql.execute("UPDATE sync_state SET cursor = NULL, fullResync = 1, generation = generation + 1")
        for ((table, column, type) in ADDED) {
            if (column !in columns(sql, table)) sql.execute("ALTER TABLE $table ADD COLUMN $column $type")
        }
    }

    /** The columns [table] has, in its own order; none when there is no such table. */
    fun columns(sql: SyncSql, table: String): List<String> =
        sql.query("SELECT name FROM pragma_table_info('$table') ORDER BY cid") { it.text(0)!! }
}
