package io.grimoire.app.data.sync

import io.grimoire.reading.sync.LocalBooks
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SourceBookMigrationTest {
    @Test fun upgradePreservesSignedOutReservationsAndDoesNotInventOriginals() = runBlocking {
        for (version in listOf("absent", "early", "current")) {
            val db = LibraryDatabase(43)
            val url = "epub:sha256:${"f".repeat(64)}"
            val id = LocalBooks.parse(url)!!.novelId
            db.transaction { sql ->
                if (version != "absent") {
                    sql.execute("CREATE TABLE book_locker_files (account TEXT, url TEXT, state TEXT, PRIMARY KEY(account,url))")
                    sql.execute("INSERT INTO book_locker_files VALUES('a', ?, 'local'), ('b', ?, 'cloud')", listOf(url, url))
                    if (version == "current") {
                        sql.execute("ALTER TABLE book_locker_files ADD COLUMN deletedThrough INTEGER")
                        sql.execute("UPDATE book_locker_files SET deletedThrough=10 WHERE account='b'")
                    }
                }
                MIGRATION_43_44.migrate(db.support)
                io.grimoire.app.data.local.MIGRATION_44_45.migrate(db.support)
                io.grimoire.app.data.local.MIGRATION_45_46.migrate(db.support)
                assertNull(db.roomAccepts())
                assertEquals(0L, sql.query("SELECT count(*) FROM novel_files") { it.long(0) }.single())
                val rows = sql.query("SELECT account,novelId,state,deletedThrough FROM book_locker_files ORDER BY account") {
                    listOf(it.text(0), it.text(1), it.text(2), it.text(3))
                }
                if (version == "absent") assertTrue(rows.isEmpty()) else {
                    assertEquals(listOf("a", id, "local", if (version == "early") "0" else null), rows.first())
                    assertEquals(listOf("b", id, "cloud", if (version == "early") "0" else "10"), rows.last())
                }
            }
        }
    }
}
