package io.grimoire.app.data.local.dao

import java.sql.Connection
import java.sql.DriverManager
import org.junit.Assert.assertEquals
import org.junit.Test

class LibraryUpdateQueriesTest {
    private val NEW_CHAPTER_COUNT_QUERY = BOUND_COUNT.replace(":subscribed", "0")
    private val SUBSCRIBED_NEW_CHAPTER_COUNT_QUERY = BOUND_COUNT.replace(":subscribed", "1")
    private fun Connection.count(query: String, foundAfter: Long, excludeHidden: Boolean = true): Int =
        prepareStatement(query).use {
            it.setBoolean(2, excludeHidden)
            it.setLong(1, foundAfter)
            it.executeQuery().use { rows -> rows.next(); rows.getInt(1) }
        }

    private fun database(vararg inserts: String, check: Connection.() -> Unit) =
        DriverManager.getConnection("jdbc:sqlite::memory:").use { db ->
            db.createStatement().use { sql ->
                sql.execute("CREATE TABLE categories (id INTEGER, isHidden INTEGER)")
                sql.execute("CREATE TABLE novels (id INTEGER, categoryId INTEGER, notifyOnNewChapters INTEGER, notifyOnNewLockedChapters INTEGER)")
                sql.execute("CREATE TABLE chapters (id INTEGER, novelId INTEGER, url TEXT, read INTEGER)")
                sql.execute("CREATE TABLE library_updates (id INTEGER, novelId INTEGER, chapterUrl TEXT, foundAt INTEGER)")
                sql.execute("CREATE TABLE source_chapter_identities (chapterId INTEGER, listed INTEGER)")
                inserts.forEach(sql::execute)
                sql.execute("ALTER TABLE library_updates ADD COLUMN novelUrl TEXT DEFAULT 'book'")
                sql.execute("ALTER TABLE novels ADD COLUMN url TEXT DEFAULT 'book'")
                sql.execute("ALTER TABLE novels ADD COLUMN sourceId INTEGER DEFAULT 9")
                sql.execute("CREATE TABLE chapter_addresses(sourceId,novelUrl,book,url,permanent,verifying,doubted)")
                sql.execute("ALTER TABLE library_updates ADD COLUMN chapterId INTEGER")
                sql.execute("UPDATE library_updates SET chapterId=(SELECT id FROM chapters c WHERE c.novelId=library_updates.novelId AND c.url=chapterUrl)")
            }
            db.check()
        }

    @Test fun `counts each unread chapter once, and only when found after the cutoff`() = database(
        "INSERT INTO novels VALUES (1,NULL,1,0)",
        "INSERT INTO chapters VALUES (10,1,'new',0),(11,1,'read',1),(12,1,'old',0)",
        // 'new' was found twice; 'old' was found at the cutoff itself, which is not after it.
        "INSERT INTO library_updates VALUES (1,1,'new',200),(2,1,'new',300),(3,1,'read',300),(4,1,'old',100)",
    ) {
        for (query in listOf(NEW_CHAPTER_COUNT_QUERY, SUBSCRIBED_NEW_CHAPTER_COUNT_QUERY)) {
            assertEquals(2, count(query, foundAfter = 99))
            assertEquals(1, count(query, foundAfter = 100))
            assertEquals(1, count(query, foundAfter = 299))
            assertEquals(0, count(query, foundAfter = 300))
        }
    }

    @Test fun `the subscribed count leaves out novels without notifications`() = database(
        "INSERT INTO novels VALUES (1,NULL,1,0),(2,NULL,0,1),(3,NULL,0,0)",
        // The same URL in every novel: a chapter belongs to an update only within its own novel.
        "INSERT INTO chapters VALUES (10,1,'shared',0),(20,2,'shared',0),(30,3,'shared',0)",
        "INSERT INTO library_updates VALUES (1,1,'shared',200),(2,2,'shared',200),(3,3,'shared',200)",
    ) {
        assertEquals(3, count(NEW_CHAPTER_COUNT_QUERY, foundAfter = 100))
        assertEquals(2, count(SUBSCRIBED_NEW_CHAPTER_COUNT_QUERY, foundAfter = 100))
    }

    @Test fun `hidden categories count only while they are unlocked`() = database(
        "INSERT INTO categories VALUES (5,1),(6,0)",
        "INSERT INTO novels VALUES (1,5,1,0),(2,6,1,0),(3,NULL,1,0)",
        "INSERT INTO chapters VALUES (10,1,'a',0),(20,2,'b',0),(30,3,'c',0)",
        "INSERT INTO library_updates VALUES (1,1,'a',200),(2,2,'b',200),(3,3,'c',200)",
    ) {
        for (query in listOf(NEW_CHAPTER_COUNT_QUERY, SUBSCRIBED_NEW_CHAPTER_COUNT_QUERY)) {
            assertEquals(2, count(query, foundAfter = 0, excludeHidden = true))
            assertEquals(3, count(query, foundAfter = 0, excludeHidden = false))
        }
    }
}
