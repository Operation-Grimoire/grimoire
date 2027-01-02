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
        "sync_extension_outbox",
        "sync_extension_answers",
        "sync_extension_attempt",
        "sync_extension_tombstones",
        "sync_novels",
        "sync_categories",
        "sync_chapter_states",
        "sync_resumes",
        "sync_repos",
        "sync_sources",
        "sync_hidden_lock",
        "sync_hidden_lock_outbox",
        "sync_pending_reconcile",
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
            wallAtServerTime INTEGER,
            features TEXT,
            extensionsSeeded INTEGER NOT NULL DEFAULT 0,
            extensionsSeedInFlight INTEGER NOT NULL DEFAULT 0,
            extensionsAccepted TEXT,
            extensionsSeedSuppressed INTEGER NOT NULL DEFAULT 0,
            previousCursor TEXT,
            pullFirst INTEGER NOT NULL DEFAULT 0,
            scanDirty INTEGER NOT NULL DEFAULT 0,
            extensionsActive INTEGER NOT NULL DEFAULT 0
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
            rejection TEXT,
            fallback INTEGER NOT NULL DEFAULT 0,
            batchStart INTEGER NOT NULL DEFAULT 0,
            batchSize INTEGER NOT NULL DEFAULT 0,
            rejectionDetail TEXT,
            rejectionQuotaCode TEXT,
            queuedWallMillis INTEGER,
            requestEpoch TEXT,
            unchangedIndices TEXT
        )
        """,
        "CREATE INDEX IF NOT EXISTS sync_outbox_record ON sync_outbox (kind, record, position)",
        "CREATE INDEX IF NOT EXISTS sync_outbox_sendable ON sync_outbox (rejection, position)",
        """
        CREATE TABLE IF NOT EXISTS sync_extension_outbox (
            position INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
            kind TEXT NOT NULL, record TEXT NOT NULL, edit TEXT NOT NULL, hlc TEXT NOT NULL,
            notBefore TEXT, queuedWallMillis INTEGER, batch TEXT, rejection TEXT,
            rejectionDetail TEXT, rejectionQuotaCode TEXT, automatic INTEGER NOT NULL,
            damaged INTEGER NOT NULL DEFAULT 0
        )
        """,
        "CREATE INDEX IF NOT EXISTS sync_extension_record ON sync_extension_outbox (kind, record, position)",
        "CREATE INDEX IF NOT EXISTS sync_extension_batch ON sync_extension_outbox (batch, position)",
        """
        CREATE TABLE IF NOT EXISTS sync_extension_answers (
            kind TEXT NOT NULL, record TEXT NOT NULL, slot TEXT NOT NULL, limited INTEGER NOT NULL,
            PRIMARY KEY(kind, record, slot)
        )
        """,
        """
        CREATE TABLE IF NOT EXISTS sync_extension_attempt (
            id INTEGER PRIMARY KEY, failure TEXT, retryAt INTEGER NOT NULL,
            splitThrough INTEGER NOT NULL, batchLimit INTEGER NOT NULL, frozenCursor TEXT, failures INTEGER NOT NULL,
            retryAfter INTEGER NOT NULL DEFAULT 0
        )
        """,
        // Legacy extension tombstones contain no package name. Retain their identity and seq
        // in the account snapshot, separately from attempts that OFF discards.
        """
        CREATE TABLE IF NOT EXISTS sync_extension_tombstones (
            kind TEXT NOT NULL, record TEXT NOT NULL, seq INTEGER NOT NULL, hlc TEXT NOT NULL,
            generation INTEGER NOT NULL, PRIMARY KEY(kind, record)
        )
        """,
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
            chapterNumber REAL,
            readingAt INTEGER,
            progressHlc TEXT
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
        // Synced custom extension repositories (`g#<repoId>`). Non-identity columns are nullable
        // because removed entries strip address, name, and signing key immediately.
        """
        CREATE TABLE IF NOT EXISTS sync_repos (
            id TEXT PRIMARY KEY NOT NULL,
            added INTEGER NOT NULL,
            name TEXT,
            androidUrl TEXT,
            desktopUrl TEXT,
            desktopPublicKey TEXT,
            seq INTEGER NOT NULL,
            hlc TEXT NOT NULL,
            generation INTEGER NOT NULL
        )
        """,
        // Synced installed extensions (`x#<sourceId>`). Non-identity columns are nullable
        // because uninstalled entries strip repoId, name, and lang immediately.
        """
        CREATE TABLE IF NOT EXISTS sync_sources (
            id TEXT PRIMARY KEY NOT NULL,
            packageName TEXT NOT NULL,
            installed INTEGER NOT NULL,
            repoId TEXT,
            name TEXT,
            lang TEXT,
            seq INTEGER NOT NULL,
            hlc TEXT NOT NULL,
            generation INTEGER NOT NULL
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
        // Chapters affected by a `pullNeeded` whole-list answer awaiting reconciliation after
        // the required follow-up pull completes (so pre-pull cached rows never end private marks).
        """
        CREATE TABLE IF NOT EXISTS sync_pending_reconcile (
            record TEXT PRIMARY KEY NOT NULL,
            novelId TEXT NOT NULL,
            chapterUrl TEXT NOT NULL
        )
        """,
    ).map { it.trimIndent() }

    /** Columns a later version added to a table, in the order it added them. */
    private val ADDED = listOf(
        Triple("sync_chapter_states", "chapterTitle", "TEXT"),
        Triple("sync_chapter_states", "chapterNumber", "REAL"),
        Triple("sync_chapter_states", "readingAt", "INTEGER"),
        Triple("sync_chapter_states", "progressHlc", "TEXT"),
        // A Book Locker file: all five, or none.
        Triple("sync_novels", "fileSha256", "TEXT"),
        Triple("sync_novels", "fileSize", "INTEGER"),
        Triple("sync_novels", "fileFormat", "TEXT"),
        Triple("sync_novels", "fileMediaType", "TEXT"),
        Triple("sync_novels", "fileName", "TEXT"),
        // Service features, post-pull extension seeding, whole-list fallback state, and per-edit quota details.
        Triple("sync_state", "features", "TEXT"),
        Triple("sync_state", "extensionsSeeded", "INTEGER NOT NULL DEFAULT 0"),
        Triple("sync_state", "extensionsSeedInFlight", "INTEGER NOT NULL DEFAULT 0"),
        Triple("sync_state", "extensionsAccepted", "TEXT"),
        Triple("sync_state", "extensionsSeedSuppressed", "INTEGER NOT NULL DEFAULT 0"),
        Triple("sync_state", "previousCursor", "TEXT"),
        Triple("sync_state", "pullFirst", "INTEGER NOT NULL DEFAULT 0"),
        Triple("sync_state", "scanDirty", "INTEGER NOT NULL DEFAULT 0"),
        Triple("sync_state", "extensionsActive", "INTEGER NOT NULL DEFAULT 0"),
        Triple("sync_outbox", "fallback", "INTEGER NOT NULL DEFAULT 0"),
        Triple("sync_outbox", "batchStart", "INTEGER NOT NULL DEFAULT 0"),
        Triple("sync_outbox", "batchSize", "INTEGER NOT NULL DEFAULT 0"),
        Triple("sync_outbox", "rejectionDetail", "TEXT"),
        Triple("sync_outbox", "rejectionQuotaCode", "TEXT"),
        Triple("sync_outbox", "queuedWallMillis", "INTEGER"),
        Triple("sync_outbox", "requestEpoch", "TEXT"),
        Triple("sync_outbox", "unchangedIndices", "TEXT"),
    )

    /**
     * Brings the tables of any version before this one up to date: it creates what is
     * missing, adds the columns a table lacks, and keeps every row. A store from before
     * resumes, before the hidden-categories lock, before Book Locker files, or before
     * reading-core 0.9.0 pulls every record again in its next sync, which also brings what
     * it passed over. It may run again.
     */
    fun upgrade(sql: SyncSql) {
        // The engine passed over records from newer features: a full pull fetches them once.
        val novels = columns(sql, "sync_novels")
        val stateCols = columns(sql, "sync_state")
        val unseen = columns(sql, "sync_resumes").isEmpty() || columns(sql, "sync_hidden_lock").isEmpty() ||
            columns(sql, "sync_repos").isEmpty() || columns(sql, "sync_sources").isEmpty() ||
            columns(sql, "sync_pending_reconcile").isEmpty() ||
            (novels.isNotEmpty() && "fileSha256" !in novels) ||
            (stateCols.isNotEmpty() && ("extensionsSeeded" !in stateCols || "pullFirst" !in stateCols))
        statements.forEach { sql.execute(it) }
        for ((table, column, type) in ADDED) {
            if (column !in columns(sql, table)) sql.execute("ALTER TABLE $table ADD COLUMN $column $type")
        }
        if (unseen) {
            // Preserve the previous cursor (and its epoch) so an account restore made before the
            // upgrade triggers accountReset(), and mark previously established devices (both settled
            // and mid-scan with an existing synced baseline) to finish the upgrade pull before
            // sending unsent reading places or resumes. Brand-new installs with no baseline stay
            // unestablished so their initial library pushes first as documented.
            val establishedExpr =
                "(cursor IS NOT NULL AND fullResync = 0) " +
                    "OR EXISTS (SELECT 1 FROM sync_novels LIMIT 1) " +
                    "OR EXISTS (SELECT 1 FROM sync_chapter_states LIMIT 1) " +
                    "OR EXISTS (SELECT 1 FROM sync_resumes LIMIT 1) " +
                    "OR EXISTS (SELECT 1 FROM sync_categories LIMIT 1)"
            sql.execute(
                "UPDATE sync_state SET " +
                    "previousCursor = COALESCE(previousCursor, cursor), " +
                    "pullFirst = CASE WHEN pullFirst = 1 OR $establishedExpr THEN 1 ELSE 0 END, " +
                    "cursor = NULL, fullResync = 1, generation = generation + 1, scanDirty = 0",
            )
        }
    }

    /** The columns [table] has, in its own order; none when there is no such table. */
    fun columns(sql: SyncSql, table: String): List<String> =
        sql.query("SELECT name FROM pragma_table_info('$table') ORDER BY cid") { it.text(0)!! }
}
