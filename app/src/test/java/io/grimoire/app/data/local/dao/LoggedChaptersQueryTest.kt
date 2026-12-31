package io.grimoire.app.data.local.dao

import io.grimoire.app.data.sync.LibraryDatabase
import org.junit.Assert.assertEquals
import org.junit.Test

class LoggedChaptersQueryTest {
    private val db = LibraryDatabase()

    @Test fun `only chapters the log names, each once, and the address counts with its novel`() {
        for (novel in 1L..2L) {
            db.sql.execute(
                "INSERT INTO novels (id, sourceId, url, title, genres, status, favorite, lastUpdated, chapterSortOrder, lastReadAt, " +
                    "lastAccessedAt, readerTextAlign, notifyOnNewChapters, notifyOnNewLockedChapters, autoDownloadNewChapters) " +
                    "VALUES (?, ?, ?, 'Novel', '', 0, 1, 0, 0, 0, 0, 0, 0, 0, 0)",
                listOf(novel, novel, "/$novel"),
            )
            for (chapter in listOf("/a", "/b")) db.sql.execute(
                "INSERT INTO chapters (novelId, url, name, uploadDate, chapterNumber, read, readProgress, readAnchorItemIndex, " +
                    "readAnchorItemOffset, downloadStatus, queueOrder, wordCount, locked) VALUES (?, ?, 'Chapter', 0, 1, 0, 0, 0, 0, 0, 0, 0, 0)",
                listOf(novel, chapter),
            )
        }
        for ((novel, chapter) in listOf(1L to "/a", 1L to "/a", 2L to "/b", 2L to "/gone")) db.sql.execute(
            "INSERT INTO library_updates (novelId, sourcePackage, novelUrl, novelTitle, chapterUrl, chapterName, chapterNumber, foundAt, " +
                "locked, unlockedFromLocked) VALUES (?, 'pkg', '/n', 'Novel', ?, 'Chapter', 1, 1, 0, 0)",
            listOf(novel, chapter),
        )
        assertEquals(0, db.sql.query(LOGGED_CHAPTERS_QUERY) { it.long(0) }.size)
        db.sql.execute("""UPDATE library_updates SET chapterId=(SELECT id FROM chapters
            WHERE novelId=library_updates.novelId AND url=chapterUrl)""")
        assertEquals(listOf(1L to "/a", 2L to "/b"), db.sql.query(LOGGED_CHAPTERS_QUERY) { it.long(1)!! to it.text(2)!! }.sortedBy { it.first })
    }
}
