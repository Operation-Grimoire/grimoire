package io.grimoire.app.data.local.dao

import io.grimoire.app.data.local.entity.CategoryEntity
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.sync.LibraryInstall
import io.grimoire.app.data.sync.StandInRemote
import io.grimoire.app.data.sync.SyncIncognito
import java.util.Random
import org.junit.Assert.assertEquals
import org.junit.Test

/** Compare with the original joins and separate counts on the same Room tables and indexes. */
class LibraryQueryEquivalenceTest {
    private val app = LibraryInstall(StandInRemote(), Random(1), Random(2), sourcePackageFor = { null })
    private val random = Random(422)

    @Test fun mixedLibraries() {
        checkQueries()
        val hidden = app.save(CategoryEntity(name = "Hidden", isHidden = true))
        val shown = app.save(CategoryEntity(name = "Shown"))
        repeat(32) { book ->
            val novel = app.save(NovelEntity(
                sourceId = if (book % 4 == 0) 0 else 9, url = "/$book", title = "Book $book",
                favorite = random.nextBoolean(), categoryId = listOf(hidden, shown, null)[book % 3],
                notifyOnNewChapters = random.nextBoolean(), notifyOnNewLockedChapters = random.nextBoolean(),
            ))
            repeat(random.nextInt(28)) {
                val read = random.nextBoolean()
                val chapter = app.save(ChapterEntity(
                    novelId = novel, url = address(), name = "Page $it", read = read,
                    downloadStatus = random.nextInt(8), locked = random.nextBoolean(),
                    firstReadAt = if (random.nextBoolean()) random.nextInt(20).toLong() else null,
                    wordCount = random.nextInt(3000),
                ))
                if (random.nextInt(5) == 0) app.identify(chapter, "Page $it", listed = false)
                if (random.nextBoolean()) SyncIncognito.keepMark(app.database.support, chapter, read, onlyHere = 1)
            }
            repeat(random.nextInt(20)) {
                app.exec(
                    """INSERT INTO library_updates (novelId, sourcePackage, novelUrl, novelTitle, chapterUrl,
                         chapterName, chapterNumber, foundAt, locked, unlockedFromLocked)
                       VALUES (?, '', ?, '', ?, '', 0, ?, 0, 0)""",
                    novel, "/$book", address(), random.nextInt(5).toLong(),
                )
            }
            app.exec("""UPDATE library_updates SET chapterId=(
                SELECT MIN(id) FROM chapters WHERE novelId=library_updates.novelId AND url=chapterUrl)
                WHERE novelId=? AND id%4!=0""", novel)
            if (book % 4 == 3) checkQueries()
        }
    }

    // Repeated within and across books. Some addresses occur only on one side of the join.
    private fun address() = listOf("", "#", "/1", "/2", "1/2", "é", "E", "e")[random.nextInt(8)]

    private fun checkQueries() {
        fun rows(query: String, columns: Int) = app.database.sql.query(query) { row ->
            List(columns) { row.long(it) }
        }
        val matches = """(ch.id=u.chapterId OR (u.chapterId IS NULL AND ch.url NOT IN ('','#')
            AND (SELECT COUNT(*) FROM chapters q WHERE q.novelId=ch.novelId AND q.url=ch.url)=1))"""
        assertEquals(
            rows("SELECT DISTINCT ch.id FROM chapters ch JOIN library_updates u ON u.novelId = ch.novelId AND u.chapterUrl = ch.url AND $matches WHERE ch.id NOT IN ($UNLISTED_CHAPTERS) ORDER BY ch.id", 1),
            rows("$LOGGED_CHAPTERS_QUERY ORDER BY ch.id", 1),
        )
        assertEquals(
            rows("SELECT * FROM ($ALL_CHAPTER_STATS_QUERY) WHERE novelId IN (SELECT id FROM novels WHERE favorite = 1) ORDER BY novelId", 6),
            rows("$FAVORITE_CHAPTER_STATS_QUERY ORDER BY c.novelId", 6),
        )
        for (hidden in 0..1) {
            val shown = """WITH shown AS (
                SELECT n.* FROM novels n LEFT JOIN categories c ON c.id = n.categoryId
                WHERE $hidden = 0 OR IFNULL(c.isHidden, 0) = 0
            )"""
            for (cutoff in 0..4) {
                val original = """$shown SELECT COUNT(DISTINCT ch.id) FROM library_updates u
                    JOIN shown n ON n.id = u.novelId
                    JOIN chapters ch ON ch.novelId = u.novelId AND ch.url = u.chapterUrl
                    WHERE $matches AND ch.id NOT IN ($UNLISTED_CHAPTERS) AND ch.read = 0 AND u.foundAt > $cutoff"""
                fun count(query: String) = app.long(query.replace(":excludeHidden", "$hidden").replace(":foundAfter", "$cutoff"))
                assertEquals(app.long(original), count(BOUND_COUNT.replace(":subscribed", "0")))
                val subscribed = "$original AND (n.notifyOnNewChapters = 1 OR n.notifyOnNewLockedChapters = 1)"
                assertEquals(app.long(subscribed), count(BOUND_COUNT.replace(":subscribed", "1")))
            }

            val visible = "FROM chapters c JOIN shown n ON n.id = c.novelId"
            val listed = "c.id NOT IN ($UNLISTED_CHAPTERS)"
            val favorites = "$visible WHERE n.favorite = 1 AND $listed"
            assertEquals(
                rows("""$shown SELECT (SELECT COUNT(*) FROM shown WHERE favorite = 1),
                    (SELECT COUNT(*) $favorites), (SELECT COUNT(*) $favorites AND c.read = 0),
                    (SELECT COUNT(*) $visible WHERE c.downloadStatus IN (3, 5, 6, 7))""", 4),
                rows(LIBRARY_STATS_QUERY.replace(":excludeHidden", "$hidden"), 4),
            )
            val opened = "$visible WHERE c.firstReadAt IS NOT NULL"
            assertEquals(
                rows("""$shown SELECT (SELECT COUNT(*) $opened), (SELECT COALESCE(SUM(c.wordCount), 0) $opened),
                    (SELECT COUNT(DISTINCT c.novelId) $opened),
                    (SELECT COUNT(*) FROM shown n WHERE EXISTS (SELECT 1 FROM chapters WHERE novelId = n.id)
                       AND NOT EXISTS (SELECT 1 FROM chapters c WHERE c.novelId = n.id AND c.firstReadAt IS NULL AND $listed)),
                    (SELECT MIN(c.firstReadAt) $opened), (SELECT MAX(c.firstReadAt) $opened)""", 6),
                rows(READING_STATS_QUERY.replace(":excludeHidden", "$hidden"), 6),
            )
        }
    }
}
