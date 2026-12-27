package io.grimoire.app.data.library

import io.grimoire.app.data.local.TransientNovelPruner
import io.grimoire.app.data.local.dao.LEAVE_LIBRARY
import io.grimoire.app.data.local.dao.NovelDao
import io.grimoire.app.data.local.dao.RETURN_TO_LIBRARY
import io.grimoire.app.data.local.entity.CategoryEntity
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.sync.LibraryInstall
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.util.Random

/** Novels leaving the library and coming back, on the app's own tables and with sync's own engine. */
class LibraryRemovalTest {
    private val service = StandInService()
    private val phone = LibraryInstall(service, Random(1), Random(2)).also { it.install() }
    private var now = 1_800_000_000_000L
    private var signedIn = true
    private val inLocker = mutableSetOf<String>()

    private val dao = object : NovelDao by unused() {
        override suspend fun getByIds(ids: List<Long>) = phone.database.sql.query(
            "SELECT id, sourceId, url, title, overrideTitle, favorite FROM novels WHERE id IN (${ids.joinToString()})", emptyList(),
        ) { NovelEntity(id = it.long(0)!!, sourceId = it.long(1)!!, url = it.text(2)!!, title = it.text(3)!!, overrideTitle = it.text(4), favorite = it.long(5) == 1L) }

        override suspend fun leaveLibrary(ids: List<Long>, now: Long) =
            phone.exec(LEAVE_LIBRARY.replace(":ids", ids.joinToString()).replace(":now", "$now"))

        override suspend fun returnToLibrary(ids: List<Long>) =
            phone.exec(RETURN_TO_LIBRARY.replace(":ids", ids.joinToString()))

        /** The statement of `NovelDao.pruneTransient`. */
        override suspend fun pruneTransient(cutoff: Long): Int {
            phone.exec(
                "DELETE FROM novels WHERE favorite = 0 AND sourceId != 0 AND lastAccessedAt < ? AND id NOT IN " +
                    "(SELECT DISTINCT novelId FROM chapters WHERE read = 1 OR downloadStatus != 0)",
                cutoff,
            )
            return 0
        }
    }
    private val removal = LibraryRemoval(dao, { signedIn }, { it in inLocker }, { now })

    private val category = phone.save(CategoryEntity(name = "Reading", order = 1))
    private val novel = phone.save(
        NovelEntity(
            sourceId = 7, url = "/n1", title = "The River", favorite = true, categoryId = category, userRating = 9,
            overrideTitle = "River", notifyOnNewChapters = true, autoDownloadNewChapters = true, readerTextAlign = 2,
            chapterSortOrder = 1, lastAccessedAt = 5,
        ),
    )
    private fun book(url: String, title: String) = phone.save(NovelEntity(sourceId = 0, url = url, title = title, favorite = true))
    private fun row() = phone.database.rows("novels").single { "|/n1|" in it }.replace("|$now|", "|5|")
    private fun sync() = runBlocking { phone.engine.sync() }

    @Test fun `undo puts everything back whether or not the removal was sent`() = runBlocking {
        phone.save(ChapterEntity(novelId = novel, url = "/c1", name = "One", readProgress = 0.4f))
        sync()
        val before = row()
        val account = service.novel("/n1")!!
        assertTrue(account.inLibrary)

        // Undone before anything was sent, and after the account and other devices heard of it.
        for (sent in listOf(false, true, true)) {
            assertNull(removal.question(setOf(novel)))
            removal.remove(setOf(novel), canUndo = true)
            assertEquals(0L, phone.long("SELECT favorite FROM novels WHERE id = ?", novel))
            if (sent) {
                sync()
                assertFalse(service.novel("/n1")!!.inLibrary)
            }
            // Browsing leftovers are cleared at every start; this row was last opened long ago.
            TransientNovelPruner(dao).prune(now + 1_000)
            removal.undo(removal.removed.value!!)
            assertEquals("$sent", before, row())
            sync()
            val after = service.novel("/n1")!!
            assertTrue(after.inLibrary)
            assertEquals(account.copy(membershipRevision = 0, seq = 0, hlc = account.hlc), after.copy(membershipRevision = 0, seq = 0, hlc = account.hlc))
            // And nothing the account still holds takes it out again.
            sync()
            assertEquals(before, row())
        }
        assertEquals(1L, phone.long("SELECT COUNT(*) FROM chapters WHERE novelId = ? AND url = '/c1'", novel))
    }

    @Test fun `an undo while the removal is on its way wins`() = runBlocking {
        sync()
        removal.remove(setOf(novel), canUndo = true)
        service.whilePushing = { runBlocking { removal.undo(removal.removed.value!!) } }
        sync()
        sync()
        assertTrue(service.novel("/n1")!!.inLibrary)
        assertEquals(1L, phone.long("SELECT favorite FROM novels WHERE id = ?", novel))
    }

    @Test fun `an imported book asks first and says what happens`() = runBlocking {
        val sha = "a".repeat(64)
        val book = book("epub:sha256:$sha", "My Book")
        val old = book("epub:5f1c", "Old Book")
        assertEquals(RemovalQuestion(setOf(book), "My Book", 1, everywhere = true, fileStays = false), removal.question(setOf(book)))
        inLocker += "epub:sha256:$sha"
        assertEquals(RemovalQuestion(setOf(book), "My Book", 1, everywhere = true, fileStays = true), removal.question(setOf(book)))
        // Never synced: it is on this device only.
        assertEquals(RemovalQuestion(setOf(old), "Old Book", 1, everywhere = false, fileStays = false), removal.question(setOf(old)))
        // One question for several, as soon as one of them is imported.
        assertEquals(
            RemovalQuestion(setOf(book, novel, old), null, 2, everywhere = true, fileStays = true),
            removal.question(setOf(book, novel, old)),
        )
        signedIn = false
        assertEquals(RemovalQuestion(setOf(book), "My Book", 1, everywhere = false, fileStays = false), removal.question(setOf(book)))
        assertNull(removal.question(setOf(novel)))
        // Asking changes nothing.
        assertEquals(3L, phone.long("SELECT COUNT(*) FROM novels WHERE favorite = 1"))
    }

    @Test fun `the message waits for the next screen but not for long`() = runBlocking {
        removal.remove(setOf(novel), canUndo = true)
        val removed = removal.removed.value!!
        assertEquals(RemovedNovels(setOf(novel), canUndo = true, at = now), removed)
        assertTrue(removal.isCurrent(removed))
        // Added again on the page it was removed on: the library has nothing to say about it.
        removal.undo(removed)
        assertFalse(removal.isCurrent(removed))
        removal.remove(setOf(novel), canUndo = true)
        assertTrue(removal.isCurrent(removed))
        now += 11_000
        assertFalse(removal.isCurrent(removed))
        // The message of a later removal is not cleared by an earlier one.
        removal.remove(setOf(novel), canUndo = false)
        removal.messageShown(removed)
        assertFalse(removal.removed.value!!.canUndo)
        removal.messageShown(removal.removed.value!!)
        assertNull(removal.removed.value)
    }

    private companion object {
        inline fun <reified T> unused(): T =
            Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ -> error("Not used here: ${method.name}") } as T
    }
}
