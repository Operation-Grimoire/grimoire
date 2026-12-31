package io.grimoire.app.data.local

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/** Applied after the recovery file is durable. Bind legacy events once, before any link can move. */
internal val MIGRATION_44_45 = object : Migration(44, 45) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE chapter_addresses (
                sourceId INTEGER NOT NULL, novelUrl TEXT NOT NULL, book INTEGER NOT NULL, url TEXT NOT NULL,
                everLocked INTEGER NOT NULL, permanent TEXT, doubted INTEGER NOT NULL, verifying INTEGER NOT NULL,
                protectedBook INTEGER NOT NULL, firstFiltered INTEGER NOT NULL, retry INTEGER NOT NULL,
                PRIMARY KEY(sourceId, novelUrl, book, url)
            )
        """)
        db.execSQL("""
            CREATE TABLE chapter_holds (
                id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, itemKey TEXT NOT NULL,
                sourceId INTEGER NOT NULL, novelUrl TEXT NOT NULL, url TEXT NOT NULL,
                novelId INTEGER, chapterId INTEGER, kind TEXT NOT NULL, reason TEXT NOT NULL,
                account TEXT, privateValue INTEGER NOT NULL, payload TEXT NOT NULL,
                bodyId INTEGER, contentVersion INTEGER, content TEXT
            )
        """)
        db.execSQL("CREATE INDEX index_chapter_holds_sourceId_novelUrl_url ON chapter_holds(sourceId, novelUrl, url)")
        db.execSQL("CREATE INDEX index_chapter_holds_account_kind ON chapter_holds(account, kind)")
        db.execSQL("CREATE INDEX index_chapter_holds_novelId_bodyId ON chapter_holds(novelId, bodyId)")
        db.execSQL("CREATE UNIQUE INDEX index_chapter_holds_itemKey ON chapter_holds(itemKey)")
        db.execSQL("ALTER TABLE reading_history ADD COLUMN chapterId INTEGER")
        db.execSQL("ALTER TABLE library_updates ADD COLUMN chapterId INTEGER")
        db.execSQL("DROP INDEX index_reading_history_sourcePackage_novelUrl_chapterUrl")
        db.execSQL("CREATE INDEX index_reading_history_sourcePackage_novelUrl_chapterUrl ON reading_history(sourcePackage, novelUrl, chapterUrl)")
        db.execSQL("CREATE UNIQUE INDEX index_reading_history_novelId_chapterId ON reading_history(novelId, chapterId)")
        db.execSQL("CREATE INDEX index_library_updates_chapterId ON library_updates(chapterId)")
        // Count owners before filtering. Visit each affected book once, even for thousands of events.
        db.execSQL("CREATE TEMP TABLE event_rows (novelId INTEGER, url TEXT, owner INTEGER, PRIMARY KEY(novelId,url))")
        db.execSQL("""
            INSERT INTO event_rows
            SELECT c.novelId,c.url,MIN(c.id) FROM chapters c
            WHERE (c.novelId,c.url) IN (
                SELECT novelId,chapterUrl FROM reading_history UNION SELECT novelId,chapterUrl FROM library_updates
            )
            GROUP BY c.novelId,c.url
            HAVING COUNT(*)=1 AND trim(c.url)!='' AND substr(ltrim(c.url),1,1)!='#'
              AND c.id NOT IN (SELECT chapterId FROM source_chapter_identities WHERE listed=0)
        """)
        for (table in listOf("reading_history", "library_updates")) {
            db.execSQL("""
                UPDATE OR IGNORE $table SET chapterId=(
                    SELECT r.owner FROM event_rows r JOIN novels n ON n.id=r.novelId
                    JOIN chapters c ON c.id=r.owner
                    WHERE r.novelId=$table.novelId AND r.url=$table.chapterUrl AND n.url=$table.novelUrl
                      AND (NOT c.locked OR (c.name=$table.chapterName AND c.chapterNumber=$table.chapterNumber))
                )
            """)
        }
        db.execSQL("DROP TABLE event_rows")
        // Check previously filtered books on their first successful list.
        db.execSQL("""
            INSERT INTO chapter_addresses
            SELECT sourceId, url, 1, '', 0, NULL, 0, 0, 0, 1, 0 FROM novels
            WHERE sourceId != 0 AND id NOT IN (SELECT novelId FROM novel_files)
        """)
    }
}
