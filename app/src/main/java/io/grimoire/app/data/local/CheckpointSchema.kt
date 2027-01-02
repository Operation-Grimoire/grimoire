package io.grimoire.app.data.local

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/** Identity changes retire portable evidence too; a new key must not inherit the old key's anchor. */
internal fun installCheckpointTriggers(db: SupportSQLiteDatabase) {
    db.execSQL("CREATE TRIGGER IF NOT EXISTS checkpoint_chapter_identity AFTER UPDATE OF url,novelId ON chapters " +
        "WHEN OLD.url != NEW.url OR OLD.novelId != NEW.novelId " +
        "BEGIN DELETE FROM reading_checkpoints WHERE chapterId=NEW.id; END")
    db.execSQL("CREATE TRIGGER IF NOT EXISTS checkpoint_novel_identity AFTER UPDATE OF sourceId,url ON novels " +
        "WHEN OLD.sourceId != NEW.sourceId OR OLD.url != NEW.url " +
        "BEGIN DELETE FROM reading_checkpoints WHERE chapterId IN (SELECT id FROM chapters WHERE novelId=NEW.id); END")
}

/**
 * Version 34 restored the first item and pixels. Its fraction counted through the last visible item,
 * even on a page the reader never moved. Only a marked finish means the same in both readers.
 */
internal val MIGRATION_34_35 = object : Migration(34, 35) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS reading_checkpoints (chapterId INTEGER NOT NULL, state TEXT NOT NULL, " +
            "PRIMARY KEY(chapterId), FOREIGN KEY(chapterId) REFERENCES chapters(id) ON UPDATE NO ACTION ON DELETE CASCADE)")
        installCheckpointTriggers(db)
        // Keep the item and pixels. Zero leaves them in charge and gives sync no old place to send.
        db.execSQL("UPDATE chapters SET readProgress=0 WHERE readProgress!=0 AND (read=0 OR readProgress!=1)")
    }
}
