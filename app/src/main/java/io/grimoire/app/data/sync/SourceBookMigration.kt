package io.grimoire.app.data.sync

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import io.grimoire.reading.sync.LocalBooks
import io.grimoire.reading.sync.SyncSchema
import io.grimoire.reading.sync.SyncSql

internal val MIGRATION_43_44 = object : Migration(43, 44) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS novel_files (novelId INTEGER NOT NULL PRIMARY KEY, " +
                "sha256 TEXT NOT NULL, size INTEGER NOT NULL, format TEXT NOT NULL, mediaType TEXT NOT NULL, " +
                "fileName TEXT, autoUpload INTEGER NOT NULL, uploadAccount TEXT, storedAs TEXT NOT NULL, " +
                "FOREIGN KEY(novelId) REFERENCES novels(id) ON DELETE CASCADE)",
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS source_chapter_identities (chapterId INTEGER NOT NULL PRIMARY KEY, " +
                "text TEXT NOT NULL, pictures TEXT NOT NULL, titles TEXT NOT NULL, listed INTEGER NOT NULL, " +
                "others TEXT NOT NULL, FOREIGN KEY(chapterId) REFERENCES chapters(id) ON DELETE CASCADE)",
        )
        db.execSQL(NAME_SOURCE_CHAPTERS)
        val sql = SupportSyncSql(db)
        SyncSchema.upgrade(sql)
        migrateLockerFiles(sql)
    }
}

/**
 * Books that earlier versions downloaded from a source. Nothing says of a book that it is one, but only their
 * chapters have the addresses 0, 1, 2 with the numbers 1, 2, 3 and no date. Their titles protect them from the
 * marks of another edition from the first sync on. Their text is noted when it is replaced or deleted.
 */
private const val NAME_SOURCE_CHAPTERS =
    "INSERT INTO source_chapter_identities (chapterId, text, pictures, titles, listed, others) " +
        "SELECT c.id, '', '', replace(c.name, char(10), ' '), 1, '' FROM chapters c WHERE c.novelId IN (" +
        "SELECT n.id FROM novels n JOIN chapters o ON o.novelId = n.id WHERE n.sourceId != 0 GROUP BY n.id " +
        "HAVING SUM(o.uploadDate != 0 OR o.url != n.url || '/' || CAST(o.chapterNumber - 1 AS INTEGER)) = 0)"

internal const val LOCKER_FILES = "CREATE TABLE IF NOT EXISTS book_locker_files (" +
    "account TEXT NOT NULL, novelId TEXT NOT NULL, state TEXT NOT NULL, deletedThrough INTEGER DEFAULT 0, " +
    "PRIMARY KEY (account, novelId))"

/** Earlier installs may have no table, or no deletion revision. Sign-out may have emptied sync_novels. */
internal fun migrateLockerFiles(sql: SyncSql) {
    val columns = sql.query("PRAGMA table_info(book_locker_files)") { it.text(1) }
    if ("url" !in columns) {
        sql.execute(LOCKER_FILES)
        return
    }
    sql.execute("ALTER TABLE book_locker_files RENAME TO old_locker_files")
    sql.execute(LOCKER_FILES)
    val through = if ("deletedThrough" in columns) "deletedThrough" else "0"
    for (url in sql.query("SELECT DISTINCT url FROM old_locker_files") { it.text(0)!! }) {
        val id = LocalBooks.parse(url)?.novelId ?: continue
        sql.execute(
            "INSERT INTO book_locker_files(account, novelId, state, deletedThrough) " +
                "SELECT account, ?, state, $through FROM old_locker_files WHERE url = ?",
            listOf(id, url),
        )
    }
    sql.execute("DROP TABLE old_locker_files")
}
