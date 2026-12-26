package io.grimoire.app.data.sync

import io.grimoire.api.model.novel.NovelPage
import io.grimoire.api.model.novel.PageContent
import io.grimoire.app.data.local.entity.CategoryEntity
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.reading.resolveResume
import io.grimoire.app.data.reading.selectContinueChapter
import io.grimoire.app.ui.screen.reader.PageTarget
import io.grimoire.app.ui.screen.reader.ShownWhole
import io.grimoire.app.ui.screen.reader.androidReaderContent
import io.grimoire.app.ui.screen.reader.prepareReaderCheckpoint
import io.grimoire.app.ui.screen.reader.readerChapterPercent
import io.grimoire.app.ui.screen.reader.readerOpening
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.ChapterOrigin
import io.grimoire.reading.LoadedChapter
import io.grimoire.reading.NovelKey
import io.grimoire.reading.anchor.CanonicalDocument
import io.grimoire.reading.anchor.LegacyReaderViewport
import io.grimoire.reading.anchor.ReaderCheckpoints
import io.grimoire.reading.anchor.ReadingAnchor
import io.grimoire.reading.place.shownPercent
import io.grimoire.reading.storage.ChapterStorageObservation
import io.grimoire.reading.storage.CheckpointCommand
import io.grimoire.reading.storage.CheckpointCommit
import io.grimoire.reading.storage.ReadingCheckpointDao
import io.grimoire.reading.storage.ReadingSession
import io.grimoire.reading.sync.HttpSyncRemote
import io.grimoire.reading.sync.LocalSyncService
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncRecords
import io.grimoire.reading.sync.SyncReport
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.util.Random

/**
 * Two installs of the app and the sync service itself. Nothing stands in for a
 * part: each install has the app's tables, the mirror, the SQL store, the engine,
 * the HTTP remote and the app's HTTP client.
 *
 * Runs only where `GRIMOIRE_SYNC_SERVICE` names the service's local build.
 */
class LibrarySyncServiceTest {
    private var service: LocalSyncService? = null
    private val client = OkHttpClient()
    private var seed = 0L

    @Before fun start() {
        assumeTrue("GRIMOIRE_SYNC_SERVICE names no service binary", LocalSyncService.binary != null)
        service = LocalSyncService.start()
    }

