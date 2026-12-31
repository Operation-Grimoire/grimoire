package io.grimoire.app.data.local.dao

import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.sync.LibraryInstall
import io.grimoire.app.data.sync.StandInRemote
import java.util.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChapterAccessTest {
    private val app = LibraryInstall(StandInRemote(), Random(1), Random(2))

    private fun chapters(size: Int) {
        app.exec("DELETE FROM chapters")
        app.exec("""
            WITH RECURSIVE seq(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM seq WHERE i<?)
            INSERT INTO chapters(id,novelId,url,name,uploadDate,chapterNumber,read,readProgress,
                readAnchorItemIndex,readAnchorItemOffset,downloadStatus,queueOrder,wordCount,locked)
            SELECT i,1,CASE WHEN i<=2 THEN 'gate' ELSE 'p'||i END,'chapter',0,i,0,0,0,0,0,0,0,0 FROM seq
        """, size.toLong())
    }

    @Test fun downloadAllGroupsLinksOncePerBook() {
        app.save(NovelEntity(sourceId=9, url="/book", title="Book"))
        fun cost(size: Int): Long {
            chapters(size)
            val sql = app.database.sql
            val steps = app.database.instructions {
                val ids = (1..size).toList()
                val books = ids.chunked(999).flatMapTo(HashSet()) { chunk ->
                    sql.query(DOWNLOAD_BOOKS.replace(":ids", chunk.joinToString())) { it.long(0)!! }
                }
                val unique = sql.query(SINGLE_DOWNLOAD_LINKS.replace(":books", books.joinToString())) { it.long(0)!! }
                for (chunk in unique.chunked(995)) {
                    app.exec(REQUEST_DOWNLOADS.replace(":ids", chunk.joinToString())
                        .replace(":previousStatuses", "0").replace(":status", "1").replace(":unlocked", "1"))
                }
            }
            assertEquals(size - 2L, app.long("SELECT COUNT(*) FROM chapters WHERE downloadStatus=1"))
            return steps
        }
        val small = cost(1_000)
        val large = cost(5_000)
        assertTrue("$small to $large", large < small * 8)
    }

    @Test fun missingBindingsUseOnlyTheOneUnrestrictedLiveChapter() {
        app.save(NovelEntity(sourceId=9, url="/book", title="Book"))
        chapters(6)
        app.exec("""
            INSERT INTO library_updates(novelId,sourcePackage,novelUrl,novelTitle,chapterUrl,chapterName,
                chapterNumber,foundAt,locked,unlockedFromLocked,chapterId)
            SELECT novelId,'pkg','/book','Book',url,name,chapterNumber,1,0,0,
                CASE WHEN id=3 THEN 999 ELSE NULL END FROM chapters
        """)
        fun count() = app.long(BOUND_COUNT.replace(":excludeHidden","0").replace(":foundAfter","0").replace(":subscribed","0"))
        assertEquals(4L, count())
        app.exec("INSERT INTO chapter_addresses VALUES(9,'/book',0,'p4',1,'SHARED',0,0,0,0,0)")
        assertEquals(3L, count())
        assertEquals(listOf(3L,5L,6L), app.database.sql.query("$LOGGED_CHAPTERS_QUERY ORDER BY ch.id") { it.long(0) })
    }
}
