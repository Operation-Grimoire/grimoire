package io.grimoire.app.data.local

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/** Two empty tables of this device: the places it keeps for the reader, and the read marks it was asked for. */
internal val MIGRATION_41_42 = object : Migration(41, 42) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `kept_places` (`chapterId` INTEGER NOT NULL, `fraction` REAL, `keptAt` INTEGER NOT NULL, " +
                "PRIMARY KEY(`chapterId`), FOREIGN KEY(`chapterId`) REFERENCES `chapters`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `read_requests` (`chapterId` INTEGER NOT NULL, `read` INTEGER NOT NULL, `at` INTEGER NOT NULL, " +
                "`onlyHere` INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(`chapterId`), FOREIGN KEY(`chapterId`) REFERENCES `chapters`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
        )
    }
}
