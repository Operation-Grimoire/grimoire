package io.grimoire.app.data.sync

import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import io.grimoire.reading.sync.SyncSchema
import io.grimoire.reading.sync.SyncSql

/**
 * The tables sync adds to the app's database: the ones of [SyncSchema], and two
 * that [LibraryMirror] keeps. They are not Room entities, and nothing reads or
 * writes them until sync is set up on the device.
 */
internal object LibrarySyncSchema {
    val statements: List<String> = SyncSchema.statements + listOf(
        // Rows of the library that changed and are not yet queued as edits. Append only.
        // `sourceId` and `url` name a novel whose row no longer says which one it was.
        """
        CREATE TABLE IF NOT EXISTS sync_changes (
            id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
            kind TEXT NOT NULL,
            localId INTEGER NOT NULL,
            field TEXT NOT NULL,
            at INTEGER NOT NULL,
            sourceId INTEGER,
            url TEXT
        )
        """,
        // The sync id of each category row that has one. Category row ids differ between devices.
        """
        CREATE TABLE IF NOT EXISTS sync_category_rows (
            localId INTEGER PRIMARY KEY NOT NULL,
            id TEXT NOT NULL UNIQUE
        )
        """,
        // Local installation provenance is independent of account membership. No signing grant.
        "CREATE TABLE IF NOT EXISTS extension_origins (pkg TEXT PRIMARY KEY NOT NULL, address TEXT NOT NULL, " +
            "signer TEXT NOT NULL, version INTEGER NOT NULL)",
        // File and Android package commits cannot participate in Room. Recover a confirmed change
        // only for the owner who requested it and only while that account still has sync enabled.
        "CREATE TABLE IF NOT EXISTS extension_pending (pkg TEXT PRIMARY KEY NOT NULL, owner TEXT NOT NULL, " +
            "address TEXT NOT NULL, signer TEXT NOT NULL, version INTEGER NOT NULL, removing INTEGER NOT NULL, attempt TEXT NOT NULL)",
        // Durable bulk read/unread actions captured at commit time, separate from sync_changes.
        """
        CREATE TABLE IF NOT EXISTS sync_mark_actions (
            id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
            novelLocalId INTEGER NOT NULL,
            read INTEGER NOT NULL,
            at INTEGER NOT NULL,
            epoch TEXT,
            changeStartId INTEGER NOT NULL DEFAULT 0,
            changeEndId INTEGER NOT NULL DEFAULT 0
        )
        """,
        // Chapters belonging to a durable bulk mark action; removed as bounded chunks queue them.
        """
        CREATE TABLE IF NOT EXISTS sync_mark_action_chapters (
            actionId INTEGER NOT NULL,
            chapterId INTEGER NOT NULL,
            changed INTEGER NOT NULL,
            PRIMARY KEY (actionId, chapterId),
            FOREIGN KEY (actionId) REFERENCES sync_mark_actions(id) ON DELETE CASCADE
        )
        """,
        "CREATE UNIQUE INDEX IF NOT EXISTS index_sync_mark_action_chapters_chapter ON sync_mark_action_chapters (chapterId)",
        // Previously mirrored novels removed from the library, so re-adding or restoring them
        // replays stored sync state instead of treating stale local rows as fresh first-import choices.
        """
        CREATE TABLE IF NOT EXISTS sync_removed_novels (
            novelId INTEGER PRIMARY KEY NOT NULL REFERENCES novels(id) ON DELETE CASCADE,
            syncId TEXT NOT NULL
        )
        """,
        // A restore can drop a chapter while the book is out of the library.
        // Remember only its last synced place until the book returns.
        """
        CREATE TABLE IF NOT EXISTS sync_removed_places (
            novelId INTEGER NOT NULL REFERENCES sync_removed_novels(novelId) ON DELETE CASCADE,
            chapterUrl TEXT NOT NULL,
            fraction REAL NOT NULL,
            PRIMARY KEY (novelId, chapterUrl)
        )
        """,
    ).map { it.trimIndent() }

    /** Creates any mirror tables added in database version 43 and cleans up removed trigger artifacts. */
    fun upgrade(sql: SyncSql) {
        SyncSchema.upgrade(sql)
        val requests = SyncSchema.columns(sql, "read_requests")
        if (requests.isNotEmpty() && "requestHlc" !in requests) sql.execute("ALTER TABLE read_requests ADD COLUMN requestHlc TEXT")
        statements.drop(SyncSchema.statements.size).forEach { sql.execute(it) }
        sql.execute("DROP TRIGGER IF EXISTS ${LibraryMirror.PREFIX}chapter_requested")
        LibraryMirror.upgradePrivateTriggersIfPresent(sql)
        LibraryMirror.rememberRemovedNovels(sql)
        LibraryMirror.upgradeCaptureIfPresent(sql)
    }

    /**
     * The account this device's library was last synced for. It stays when the device
     * leaves sync, so the library is not sent to the next account unasked. The first
     * start makes the table, as it makes the triggers: a device that never syncs has neither.
     */
    const val OWNER = "CREATE TABLE IF NOT EXISTS sync_owner (id INTEGER PRIMARY KEY NOT NULL CHECK (id = 1), account TEXT NOT NULL)"
}

