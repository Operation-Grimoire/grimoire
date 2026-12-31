package io.grimoire.app.data.local

import android.database.sqlite.SQLiteDatabase
import android.os.SystemClock
import android.util.Log
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.grimoire.app.data.book.SourceShelf
import io.grimoire.app.data.book.hasLastingAddress
import io.grimoire.app.data.sync.SYNC_SCHEMA_CALLBACK
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.security.MessageDigest

/** From Room 45 to 46 with a large library, on the device's SQLite, and then the move of its source EPUBs. */
@RunWith(AndroidJUnit4::class)
class EpubNumbersUpgradeTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private var shelf: SourceShelf? = null

    private fun open(): SourceShelf = Room.databaseBuilder(context, AppDatabase::class.java, NAME).addMigrations(MIGRATION_45_46)
        .addCallback(DOWNLOAD_SCHEMA_CALLBACK).addCallback(SYNC_SCHEMA_CALLBACK).build().let { SourceShelf(context, it) }.also { shelf = it }

    @Before fun setUp() { context.deleteDatabase(NAME) }
    @After fun cleanUp() {
        shelf?.close()
        context.deleteDatabase(NAME)
    }

    private fun raw(): SQLiteDatabase = SQLiteDatabase.openDatabase(context.getDatabasePath(NAME).path, null, SQLiteDatabase.OPEN_READWRITE)

    /** Of every table: its columns, and every value in it. */
    private fun SQLiteDatabase.contents(): Map<String, String> =
        rawQuery("SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT IN ('room_master_table', 'android_metadata') ORDER BY name", null).use { tables ->
            buildMap {
                while (tables.moveToNext()) {
                    val digest = MessageDigest.getInstance("SHA-256")
                    val name = tables.getString(0)
                    rawQuery("SELECT * FROM `$name` ORDER BY 1, 2", null).use { row ->
                        digest.update(row.columnNames.joinToString().toByteArray())
                        while (row.moveToNext()) for (i in 0 until row.columnCount) digest.update((row.getString(i) ?: "-").toByteArray() + 0)
                    }
                    put(name, digest.digest().joinToString("") { "%02x".format(it) })
                }
            }
        }

    @Test fun aLargeLibraryOpensAtOnceAndItsBooksMoveWithEverything() = runBlocking {
        val before = open()
        // Books are full of text: that is what a slow upgrade would copy.
        val pages = List(CHAPTERS) { "Chapter ${it + 1}" to "What page $it tells. ".repeat(500) }
        val books = List(BOOKS) { n -> before.numbered(SourceShelf.epub(listOf("Book $n" to "By nobody.", "Volume $n" to "") + pages), "/epub/$n") }
        for (book in books) before.rows(book).let { rows ->
            before.database.chapterDao().setRead(rows[3].id, true)
            before.database.chapterDao().setReadAnchor(rows[4].id, .4f, 3, 25)
        }
        val files = books.map { before.database.novelDao().original(it.id)!!.storedAs }
        before.database.close()
        val was = raw().use { old ->
            old.execSQL("INSERT INTO novels (sourceId, url, title, genres, status, favorite, lastUpdated, chapterSortOrder, lastReadAt, lastAccessedAt, readerTextAlign, " +
                "notifyOnNewChapters, notifyOnNewLockedChapters, autoDownloadNewChapters) WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < $NOVELS) " +
                "SELECT 9, '/web/' || i, 'Novel ' || i, '', 1, 1, 0, 0, i, 0, 0, 1, 0, 0 FROM n")
            old.execSQL("INSERT INTO chapters (novelId, url, name, uploadDate, chapterNumber, read, readProgress, readAnchorItemIndex, readAnchorItemOffset, downloadStatus, " +
                "queueOrder, wordCount, locked) WITH RECURSIVE c(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM c WHERE i < $WEB_CHAPTERS) " +
                "SELECT n.id, n.url || '/' || i, 'Chapter ' || i, 0, i, i % 2, 0, 0, 0, 0, 0, 900, 0 FROM novels n, c WHERE n.sourceId = 9")
            old.execSQL("DROP TRIGGER numbered_mark_answered")
            old.execSQL("DROP TABLE numbered_marks")
            old.execSQL("DROP TABLE epub_numbers")
            old.version = 45
            old.contents()
        }

        var started = SystemClock.elapsedRealtime()
        val after = open()
        assertEquals(46, after.database.openHelper.writableDatabase.version)
        val opened = SystemClock.elapsedRealtime() - started
        after.database.close()
        val now = raw().use { it.contents() }
        assertEquals(was, now - "epub_numbers" - "numbered_marks")
        assertEquals(setOf("epub_numbers", "numbered_marks"), now.keys - was.keys)

        val shelf = open()
        shelf.take(before)
        assertEquals(files, books.map { shelf.database.novelDao().original(it.id)!!.storedAs })
        started = SystemClock.elapsedRealtime()
        shelf.mover().moveAll()
        val moved = SystemClock.elapsedRealtime() - started
        for (book in books) {
            assertTrue(shelf.hasMoved(book))
            val rows = shelf.listed(book)
            assertEquals(CHAPTERS + 2, rows.size)
            assertTrue(rows.all { hasLastingAddress(it.url) })
            assertEquals(listOf(3), rows.indices.filter { rows[it].read })
            assertEquals(listOf(.4f, 3, 25), rows[4].run { listOf(readProgress, readAnchorItemIndex, readAnchorItemOffset) })
        }
        Log.i("EpubNumbersUpgrade", "Room 45 to 46: $opened ms with ${NOVELS * WEB_CHAPTERS + BOOKS * (CHAPTERS + 2)} chapters. Move: ${moved / BOOKS} ms for each book of ${CHAPTERS + 2} chapters")
        assertTrue("$opened ms", opened < 2_000)
    }

    private companion object {
        const val NAME = "epub-numbers-upgrade-test.db"
        const val NOVELS = 500
        const val WEB_CHAPTERS = 300
        const val BOOKS = 10
        const val CHAPTERS = 60
    }
}
