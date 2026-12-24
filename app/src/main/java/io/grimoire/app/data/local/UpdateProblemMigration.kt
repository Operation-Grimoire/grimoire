package io.grimoire.app.data.local

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Lets a dismissed update problem stay dismissed, and counts how many updates in a row had it.
 * The log of the Tasks page goes with the page.
 */
internal val MIGRATION_40_41 = object : Migration(40, 41) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE update_issues ADD COLUMN failures INTEGER NOT NULL DEFAULT 1")
        db.execSQL("ALTER TABLE update_issues ADD COLUMN dismissed INTEGER NOT NULL DEFAULT 0")
        db.execSQL("DROP TABLE IF EXISTS task_log")
    }
}
