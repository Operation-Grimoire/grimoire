package io.grimoire.app.data.sync

import io.grimoire.api.model.novel.NovelPage
import io.grimoire.api.model.novel.PageContent
import io.grimoire.app.data.book.BookFileStore
import io.grimoire.app.data.book.LOCAL_SOURCE_ID
import io.grimoire.app.data.storage.RemovedBookFiles
import io.grimoire.app.data.book.bookChapterUrls
import io.grimoire.app.data.local.dao.FAVORITE_CHAPTER_STATS_QUERY
import io.grimoire.app.data.local.entity.CategoryEntity
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.KeptPlaceEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.reading.ContinueResets
import io.grimoire.app.data.reading.resolveResume
import io.grimoire.app.data.reading.selectContinueChapter
import io.grimoire.app.data.txt.TxtParser
import io.grimoire.app.ui.screen.reader.PageTarget
import io.grimoire.app.ui.screen.reader.ReaderOffer
import io.grimoire.app.ui.screen.reader.ShownWhole
import io.grimoire.app.ui.screen.reader.androidReaderContent
import io.grimoire.app.ui.screen.reader.prepareReaderCheckpoint
import io.grimoire.app.ui.screen.reader.readerChapterPercent
import io.grimoire.app.ui.screen.reader.readerOffer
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
import io.grimoire.reading.sync.HttpBookLocker
import io.grimoire.reading.sync.LocalBookFormat
import io.grimoire.reading.sync.SyncSession
import io.grimoire.reading.sync.HttpSyncRemote
import io.grimoire.reading.sync.LocalSyncService
import io.grimoire.reading.sync.SqlSyncStore
import io.grimoire.reading.sync.SyncDevice
import io.grimoire.reading.sync.SyncEdit
import io.grimoire.reading.sync.SyncEngine
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncRecords
import io.grimoire.reading.sync.SyncReport
import java.io.File
import java.util.Random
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

    /** Both edits are offline. A fixed delay can be shorter than the difference between clock samples. */
    private fun LibraryInstall.waitForLaterEditThan(first: LibraryInstall) {
        val earlier = first.queue().maxOf { it.hlc.wallMillis }
        val here = sync { requireNotNull(state()).time(System.currentTimeMillis()) }
        // Leave room for the SQLite trigger's millisecond rounding.
        Thread.sleep((earlier + 3 - here).coerceAtLeast(0))
    }

    @Test fun offlineTxtPlaceSurvivesRestartAndIsOfferedOnContinue() {
        val file = File.createTempFile("book", ".txt")
        val book = try {
            file.writeText("An unusually long paragraph of text. ".repeat(20).plus("\n\n").repeat(500))
            TxtParser.parse(file, "Journey.txt")
        } finally {
            file.delete()
        }
        val url = "txt:sha256:" + "a".repeat(64)
        val chapterUrl = bookChapterUrls(url, book, keyed = true).single()
        assertEquals(500, book.chapters.single().pages.size)
        val phone = install()
        val other = install()
        for (device in listOf(phone, other)) {
            val id = device.save(NovelEntity(sourceId = LOCAL_SOURCE_ID, url = url, title = book.title, favorite = true))
            device.save(ChapterEntity(novelId = id, url = chapterUrl, name = book.chapters.single().title))
            device.install()
            device.synced()
        }
        phone.synced()
        phone.exec("UPDATE chapters SET readProgress = 0.31")
        phone.open(1, chapterUrl, System.currentTimeMillis())
        other.waitForLaterEditThan(phone)
        other.exec("UPDATE chapters SET readProgress = 0.08")
        other.synced()
        phone.synced()

        // New engine and mirror, same database tables. No in-memory offer survives.
        val restarted = LibraryMirror(Random(++seed))
        val running = checkNotNull(service)
        val remote = HttpSyncRemote(running.endpoint, { running.token }, OkHttpSyncTransport(client))
        val engine = SyncEngine("owner", SyncDevice(SyncDevice.Platform.ANDROID, "1.0"), SqlSyncStore(phone.database, restarted), remote)
        runBlocking {
            phone.database.transaction { restarted.install(it) }
            engine.sync()
        }
        val chapter = phone.chapterRow(1, chapterUrl)
        assertEquals(chapterUrl, phone.continueUrl(1, url, LOCAL_SOURCE_ID))
        val opening = readerOpening(chapter, chapter, asked = true)
        assertEquals(8, readerChapterPercent(opening.chapter, live = null))
        val kept = phone.database.sql.query("SELECT chapterId, fraction, keptAt FROM kept_places") {
            KeptPlaceEntity(it.long(0)!!, it.double(1), it.long(2)!!)
        }.single()
        val offer = readerOffer(
            opening.chapter, kept, finished = opening.finished, opened = opening.moved,
            other = null, hasNext = false, incognito = false, now = System.currentTimeMillis(),
        )
        assertEquals(31, (offer as ReaderOffer.Further).percent)
    }

    @Test fun bothLocalAndSyncedRemovalsReleaseOnlyRecoverableFiles() = runBlocking {
        val phone = install()
        val other = install()
        val running = checkNotNull(service)
        val session = SyncSession("owner", running.endpoint) { running.token }
        val remote = HttpBookLocker(session, OkHttpSyncTransport(client), OkHttpBookFileTransport(client))
        val enabled = remote.status().enabled
        val root = kotlin.io.path.createTempDirectory().toFile()
        try {
            val files = BookFileStore(root.resolve("books"))
            val urls = (1..2).map {
                val stage = files.stage("This is a book $it.".byteInputStream(), LocalBookFormat.TXT)
                files.keep(stage)
                phone.save(NovelEntity(sourceId = LOCAL_SOURCE_ID, url = stage.novelUrl, title = "Book $it", favorite = true))
                stage.novelUrl
            }
            val locker = BookLockerSync(phone.database, { remote }, files::original, files::place,
                { _, _ -> Result.success(Unit) }, { session })
            val removed = RemovedBookFiles(phone.database, files, root, locker, { _, _, _ -> false }, { false })
            removed.install()
            phone.install()
            other.install()
            phone.synced()
            val size = files.usage()
            if (enabled) assertTrue(locker.upload(session) { phone.engine.queue(it) })
            phone.synced()
            other.synced()
            phone.exec("UPDATE novels SET favorite=0 WHERE url=?", urls.first())
            other.exec("UPDATE novels SET favorite=0 WHERE url=?", urls.last())
            other.synced()
            phone.synced()
            assertEquals(0L, phone.long("SELECT COUNT(*) FROM novels WHERE favorite=1"))
            removed.sweep()
            // A service without file storage still delivers both removals.
            assertEquals(if (enabled) 0L else size, files.usage())
            assertEquals(if (enabled) 0L else size, removed.measure().originals)
            phone.exec("UPDATE novels SET favorite=1")
            phone.synced()
            removed.sweep()
            for ((i, url) in urls.withIndex()) {
                assertEquals("This is a book ${i + 1}.", files.original(url)?.readText())
            }
        } finally {
            root.deleteRecursively()
        }
        Unit
    }

    @Test fun aRemoteUnreadResetSupersedesTheLastOpeningUntilTheNextVisit() {
        val phone = install()
        val other = install()
        for (device in listOf(phone, other)) {
            val book = device.save(novel(1))
            for (index in 1..4) device.save(chapter(book, index).copy(chapterNumber = index.toFloat(), locked = index == 1))
            device.install()
            device.synced()
        }
        phone.open(1, "/c/4", System.currentTimeMillis())
        phone.synced()
        other.synced()
        assertEquals("/c/4", phone.continueUrl(1, "/n/1"))
        other.exec("UPDATE chapters SET read=1, readProgress=1, firstReadAt=?", System.currentTimeMillis() - 5000)
        other.synced()
        phone.synced()
        Thread.sleep(50)
        other.exec("UPDATE chapters SET read=0")
        other.synced()
        phone.synced()
        assertEquals("/c/2", phone.continueUrl(1, "/n/1"))
        assertEquals("/c/4", phone.text("SELECT chapterUrl FROM reading_history"))
        Thread.sleep(50)
        phone.open(1, "/c/3", System.currentTimeMillis())
        phone.synced()
        other.synced()
        assertEquals("/c/3", phone.continueUrl(1, "/n/1"))
        assertEquals("/c/3", other.continueUrl(1, "/n/1"))
    }

    @Test fun anotherInstallReceivesTheLastOpenedChapterAndItsTime() {
        val phone = install()
        val other = install()
        for (device in listOf(phone, other)) {
            val id = device.save(novel(1))
            device.save(chapter(id, 1))
            device.save(chapter(id, 2))
            device.install()
            device.synced()
        }
        phone.open(1, "/c/1", System.currentTimeMillis())
        phone.synced()
        Thread.sleep(50)
        val opened = System.currentTimeMillis()
        phone.open(1, "/c/2", opened)
        val written = System.currentTimeMillis()
        val noted = requireNotNull(phone.long("SELECT MAX(at) FROM sync_changes WHERE field='opened'"))
        assertTrue("Expected $opened..$written, got $noted", noted in (opened - 2)..(written + 2))
        val outgoing = phone.queue().single { it.edit is SyncEdit.PutResume }
        phone.synced()
        // History is applied with the clock sample held before takeFinal saves the new response time.
        val beforeSample = other.sync { requireNotNull(state()) }
        other.synced()
        val id = SyncIds.novelId(SOURCE, "/n/1")
        val record = requireNotNull(SyncRecords(other.database.sql).resume(id))
        assertEquals(SyncIds.chapterId(id, "/c/2"), record.chapterId)
        assertEquals("Chapter 2", record.chapterTitle)
        // The queue stamps the opening in service time, which can differ from the phone clock.
        assertEquals(outgoing.hlc, record.hlc)
        val otherOffset = beforeSample.time(record.hlc.wallMillis) - record.hlc.wallMillis
        assertEquals(record.hlc.wallMillis - otherOffset, other.long("SELECT openedAt FROM reading_history WHERE chapterUrl = '/c/2'"))
    }

    @Test fun syncedWebNovelNeedsItsLocalListForTheLibraryCount() {
        val other = install()
        val id = other.save(novel(1))
        other.save(chapter(id, 1, read = true))
        other.save(chapter(id, 2))
        other.install()
        other.synced()
        val phone = install()
        phone.install()
        phone.synced()
        val row = phone.novelRow(1)
        fun totals() = phone.database.sql.query(FAVORITE_CHAPTER_STATS_QUERY) { it.long(1) }
        assertEquals(emptyList<Long>(), totals())
        for (n in 1..2) phone.save(chapter(row, n))
        assertEquals(listOf(2L), totals())
    }

    @Test fun addingBackATxtBookTakesTheFurtherPlace() = readdTxt(0.42f)

    @Test fun addingBackATxtBookTakesTheNewerLowerPlace() = readdTxt(0.08f)

    private fun readdTxt(later: Float) {
        val url = "txt:sha256:" + "b".repeat(64)
        val phone = install()
        val other = install()
        for (device in listOf(phone, other)) {
            val row = device.save(NovelEntity(sourceId = LOCAL_SOURCE_ID, url = url, title = "Journey", favorite = true))
            device.save(ChapterEntity(novelId = row, url = "$url/1", name = "Journey", readProgress = 0.38f))
            device.install()
            device.synced()
        }
        phone.synced()
        Thread.sleep(40)
        other.exec("UPDATE chapters SET readProgress = ?", later.toDouble())
        phone.exec("UPDATE novels SET favorite = 0")
        phone.synced()
        other.synced()
        phone.synced()
        assertEquals(0L, phone.long("SELECT favorite FROM novels"))
        assertEquals(0.38f, phone.chapterRow(1, "$url/1").readProgress)
        val novelId = SyncIds.novelId(-1L, url)
        val chapterId = SyncIds.chapterId(novelId, "$url/1")
        assertEquals(later, SyncRecords(phone.database.sql).chapterState(chapterId)?.progress?.fraction?.toFloat())
        phone.exec("UPDATE novels SET favorite = 1")
        repeat(2) { phone.synced(); other.synced() }
        assertEquals(later, other.chapterRow(1, "$url/1").readProgress)
        assertEquals(later, phone.chapterRow(1, "$url/1").readProgress)
    }

    @Test fun addingBackANovelAdoptsAFurtherPlace() = reenter(0.42f)

    @Test fun addingBackANovelAdoptsANewerLowerPlace() = reenter(0.08f)

    private fun reenter(place: Float) {
        val phone = install()
        val other = install()
        val id = phone.save(novel(1).copy(userRating = 3, categoryId = phone.save(CategoryEntity(name = "Old"))))
        phone.save(chapter(id, 1).copy(chapterNumber = 1f))
        phone.save(chapter(id, 2).copy(chapterNumber = 2f, readProgress = 0.38f))
        phone.save(chapter(id, 3).copy(chapterNumber = 3f))
        phone.install()
        phone.synced()
        other.install()
        other.synced()
        val there = other.novelRow(1)
        for (n in 1..3) other.save(chapter(there, n).copy(chapterNumber = n.toFloat()))
        other.synced()
        phone.synced()
        assertEquals(0.38f, phone.chapterRow(id, "/c/2").readProgress)
        assertEquals(0.38f, other.chapterRow(there, "/c/2").readProgress)
        val fresh = other.save(CategoryEntity(name = "New"))
        other.exec("UPDATE novels SET userRating = 8, categoryId = ?", fresh)
        other.exec("UPDATE chapters SET readProgress = ? WHERE url = '/c/2'", place.toDouble())
        other.exec("UPDATE chapters SET read = 1, firstReadAt = 1700000000000 WHERE url = '/c/1'")
        other.open(there, "/c/3", System.currentTimeMillis())
        phone.exec("UPDATE novels SET favorite = 0")
        phone.synced()
        other.synced()
        phone.synced()
        assertEquals(0L, phone.long("SELECT favorite FROM novels"))
        phone.exec("UPDATE novels SET favorite = 1")
        repeat(2) { phone.synced(); other.synced() }
        assertEquals(
            listOf(place, true, 8L, "New", "/c/3"),
            listOf(
                phone.chapterRow(id, "/c/2").readProgress,
                phone.chapterRow(id, "/c/1").read,
                phone.long("SELECT userRating FROM novels"),
                phone.text("SELECT name FROM categories WHERE id = (SELECT categoryId FROM novels)"),
                phone.continueUrl(id, "/n/1"),
            ),
        )
    }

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
        assertEquals(SyncReport(pushed = 4, pulled = 4, fullResync = true, completedPull = true), a.synced())
        assertEquals(SyncReport(pushed = 4, pulled = 7, fullResync = true, completedPull = true), b.synced())
        assertEquals(SyncReport(pulled = 4, completedPull = true), a.synced())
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
        b.waitForLaterEditThan(a)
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
            assertEquals(SyncReport(completedPull = true), install.synced())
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
        assertEquals(SyncReport(completedPull = true), phone.synced())
        phone.exec("UPDATE novels SET userRating = 7 WHERE url = '/n/2'")
        phone.synced()
        other.synced()
        assertEquals("Royal Road", other.text("SELECT sourceName FROM sync_novels WHERE url = '/n/2'"))

        // Device with another label for the same source does not ping-pong.
        renamed.synced()
        assertEquals("Royal Road", renamed.text("SELECT sourceName FROM sync_novels WHERE url = '/n/1'"))
        assertEquals(SyncReport(completedPull = true), renamed.synced())
        assertEquals(SyncReport(completedPull = true), phone.synced())
    }

    private fun LibraryInstall.continueUrl(novelRow: Long, novelUrl: String, source: Long = SOURCE): String? {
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
        val novelId = SyncIds.novelId(checkNotNull(LibraryMirror.wireSource(source, novelUrl)), novelUrl)
        val stored = SyncRecords(database.sql).resume(novelId)
        val adopted = database.sql.query(
            "SELECT 1 FROM ${LibraryMirror.MIRRORED_RESUMES} WHERE novelId = ? AND historyRowId = ${LibraryMirror.ADOPTED_HISTORY_ROW_ID} LIMIT 1",
            listOf(novelRow),
        ) { it }.isNotEmpty()
        ContinueResets.install(database.sql)
        val resolved = resolveResume(
            sourceId = source,
            novelUrl = novelUrl,
            chapters = chapters,
            latestHistoryChapterUrl = latest?.first,
            latestHistoryOpenedAt = latest?.second,
            syncedResume = stored,
            preferSyncedResume = adopted,
            timing = ContinueResets.times(database.sql, novelRow, source, novelUrl),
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

        // --- Case 1: Phone finishes 1..10 & opens Ch 11 (31%) online;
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
        assertEquals(SyncReport(completedPull = true), desktop.synced())
        assertEquals(SyncReport(completedPull = true), phone.synced())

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
        assertEquals(SyncReport(completedPull = true), phone.synced())
        assertEquals(SyncReport(completedPull = true), desktop.synced())

        // --- True reread: Desktop already knows Ch 8 is read on Novel 1, opens Ch 8 to reread at 45% -> Continue goes to Ch 8 on both.
        Thread.sleep(30)
        val rereadAt = System.currentTimeMillis() + 5_000L
        desktop.exec("UPDATE chapters SET readProgress = 0.45 WHERE novelId = ? AND url = '/c/8'", d1)
        desktop.open(d1, "/c/8", rereadAt)
        desktop.synced()
        phone.synced()

        assertEquals("True reread: desktop Continue goes to Ch 8", "/c/8", desktop.continueUrl(d1, "/n/1"))
        assertEquals("True reread: phone Continue goes to Ch 8", "/c/8", phone.continueUrl(p1, "/n/1"))
        assertEquals(SyncReport(completedPull = true), desktop.synced())
        assertEquals(SyncReport(completedPull = true), phone.synced())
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
        assertEquals(SyncReport(completedPull = true), phone.synced())
        assertEquals(SyncReport(completedPull = true), desktop.synced())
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
