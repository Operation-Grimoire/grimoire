package io.grimoire.app.data.local

import io.grimoire.app.data.sync.LibraryDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class UpdateProblemMigrationTest {
    @Test fun problemsStayAndStartAtOneFailureUndismissed() {
        val db = LibraryDatabase()
        db.toVersion40()
        db.sql.execute(
            "INSERT INTO novels (id, sourceId, url, title, genres, status, favorite, lastUpdated, chapterSortOrder, lastReadAt, " +
                "lastAccessedAt, readerTextAlign, notifyOnNewChapters, notifyOnNewLockedChapters, autoDownloadNewChapters) " +
                "VALUES (1, 17, '/n/1', 'One', '', 0, 1, 0, 0, 0, 0, 0, 0, 0, 0)",
        )
        db.sql.execute("INSERT INTO update_issues VALUES (5, 1, 'pkg', '/n/1', 'One', 1, 'timed_out', 99)")
        db.sql.execute("INSERT INTO task_log VALUES (1, 0, 99, 1, 'done')")

        MIGRATION_40_41.migrate(db.support)

        assertEquals(listOf("5|1|pkg|/n/1|One|1|timed_out|99|1|0"), db.rows("update_issues"))
        assertFalse("table task_log" in db.schema())
        assertNull(db.roomAccepts())
    }

    /** [LibraryDatabase] starts with today's tables; these two are as version 40 made them. */
    private fun LibraryDatabase.toVersion40() {
        sql.execute("DROP TABLE update_issues")
        sql.execute(
            "CREATE TABLE `update_issues` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `novelId` INTEGER NOT NULL, " +
                "`sourcePackage` TEXT NOT NULL, `novelUrl` TEXT NOT NULL, `novelTitle` TEXT NOT NULL, `severity` INTEGER NOT NULL, " +
                "`message` TEXT NOT NULL, `occurredAt` INTEGER NOT NULL, " +
                "FOREIGN KEY(`novelId`) REFERENCES `novels`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
        )
        sql.execute("CREATE UNIQUE INDEX `index_update_issues_novelId` ON `update_issues` (`novelId`)")
        sql.execute(
            "CREATE TABLE `task_log` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `type` INTEGER NOT NULL, " +
                "`completedAt` INTEGER NOT NULL, `success` INTEGER NOT NULL, `summary` TEXT NOT NULL)",
        )
    }
}