/** Empty expansion only: new tables, and no change to a table or row that exists. */
internal val MIGRATION_36_37 = object : Migration(36, 37) {
    override fun migrate(db: SupportSQLiteDatabase) = LibrarySyncSchema.statements.forEach(db::execSQL)
}

/**
 * Adds what the store keeps since: chapter labels, and where to resume a novel. Every row
 * stays. Coming from version 36 the tables are new and there is nothing to add.
 */
internal val MIGRATION_37_38 = object : Migration(37, 38) {
    override fun migrate(db: SupportSQLiteDatabase) = SyncSchema.upgrade(SupportSyncSql(db))
}

/**
 * Adds the store's hidden-categories lock. Every row stays. A device that already syncs
 * pulls every record again, which brings a lock another device set before this version.
 */
internal val MIGRATION_38_39 = object : Migration(38, 39) {
    override fun migrate(db: SupportSQLiteDatabase) = SyncSchema.upgrade(SupportSyncSql(db))
}

/**
 * Adds the store's Book Locker files to its novels, and heals any canonical imported book
 * rows an older beta stored under source -1. A device that already syncs pulls every record
 * again, which brings the files other devices kept before this version.
 */
internal val MIGRATION_39_40 = object : Migration(39, 40) {
    override fun migrate(db: SupportSQLiteDatabase) {
        val sql = SupportSyncSql(db)
        SyncSchema.upgrade(sql)
        healStrayLocalBooks(sql)
    }
}

/**
 * Upgrades the sync tables for reading-core 0.9.0 (advertised service features, whole-list
 * chapter marks outbox fields, and extension sync tables). Every existing row stays. Once new
 * sync record tables are added, a device that already syncs runs one full pull to populate them.
 * Older app versions cannot open a database upgraded to version 43.
 */
internal val MIGRATION_42_43 = object : Migration(42, 43) {
    override fun migrate(db: SupportSQLiteDatabase) = LibrarySyncSchema.upgrade(SupportSyncSql(db))
}

/**
 * An imported book keyed by its file syncs under the service's local source, -1, and is
 * kept here under [io.grimoire.app.data.book.LOCAL_SOURCE_ID]. A version before 40 kept
 * a record of such a book that it pulled under -1 as it came. Each of those rows becomes
 * the local book; where this device has the book already, the stray row goes, with
 * anything of its own. Nothing of this is noted for sync: the full pull that follows
 * brings every record to the local row again.
 */
internal fun healStrayLocalBooks(sql: SyncSql) {
    val stray = "sourceId = -1 AND (url GLOB 'epub:sha256:*' OR url GLOB 'txt:sha256:*')"
    val duplicate = "SELECT id FROM novels s WHERE s.$stray AND EXISTS " +
        "(SELECT 1 FROM novels k WHERE k.sourceId = 0 AND k.url = s.url)"
    val chapters = "SELECT id FROM chapters WHERE novelId IN ($duplicate)"
    // The capture triggers note what this changes; none of it is the user's.
    val before = sql.query("SELECT COALESCE(MAX(id), 0) FROM sync_changes") { it.long(0)!! }.single()
    sql.execute(
        "DELETE FROM sync_changes WHERE (kind IN ('novel', 'resume') AND localId IN ($duplicate)) " +
            "OR (kind = 'chapter' AND localId IN ($chapters))",
    )
    for (table in listOf("reading_states", "reading_state_receipts", "chapter_download_state", "reading_checkpoints", "chapter_content")) {
        sql.execute("DELETE FROM $table WHERE chapterId IN ($chapters)")
    }
    sql.execute("DELETE FROM chapters WHERE novelId IN ($duplicate)")
    for (table in listOf("reading_history", "browsing_history", "library_updates", "update_issues")) {
        sql.execute("DELETE FROM $table WHERE novelId IN ($duplicate)")
    }
    sql.execute("DELETE FROM novels WHERE id IN ($duplicate)")
    sql.execute("UPDATE novels SET sourceId = 0 WHERE $stray")
    sql.execute("DELETE FROM sync_changes WHERE id > ? OR ($stray)", listOf(before))
}

/** A new install creates the same tables; Room runs no migration then. */
internal val SYNC_SCHEMA_CALLBACK = object : RoomDatabase.Callback() {
    override fun onCreate(db: SupportSQLiteDatabase) {
        LibrarySyncSchema.statements.forEach(db::execSQL)
        db.execSQL(LOCKER_FILES)
        LockerMarks.install(SupportSyncSql(db))
    }

    override fun onOpen(db: SupportSQLiteDatabase) {
        db.beginTransaction()
        try {
            val sql = SupportSyncSql(db)
            // Existing versions 44–46 already have sync but run no further sync migration.
            val chapters = SyncSchema.columns(sql, "sync_chapter_states")
            if (chapters.isNotEmpty() && "progressHlc" !in chapters) {
                sql.execute("ALTER TABLE sync_chapter_states ADD COLUMN progressHlc TEXT")
            }
            LockerMarks.update(sql)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }
}
