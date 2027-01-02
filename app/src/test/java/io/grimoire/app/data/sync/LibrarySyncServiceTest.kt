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
import io.grimoire.reading.sync.Choice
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
    private fun install(clock: TestClock? = null, sourceNameFor: (Long) -> String? = { null }): LibraryInstall {
        val running = checkNotNull(service)
        val remote = HttpSyncRemote(running.endpoint, { running.token }, OkHttpSyncTransport(client))
        return LibraryInstall(remote, Random(++seed), Random(++seed), sourceNameFor = sourceNameFor, clock = clock)
    }

    private fun novel(n: Int, favorite: Boolean = true) = NovelEntity(
        sourceId = SOURCE, url = "/n/$n", title = "Novel $n", author = "Author $n", thumbnailUrl = "https://covers.test/$n",
        favorite = favorite,
    )

    private fun chapter(novel: Long, c: Int, read: Boolean = false, firstReadAt: Long? = null) =
        ChapterEntity(novelId = novel, url = "/c/$c", name = "Chapter $c", read = read, firstReadAt = firstReadAt)

    private fun LibraryInstall.novelRow(n: Int): Long = checkNotNull(long("SELECT id FROM novels WHERE url = ?", "/n/$n"))
    /** The address of the listed chapter with this name. */
    private fun LibraryInstall.address(name: String) = checkNotNull(text("SELECT url FROM chapters WHERE name = ? AND url NOT LIKE 'absent:%'", name))
    private fun LibraryInstall.categoryRow(name: String): Long = checkNotNull(long("SELECT id FROM categories WHERE name = ?", name))

    /** A sync in which the service took every edit. */
    private fun LibraryInstall.synced(): SyncReport = runBlocking { engine.sync() }.also { assertEquals(0, it.rejected) }

    @Test fun futureFirstReadMustNotBecomeTheSignInDateOnAnotherDevice() {
        val a = install()
        val b = install()
        try {
            val id = a.save(novel(1))
            a.save(chapter(id, 1, true, System.currentTimeMillis() + 600_000).copy(readProgress = 1f))
            a.install()
            a.synced()
            val other = b.save(novel(1))
            b.save(chapter(other, 1))
            b.install()
            b.synced()
            assertEquals(1L, b.long("SELECT read FROM chapters WHERE novelId = ?", other))
            assertNull(b.long("SELECT firstReadAt FROM chapters WHERE novelId = ?", other))
        } finally {
            a.database.close()
            b.database.close()
        }
    }

    /** Both edits are offline. A fixed delay can be shorter than the difference between clock samples. */
    private fun LibraryInstall.waitForLaterEditThan(first: LibraryInstall) {
        val earlier = first.queue().maxOf { it.hlc.wallMillis }
        val here = sync { requireNotNull(state()).time(System.currentTimeMillis()) }
        // Leave room for the SQLite trigger's millisecond rounding.
        Thread.sleep((earlier + 3 - here).coerceAtLeast(0))
    }

    @Test fun aCategoryAloneCreatesANonmemberWithNoMembershipRevision() = runBlocking {
        val phone = install()
        val computer = install()
        val category = SyncIds.newCategoryId()
        val id = SyncIds.novelId(SOURCE, "/n/1")
        phone.install()
        phone.engine.queue(SyncEdit.PutCategory(category, "Open", 1, false))
        phone.engine.queue(SyncEdit.PutNovel(id, SOURCE, "/n/1", category = Choice.Set(category)))
        assertEquals(0, phone.engine.sync().rejected)
        computer.install()
        computer.engine.sync()
        for (device in listOf(phone, computer)) {
            assertEquals(category, device.text("SELECT categoryId FROM sync_novels WHERE id = ?", id))
            assertEquals(0L, device.long("SELECT inLibrary FROM sync_novels WHERE id = ?", id))
            assertEquals(0L, device.long("SELECT membershipRevision FROM sync_novels WHERE id = ?", id))
            device.database.close()
        }
    }

    @Test fun hiddenCategoriesWinAtFirstSignIn() = firstCategories(1_000L)

    @Test fun hiddenCategoriesWinInTheOtherOrder() = firstCategories(-1_000L)

    @Test fun hiddenCategoriesWinWhenBothSignInTogether() = firstCategories(0L)

    private fun firstCategories(offset: Long) {
        val local = checkNotNull(service)
        val remote = HttpSyncRemote(local.endpoint, { local.token }, OkHttpSyncTransport(client))
        val start = System.currentTimeMillis() - 3_000
        fun ready(name: String, time: Long, hidden: Set<Int>): LibraryInstall {
            val device = LibraryInstall(remote, Random(++seed), Random(++seed), clock = TestClock(time))
            val open = device.save(CategoryEntity(name = "$name open"))
            val secret = device.save(CategoryEntity(name = "$name private", isHidden = true))
            for (n in 1..5) {
                val category = when {
                    n in hidden -> secret
                    n == 4 && name == "A" -> null
                    else -> open
                }
                device.save(novel(n).copy(categoryId = category))
            }
            device.install()
            device.sync { saveState(io.grimoire.reading.sync.SyncState("owner", SyncIds.newDeviceId())) }
            return device
        }
        val a = ready("A", start, setOf(1, 5))
        val b = ready("B", start + offset, setOf(2, 5))
        fun stamp(device: LibraryInstall, n: Int) = device.queue().single {
            val edit = it.edit as? SyncEdit.PutNovel
            edit?.novelUrl == "/n/$n" && edit.category != null
        }.hlc
        fun winner(n: Int) = if (stamp(a, n) > stamp(b, n)) "A" else "B"
        assertEquals(1_577_836_800_000L, stamp(a, 3).wallMillis)
        assertEquals(1_577_836_800_000L, stamp(b, 3).wallMillis)
        val expected = listOf("A private", "B private", "${winner(3)} open", "B open", "${winner(5)} private")
        val order = if (offset > 0) listOf(a, b) else listOf(b, a)
        for (device in order + order) device.synced()
        for (device in order) {
            for ((i, name) in expected.withIndex()) {
                val url = "/n/${i + 1}"
                assertEquals("offset $offset, $url", device.categoryRow(name), device.long("SELECT categoryId FROM novels WHERE url = ?", url))
            }
            device.database.close()
        }
    }

    @Test fun signedOutCategoryMovesRespectLaterChangesAndRemoval() = signedOutMoves(sampleDelay = 0L)

    @Test fun aDelayedClockSampleCannotUndoANewPrivateMoveAtSignIn() = signedOutMoves(sampleDelay = 6_000L)

    private fun signedOutMoves(sampleDelay: Long) {
        val clock = TestClock(System.currentTimeMillis() - 60_000L)
        val phone = install(clock)
        val computer = install(clock)
        val open = phone.save(CategoryEntity(name = "Open"))
        val hidden = phone.save(CategoryEntity(name = "Private", isHidden = true))
        for (n in 1..6) phone.save(novel(n).copy(categoryId = if (n % 2 == 0) hidden else open))
        phone.install()
        phone.synced()
        computer.install()
        computer.synced()
        // Both wall clocks are right. The computer saved the server time when its last pull finished.
        clock.now += 10_000L
        computer.sync {
            saveState(checkNotNull(state()).copy(serverTime = clock.now - sampleDelay, wallAtServerTime = clock.now))
        }
        clock.now += 2_000L
        phone.uninstall()
        val signedOut = clock.now
        clock.now += 2_000L
        phone.exec("UPDATE novels SET categoryId = CASE WHEN categoryId = ? THEN ? ELSE ? END", open, hidden, open)
        phone.exec("UPDATE novels SET favorite = 0 WHERE id IN (5, 6)")
        clock.now += 2_000L
        val later = computer.save(CategoryEntity(name = "Later", isHidden = true))
        computer.exec("UPDATE novels SET categoryId = ? WHERE url IN ('/n/3', '/n/4')", later)
        fun move(device: LibraryInstall) = device.queue().single {
            val edit = it.edit as? SyncEdit.PutNovel
            edit?.novelUrl == "/n/4" && edit.category != null
        }.hlc.wallMillis
        assertEquals(signedOut + 4_000L - sampleDelay, move(computer))
        computer.synced()
        clock.now += 2_000L
        // As on the same installation in SyncRunner, restore the account rows and device id, not the old clock sample.
        LibraryMirror.rememberRemovedNovels(phone.database.sql)
        phone.sync { saveState(io.grimoire.reading.sync.SyncState("owner", checkNotNull(state()).deviceId, pullFirst = true)) }
        phone.install()
        assertEquals(signedOut, move(phone))
        phone.synced()
        computer.synced()
        for (device in listOf(phone, computer)) {
            val choices = listOf("Private", "Open", "Private", "Later", "Private", "Private")
            for ((i, name) in choices.withIndex()) {
                val url = "/n/${i + 1}"
                assertEquals(url, device.categoryRow(name), device.long("SELECT categoryId FROM novels WHERE url = ?", url))
                assertEquals(url, 1L, device.long("SELECT favorite FROM novels WHERE url = ?", url))
            }
            device.database.close()
        }
    }

    @Test fun aRemovalCarriesTheLastChoicesEvenWhenAnotherDeviceAddsTheBookBack() {
        val phone = install()
        val computer = install()
        val book = phone.save(novel(1))
        phone.install()
        phone.synced()
        computer.install()
        computer.synced()
        val hidden = phone.save(CategoryEntity(name = "Private", isHidden = true))
        phone.exec("UPDATE novels SET categoryId = ?, userRating = 7, overrideTitle = 'Mine' WHERE id = ?", hidden, book)
        phone.exec("UPDATE novels SET favorite = 0 WHERE id = ?", book)
        phone.install()
        phone.synced()
        computer.synced()
        assertEquals(0L, computer.long("SELECT favorite FROM novels"))
        computer.exec("UPDATE novels SET favorite = 1")
        computer.synced()
        phone.synced()
        for (device in listOf(phone, computer)) {
            assertEquals(device.categoryRow("Private"), device.long("SELECT categoryId FROM novels"))
            assertEquals(7L, device.long("SELECT userRating FROM novels"))
            assertEquals("Mine", device.text("SELECT overrideTitle FROM novels"))
            device.database.close()
        }
    }

    @Test fun deletingTheCategoryElsewhereWhileAMoveIsOfflineLeavesTheBookUncategorized() {
        val phone = install()
        val computer = install()
        val hidden = phone.save(CategoryEntity(name = "Private", isHidden = true))
        phone.save(novel(1))
        phone.install()
        phone.synced()
        computer.install()
        computer.synced()
        phone.exec("UPDATE novels SET categoryId = ?", hidden)
        phone.exec("UPDATE novels SET favorite = 0")
        computer.exec("DELETE FROM categories WHERE name = 'Private'")
        computer.synced()
        phone.synced()
        assertEquals(0L, phone.long("SELECT favorite FROM novels"))
        assertNull(phone.long("SELECT categoryId FROM novels"))
        phone.exec("UPDATE novels SET favorite = 1")
        phone.synced()
        computer.synced()
        for (device in listOf(phone, computer)) {
            assertEquals(1L, device.long("SELECT favorite FROM novels"))
            assertNull(device.long("SELECT categoryId FROM novels"))
            device.database.close()
        }
    }

    @Test fun aPushLimitCanLeaveOnlyTheRemovalForLater() {
        val running = checkNotNull(service)
        var stop = false
        val transport = OkHttpSyncTransport(client)
        val remote = HttpSyncRemote(running.endpoint, { running.token }, io.grimoire.reading.sync.SyncTransport { request ->
            val answer = transport.send(request)
            if (stop && request.url.endsWith("/v1/sync/push")) {
                stop = false
                throw java.io.IOException("Lost the answer at the push limit")
            }
            answer
        })
        val phone = LibraryInstall(remote, Random(++seed), Random(++seed))
        val computer = install()
        phone.install()
        val hidden = phone.save(CategoryEntity(name = "Private", isHidden = true))
        val last = SyncEngine.MAX_BATCH
        for (n in 1..last) phone.save(novel(n))
        phone.synced()
        computer.install()
        computer.synced()
        phone.exec("UPDATE novels SET userRating = 7 WHERE id < $last")
        phone.exec("UPDATE novels SET categoryId = ? WHERE id = $last", hidden)
        phone.exec("UPDATE novels SET favorite = 0 WHERE id = $last")
        stop = true
        assertTrue(runCatching { phone.synced() }.isFailure)
        assertFalse(stop)
        computer.synced()
        assertEquals(1L, computer.long("SELECT favorite FROM novels WHERE url = '/n/$last'"))
        assertEquals(computer.categoryRow("Private"), computer.long("SELECT categoryId FROM novels WHERE url = '/n/$last'"))
        phone.install()
        phone.synced()
        computer.synced()
        assertEquals(0L, computer.long("SELECT favorite FROM novels WHERE url = '/n/$last'"))
        assertEquals(computer.categoryRow("Private"), computer.long("SELECT categoryId FROM novels WHERE url = '/n/$last'"))
        phone.database.close()
        computer.database.close()
    }

    @Test fun theServiceWeighsAnUnchangedReadAgainstTheUnreadBeforeTheScroll() {
        val phone = install()
        val computer = install()
        for (device in listOf(phone, computer)) {
            val book = device.save(novel(1))
            for (n in 1..3) device.save(chapter(book, n, read = n == 1))
            device.install()
            device.synced()
        }
        phone.synced()
        computer.exec("UPDATE chapters SET read = 0 WHERE id = 1")
        phone.waitForLaterEditThan(computer)
        val sql = phone.database.sql
        val before = LibraryMirror.maxChangeId(sql)
        val tap = System.currentTimeMillis()
        phone.exec("UPDATE chapters SET read = 1, firstReadAt = ? WHERE id > 1", tap)
        phone.exec("INSERT OR REPLACE INTO read_requests (chapterId, read, at) SELECT id, 1, ? FROM chapters", tap)
        // As in the app, the tap has its stamp at once: a later answer of the service must not move it.
        LibraryMirror.recordMarkAction(
            sql, phone.novelRow(1), true, listOf(1L to false, 2L to true, 3L to true), before + 1, LibraryMirror.maxChangeId(sql),
            atMillis = tap, clock = phone.time,
        )
        computer.waitForLaterEditThan(phone)
        phone.synced()
        computer.exec("UPDATE chapters SET readProgress = 0.8 WHERE id = 1")
        computer.install()
        computer.synced()
        phone.synced()
        phone.synced()
        computer.synced()
        for (device in listOf(phone, computer)) {
            assertEquals(3L, device.long("SELECT COUNT(*) FROM chapters WHERE read = 1"))
            assertEquals(80L, device.long("SELECT round(readProgress * 100) FROM chapters WHERE id = 1"))
            assertEquals(0, device.synced().pushed)
            device.database.close()
        }
    }

    private fun releasedMirrorLoader(path: String): java.net.URLClassLoader {
        val mirrorName = LibraryMirror::class.java.name
        return object : java.net.URLClassLoader(arrayOf(File(path).toURI().toURL()), javaClass.classLoader) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> {
                if (name != mirrorName && !name.startsWith(mirrorName + "$")) return super.loadClass(name, resolve)
                return synchronized(this) {
                    (findLoadedClass(name) ?: findClass(name)).also { if (resolve) resolveClass(it) }
                }
            }
        }
    }

    @Test fun releasedMirrorGetsTheCategoryOnReturn() = runBlocking {
        val path = System.getenv("REVIEW_428_CLASSES")
        assumeTrue("Supply the classes directory of the beta 428 mirror", !path.isNullOrEmpty())
        val old = install()
        val current = install()
        releasedMirrorLoader(path!!).use { loader ->
            val mirrorName = LibraryMirror::class.java.name
            val type = loader.loadClass(mirrorName)
            check(type.classLoader === loader)
            val released = type.getConstructor().newInstance() as io.grimoire.reading.sync.SyncMirror
            val running = checkNotNull(service)
            val oldEngine = SyncEngine("owner", SyncDevice(SyncDevice.Platform.ANDROID, "428"),
                SqlSyncStore(old.database, released), HttpSyncRemote(running.endpoint, { running.token }, OkHttpSyncTransport(client)))
            type.getMethod("install", io.grimoire.reading.sync.SyncSql::class.java).invoke(released, old.database.sql)
            val oldPrivate = old.save(CategoryEntity(name = "Old private", isHidden = true))
            old.save(novel(2).copy(categoryId = oldPrivate))
            oldEngine.sync()
            val open = current.save(CategoryEntity(name = "Open"))
            current.save(novel(2).copy(categoryId = open))
            current.install()
            current.save(novel(1))
            current.synced()
            oldEngine.sync()
            val hidden = current.save(CategoryEntity(name = "Private", isHidden = true))
            current.exec("UPDATE novels SET categoryId = ? WHERE url = '/n/1'", hidden)
            current.exec("UPDATE novels SET favorite = 0 WHERE url = '/n/1'")
            current.synced()
            oldEngine.sync()
            assertEquals(current.categoryRow("Old private"), current.long("SELECT categoryId FROM novels WHERE url = '/n/2'"))
            assertEquals(0L, old.long("SELECT favorite FROM novels WHERE url = '/n/1'"))
            old.exec("UPDATE novels SET favorite = 1 WHERE url = '/n/1'")
            // The old mirror applies the category during collection, after the local add.
            assertNull(old.long("SELECT categoryId FROM novels WHERE url = '/n/1'"))
            oldEngine.sync()
            assertEquals(old.categoryRow("Private"), old.long("SELECT categoryId FROM novels WHERE url = '/n/1'"))
            old.database.close()
            current.database.close()
        }
    }

    /**
     * The push is made and waits for the account token when the file changes. It goes out as it was: the mark may
     * arrive at the old address with its title, and shows on no other chapter, also not on a fresh phone.
     */
    @Test fun aMarkInAPushThatWaitsForATokenShowsOnNoOtherChapter() {
        val local = checkNotNull(service)
        val clientTransport = OkHttpSyncTransport(client)
        lateinit var a: LibraryInstall
        var ready = false
        var changed = false
        val river = io.grimoire.app.data.book.story("River")
        val observed = ArrayList<String>()
        val remote = HttpSyncRemote(local.endpoint, {
            if (ready && a.long("SELECT count(*) FROM sync_outbox WHERE batch IS NOT NULL")!! > 0L) {
                val frozen = a.database.rows("sync_outbox WHERE batch IS NOT NULL")
                ready = false
                a.download(novel(1).copy(id = a.novelRow(1)), io.grimoire.app.data.book.bookOf(river))
                assertEquals(frozen, a.database.rows("sync_outbox WHERE batch IS NOT NULL"))
                assertEquals(1L, a.long("SELECT count(*) FROM chapters WHERE read=1 AND url LIKE 'absent:%'"))
                assertEquals(1L, a.long("SELECT count(*) FROM sync_outbox WHERE edit LIKE '%Forest%' AND batch IS NOT NULL"))
                changed = true
            }
            local.token
        }, io.grimoire.reading.sync.SyncTransport { request ->
            if (changed && request.url.endsWith("/v1/sync/push")) observed += request.body.orEmpty()
            clientTransport.send(request)
        })
        a = LibraryInstall(remote, Random(++seed), Random(++seed))
        a.install()
        val row = a.save(novel(1))
        a.download(novel(1).copy(id = row), io.grimoire.app.data.book.bookOf(io.grimoire.app.data.book.story("Forest"), river))
        a.synced()
        val old = a.address("Forest")
        a.exec("UPDATE chapters SET read=1,firstReadAt=? WHERE name='Forest'", System.currentTimeMillis() - 5000)
        a.save(novel(2))
        assertTrue(a.edits().any { it is SyncEdit.PutChapterState && it.chapterTitle == "Forest" })
        repeat(2) {
            if (it == 0) ready = true
            a.synced()
        }
        assertTrue(changed)
        val fresh = install()
        fresh.install()
        fresh.synced()
        assertEquals(1L, fresh.long("SELECT favorite FROM novels WHERE url='/n/2'"))
        assertEquals("Sent once", 1, observed.count { "Forest" in it })
        assertEquals(old, fresh.text("SELECT chapterUrl FROM sync_chapter_states WHERE chapterTitle='Forest' AND read=1"))
        val book = novel(1).copy(id = fresh.novelRow(1))
        fresh.download(book, io.grimoire.app.data.book.bookOf(river))
        repeat(2) { fresh.synced(); a.synced() }
        for (phone in listOf(a, fresh)) {
            assertEquals(0L, phone.long("SELECT read FROM chapters WHERE name='River' AND url NOT LIKE 'absent:%'"))
            assertEquals(0L, phone.long("SELECT count(*) FROM chapters WHERE name='River' AND (read=1 OR readProgress>0)"))
            phone.assertQuiet()
        }
        assertEquals("The phone that read it still has it", 1L, a.long("SELECT read FROM chapters WHERE name='Forest'"))
        // With the file that has it, the mark is on it.
        fresh.download(book, io.grimoire.app.data.book.bookOf(io.grimoire.app.data.book.story("Forest"), river))
        repeat(2) { fresh.synced(); a.synced() }
        assertEquals(1L, fresh.long("SELECT read FROM chapters WHERE name='Forest'"))
        assertEquals(0L, fresh.long("SELECT read FROM chapters WHERE name='River'"))
    }

    /** Same two phones, same choices on a web novel, with or without an unrelated EPUB change. */
    @Test fun anEditionChangeCannotRemoveAnOrdinaryBookAnotherDeviceAddedBack() = checkLibraryChoices(null, loseFile = false)

    /** Same choices, with the details of a source file among the edits and the real look at its consent before the repetition. */
    @Test fun aSourceFileCannotRemoveABookAnotherDeviceAddedBack() {
        service?.close()
        service = null
        val root = kotlin.io.path.createTempDirectory().toFile()
        try {
            io.grimoire.reading.sync.LoopbackBookStore().use { books ->
                service = LocalSyncService.start("sourceBookFiles,pushCursor", books = books)
                for (loseFile in listOf(false, true)) checkLibraryChoices(BookFileStore(root.resolve("books")), loseFile)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    /** Loses the answer to the push with the add, or with [loseFile] to the one after it, which has the file. */
    private fun checkLibraryChoices(files: BookFileStore?, loseFile: Boolean) {
        fun present(withdraw: Boolean): Long? {
            val local = checkNotNull(service)
            val clientTransport = OkHttpSyncTransport(client)
            var drop: String? = null
            val remote = HttpSyncRemote(local.endpoint, { local.token }, io.grimoire.reading.sync.SyncTransport { request ->
                val response = clientTransport.send(request)
                if (request.url.endsWith("/v1/sync/push") && drop?.let { it in request.body.orEmpty() } == true) {
                    drop = null
                    assertEquals(200, response.status)
                    throw java.io.IOException("Lost answer")
                }
                response
            })
            lateinit var locker: BookLockerSync
            val a = if (files == null) LibraryInstall(remote, Random(++seed), Random(++seed))
                else LibraryInstall(remote, Random(++seed), Random(++seed),
                    sourceFileConsent = { locker.sourceFileConsent("owner", it) })
            val b = install()
            val ordinary = (if (withdraw) 11 else 12) + (if (loseFile) 2 else 0)
            val epub = ordinary + 100
            a.install()
            b.install()
            val book = novel(epub).let { it.copy(id = a.save(it)) }
            val forest = io.grimoire.app.data.book.story("Forest")
            val river = io.grimoire.app.data.book.story("River")
            fun keep(bytes: String) {
                val originals = checkNotNull(files)
                val staged = originals.stage(bytes.byteInputStream())
                val key = io.grimoire.app.data.book.newSourceFile()
                originals.keep(staged, key)
                a.exec("INSERT OR REPLACE INTO novel_files(novelId,sha256,size,format,mediaType,fileName,autoUpload,uploadAccount,storedAs) " +
                    "VALUES (?,?,?,'epub','application/epub+zip','Book.epub',1,'owner',?)",
                    book.id, staged.sha256, checkNotNull(originals.original(key)).length(), key)
            }
            val session = SyncSession("owner", local.endpoint) { local.token }
            if (files != null) {
                val http = HttpBookLocker(session, clientTransport, OkHttpBookFileTransport(client))
                locker = BookLockerSync(a.database, { http }, files::original, files::place, { _, _ -> error("Import") }, { session })
                keep("Forest and River $epub")
            }
            a.download(book, io.grimoire.app.data.book.bookOf(forest, river))
            a.synced()
            a.save(novel(ordinary))
            a.exec("UPDATE chapters SET read=1,firstReadAt=? WHERE name='Forest'", System.currentTimeMillis() - 5000)
            // The reader made those two edits while the file was uploading.
            if (files != null) runBlocking { assertTrue(locker.upload(session) { a.engine.queue(it) }) }
            drop = if (loseFile) "\"sha256\"" else "/n/$ordinary\""
            assertTrue(runCatching { a.synced() }.exceptionOrNull() is io.grimoire.reading.sync.SyncRemoteException)
            assertNull("The answer that was to be lost", drop)
            val waiting = a.queue()
            assertEquals(files != null, waiting.any { (it.edit as? SyncEdit.PutNovel)?.file != null })
            val frozen = waiting.filter { it.batch != null }
            assertEquals(1, frozen.map { it.batch }.distinct().size)
            val sentFile = frozen.mapNotNull { (it.edit as? SyncEdit.PutNovel)?.file }.singleOrNull()
            assertEquals(loseFile, sentFile != null)
            if (loseFile) assertEquals("The file goes alone", 1, frozen.size)
            else {
                assertTrue(frozen.any { (it.edit as? SyncEdit.PutNovel)?.membership?.inLibrary == true })
                assertTrue(frozen.any { it.edit is SyncEdit.PutChapterState })
            }
            a.exec("UPDATE novels SET favorite=0 WHERE id=?", a.novelRow(ordinary))
            assertTrue(a.edits().any { (it as? SyncEdit.PutNovel)?.membership?.inLibrary == false })
            b.synced()
            if (sentFile != null) assertEquals(sentFile.sha256, b.text("SELECT fileSha256 FROM sync_novels WHERE url=?", book.url))
            val id = b.novelRow(ordinary)
            b.exec("UPDATE novels SET favorite=0 WHERE id=?", id)
            b.synced()
            b.exec("UPDATE novels SET favorite=1 WHERE id=?", id)
            b.synced()
            assertEquals(3L, b.long("SELECT membershipRevision FROM sync_novels WHERE url=?", "/n/$ordinary"))
            if (withdraw) {
                if (files != null) keep("River without Forest $epub")
                a.download(book, io.grimoire.app.data.book.bookOf(river))
            }
            assertEquals(frozen, a.queue().filter { it.batch != null })
            repeat(3) { a.synced(); b.synced() }
            a.assertQuiet()
            b.assertQuiet()
            val first = a.long("SELECT favorite FROM novels WHERE id=?", a.novelRow(ordinary))
            val second = b.long("SELECT favorite FROM novels WHERE id=?", id)
            assertEquals(first, second)
            assertEquals("Favorite = $second, replaced = $withdraw, with a file = ${files != null}, lost with it = $loseFile",
                3L, b.long("SELECT membershipRevision FROM sync_novels WHERE url=?", "/n/$ordinary"))
            return second
        }
        assertEquals("Original receipt", 1L, present(false))
        assertEquals("Unrelated EPUB replaced", 1L, present(true))
    }

    @Test fun continueFollowsTwoMovesAfterALostAnswer() = twoMoves(lost = true, rename = false)

    @Test fun anUnsentOpeningFollowsTwoMovesAndANewTitle() = twoMoves(lost = false, rename = true)

    @Test fun continueFollowsTwoMovesAndANewTitleAfterALostAnswer() = twoMoves(lost = true, rename = true)

    /** The first copy knows Forest at 0. The other phone has only ever seen the last copy, with that text at 2. */
    private fun twoMoves(lost: Boolean, rename: Boolean) {
        val local = checkNotNull(service)
        val transport = OkHttpSyncTransport(client)
        var lose = false
        val remote = HttpSyncRemote(local.endpoint, { local.token }, io.grimoire.reading.sync.SyncTransport { request ->
            val answer = transport.send(request)
            if (lose && request.url.endsWith("/v1/sync/push")) {
                lose = false
                assertEquals(200, answer.status)
                throw java.io.IOException("Lost resume answer")
            }
            answer
        })
        val a = LibraryInstall(remote, Random(++seed), Random(++seed))
        a.install()
        val book = novel(1).let { it.copy(id = a.save(it)) }
        val forest = io.grimoire.app.data.book.story("Forest")
        val river = io.grimoire.app.data.book.story("River")
        val preface = io.grimoire.app.data.book.story("Preface")
        val title = if (rename) "Pines" else "Forest"
        val last = io.grimoire.app.data.book.bookOf(preface, river, io.grimoire.app.data.book.story(title, "Story of Forest"))
        val key = SyncIds.novelId(SOURCE, book.url)
        fun chapter(url: String) = SyncIds.chapterId(key, url)
        a.download(book, io.grimoire.app.data.book.bookOf(forest, river))
        a.synced()
        val row = checkNotNull(a.long("SELECT id FROM chapters WHERE name='Forest'"))
        val before = a.address("Forest")
        a.open(book.id, before, System.currentTimeMillis())
        if (lost) {
            lose = true
            assertTrue(runCatching { a.synced() }.exceptionOrNull() is io.grimoire.reading.sync.SyncRemoteException)
        }
        val start = a.queue().single { it.edit is SyncEdit.PutResume }
        assertEquals(lost, start.batch != null)
        assertEquals(chapter(before), (start.edit as SyncEdit.PutResume).chapterId)
        a.download(book, io.grimoire.app.data.book.bookOf(preface, forest, river))
        val first = a.queue().filter { it.edit is SyncEdit.PutResume }
        if (lost) assertEquals(start, first.single { it.batch != null })
        assertEquals(chapter(a.address("Forest")), (first.last().edit as SyncEdit.PutResume).chapterId)
        a.download(book, last)
        val now = a.address(title)
        assertEquals(3, setOf(before, now, a.address("Preface")).size)
        assertEquals(row, a.long("SELECT id FROM chapters WHERE url=?", now))
        assertEquals(now, a.text("SELECT chapterUrl FROM reading_history WHERE novelId=?", book.id))
        if (lost) assertEquals(start, a.queue().single { it.batch != null && it.edit is SyncEdit.PutResume })
        repeat(2) { a.synced() }

        val fresh = install()
        fresh.install()
        fresh.synced()
        fresh.download(book.copy(id = fresh.novelRow(1)), last)
        repeat(2) { fresh.synced(); a.synced() }
        fresh.assertQuiet()
        a.assertQuiet()
        val stored = checkNotNull(SyncRecords(fresh.database.sql).resume(key))
        if (lost) assertTrue("The new opening follows the frozen one", stored.hlc > start.hlc)
        val target = runBlocking {
            val runner = SyncRunner(fresh.database, this, SyncDevice(SyncDevice.Platform.ANDROID, "1"), { remote })
            runner.resumeTargetFor(SOURCE, book.url)?.resume
        }
        assertEquals("Continue on the fresh phone, stored $stored", chapter(now), target?.chapterId)
        assertEquals(now, fresh.text("SELECT chapterUrl FROM reading_history WHERE novelId=?", fresh.novelRow(1)))
        assertEquals(chapter(now), stored.chapterId)
        assertEquals(title, stored.chapterTitle)
    }

    /** Use the released mirror's reader of chapter state, with the same SQL store and transport as the other device. */
    @Test fun oldMirrorBesideTheNewOneKeepsAddressCompatibility() = runBlocking {
        val path = System.getenv("REVIEW_417_CLASSES")
        assumeTrue("Supply the classes directory of the beta 417 mirror", !path.isNullOrEmpty())
        val old = install()
        val current = install()
        releasedMirrorLoader(path!!).use { loader ->
            val mirrorName = LibraryMirror::class.java.name
            val type = loader.loadClass(mirrorName)
            check(type.classLoader === loader)
            val released = type.getConstructor().newInstance() as io.grimoire.reading.sync.SyncMirror
            val mirror = object : io.grimoire.reading.sync.SyncMirror by released {
                override suspend fun looksFirst(sql: io.grimoire.reading.sync.SyncSql, sync: io.grimoire.reading.sync.SyncTransaction, edit: SyncEdit) = false
            }
            val running = checkNotNull(service)
            val oldEngine = SyncEngine("owner", SyncDevice(SyncDevice.Platform.ANDROID, "417"),
                SqlSyncStore(old.database, mirror), HttpSyncRemote(running.endpoint, { running.token }, OkHttpSyncTransport(client)))
            val before = old.save(novel(1))
            listOf("Forest", "River", "Epilogue").forEachIndexed { i, name ->
                old.save(chapter(before, 1).copy(url = "/n/1/$i", name = name, chapterNumber = i + 1f))
            }
            type.getMethod("install", io.grimoire.reading.sync.SyncSql::class.java).invoke(released, old.database.sql)
            assertEquals(0, oldEngine.sync().rejected)
            current.install()
            current.synced()
            val after = current.novelRow(1)
            listOf("Preface", "Forest", "Epilogue").forEachIndexed { i, name ->
                val id = current.save(chapter(after, 1).copy(url = "/n/1/$i", name = name, chapterNumber = i + 1f))
                current.identify(id, name)
            }
            current.exec("UPDATE chapters SET read=1, readProgress=1, firstReadAt=? WHERE name IN ('Preface','Epilogue')",
                System.currentTimeMillis() - 20_000)
            current.synced()
            assertEquals(0, oldEngine.sync().rejected)
            assertTrue("Unchanged chapter should sync", old.chapterRow(before, "/n/1/2").read)
            // The released client still uses position alone. Verify the new client ignores a conflicting title in return.
            assertTrue("417 still uses position", old.chapterRow(before, "/n/1/0").read)
            old.exec("UPDATE chapters SET read=0 WHERE name='Forest'")
            assertEquals(0, oldEngine.sync().rejected)
            current.synced()
            assertTrue("417 unread on Forest transferred to Preface", current.chapterRow(after, "/n/1/0").read)
        }
    }

    @Test fun aFileChangeCannotReverseTheLastManualUnreadThroughTheService() {
        val a = install()
        val b = install()
        val forest = io.grimoire.app.data.book.story("Forest")
        val river = io.grimoire.app.data.book.story("River")
        val before = io.grimoire.app.data.book.bookOf(forest, river)
        val after = io.grimoire.app.data.book.bookOf(io.grimoire.app.data.book.story("Preface"), forest, river)
        fun LibraryInstall.take(book: io.grimoire.app.data.book.ParsedBook) = download(novel(1).copy(id = novelRow(1)), book)
        fun LibraryInstall.forest() = long("SELECT read FROM chapters WHERE name='Forest' AND url NOT LIKE 'absent:%'")
        for (phone in listOf(a, b)) {
            phone.save(novel(1))
            phone.install()
            phone.take(before)
            phone.synced()
        }
        a.exec("UPDATE chapters SET read=1,firstReadAt=? WHERE name='Forest'", System.currentTimeMillis() - 5000)
        a.synced()
        b.synced()
        assertEquals(1L, b.forest())
        val id = b.long("SELECT id FROM chapters WHERE name='Forest'")!!
        val at = System.currentTimeMillis()
        val previous = LibraryMirror.maxChangeId(b.database.sql)
        b.exec("UPDATE chapters SET read=0 WHERE id=?", id)
        b.exec(io.grimoire.app.data.local.dao.REQUEST_READ.replace(Regex(":\\w+"), "?"), id, 0L, at)
        LibraryMirror.recordMarkAction(b.database.sql, b.novelRow(1), false, listOf(id to true), previous + 1,
            LibraryMirror.maxChangeId(b.database.sql), atMillis = at, clock = b.time)
        b.synced()
        assertEquals(0L, b.forest())
        // A changes files before its next pull. B changes after it has heard from A.
        a.take(after)
        a.synced()
        b.synced()
        b.take(after)
        repeat(3) { b.synced(); a.synced() }
        a.assertQuiet()
        b.assertQuiet()
        assertEquals("No one read Forest again", listOf(0L, 0L), listOf(a.forest(), b.forest()))
    }

    /** Two editions were obtained independently, before a single mark existed for either. */
    @Test fun aPlaceQueuedOfflineMustNotBringAnotherChaptersFinishBack() {
        val a = install()
        val b = install()
        val url = "/n/1/0"
        fun LibraryInstall.edition(name: String) {
            val row = save(novel(1))
            val id = save(chapter(row, 1).copy(url = url, name = name, chapterNumber = 1f))
            identify(id, name)
            install()
            synced()
        }
        a.edition("Forest")
        b.edition("Preface")
        a.synced()
        b.exec("UPDATE chapters SET read=1, firstReadAt=?, readProgress=1", System.currentTimeMillis() - 10_000)
        a.waitForLaterEditThan(b)
        a.exec("UPDATE chapters SET readProgress=0.25")
        val edit = a.edits().filterIsInstance<SyncEdit.PutChapterState>().single()
        assertEquals("Forest", edit.chapterTitle)
        assertNull(edit.read)
        b.synced()
        a.synced()
        b.synced()
        val forest = a.chapterRow(1, url)
        val preface = b.chapterRow(1, url)
        // Its first-read date can be that of the preface: the service keeps the first one it was given for an address.
        assertTrue("Forest after the push: $forest. Preface: $preface", !forest.read && forest.readProgress == .25f && preface.read)
    }

    @Test fun aProgressEditMadeAfterSeeingTheOtherEditionMustNotAdoptItsReadMark() {
        val a = install()
        val b = install()
        val url = "/n/1/0"
        fun LibraryInstall.edition(name: String) {
            val row = save(novel(1))
            val id = save(chapter(row, 1).copy(url = url, name = name, chapterNumber = 1f))
            identify(id, name)
            install()
            synced()
        }
        a.edition("Forest")
        b.edition("Preface")
        b.exec("UPDATE chapters SET read=1, firstReadAt=?, readProgress=1", System.currentTimeMillis() - 10_000)
        b.synced()
        a.synced()
        assertNull(a.chapterRow(1, url).firstReadAt)
        a.exec("UPDATE chapters SET readProgress=0.25")
        val edit = a.edits().filterIsInstance<SyncEdit.PutChapterState>().single()
        assertEquals(false, edit.read?.read)
        a.synced()
        assertEquals(.25f, a.chapterRow(1, url).readProgress)
        assertFalse("Forest inherited the read mark of Preface", a.chapterRow(1, url).read)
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
            if (enabled) for (url in urls) assertTrue(locker.download(url))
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
        assertEquals(SyncReport(pushed = 5, pulled = 4, fullResync = true, completedPull = true), a.synced())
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