    @After fun stop() {
        service?.close()
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    /** An install signed in to the one account the service has. */
    private fun install(sourceNameFor: (Long) -> String? = { null }): LibraryInstall {
        val running = checkNotNull(service)
        val remote = HttpSyncRemote(running.endpoint, { running.token }, OkHttpSyncTransport(client))
        return LibraryInstall(remote, Random(++seed), Random(++seed), sourceNameFor = sourceNameFor)
    }

    private fun novel(n: Int, favorite: Boolean = true) = NovelEntity(
        sourceId = SOURCE, url = "/n/$n", title = "Novel $n", author = "Author $n", thumbnailUrl = "https://covers.test/$n",
        favorite = favorite,
    )

    private fun chapter(novel: Long, c: Int, read: Boolean = false, firstReadAt: Long? = null) =
        ChapterEntity(novelId = novel, url = "/c/$c", name = "Chapter $c", read = read, firstReadAt = firstReadAt)

    private fun LibraryInstall.novelRow(n: Int): Long = checkNotNull(long("SELECT id FROM novels WHERE url = ?", "/n/$n"))
    private fun LibraryInstall.categoryRow(name: String): Long = checkNotNull(long("SELECT id FROM categories WHERE name = ?", name))

    /** A sync in which the service took every edit. */
    private fun LibraryInstall.synced(): SyncReport = runBlocking { engine.sync() }.also { assertEquals(0, it.rejected) }

    @Test fun twoInstallsConvergeAfterOfflineEditsOnBoth() {
        val a = install()
        val b = install()
        val hourAgo = System.currentTimeMillis() - 3_600_000
        // Two `Char`s each, and more of them than the service takes in a title.
        val long = "\uD835\uDD0A".repeat(600)
        val cut = "\uD835\uDD0A".repeat(500)

        // Each has a library before it has sync. The first holds text the service would refuse as it is.
        val fantasy = a.save(CategoryEntity(name = "Fantasy", order = 1))
        val one = a.save(
            novel(1).copy(title = long, author = "", thumbnailUrl = "", categoryId = fantasy, userRating = 8, overrideTitle = "Mine"),
        )
        a.save(chapter(one, 1, read = true, firstReadAt = hourAgo))
        a.save(chapter(one, 2))
        a.save(novel(2))
        a.save(novel(3, favorite = false))
        val later = b.save(CategoryEntity(name = "Later", isHidden = true))
        val two = b.save(novel(2).copy(categoryId = later, userRating = 3))
        b.save(chapter(two, 1, read = true, firstReadAt = hourAgo + 60_000))
        b.save(novel(4))
        a.install()
        b.install()

        // The first sync of each merges its library into the account.
        assertEquals(SyncReport(pushed = 4, pulled = 4, fullResync = true), a.synced())
        assertEquals(SyncReport(pushed = 4, pulled = 7, fullResync = true), b.synced())
        assertEquals(SyncReport(pulled = 4), a.synced())
        val merged = listOf(
            "novel /n/1|Fantasy|8|Mine|null|$cut", "novel /n/2|Later|3|null|null|Novel 2", "novel /n/4|null|null|null|null|Novel 4",
            "category Fantasy|1|0", "category Later|0|1",
        )
        assertEquals(merged + listOf("chapter /n/1/c/1|1|$hourAgo", "chapter /n/1/c/2|0|null"), a.library().map { it.replace(long, cut) })
        assertEquals(merged + "chapter /n/2/c/1|1|${hourAgo + 60_000}", b.library())
        // The row keeps the title the service took the start of.
        assertEquals(long, a.text("SELECT title FROM novels WHERE id = ?", one))

        // Each fetches the chapters of what came from the other, and the user goes on with both offline.
        a.save(chapter(a.novelRow(2), 1))
        a.save(chapter(one, 3))
        a.exec("UPDATE chapters SET read = 1, firstReadAt = ? WHERE novelId = ? AND url = '/c/3'", hourAgo + 120_000, one)
        a.exec("UPDATE novels SET userRating = 9, overrideAuthor = 'Me' WHERE id = ?", one)
        a.exec("UPDATE novels SET categoryId = ? WHERE url = '/n/2'", fantasy)
        a.exec("DELETE FROM categories WHERE id = ?", a.categoryRow("Later"))
        a.save(novel(5))
        // What the second does to the same rating is the later of the two.
        Thread.sleep(20)
        for (c in 1..3) b.save(chapter(b.novelRow(1), c))
        b.exec("UPDATE chapters SET read = 1, firstReadAt = ? WHERE novelId = ? AND url = '/c/2'", hourAgo + 180_000, b.novelRow(1))
        b.exec("UPDATE novels SET userRating = 6 WHERE url = '/n/1'")
        b.exec("UPDATE categories SET name = 'Fiction', `order` = 5 WHERE id = ?", b.categoryRow("Fantasy"))
        b.exec("UPDATE novels SET favorite = 0 WHERE url = '/n/4'")

        a.synced()
        b.synced()
        a.synced()
        val converged = listOf(
            "novel /n/1|Fiction|6|Mine|Me|$cut", "novel /n/2|Fiction|3|null|null|Novel 2", "novel /n/5|null|null|null|null|Novel 5",
            "category Fiction|5|0",
            "chapter /n/1/c/1|1|$hourAgo", "chapter /n/1/c/2|1|${hourAgo + 180_000}", "chapter /n/1/c/3|1|${hourAgo + 120_000}",
            "chapter /n/2/c/1|1|${hourAgo + 60_000}",
        )
        assertEquals(converged, a.library().map { it.replace(long, cut) })
        assertEquals(converged, b.library())

        // Nothing either wrote for sync comes back as a change of its own.
        for (install in listOf(a, b)) {
            assertEquals(SyncReport(), install.synced())
            install.assertQuiet()
        }
    }

    @Test fun sourceNameSyncsThroughServiceWithoutOverwriteOrPingPong() {
        val phone = install(sourceNameFor = { if (it == SOURCE) "Royal Road" else null })
        val other = install(sourceNameFor = { null })
        val renamed = install(sourceNameFor = { if (it == SOURCE) "RoyalRoad" else null })
        phone.install()
        other.install()
        renamed.install()

        // Added on phone with source installed -> other device receives sourceName.
        phone.save(novel(1))
        phone.synced()
        other.synced()
        assertEquals("Royal Road", other.text("SELECT sourceName FROM sync_novels WHERE url = '/n/1'"))

        // Other device (without source installed) removes and re-adds -> sourceName preserved.
        other.exec("UPDATE novels SET favorite = 0 WHERE url = '/n/1'")
        other.synced()
        other.exec("UPDATE novels SET favorite = 1 WHERE url = '/n/1'")
        other.synced()
        phone.synced()
        assertEquals("Royal Road", phone.text("SELECT sourceName FROM sync_novels WHERE url = '/n/1'"))

        // Novel synced without sourceName before -> filled on next edit by a device with the source installed.
        other.save(novel(2))
        other.synced()
        phone.synced()
        assertEquals(null, phone.text("SELECT sourceName FROM sync_novels WHERE url = '/n/2'"))
        // Untouched novel is not re-uploaded just for the name.
        assertEquals(SyncReport(), phone.synced())
        phone.exec("UPDATE novels SET userRating = 7 WHERE url = '/n/2'")
        phone.synced()
        other.synced()
        assertEquals("Royal Road", other.text("SELECT sourceName FROM sync_novels WHERE url = '/n/2'"))

        // Device with another label for the same source does not ping-pong.
        renamed.synced()
        assertEquals("Royal Road", renamed.text("SELECT sourceName FROM sync_novels WHERE url = '/n/1'"))
        assertEquals(SyncReport(), renamed.synced())
        assertEquals(SyncReport(), phone.synced())
    }

    private fun LibraryInstall.continueUrl(novelRow: Long, novelUrl: String): String? {
        val chapters = database.sql.query(
            "SELECT id, novelId, url, name, chapterNumber, read, readProgress, firstReadAt, locked FROM chapters WHERE novelId = ?",
            listOf(novelRow),
        ) {
            ChapterEntity(
                id = it.long(0)!!, novelId = it.long(1)!!, url = it.text(2)!!, name = it.text(3)!!,
                chapterNumber = it.double(4)!!.toFloat(), read = it.long(5)!! != 0L,
                readProgress = it.double(6)!!.toFloat(), firstReadAt = it.long(7), locked = it.long(8)!! != 0L,
            )
        }
        val latest = database.sql.query(
            "SELECT chapterUrl, openedAt FROM reading_history WHERE novelId = ? ORDER BY openedAt DESC, id DESC LIMIT 1",
            listOf(novelRow),
        ) { it.text(0)!! to it.long(1)!! }.firstOrNull()
        val novelId = SyncIds.novelId(SOURCE, novelUrl)
        val stored = SyncRecords(database.sql).resume(novelId)
        val adopted = database.sql.query(
            "SELECT 1 FROM ${LibraryMirror.MIRRORED_RESUMES} WHERE novelId = ? AND historyRowId = ${LibraryMirror.ADOPTED_HISTORY_ROW_ID} LIMIT 1",
            listOf(novelRow),
        ) { it }.isNotEmpty()
        val resolved = resolveResume(
            sourceId = SOURCE,
            novelUrl = novelUrl,
            chapters = chapters,
            latestHistoryChapterUrl = latest?.first,
            latestHistoryOpenedAt = latest?.second,
            syncedResume = stored,
            preferSyncedResume = adopted,
        )
        return selectContinueChapter(chapters, resolved)?.url
    }

    @Test fun continueDoesNotRollBackToFinishedChapterAcrossBothConflictDirectionsAndKeepsTrueRereads() {
        val phone = install()
        val desktop = install()
        phone.install()
        desktop.install()

        // Seed novel 1 (Case 1: phone syncs first, desktop offline later) and novel 2 (Case 2: desktop syncs first, phone offline earlier).
        val p1 = phone.save(novel(1))
        val p2 = phone.save(novel(2))
        for (c in 1..12) {
            phone.save(ChapterEntity(novelId = p1, url = "/c/$c", name = "Chapter $c", chapterNumber = c.toFloat()))
            phone.save(ChapterEntity(novelId = p2, url = "/c/$c", name = "Chapter $c", chapterNumber = c.toFloat()))
        }
        phone.synced()
        desktop.synced()
        val d1 = desktop.novelRow(1)
        val d2 = desktop.novelRow(2)
        for (c in 1..12) {
            desktop.save(ChapterEntity(novelId = d1, url = "/c/$c", name = "Chapter $c", chapterNumber = c.toFloat()))
            desktop.save(ChapterEntity(novelId = d2, url = "/c/$c", name = "Chapter $c", chapterNumber = c.toFloat()))
        }
        desktop.synced()
        phone.synced()

        val baseTime = System.currentTimeMillis() - 60_000L

        // --- Case 1 (Trial 2 of report-d): Phone finishes 1..10 & opens Ch 11 (31%) online;
        // Desktop offline opens Ch 8 (11%, unread) at a LATER timestamp and comes back second.
        for (c in 1..10) {
            phone.exec("UPDATE chapters SET read = 1, readProgress = 1.0, firstReadAt = ? WHERE novelId = ? AND url = ?", baseTime + c * 100L, p1, "/c/$c")
        }
        phone.exec("UPDATE chapters SET readProgress = 0.31 WHERE novelId = ? AND url = '/c/11'", p1)
        phone.open(p1, "/c/11", baseTime + 2_000L)
        phone.synced()

        Thread.sleep(30)
        desktop.exec("UPDATE chapters SET readProgress = 0.11 WHERE novelId = ? AND url = '/c/8'", d1)
        desktop.open(d1, "/c/8", baseTime + 20_000L)
        desktop.synced()
        phone.synced()

        assertEquals("Case 1: phone Continue stays on Ch 11", "/c/11", phone.continueUrl(p1, "/n/1"))
        assertEquals("Case 1: desktop Continue follows Ch 11", "/c/11", desktop.continueUrl(d1, "/n/1"))
        // Desktop's own reading_history stays untouched (Ch 8 row still there).
        assertEquals(
            "/c/8",
            desktop.text("SELECT chapterUrl FROM reading_history WHERE novelId = ? ORDER BY openedAt DESC, id DESC LIMIT 1", d1),
        )
        // Zero ping-pong on repeated syncs.
        assertEquals(SyncReport(), desktop.synced())
        assertEquals(SyncReport(), phone.synced())

        // --- Case 2 (opposite order, both offline): Phone finishes 1..10 & opens Ch 11 earlier;
        // Desktop opens Ch 8 later and syncs FIRST; Phone comes back SECOND -> re-stamps Ch 11 once -> both converge on Ch 11.
        for (c in 1..10) {
            phone.exec("UPDATE chapters SET read = 1, readProgress = 1.0, firstReadAt = ? WHERE novelId = ? AND url = ?", baseTime + c * 100L, p2, "/c/$c")
        }
        phone.exec("UPDATE chapters SET readProgress = 0.31 WHERE novelId = ? AND url = '/c/11'", p2)
        phone.open(p2, "/c/11", baseTime + 2_000L)

        Thread.sleep(30)
        desktop.exec("UPDATE chapters SET readProgress = 0.11 WHERE novelId = ? AND url = '/c/8'", d2)
        desktop.open(d2, "/c/8", baseTime + 20_000L)
        // Desktop comes back FIRST!
        desktop.synced()
        // Phone comes back SECOND!
        phone.synced()
        // Desktop pulls Phone's freshly stamped Ch 11 resume!
        desktop.synced()

        assertEquals("Case 2: phone Continue stays on Ch 11", "/c/11", phone.continueUrl(p2, "/n/2"))
        assertEquals("Case 2: desktop Continue converges on Ch 11", "/c/11", desktop.continueUrl(d2, "/n/2"))
        assertEquals(SyncReport(), phone.synced())
        assertEquals(SyncReport(), desktop.synced())

        // --- True reread: Desktop already knows Ch 8 is read on Novel 1, opens Ch 8 to reread at 45% -> Continue goes to Ch 8 on both.
        Thread.sleep(30)
        val rereadAt = System.currentTimeMillis() + 5_000L
        desktop.exec("UPDATE chapters SET readProgress = 0.45 WHERE novelId = ? AND url = '/c/8'", d1)
        desktop.open(d1, "/c/8", rereadAt)
        desktop.synced()
        phone.synced()

        assertEquals("True reread: desktop Continue goes to Ch 8", "/c/8", desktop.continueUrl(d1, "/n/1"))
        assertEquals("True reread: phone Continue goes to Ch 8", "/c/8", phone.continueUrl(p1, "/n/1"))
        assertEquals(SyncReport(), desktop.synced())
        assertEquals(SyncReport(), phone.synced())
    }

    @Test fun chapterReadElsewhereAndBulkMarkedUnreadOpensAtStartShowsZeroAndLeavesUnreadWithoutSending() = runBlocking {
        val phone = install()
        val desktop = install()
        phone.install()
        desktop.install()

        val dNovel = desktop.save(novel(1))
        for (c in 1..3) {
            desktop.save(ChapterEntity(novelId = dNovel, url = "/c/$c", name = "Chapter $c", chapterNumber = c.toFloat()))
        }
        desktop.synced()
        phone.synced()
        val pNovel = phone.novelRow(1)
        for (c in 1..3) {
            phone.save(ChapterEntity(novelId = pNovel, url = "/c/$c", name = "Chapter $c", chapterNumber = c.toFloat()))
        }
        phone.synced()

        // Desktop finishes chapters 1..3 (read = 1, progress = 1.0) and syncs.
        val finishedAt = System.currentTimeMillis() - 10_000L
        desktop.exec(
            "UPDATE chapters SET read = 1, readProgress = 1.0, firstReadAt = ? WHERE novelId = ? AND url IN ('/c/1', '/c/2', '/c/3')",
            finishedAt, dNovel,
        )
        desktop.synced()
        phone.synced()

        // Phone bulk-marks chapters 1..3 unread (read = 0, readProgress stays 1.0 in DB) and syncs the unread marks.
        phone.exec("UPDATE chapters SET read = 0 WHERE novelId = ? AND url IN ('/c/1', '/c/2', '/c/3')", pNovel)
        phone.synced()
        desktop.synced()

        // Shown percentage is 0% for all three chapters on both devices.
        for (c in 1..3) {
            val row = phone.chapterRow(pNovel, "/c/$c")
            assertFalse(row.read)
            assertEquals(1f, row.readProgress)
            assertEquals(0, shownPercent(row.read, row.readProgress.toDouble()))
            assertEquals(0, readerChapterPercent(row, live = null))
        }

        // Open Chapter 2 on Phone (even with a stale saved checkpoint and legacy anchor at the end), then leave at once without moving.
        val ch2 = phone.chapterRow(pNovel, "/c/2").copy(readAnchorItemIndex = 10, readAnchorItemOffset = 50)
        val pages = (0..10).map { NovelPage(it, PageContent.Text("Paragraph $it with enough text to scroll.")) }
        val key = ChapterKey(NovelKey(SOURCE, "/n/1"), "/c/2")
        val loaded = androidReaderContent(ch2.id, key, LoadedChapter(pages, ChapterOrigin.SOURCE))
        val staleEndAnchor = loaded.projection.capture(10)!!
        val checkpoints = ReaderCheckpoints(object : ReadingCheckpointDao {
            override suspend fun register(observation: ChapterStorageObservation, document: CanonicalDocument): ReadingSession? =
                ReadingSession("s1", observation, document, staleEndAnchor)
            override suspend fun commit(command: CheckpointCommand): CheckpointCommit =
                CheckpointCommit.Committed(command.anchor, command.sequence, false)
            override suspend fun read(key: ChapterKey): ReadingAnchor? = staleEndAnchor
        })

        val opening = readerOpening(before = ch2, after = phone.chapterRow(pNovel, "/c/2"), asked = true)
        assertTrue(opening.resetToStart)
        assertFalse(opening.finished)
        assertFalse(opening.moved)

        val prepared = prepareReaderCheckpoint(
            loaded, checkpoints, legacy = null, opening.chapter.readProgress, opening.chapter.read,
            resetToStart = opening.resetToStart,
        )
        assertEquals(PageTarget(0), prepared.opening)
        assertNull(prepared.notice())
        val shown = opening.chapter.copy(readProgress = 0f, readAnchorItemIndex = 0, readAnchorItemOffset = 0)
        assertEquals(0, readerChapterPercent(shown, live = null))

        // Leaving at once without moving cannot record position or mark read.
        assertFalse(checkpoints.canRecordPosition(prepared.checkpoint!!))
        assertFalse(ShownWhole().counts(prepared.projection))
        checkpoints.retire()

        // Chapter 2 stays unread on Phone, nothing is sent on sync, and Desktop still sees all three unread.
        assertFalse(phone.chapterRow(pNovel, "/c/2").read)
        assertEquals(SyncReport(), phone.synced())
        assertEquals(SyncReport(), desktop.synced())
        for (c in 1..3) {
            assertFalse(desktop.chapterRow(dNovel, "/c/$c").read)
        }
    }

    private fun LibraryInstall.chapterRow(novelRow: Long, url: String): ChapterEntity =
        database.sql.query(
            "SELECT id, novelId, url, name, chapterNumber, read, readProgress, firstReadAt FROM chapters WHERE novelId = ? AND url = ? LIMIT 1",
            listOf(novelRow, url),
        ) { r ->
            ChapterEntity(
                id = r.long(0)!!,
                novelId = r.long(1)!!,
                url = r.text(2)!!,
                name = r.text(3)!!,
                chapterNumber = (r.double(4) ?: -1.0).toFloat(),
                read = (r.long(5) ?: 0L) != 0L,
                readProgress = (r.double(6) ?: 0.0).toFloat(),
                firstReadAt = r.long(7),
            )
        }.single()

    private companion object {
        const val SOURCE = 17L
    }
}
