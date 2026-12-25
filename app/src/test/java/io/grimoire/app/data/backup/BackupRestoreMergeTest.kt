package io.grimoire.app.data.backup

import io.grimoire.app.data.book.LOCAL_SOURCE_ID
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupRestoreMergeTest {
    private val local = ChapterEntity(
        id = 12, novelId = 4, url = "chapter", name = "Chapter", readProgress = .6f,
        readAnchorItemIndex = 42, readAnchorItemOffset = 17, locked = true,
        downloadStatus = 2, queueOrder = 99, wordCount = 1000,
    )

    @Test fun `old backup preserves same-device position locks and downloaded identity`() {
        val old = Json.decodeFromString<BackupChapter>(
            """{"url":"chapter","name":"Chapter","readProgress":0.5}"""
        )
        val restored = mergeBackupChapter(old, local, 4)
        assertEquals(local, restored)
    }

    @Test fun `new backup carries position and lock state across devices`() {
        val chapter = BackupChapter("chapter", "Chapter", readProgress = .8f,
            readAnchorItemIndex = 60, readAnchorItemOffset = 9, locked = true)
        val roundTrip = Json.decodeFromString<BackupChapter>(Json.encodeToString(chapter))
        val restored = mergeBackupChapter(roundTrip, null, 15)
        assertEquals(60, restored.readAnchorItemIndex)
        assertEquals(9, restored.readAnchorItemOffset)
        assertEquals(.8f, restored.readProgress)
        assertTrue(restored.locked)
        assertEquals(0, restored.downloadStatus)
    }

    @Test fun `anchors follow newer progress and keep local lock knowledge`() {
        val backup = BackupChapter("chapter", "Chapter", readProgress = .8f,
            readAnchorItemIndex = 60, readAnchorItemOffset = 9, locked = false)
        val newer = mergeBackupChapter(backup, local, 4)
        assertEquals(60, newer.readAnchorItemIndex)
        assertEquals(9, newer.readAnchorItemOffset)
        assertTrue(newer.locked)
        val older = mergeBackupChapter(backup.copy(readProgress = .2f), local, 4)
        assertEquals(42, older.readAnchorItemIndex)
        assertEquals(17, older.readAnchorItemOffset)
        assertEquals(.6f, older.readProgress)
    }

    @Test fun `equal progress restores a missing local anchor but never erases a known anchor`() {
        val backup = BackupChapter("chapter", "Chapter", readProgress = .6f,
            readAnchorItemIndex = 60, readAnchorItemOffset = 9)
        val missing = local.copy(readAnchorItemIndex = 0, readAnchorItemOffset = 0)
        val restoredMissing = mergeBackupChapter(backup, missing, 4)
        assertEquals(60, restoredMissing.readAnchorItemIndex)
        assertEquals(9, restoredMissing.readAnchorItemOffset)
        val restoredKnown = mergeBackupChapter(backup, local, 4)
        assertEquals(42, restoredKnown.readAnchorItemIndex)
        assertEquals(17, restoredKnown.readAnchorItemOffset)
        val absent = backup.copy(readProgress = .8f, readAnchorItemIndex = 0, readAnchorItemOffset = 0)
        val restoredAbsent = mergeBackupChapter(absent, local, 4)
        assertEquals(42, restoredAbsent.readAnchorItemIndex)
        assertEquals(17, restoredAbsent.readAnchorItemOffset)
    }

    @Test fun `new-device EPUB is skipped while existing EPUB state can merge`() {
        val epub = BackupNovel(LOCAL_SOURCE_ID, "epub:book", "Book", favorite = true)
        assertNull(mergeBackupNovel(epub, null, null))
        val existing = NovelEntity(id = 25, sourceId = LOCAL_SOURCE_ID, url = epub.url,
            title = epub.title, customCoverPath = "device-cover")
        val restored = mergeBackupNovel(epub, existing, 3)!!
        assertEquals(25L, restored.id)
        assertEquals("device-cover", restored.customCoverPath)
        assertTrue(restored.favorite)
        assertEquals(3L, restored.categoryId)
        assertNotNull(mergeBackupNovel(epub.copy(sourceId = 100), null, null))
    }

    // What was read in Incognito

    private val finished = BackupChapter("chapter", "Chapter", read = true, readProgress = 1f, firstReadAt = 5L, privateMark = 2, privatePlace = true)

    @Test fun `an older version reads the backup and an older backup has nothing private`() {
        val written = Json { encodeDefaults = true }.encodeToString(finished)
        assertTrue(""""privateMark":2""" in written && """"privatePlace":true""" in written)
        val old = Json.decodeFromString<BackupChapter>("""{"url":"chapter","name":"Chapter","read":true}""")
        assertEquals(false, old.isPrivate)
        assertEquals(old, old.withoutPrivate(isHere = false))
    }

    @Test fun `what everybody may know leaves out what was read in Incognito`() {
        val open = finished.withoutPrivate(isHere = false)
        assertEquals(listOf(false, 0f, null), listOf(open.read, open.readProgress, open.firstReadAt))
        // Only the place, or only the mark.
        assertEquals(listOf(true, 0f, 5L), finished.copy(privateMark = 0).withoutPrivate(false).let { listOf(it.read, it.readProgress, it.firstReadAt) })
        assertEquals(listOf(false, 1f, null), finished.copy(privatePlace = false).withoutPrivate(false).let { listOf(it.read, it.readProgress, it.firstReadAt) })
        // Marked unread in Incognito: everybody knows it as read. A chapter that is here keeps its own mark.
        val unread = finished.copy(read = false, privateMark = 1, privatePlace = false)
        assertEquals(true to 5L, unread.withoutPrivate(isHere = false).let { it.read to it.firstReadAt })
        assertEquals(false, unread.withoutPrivate(isHere = true).read)
    }

    @Test fun `what was read in Incognito comes back on top of the rest`() {
        val row = mergeBackupChapter(finished.withoutPrivate(isHere = false), null, 4).copy(id = 12)
        val restored = mergePrivate(finished, row, isNew = true)
        assertEquals(listOf(true, 1f, 5L), listOf(restored.read, restored.readProgress, restored.firstReadAt))
        val unread = finished.copy(read = false, privateMark = 1, privatePlace = false)
        assertEquals(false, mergePrivate(unread, mergeBackupChapter(unread.withoutPrivate(false), null, 4), isNew = true).read)
        // A time everybody knows stays, and one that is private does not come without the mark that keeps it so.
        assertEquals(3L, mergePrivate(finished, row.copy(read = true, firstReadAt = 3L), isNew = false).firstReadAt)
        assertNull(mergePrivate(finished.copy(read = false), row, isNew = true).firstReadAt)
        // The further place on this device stays.
        assertEquals(.6f, mergePrivate(finished.copy(readProgress = .2f), local, isNew = false).readProgress)
    }
}
