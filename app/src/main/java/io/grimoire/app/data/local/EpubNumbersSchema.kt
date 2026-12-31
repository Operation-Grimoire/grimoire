package io.grimoire.app.data.local

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

internal fun installNumberedMarkTrigger(db: SupportSQLiteDatabase) {
    db.execSQL("CREATE TRIGGER IF NOT EXISTS numbered_mark_answered AFTER UPDATE OF read,readProgress ON chapters " +
        "BEGIN DELETE FROM numbered_marks WHERE chapterId=NEW.id; END")
}

/** Empty tables only. The books move to their lasting addresses later, one at a time ([io.grimoire.app.data.book.SourceBookMover]). */
internal val MIGRATION_45_46 = object : Migration(45, 46) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS epub_numbers (novelId INTEGER NOT NULL, numbers TEXT NOT NULL, " +
            "PRIMARY KEY(novelId), FOREIGN KEY(novelId) REFERENCES novels(id) ON UPDATE NO ACTION ON DELETE CASCADE)")
        db.execSQL("CREATE TABLE IF NOT EXISTS numbered_marks (chapterId INTEGER NOT NULL, app TEXT, " +
            "PRIMARY KEY(chapterId), FOREIGN KEY(chapterId) REFERENCES chapters(id) ON UPDATE NO ACTION ON DELETE CASCADE)")
        installNumberedMarkTrigger(db)
    }
}
