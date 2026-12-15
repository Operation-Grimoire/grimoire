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
}

/** Empty expansion only: new tables, and no change to a table or row that exists. */
internal val MIGRATION_36_37 = object : Migration(36, 37) {
    override fun migrate(db: SupportSQLiteDatabase) = LibrarySyncSchema.statements.forEach(db::execSQL)
}

/** A new install creates the same tables; Room runs no migration then. */
internal val SYNC_SCHEMA_CALLBACK = object : RoomDatabase.Callback() {
    override fun onCreate(db: SupportSQLiteDatabase) = LibrarySyncSchema.statements.forEach(db::execSQL)
}
