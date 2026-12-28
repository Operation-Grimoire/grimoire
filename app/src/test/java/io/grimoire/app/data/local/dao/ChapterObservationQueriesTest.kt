package io.grimoire.app.data.local.dao

import io.grimoire.app.data.download.ChapterDownloadStatus
import io.grimoire.app.data.local.entity.NovelChapterStats
import io.grimoire.app.data.local.entity.counts
import io.grimoire.app.data.local.entity.effectiveTotal
import io.grimoire.app.data.local.entity.readPercent
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.reading.readTimesSince
import io.grimoire.app.data.sync.LibraryDatabase
import io.grimoire.app.data.sync.LibraryInstall
import io.grimoire.app.data.sync.StandInRemote
import io.grimoire.app.domain.migration.migratedChapters
import io.grimoire.app.domain.migration.recordMigratedReadReceipts
import io.grimoire.reading.NovelKey
import kotlinx.coroutines.runBlocking
import io.grimoire.ui.library.unreadCount
import java.sql.DriverManager
import java.util.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChapterObservationQueriesTest {
    @Test fun statsAreScopedToOneNovelIncludingNonFavorites() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { db ->
            db.createStatement().use { sql ->
                sql.execute("CREATE TABLE chapters (id INTEGER PRIMARY KEY, novelId INTEGER, read INTEGER, downloadStatus INTEGER, locked INTEGER)")
                sql.execute("CREATE TABLE source_chapter_identities (chapterId INTEGER, listed INTEGER)")
                sql.execute("INSERT INTO chapters (novelId, read, downloadStatus, locked) VALUES (1,1,3,0),(1,0,5,1),(2,1,6,1),(2,1,7,0)")
            }
            db.prepareStatement(NOVEL_CHAPTER_STATS_QUERY).use { query ->
                query.setLong(1, 1)
                query.executeQuery().use { rows ->
                    rows.next()
                    assertEquals(1L, rows.getLong("novelId"))
                    assertEquals(2, rows.getInt("total"))
                    assertEquals(1, rows.getInt("readCount"))
                    assertEquals(2, rows.getInt("downloadedCount"))
                    assertEquals(1, rows.getInt("lockedCount"))
                    assertFalse(rows.next())
                }
                query.setLong(1, 99)
                query.executeQuery().use { assertFalse(it.next()) }
            }
        }
    }

    /** A chapter of a source EPUB that the file here does not have keeps its mark, and no count or list has it. */
    @Test fun aChapterTheFileDoesNotHaveIsNotCounted() {
        val app = LibraryInstall(StandInRemote(), Random(1), Random(2))
        val novel = app.save(NovelEntity(sourceId = 7, url = "/n1", title = "Novel", favorite = true))
        val chapters = (0..2).map { app.save(ChapterEntity(novelId = novel, url = "/n1/$it", name = "Chapter", chapterNumber = it + 1f, read = it < 2, firstReadAt = if (it < 2) 5 else null)) }
        fun counts() = app.database.sql.query(NOVEL_CHAPTER_STATS_QUERY.replace(":novelId", "$novel"), emptyList()) { it.long(1) to it.long(2) }.single()
        fun library() = app.database.sql.query(LIBRARY_STATS_QUERY.replace(":excludeHidden", "0"), emptyList()) { it.long(1) to it.long(2) }.single()
        fun finished() = app.database.sql.query(READING_STATS_QUERY.replace(":excludeHidden", "0"), emptyList()) { it.long(0) to it.long(3) }.single()
        fun listed() = app.database.sql.query(CHAPTER_METADATA_IN_READING_ORDER_QUERY.replace(":novelId", "$novel"), emptyList()) { it.long(0)!! }
        app.identify(chapters[0], "Chapter")
        assertEquals(chapters, listed())
        assertEquals(3L to 2L, counts())
        app.identify(chapters[2], "Chapter", listed = false)
        assertEquals(chapters.take(2), listed())
        assertEquals(2L to 2L, counts())
        assertEquals(2L to 0L, library())
        assertEquals("What was read stays read", 2L to 1L, finished())
        for (query in listOf(ALL_CHAPTER_STATS_QUERY, FAVORITE_CHAPTER_STATS_QUERY)) {
            assertEquals(2L, app.database.sql.query(query, emptyList()) { it.long(1) }.single())
        }
    }

    @Test fun aReadLockedChapterDoesNotHideAnUnreadOne() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { db ->
            db.createStatement().use { sql ->
                sql.execute("CREATE TABLE chapters (id INTEGER PRIMARY KEY, novelId INTEGER, read INTEGER, downloadStatus INTEGER, locked INTEGER)")
                sql.execute("CREATE TABLE source_chapter_identities (chapterId INTEGER, listed INTEGER)")
                sql.execute("CREATE TABLE novels (id INTEGER, favorite INTEGER)")
                sql.execute("INSERT INTO novels VALUES (1,1),(2,0)")
                // Ten chapters: three locked and read, one locked and unread, and four of the other six read.
                repeat(3) { sql.execute("INSERT INTO chapters (novelId, read, downloadStatus, locked) VALUES (1,1,0,1)") }
                sql.execute("INSERT INTO chapters (novelId, read, downloadStatus, locked) VALUES (1,0,0,1)")
                repeat(4) { sql.execute("INSERT INTO chapters (novelId, read, downloadStatus, locked) VALUES (1,1,0,0)") }
                repeat(2) { sql.execute("INSERT INTO chapters (novelId, read, downloadStatus, locked) VALUES (1,0,0,0)") }
                sql.execute("INSERT INTO chapters (novelId, read, downloadStatus, locked) VALUES (2,0,0,0)")
                val novels = mapOf(
                    NOVEL_CHAPTER_STATS_QUERY.replace(":novelId", "1") to 1,
                    ALL_CHAPTER_STATS_QUERY to 2,
                    FAVORITE_CHAPTER_STATS_QUERY to 1,
                )
                for ((query, count) in novels) {
                    val all = sql.executeQuery(query).use { rows ->
                        buildList {
                            while (rows.next()) add(
                                NovelChapterStats(
                                    novelId = rows.getLong("novelId"),
                                    total = rows.getInt("total"),
                                    readCount = rows.getInt("readCount"),
                                    downloadedCount = rows.getInt("downloadedCount"),
                                    lockedCount = rows.getInt("lockedCount"),
                                    lockedReadCount = rows.getInt("lockedReadCount"),
                                ),
                            )
                        }
                    }
                    assertEquals(count, all.size)
                    val stats = all.single { it.novelId == 1L }
                    assertEquals(9, stats.effectiveTotal(includeLocked = false))
                    assertEquals(10, stats.effectiveTotal(includeLocked = true))
                    assertEquals(77, stats.readPercent(includeLocked = false))
                    assertEquals(70, stats.readPercent(includeLocked = true))
                    assertEquals(2, stats.counts().unreadCount(includeLocked = false))
                    assertEquals(3, stats.counts().unreadCount(includeLocked = true))
                }
            }
        }
    }

    @Test fun countIncludesRefreshesAndHonorsHiddenCategories() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { db ->
            db.createStatement().use { sql ->
                sql.execute("CREATE TABLE chapters (novelId INTEGER, downloadStatus INTEGER)")
                sql.execute("CREATE TABLE novels (id INTEGER, categoryId INTEGER)")
                sql.execute("CREATE TABLE categories (id INTEGER, isHidden INTEGER)")
                sql.execute("INSERT INTO categories VALUES (10,1),(20,0)")
                sql.execute("INSERT INTO novels VALUES (1,10),(2,20),(3,NULL)")
                for (novel in 1..3) for (status in ChapterDownloadStatus.entries.indices) {
                    sql.execute("INSERT INTO chapters VALUES ($novel,$status)")
                }
                val query = DOWNLOAD_COUNT_QUERY.replace(
                    ":statuses", ChapterDownloadStatus.IN_FLIGHT_ORDINALS.joinToString(","),
                )
                db.prepareStatement(query).use { count ->
                    count.setBoolean(1, false)
                    count.executeQuery().use { it.next(); assertEquals(12, it.getInt(1)) }
                    count.setBoolean(1, true)
                    count.executeQuery().use { it.next(); assertEquals(8, it.getInt(1)) }
                    sql.execute("UPDATE chapters SET downloadStatus=3 WHERE downloadStatus IN (1,2,5,6)")
                    count.executeQuery().use { it.next(); assertEquals(0, it.getInt(1)) }
                }
            }
        }
    }

    @Test fun readTimesLeaveOutHiddenNovelsAndWhatWasReadInIncognito() {
        library { sql, query ->
            sql("INSERT INTO chapters VALUES (1,1,'/a',500),(2,1,'/incognito',600),(3,1,'/old',10),(4,1,'/unread',NULL),(5,2,'/b',700),(6,3,'/c',800)")
            sql("INSERT INTO reading_state_receipts VALUES (1),(2),(3),(5),(6)")
            sql("INSERT INTO reading_history VALUES (1,'/n1','/a',1),(1,'/n1','/old',1),(1,'/n1','/unread',1),(2,'/n2','/b',1),(NULL,'/n3','/c',1)")
            val read = { hidden: Int -> query(CHAPTER_READ_TIMES_QUERY.replace(":since", "100").replace(":excludeHidden", "$hidden")) }
            assertEquals(listOf(500L, 700L, 800L), read(0).sortedBy { it })
            assertEquals(listOf(700L, 800L), read(1).sortedBy { it })
        }
    }

    /**
     * Sync brings that a chapter is read and when, but only the last opened chapter of a novel into
     * History. A chapter finished on this device has a receipt, one finished on another has none.
     */
    @Test fun readTimesCountWhatWasFinishedOnAnotherDevice() {
        val app = LibraryInstall(StandInRemote(), Random(1), Random(2))
        val novel = app.save(NovelEntity(sourceId = 7, url = "/n1", title = "Novel", favorite = true))
        fun read(url: String, at: Long, here: Boolean = false) {
            val id = app.save(ChapterEntity(novelId = novel, url = url, name = "Chapter", read = true, firstReadAt = at))
            if (here) app.exec("INSERT INTO reading_state_receipts VALUES (?, ?, '')", id, url)
        }
        // Read on the computer; the last one is in History here.
        read("/1", 501)
        read("/2", 502)
        read("/3", 503)
        app.open(novel, "/3", 503)
        // Finished here in Incognito, or marked as read here without being opened.
        read("/4", 600, here = true)
        // The same, and since moved to another source or address, where the receipt does not follow it.
        read("/9", 650)
        app.exec("INSERT INTO read_requests (chapterId, read, at, onlyHere) SELECT id, 1, 0, 2 FROM chapters WHERE url = '/9'")
        // At the same address in another source, read here in Incognito: opened there, not in this one.
        val other = app.save(NovelEntity(sourceId = 8, url = "/n1", title = "Elsewhere", favorite = true))
        app.exec("INSERT INTO reading_state_receipts VALUES (?, '/3', '')",
            app.save(ChapterEntity(novelId = other, url = "/3", name = "Chapter", read = true, firstReadAt = 660)))
        // Marked as read on the computer, all at once.
        for (chapter in 5..8) read("/$chapter", 700)
        val query = CHAPTER_READ_TIMES_QUERY.replace(":since", "100").replace(":excludeHidden", "1")
        assertEquals(listOf(501L, 502L, 503L), app.database.sql.query(query, emptyList()) { it.long(0)!! }.sorted())
    }

    @Test fun clearingReadingHistoryExcludesPriorChaptersWhereverTheyWereRead() {
        val app = LibraryInstall(StandInRemote(), Random(1), Random(2))
        val novel = app.save(NovelEntity(sourceId = 7, url = "/n1", title = "Novel", favorite = true))
        // Finished locally before clear (has receipt + History row).
        val localBefore = app.save(ChapterEntity(novelId = novel, url = "/1", name = "Ch 1", read = true, firstReadAt = 500))
        app.exec("INSERT INTO reading_state_receipts VALUES (?, 'c1', '')", localBefore)
        app.open(novel, "/1", 500)
        // Finished on another device before clear (no receipt, no History row).
        app.save(ChapterEntity(novelId = novel, url = "/2", name = "Ch 2", read = true, firstReadAt = 600))
        // Finished on another device at the exact clear timestamp.
        app.save(ChapterEntity(novelId = novel, url = "/3", name = "Ch 3", read = true, firstReadAt = 700))

        fun count(since: Long) = app.database.sql.query(
            CHAPTER_READ_TIMES_QUERY.replace(":since", "$since").replace(":excludeHidden", "0"),
            emptyList(),
        ) { it.long(0)!! }.sorted()

        assertEquals(listOf(500L, 600L, 700L), count(readTimesSince(periodStart = 100L, clearedAt = 0L)))

        // User clears reading history at t = 700: reading_history emptied and clearedAt = 700 recorded.
        app.exec("DELETE FROM reading_history")
        val clearedAt = 700L
        assertEquals(emptyList<Long>(), count(readTimesSince(periodStart = 100L, clearedAt = clearedAt)))

        // New reads after clearing (both local and from another device) count again.
        val localAfter = app.save(ChapterEntity(novelId = novel, url = "/4", name = "Ch 4", read = true, firstReadAt = 800))
        app.exec("INSERT INTO reading_state_receipts VALUES (?, 'c4', '')", localAfter)
        app.open(novel, "/4", 800)
        app.save(ChapterEntity(novelId = novel, url = "/5", name = "Ch 5", read = true, firstReadAt = 900))
        assertEquals(listOf(800L, 900L), count(readTimesSince(periodStart = 100L, clearedAt = clearedAt)))
    }

    @Test fun migratingANovelDoesNotDoubleCountChaptersOrLeakIncognitoReads() = runBlocking {
        val app = LibraryInstall(StandInRemote(), Random(1), Random(2))
        val sourceNovelId = app.save(NovelEntity(sourceId = 7, url = "/src", title = "Novel", favorite = true))
        val targetNovelId = app.save(NovelEntity(sourceId = 8, url = "/dst", title = "Novel", favorite = false))

        // 1. Read normally on this device (receipt + reading_history).
        val s1 = app.save(ChapterEntity(novelId = sourceNovelId, url = "/s1", name = "Chapter 1", chapterNumber = 1f, read = true, firstReadAt = 501))
        app.exec("INSERT INTO reading_state_receipts VALUES (?, 'c1', '')", s1)
        app.open(sourceNovelId, "/s1", 501)
        // 2. Finished on another device (no receipt, no reading_history).
        val s2 = app.save(ChapterEntity(novelId = sourceNovelId, url = "/s2", name = "Chapter 2", chapterNumber = 2f, read = true, firstReadAt = 502))
        // 3. Finished in Incognito on this device (receipt only, no reading_history, even without read_requests).
        val s3 = app.save(ChapterEntity(novelId = sourceNovelId, url = "/s3", name = "Chapter 3", chapterNumber = 3f, read = true, firstReadAt = 503))
        app.exec("INSERT INTO reading_state_receipts VALUES (?, 'c3', '')", s3)

        val sourceChapters = listOf(
            ChapterEntity(id = s1, novelId = sourceNovelId, url = "/s1", name = "Chapter 1", chapterNumber = 1f, read = true, firstReadAt = 501),
            ChapterEntity(id = s2, novelId = sourceNovelId, url = "/s2", name = "Chapter 2", chapterNumber = 2f, read = true, firstReadAt = 502),
            ChapterEntity(id = s3, novelId = sourceNovelId, url = "/s3", name = "Chapter 3", chapterNumber = 3f, read = true, firstReadAt = 503),
        )
        val t1 = app.save(ChapterEntity(novelId = targetNovelId, url = "/t1", name = "Chapter 1", chapterNumber = 1f))
        val t2 = app.save(ChapterEntity(novelId = targetNovelId, url = "/t2", name = "Chapter 2", chapterNumber = 2f))
        val t3 = app.save(ChapterEntity(novelId = targetNovelId, url = "/t3", name = "Chapter 3", chapterNumber = 3f))
        val targetChapters = listOf(
            ChapterEntity(id = t1, novelId = targetNovelId, url = "/t1", name = "Chapter 1", chapterNumber = 1f),
            ChapterEntity(id = t2, novelId = targetNovelId, url = "/t2", name = "Chapter 2", chapterNumber = 2f),
            ChapterEntity(id = t3, novelId = targetNovelId, url = "/t3", name = "Chapter 3", chapterNumber = 3f),
        )

        val migrated = migratedChapters(sourceChapters, targetChapters)
        for (entry in migrated) {
            app.exec(
                "UPDATE chapters SET read = ?, readProgress = ?, firstReadAt = ? WHERE id = ?",
                if (entry.chapter.read) 1 else 0, entry.chapter.readProgress.toDouble(), entry.chapter.firstReadAt, entry.chapter.id,
            )
        }
        val receipts = mutableListOf<String>()
        recordMigratedReadReceipts(
            targetNovel = NovelKey(8, "/dst"),
            migrated = migrated,
            targetHadFirstRead = emptySet(),
            putState = { app.exec("INSERT OR REPLACE INTO reading_states VALUES (?, ?)", it.chapterId, it.state) },
            putReceipt = {
                receipts += it.receipt
                app.exec("INSERT OR REPLACE INTO reading_state_receipts VALUES (?, ?, ?)", it.chapterId, it.commandId, it.receipt)
            },
        )
        assertEquals(3, receipts.size)
        for (raw in receipts) {
            val decoded = io.grimoire.reading.storage.decodeReadingStateReceipt(raw)
            assertTrue(Regex("[a-f0-9]{64}").matches(decoded.fingerprint))
        }

        val times = app.database.sql.query(
            CHAPTER_READ_TIMES_QUERY.replace(":since", "100").replace(":excludeHidden", "0"),
            emptyList(),
        ) { it.long(0)!! }.sorted()
        // Chapter 1 (local) and Chapter 2 (remote) each count once; Chapter 3 (Incognito) never counts.
        assertEquals(listOf(501L, 502L), times)
    }

    @Test fun theLastOpenedTimeNeverComesFromAHiddenNovel() {
        library { sql, query ->
            val last = { hidden: Int -> query(LAST_OPENED_QUERY.replace(":excludeHidden", "$hidden")).single() }
            assertEquals(null, last(1))
            sql("INSERT INTO reading_history VALUES (2,'/n2','/b',100),(99,'/gone','/x',200),(1,'/n1','/a',300),(NULL,'/n1','/a2',400)")
            assertEquals(400L, last(0))
            assertEquals(200L, last(1))
        }
    }

    @Test fun historyLeavesOutHiddenNovels() {
        for ((table, all) in listOf("reading_history" to READING_HISTORY_QUERY, "browsing_history" to BROWSING_HISTORY_QUERY)) {
            library { sql, query ->
                val times = { hidden: Int -> query(all.replace("h.*", "h.openedAt").replace(":excludeHidden", "$hidden")) }
                assertEquals(table, emptyList<Long?>(), times(1))
                // Another source has a novel at the address of the hidden one, in an open category.
                sql("INSERT INTO novels VALUES (4,'/n1',20)")
                sql("INSERT INTO $table (novelId, novelUrl, openedAt) VALUES (1,'/n1',700),(NULL,'/n1',600),(4,'/n1',500),(1,'/moved',400),(2,'/n2',300),(3,'/n3',200),(99,'/gone',100)")
                assertEquals(table, listOf(700L, 600L, 500L, 400L, 300L, 200L, 100L), times(0))
                assertEquals(table, listOf(300L, 200L, 100L), times(1))
                if (table == "reading_history") {
                    assertEquals(300L, query(LAST_OPENED_QUERY.replace(":excludeHidden", "1")).single())
                }
            }
        }
    }

    /** On the app's own tables and indexes: these run again whenever a chapter or History changes. */
    @Test fun historyAndNovelsAreNotScannedAgainForEachRow() {
        val db = LibraryDatabase()
        assertEquals(emptyList<String>(), db.repeatedScans(CHAPTER_READ_TIMES_QUERY))
        assertEquals(emptyList<String>(), db.repeatedScans(LAST_OPENED_QUERY))
        assertEquals(emptyList<String>(), db.repeatedScans(READING_HISTORY_QUERY))
        assertEquals(emptyList<String>(), db.repeatedScans(BROWSING_HISTORY_QUERY))

        // What the queries were before: the check has to see it.
        val byChapter = "SELECT 1 FROM chapters ch JOIN novels n ON n.id = ch.novelId WHERE EXISTS " +
            "(SELECT 1 FROM reading_history h WHERE h.novelUrl = n.url AND h.chapterUrl = ch.url)"
        val byHistory = "SELECT 1 FROM reading_history h WHERE NOT EXISTS " +
            "(SELECT 1 FROM novels n WHERE n.id = h.novelId OR n.url = h.novelUrl)"
        val joined = "SELECT 1 FROM chapters ch CROSS JOIN reading_history h WHERE h.chapterUrl > ch.url"
        for (slow in listOf(byChapter, byHistory, joined)) assertEquals(slow, 1, db.repeatedScans(slow).size)
    }

    /** The tables [query] reads from start to end once for each row of another. */
    private fun LibraryDatabase.repeatedScans(query: String): List<String> {
        class Step(val id: Long, val parent: Long, val does: String)
        val arguments = Regex(":\\w+").findAll(query).map { it.value }.distinct().map { 1L }.toList()
        val steps = sql.query("EXPLAIN QUERY PLAN $query", arguments) { Step(it.long(0)!!, it.long(1)!!, it.text(3)!!) }
        val byId = steps.associateBy { it.id }
        fun Step.repeats(): Boolean {
            val outer = byId[parent]
            // A step after another one of the same query runs for each of its rows.
            val inner = steps.any { it.parent == parent && it.id < id && (it.does.startsWith("SCAN") || it.does.startsWith("SEARCH")) }
            return inner || (outer != null && outer.does.startsWith("CORRELATED"))
        }
        return steps.filter { it.does.startsWith("SCAN") && it.repeats() }.map { it.does }
    }

    @Test fun statisticsLeaveOutHiddenNovelsWhileTheyAreLocked() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { db ->
            db.createStatement().use { sql ->
                sql.execute("CREATE TABLE chapters (id INTEGER PRIMARY KEY, novelId INTEGER, wordCount INTEGER, firstReadAt INTEGER, read INTEGER, downloadStatus INTEGER)")
                sql.execute("CREATE TABLE source_chapter_identities (chapterId INTEGER, listed INTEGER)")
                sql.execute("CREATE TABLE novels (id INTEGER, favorite INTEGER, categoryId INTEGER)")
                sql.execute("CREATE TABLE categories (id INTEGER, isHidden INTEGER)")
                sql.execute("INSERT INTO categories VALUES (10,1),(20,0)")
                sql.execute("INSERT INTO novels VALUES (1,1,10),(2,1,20),(3,0,NULL)")
                sql.execute("INSERT INTO chapters (novelId, wordCount, firstReadAt, read, downloadStatus) VALUES (1,100,5,1,3),(2,200,50,1,3),(2,0,NULL,0,0),(3,400,70,1,5)")
                fun row(query: String, hidden: Int) = sql.executeQuery(query.replace(":excludeHidden", "$hidden")).use { rows ->
                    rows.next()
                    (1..rows.metaData.columnCount).associate { rows.metaData.getColumnLabel(it) to rows.getLong(it) }
                }
                assertEquals(
                    mapOf("chaptersRead" to 3L, "wordsRead" to 700L, "novelsStarted" to 3L, "novelsCompleted" to 2L, "firstReadAt" to 5L, "lastReadAt" to 70L),
                    row(READING_STATS_QUERY, 0),
                )
                assertEquals(
                    mapOf("chaptersRead" to 2L, "wordsRead" to 600L, "novelsStarted" to 2L, "novelsCompleted" to 1L, "firstReadAt" to 50L, "lastReadAt" to 70L),
                    row(READING_STATS_QUERY, 1),
                )
                assertEquals(
                    mapOf("favoriteNovels" to 2L, "libraryChapters" to 3L, "libraryUnreadChapters" to 1L, "downloadedChapters" to 3L),
                    row(LIBRARY_STATS_QUERY, 0),
                )
                assertEquals(
                    mapOf("favoriteNovels" to 1L, "libraryChapters" to 2L, "libraryUnreadChapters" to 1L, "downloadedChapters" to 2L),
                    row(LIBRARY_STATS_QUERY, 1),
                )
            }
        }
    }

    /** Novel 1 is in a hidden category, 2 in an open one and 3 in none. */
    private fun library(test: (sql: (String) -> Unit, query: (String) -> List<Long?>) -> Unit) {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { db ->
            db.createStatement().use { statement ->
                statement.execute("CREATE TABLE chapters (id INTEGER, novelId INTEGER, url TEXT, firstReadAt INTEGER)")
                statement.execute("CREATE TABLE reading_state_receipts (chapterId INTEGER)")
                statement.execute("CREATE TABLE read_requests (chapterId INTEGER, onlyHere INTEGER)")
                statement.execute("CREATE TABLE novels (id INTEGER, url TEXT, categoryId INTEGER)")
                statement.execute("CREATE TABLE categories (id INTEGER, isHidden INTEGER)")
                statement.execute("CREATE TABLE reading_history (novelId INTEGER, novelUrl TEXT, chapterUrl TEXT, openedAt INTEGER)")
                statement.execute("CREATE TABLE browsing_history (novelId INTEGER, novelUrl TEXT, openedAt INTEGER)")
                statement.execute("INSERT INTO categories VALUES (10,1),(20,0)")
                statement.execute("INSERT INTO novels VALUES (1,'/n1',10),(2,'/n2',20),(3,'/n3',NULL)")
                test({ statement.execute(it) }) { query ->
                    statement.executeQuery(query).use { rows ->
                        buildList { while (rows.next()) add(rows.getLong(1).takeUnless { rows.wasNull() }) }
                    }
                }
            }
        }
    }
}
