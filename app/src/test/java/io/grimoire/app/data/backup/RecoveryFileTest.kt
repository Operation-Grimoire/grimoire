package io.grimoire.app.data.backup

import androidx.sqlite.db.SupportSQLiteDatabase
import io.grimoire.app.data.local.MIGRATION_44_45
import io.grimoire.app.data.local.MIGRATION_45_46
import io.grimoire.app.data.sync.LibraryDatabase
import io.grimoire.app.data.sync.LibraryMirror
import io.grimoire.app.data.sync.SYNC_SCHEMA_CALLBACK
import java.io.File
import java.io.IOException
import java.util.zip.GZIPInputStream
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RecoveryFileTest {
    @Test fun aFailedCheckDoesNotOfferToReplaceAHealthyLibrary() {
        assertTrue(integrityOk { "ok" })
        assertFalse(integrityOk { "missing page" })
        org.junit.Assert.assertThrows(java.io.IOException::class.java) {
            integrityOk { throw java.io.IOException("temporarily unavailable") }
        }
    }


    @get:Rule val folder = TemporaryFolder()
    private val file get() = File(folder.root, "upgrade.json.gz")
    private val preference = BackupPreference("reader", "s", "one\ntwo")

    @Test fun resetCanResumeAtEveryFileAndNeverReplacesAnEarlierCopy() {
        val directory = folder.newFolder()
        val db = folder.newFile("grimoire.db")
        fun damage(sync: (File) -> Unit = {}) = DamagedLibrary(directory, sync)
        val raw = directory.resolve("grimoire-before-upgrade.zip").apply { writeText("old") }
        damage().mark()
        assertTrue(damage().marked)
        damage().repaired()
        assertFalse(damage().marked)
        for ((step, suffix) in listOf("-wal", "-shm", "-journal", "").withIndex()) {
            val parts = listOf("-wal", "-shm", "-journal", "")
            parts.forEach { File(db.path + it).writeText("$step$it") }
            damage().mark()
            damage().requestReset(step % 2 == 0)
            assertThrows(IOException::class.java) {
                damage { if (it.name == db.name + suffix) throw IOException() }.finishReset(db)
            }
            assertTrue(damage().resetting)
            damage().finishReset(db)
            assertEquals(step % 2 == 0, damage().restoring)
            damage().restored()
            assertFalse(damage().marked)
            assertFalse(db.exists())
            val copies = damagedCopies(directory)
            assertEquals(step + 1, copies.size)
            val copy = copies.single { it.resolve(db.name).readText() == step.toString() }
            for (part in parts) assertEquals("$step$part", copy.resolve(db.name + part).readText())
            assertEquals("old", raw.readText())
        }
    }

    @Test fun onlyRawRecoveryAsksForRoomForTheDatabase() {
        val db = folder.newFile("grimoire.db")
        val mib = 1024L * 1024
        java.io.RandomAccessFile(db, "rw").use { it.setLength(60 * mib) }
        assertTrue(spaceForUpgrade(db, false, 0) < 10 * mib)
        assertEquals(68 * mib, spaceForUpgrade(db, true, 0))
    }

    private fun database(sync: Boolean = true): LibraryDatabase = LibraryDatabase(44).also { db ->
        if (sync) SYNC_SCHEMA_CALLBACK.onCreate(db.support)
        val sql = db.sql
        sql.execute("UPDATE categories SET isHidden=1")
        sql.execute("""INSERT INTO novels(id,sourceId,url,title,genres,status,favorite,lastUpdated,chapterSortOrder,
            lastReadAt,lastAccessedAt,readerTextAlign,notifyOnNewChapters,notifyOnNewLockedChapters,autoDownloadNewChapters,categoryId)
            VALUES (1,99,'/n','Book','',1,1,0,0,456,0,0,1,0,0,1),(2,0,'/local','Local','',1,1,0,0,0,0,0,0,0,0,NULL)""")
        sql.execute("""INSERT INTO chapters(id,novelId,url,name,uploadDate,chapterNumber,read,readProgress,
            readAnchorItemIndex,readAnchorItemOffset,downloadStatus,queueOrder,firstReadAt,wordCount,locked)
            VALUES (1,1,'/gate','Dawn',0,12.1,1,1,0,0,3,0,450,9,0),
                   (2,1,'/gate','Noon',0,13,0,0.25,1,9,0,0,NULL,0,1),
                   (3,1,'/gate','Dusk',0,14,0,0,0,0,0,0,NULL,0,1)""")
        sql.execute("INSERT INTO chapter_content VALUES(1,'Saved text',1)")
        sql.execute("INSERT INTO read_requests(chapterId,read,at,onlyHere) VALUES(1,1,0,2),(3,0,0,1)")
        if (sync) {
            sql.execute(LibraryMirror.INCOGNITO_PROGRESS_TABLE)
            sql.execute("INSERT INTO sync_incognito_progress VALUES(2)")
        }
    }

    private fun snapshot(db: LibraryDatabase) = RecoverySnapshot(db.sql, listOf(preference), 1, "version")
    private fun decode() = GZIPInputStream(file.inputStream()).bufferedReader().use { Json.decodeFromString<BackupFile>(it.readText()) }

    @Test fun v2PreservesOccurrencesAndPrivateFlagsWithOrWithoutSync() {
        for (sync in listOf(false, true)) {
            val db = database(sync)
            val old = snapshot(db)
            writeRecovery(old, file)
            val decoded = decode()
            assertEquals(2, decoded.version)
            assertEquals(old.header.copy(novels = old.books().toList()), decoded)
            assertEquals(listOf(preference), decoded.preferences)
            assertTrue(decoded.categories.single().isHidden)
            val book = decoded.novels.first()
            assertEquals("Default", book.categoryName)
            assertEquals(listOf("Dawn", "Noon", "Dusk"), book.chapters.map { it.name })
            assertEquals(listOf(2, 0, 1), book.chapters.map { it.privateMark })
            assertEquals(sync, book.chapters[1].privatePlace)
            assertEquals(9, book.chapters[1].readAnchorItemOffset)
        }
    }

    @Test fun unusualSourceNumbersStillGiveAReadableBackup() {
        val db = database()
        db.sql.execute("UPDATE chapters SET chapterNumber=9e999 WHERE id=1")
        db.sql.execute("UPDATE novels SET rating=-9e999 WHERE id=1")
        writeRecovery(snapshot(db), file)
        val book = decode().novels.first()
        assertNull(book.rating)
        assertEquals(-1f, book.chapters.single { it.name == "Dawn" }.chapterNumber)
    }

    @Test fun aSplitSurrogateInTheHeaderSurvivesJson() {
        val split = preference.copy(value = "a\uD83C")
        writeRecovery(RecoverySnapshot(database().sql, listOf(split), 1, "test"), file)
        assertEquals(split, decode().preferences.single())
    }

    @Test fun booksWithOnlyAPlaceOrPrivateUnreadAreKept() {
        for (id in listOf(2, 3)) {
            val db = database()
            db.sql.execute("UPDATE novels SET favorite=0")
            db.sql.execute("DELETE FROM chapters WHERE id!=$id")
            writeRecovery(snapshot(db), file)
            assertEquals("/n", decode().novels.single().url)
        }
    }

    @Test fun rejectsAChangedBookEvenWhenHeaderAndCountsMatch() {
        assertThrows(IllegalStateException::class.java) {
            writeRecovery(snapshot(database()), file) {
                if (it == RecoveryStep.FLUSHED) {
                    val temp = File(file.path + ".tmp")
                    val text = GZIPInputStream(temp.inputStream()).bufferedReader().use { reader -> reader.readText() }
                    java.util.zip.GZIPOutputStream(temp.outputStream()).bufferedWriter().use { out ->
                        out.write(text.replace("Dawn", "Dusk"))
                    }
                }
            }
        }
        assertFalse(file.exists())
    }

    @Test fun anEmptyLibraryIsStillACompleteFile() {
        val old = snapshot(LibraryDatabase(44))
        writeRecovery(old, file)
        assertEquals(old.header, decode())
    }

    @Test fun failedWriteOrVerificationNeverReplacesAGoodCopy() {
        val old = snapshot(LibraryDatabase(44))
        writeRecovery(old, file)
        val next = snapshot(database())
        val temp = File(file.path + ".tmp")
        for (failAt in listOf(RecoveryStep.WRITING, RecoveryStep.FLUSHED, RecoveryStep.VERIFIED)) {
            assertThrows(IOException::class.java) {
                writeRecovery(next, file) { if (it == failAt) throw IOException("full") }
            }
            assertEquals(old.header, decode())
            assertFalse(temp.exists())
        }
        assertThrows(IOException::class.java) {
            writeRecovery(next, file) { if (it == RecoveryStep.FLUSHED) temp.writeText("broken") }
        }
        assertEquals(old.header, decode())
        assertTrue(temp.mkdir())
        assertThrows(IOException::class.java) { writeRecovery(next, file) }
        assertEquals(old.header, decode())
    }

    @Test fun outOfMemoryDuringTheCopyRequestsRecoveryBeforeChangingTheSchema() {
        val db = database()
        val before = db.schema()
        var reported: Throwable? = null
        val migration = RecoveryMigration({ file }, { throw OutOfMemoryError() }, copyFailed = { reported = it })
        db.support.beginTransaction()
        try {
            assertThrows(OutOfMemoryError::class.java) { migration.migrate(db.support) }
        } finally {
            db.support.endTransaction()
        }
        assertTrue(reported is OutOfMemoryError)
        assertEquals(before, db.schema())
        assertFalse(file.exists())
    }

    @Test fun rawRecoveryPreservesTheClosedDatabaseAndCommittedWal() {
        val database = folder.newFile("library.db")
        database.writeBytes(ByteArray(425_100) { it.toByte() })
        val wal = folder.newFile("library.db-wal")
        wal.writeText("Last changes")
        val raw = File(folder.root, "raw.zip")
        keepDatabase(database, raw)
        java.util.zip.ZipFile(raw).use { archive ->
            for (input in listOf(database, wal)) {
                val entry = archive.getEntry(input.name)
                assertArrayEquals(input.readBytes(), archive.getInputStream(entry).use { it.readBytes() })
            }
        }
        val before = raw.readBytes()
        database.delete()
        assertThrows(IllegalStateException::class.java) { keepDatabase(database, raw) }
        assertArrayEquals(before, raw.readBytes())
    }

    @Test fun everySchemaStatementCanRollBackAndRetry() {
        val db = database()
        val before = db.schema()
        val rows = listOf("chapters", "novels", "chapter_content", "read_requests", "sync_incognito_progress").associateWith(db::rows)
        var fault = 1
        while (true) {
            var statements = 0
            val connection = object : SupportSQLiteDatabase by db.support {
                override fun execSQL(sql: String) {
                    db.support.execSQL(sql)
                    if (++statements == fault) throw IOException("interrupted")
                }
            }
            connection.beginTransaction()
            try {
                MIGRATION_44_45.migrate(connection)
                connection.setTransactionSuccessful()
                break
            } catch (_: IOException) {
                fault++
            } finally {
                connection.endTransaction()
            }
            assertEquals(before, db.schema())
            assertEquals(rows, rows.keys.associateWith(db::rows))
        }
        assertTrue(fault > 10)
        MIGRATION_45_46.migrate(db.support)
        assertNull(db.roomAccepts())
        assertEquals(rows, rows.keys.associateWith(db::rows))
        assertEquals(listOf("99|/n|1||0|null|0|0|0|1|0"), db.rows("chapter_addresses"))
        assertTrue(db.rows("chapter_holds").isEmpty())
    }
}
