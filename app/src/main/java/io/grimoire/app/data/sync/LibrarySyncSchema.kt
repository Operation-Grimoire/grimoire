package io.grimoire.app.data.sync

import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import io.grimoire.reading.sync.SyncSchema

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
    ).map { it.trimIndent() }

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
 * Adds the store's Book Locker files to its novels. Every row stays. A device that already
 * syncs pulls every record again, which brings the files other devices kept before this version.
 */
internal val MIGRATION_39_40 = object : Migration(39, 40) {
    override fun migrate(db: SupportSQLiteDatabase) = SyncSchema.upgrade(SupportSyncSql(db))
}

/** A new install creates the same tables; Room runs no migration then. */
internal val SYNC_SCHEMA_CALLBACK = object : RoomDatabase.Callback() {
    override fun onCreate(db: SupportSQLiteDatabase) = LibrarySyncSchema.statements.forEach(db::execSQL)
}
