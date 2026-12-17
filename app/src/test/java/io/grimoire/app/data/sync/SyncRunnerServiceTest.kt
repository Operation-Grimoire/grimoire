package io.grimoire.app.data.sync

import io.grimoire.app.data.local.entity.CategoryEntity
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.reading.sync.LocalSyncService
import io.grimoire.reading.sync.RemoteFailure
import io.grimoire.reading.sync.HttpSyncRemote
import io.grimoire.reading.sync.SyncDevice
import io.grimoire.reading.sync.SyncHttpRequest
import io.grimoire.reading.sync.SyncSession
import io.grimoire.reading.sync.SyncTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.Random
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Two installs, each with the runner the app has, against the sync service itself:
 * the runner's own schedule and triggers bring both to the same library.
 *
 * Runs only where `GRIMOIRE_SYNC_SERVICE` names the service's local build.
 */
class SyncRunnerServiceTest {
    private var service: LocalSyncService? = null
    private val client = OkHttpClient()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var seed = 0L

    @Before fun start() {
        assumeTrue("GRIMOIRE_SYNC_SERVICE names no service binary", LocalSyncService.binary != null)
        service = LocalSyncService.start()
    }

    @After fun stop() {
        scope.cancel()
        service?.close()
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    private inner class Device(boot: Int = 1) {
        /** How far the device's wall clock is ahead. */
        @Volatile var ahead = 0L
        val install = LibraryInstall(UnusedRemote, Random(++seed), Random(++seed))
        val requests = CopyOnWriteArrayList<SyncHttpRequest>()
        @Volatile var offline = false
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 16)
        val runner = SyncRunner(
            database = install.database,
            scope = scope,
            device = SyncDevice(SyncDevice.Platform.ANDROID, "1.0"),
            remoteFor = { session ->
                val http = OkHttpSyncTransport(client)
                val transport = SyncTransport { request ->
                    requests += request
                    if (offline) throw IOException("No network")
                    http.send(request)
                }
                HttpSyncRemote.withRefresh(session.endpoint, session::idToken, transport)
            },
            changes = changes,
            clock = AndroidSyncClock({ System.currentTimeMillis() + ahead }, { System.nanoTime() / 1_000_000 }, { boot }),
            random = Random(++seed),
            settleMillis = 50,
        )

        /** A change made by the device's wall clock. The triggers read the computer's. */
        fun change(sql: String) {
            install.exec(sql)
            install.exec("UPDATE sync_changes SET at = at + ? WHERE id = (SELECT MAX(id) FROM sync_changes)", ahead)
        }

        /** Waits for a sync that finishes after [after] and returns its status. */
        fun synced(after: Long): SyncStatus = runBlocking {
            withTimeout(30_000) {
                runner.status.first { (it is SyncStatus.Synced && it.at > after) || (it is SyncStatus.Failed && it.at > after) }
            }
        }

        fun syncNow(): SyncStatus {
            val asked = System.currentTimeMillis() + ahead
            // An offline sync can fail within the millisecond, and its status has to be a later one.
            Thread.sleep(2)
            assertTrue(runner.syncNow())
            return synced(asked)
        }
    }

    private fun connection(token: String = checkNotNull(service).token) = connection(checkNotNull(service), "owner", token)

    private fun connection(service: LocalSyncService, account: String, token: String = service.token) =
        SyncConnection(SyncSession(account, service.endpoint) { token })

    private fun novel(n: Int) = NovelEntity(sourceId = 17, url = "/n/$n", title = "Novel $n", favorite = true)

    @Test fun signingBackInPreservesRemoteCategoryRatingAndOverrideEdits() {
        val a = Device()
        val b = Device()
        val novelId = a.install.save(novel(1).copy(userRating = 5, overrideTitle = "Old"))
        val chapter = ChapterEntity(novelId = novelId, url = "/n/1/c/1", name = "1", chapterNumber = 1f, read = true)
        a.install.save(chapter)
        val row = a.install.save(CategoryEntity(name = "Before", order = 1))
        fun start(device: Device) {
            runBlocking { device.runner.start(connection()) }
            assertTrue(device.synced(0) is SyncStatus.Synced)
        }
        start(a)
        val id = checkNotNull(a.install.categoryId(row))
        val device = a.install.text("SELECT deviceId FROM sync_state")
        runBlocking { a.runner.leave() }
        assertEquals(0L, a.install.long("SELECT COUNT(*) FROM sync_novels"))
        assertEquals(0L, a.install.long("SELECT COUNT(*) FROM sync_chapter_states"))
        start(b)
        b.install.save(chapter.copy(novelId = checkNotNull(b.install.long("SELECT id FROM novels")), read = false))
        assertTrue(b.syncNow() is SyncStatus.Synced)
        assertEquals(1L, b.install.long("SELECT read FROM chapters"))
        b.change("UPDATE chapters SET read = 0")
        b.change("UPDATE novels SET userRating = 9, overrideTitle = 'New' WHERE url = '/n/1'")
        b.change("UPDATE categories SET name = 'After', isHidden = 1 WHERE name = 'Before'")
        assertTrue(b.syncNow() is SyncStatus.Synced)
        a.requests.clear()
        start(a)
        assertEquals(device, a.install.text("SELECT deviceId FROM sync_state"))
        // A service from before labels lost this chapter's, so it is offered again: the label, and no read state.
        val keepsLabels = b.install.text("SELECT chapterTitle FROM sync_chapter_states") != null
        val sent = a.requests.map { it.body.orEmpty() }.filter { "/n/1/c/1" in it }
        assertFalse(sent.any { keepsLabels || "\"read\"" in it || "\"firstReadAt\"" in it })
        assertEquals(0L, a.install.long("SELECT read FROM chapters"))
        assertEquals(9L, a.install.long("SELECT userRating FROM novels WHERE url = '/n/1'"))
        assertEquals("New", a.install.text("SELECT overrideTitle FROM novels WHERE url = '/n/1'"))
        assertEquals(id, a.install.categoryId(row))
        assertEquals("After", a.install.text("SELECT name FROM categories WHERE id = ?", row))
        assertEquals(1L, a.install.long("SELECT isHidden FROM categories WHERE id = ?", row))
        assertEquals(1L, a.install.long("SELECT COUNT(*) FROM categories WHERE isDefault = 0"))
    }

    @Test fun debugResetSeedsAnEmptyReplacementService() {
        val a = Device()
        a.install.save(novel(1))
        runBlocking { a.runner.start(connection()) }
        assertTrue(a.synced(0) is SyncStatus.Synced)
        runBlocking { a.runner.leave(reset = true) }
        LocalSyncService.start().use { replacement ->
            runBlocking { a.runner.start(connection(replacement, "owner")) }
            assertEquals(1, (a.synced(0) as SyncStatus.Synced).report.pushed)
            assertEquals(1L, a.install.long("SELECT favorite FROM novels"))
        }
    }

    @Test fun twoRunnersConverge() {
        val a = Device()
        val b = Device()
        a.install.save(novel(1))
        b.install.save(novel(2))

        val started = System.currentTimeMillis()
        runBlocking { a.runner.start(connection()) }
        assertTrue(a.synced(started) is SyncStatus.Synced)
        runBlocking { b.runner.start(connection()) }
        assertTrue(b.synced(started) is SyncStatus.Synced)
        assertTrue(a.syncNow() is SyncStatus.Synced)
        assertEquals(a.install.library(), b.install.library())
        assertEquals(2, a.install.library().count { it.startsWith("novel ") })

        // A change on one is synced by the runner's own trigger, and the other takes it on request.
        val changed = System.currentTimeMillis()
        a.install.exec("UPDATE novels SET userRating = 7 WHERE url = '/n/2'")
        a.changes.tryEmit(Unit)
        assertTrue(a.synced(changed) is SyncStatus.Synced)
        assertTrue(b.syncNow() is SyncStatus.Synced)
        assertEquals(a.install.library(), b.install.library())
        assertTrue(b.install.library().contains("novel /n/2|null|7|null|null|Novel 2"))
    }

    @Test fun aTokenTheServiceRefusesStopsTheSyncs() {
        val a = Device()
        val started = System.currentTimeMillis()
        runBlocking { a.runner.start(connection(token = "not-the-token")) }
        val failed = a.synced(started) as SyncStatus.Failed
        assertEquals(RemoteFailure.SIGNED_OUT, failed.failure)
        assertEquals(null, failed.next)

        // With the right token the same device syncs.
        val restarted = System.currentTimeMillis()
        runBlocking { a.runner.start(connection()) }
        assertTrue(a.synced(restarted) is SyncStatus.Synced)
    }

    /** A token that has run out is refreshed within the sync. */
    @Test fun aSessionWithAnOldTokenRefreshesIt() {
        val a = Device()
        a.install.save(novel(1))
        val service = checkNotNull(service)
        var token = "expired"
        val session = SyncSession("owner", service.endpoint) { force -> if (force) token = service.token; token }
        val started = System.currentTimeMillis()
        runBlocking { a.runner.start(SyncConnection(session)) }
        assertEquals(1, (a.synced(started) as SyncStatus.Synced).report.pushed)
    }

    /** First sign-in with a library of more than one chunk, then a fresh install of the same account. */
    @Test fun aFirstSignInUploadsTheLibraryAndAFreshInstallGetsItBack() {
        val a = Device()
        repeat(8) { n ->
            val id = a.install.save(novel(n))
            repeat(60) { c ->
                a.install.save(ChapterEntity(novelId = id, url = "/n/$n/c/$c", name = "$c", chapterNumber = c.toFloat(), read = c < 40))
            }
        }
        var asked = System.currentTimeMillis()
        runBlocking { a.runner.start(connection()) }
        val first = a.synced(asked) as SyncStatus.Synced
        assertEquals(8 * 41, first.report.pushed)
        assertEquals(0, first.report.rejected)

        val b = Device()
        asked = System.currentTimeMillis()
        runBlocking { b.runner.start(connection()) }
        assertTrue(b.synced(asked) is SyncStatus.Synced)
        assertEquals(8, b.install.novels().size)
        // Its chapters take their read state when the app loads the chapter list.
        val row = b.install.long("SELECT id FROM novels WHERE url = '/n/3'")!!
        repeat(60) { c -> b.install.save(ChapterEntity(novelId = row, url = "/n/3/c/$c", name = "$c", chapterNumber = c.toFloat())) }
        assertTrue(b.syncNow() is SyncStatus.Synced)
        assertEquals(40L, b.install.long("SELECT COUNT(*) FROM chapters WHERE read = 1"))

        // From here on only what changed is sent.
        a.install.exec("UPDATE chapters SET read = 1 WHERE url = '/n/3/c/50'")
        assertEquals(1, (a.syncNow() as SyncStatus.Synced).report.pushed)
        assertTrue(b.syncNow() is SyncStatus.Synced)
        assertEquals(1L, b.install.long("SELECT read FROM chapters WHERE url = '/n/3/c/50'"))
    }

    @Test fun editsMadeOfflineSyncOnReconnect() {
        val a = Device()
        a.install.save(novel(1))
        val asked = System.currentTimeMillis()
        runBlocking { a.runner.start(connection()) }
        assertTrue(a.synced(asked) is SyncStatus.Synced)
        a.offline = true
        a.install.exec("UPDATE novels SET userRating = 9 WHERE url = '/n/1'")
        a.install.save(novel(2))
        assertEquals(RemoteFailure.UNAVAILABLE, (a.syncNow() as SyncStatus.Failed).failure)
        a.offline = false
        assertEquals(2, (a.syncNow() as SyncStatus.Synced).report.pushed)

        val b = Device()
        val joined = System.currentTimeMillis()
        runBlocking { b.runner.start(connection()) }
        assertTrue(b.synced(joined) is SyncStatus.Synced)
        assertEquals(a.install.library(), b.install.library())
        assertTrue(b.install.library().contains("novel /n/1|null|9|null|null|Novel 1"))
    }

    /** The clock jumps a year ahead while the device is offline, and it changes one value twice. */
    @Test fun editsStampedByAClockThatRanAheadGoThroughInTheirOrder() {
        val a = Device()
        a.install.save(novel(1))
        val asked = System.currentTimeMillis()
        runBlocking { a.runner.start(connection()) }
        assertTrue(a.synced(asked) is SyncStatus.Synced)
        a.offline = true
        a.ahead = 365L * 24 * 60 * 60_000
        a.change("UPDATE novels SET userRating = 3 WHERE url = '/n/1'")
        assertTrue(a.syncNow() is SyncStatus.Failed)
        a.change("UPDATE novels SET userRating = 4 WHERE url = '/n/1'")
        assertTrue(a.syncNow() is SyncStatus.Failed)
        assertEquals(2L, a.install.long("SELECT COUNT(*) FROM sync_outbox"))

        a.offline = false
        val synced = a.syncNow() as SyncStatus.Synced
        assertEquals(2, synced.report.pushed)
        assertEquals(0, synced.report.rejected)
        assertEquals(0L, a.install.long("SELECT COUNT(*) FROM sync_outbox"))
        assertEquals(listOf("novel /n/1|null|4|null|null|Novel 1"), a.install.library())

        // The wrong time is not in the record: a later change on a device with a right clock wins.
        val b = Device()
        val joined = System.currentTimeMillis()
        runBlocking { b.runner.start(connection()) }
        assertTrue(b.synced(joined) is SyncStatus.Synced)
        assertEquals(a.install.library(), b.install.library())
        b.change("UPDATE novels SET userRating = 5 WHERE url = '/n/1'")
        assertTrue(b.syncNow() is SyncStatus.Synced)
        assertTrue(a.syncNow() is SyncStatus.Synced)
        assertEquals(listOf("novel /n/1|null|5|null|null|Novel 1"), a.install.library())
    }

    /** The local build knows one account, so the second account has a service of its own. */
    @Test fun aPendingOutboxIsNeverSentForTheNextAccount() {
        val a = Device()
        a.install.save(novel(1))
        a.install.save(novel(2))
        var asked = System.currentTimeMillis()
        runBlocking { a.runner.start(connection()) }
        assertTrue(a.synced(asked) is SyncStatus.Synced)

        // Queued for the first account and never answered: a category, a rating and a removal.
        a.offline = true
        a.requests.clear()
        val category = a.install.save(CategoryEntity(name = "Of the first", order = 1))
        a.install.exec("UPDATE novels SET userRating = 9, categoryId = ? WHERE url = '/n/1'", category)
        a.install.exec("UPDATE novels SET favorite = 0 WHERE url = '/n/2'")
        assertTrue(a.syncNow() is SyncStatus.Failed)
        assertEquals(3L, a.install.long("SELECT COUNT(*) FROM sync_outbox"))
        val device = a.install.text("SELECT deviceId FROM sync_state")!!
        val categoryId = a.install.categoryId(category)!!
        assertTrue(a.requests.any { categoryId in it.body.orEmpty() })
        val library = a.install.library()
        runBlocking { a.runner.leave() }
        assertEquals(library, a.install.library())
        a.offline = false
        a.requests.clear()

        LocalSyncService.start().use { other ->
            // Unasked, the next account gets nothing: not one request is made.
            try {
                runBlocking { a.runner.start(connection(other, "someone else")) }
                fail("Took another account's library unasked")
            } catch (_: LibraryOwnerException) {
            }
            assertEquals(0, a.requests.size)

            // With the user's word it gets the library as it stands, and no edit that was queued before.
            asked = System.currentTimeMillis()
            runBlocking { a.runner.start(connection(other, "someone else"), takeLibrary = true) }
            assertTrue(a.synced(asked) is SyncStatus.Synced)
            val sent = a.requests.joinToString { it.url + it.headers + it.body.orEmpty() }
            for (first in listOf(device, categoryId, "/n/2", checkNotNull(service).token)) assertFalse(first, first in sent)
            assertTrue("/n/1" in sent)
            assertEquals(library, a.install.library())
            runBlocking { a.runner.leave() }
        }

        // The first account's service never got the edits either, and holds what it had.
        val b = Device()
        asked = System.currentTimeMillis()
        runBlocking { b.runner.start(connection()) }
        assertTrue(b.synced(asked) is SyncStatus.Synced)
        assertEquals(listOf("novel /n/1|null|null|null|null|Novel 1", "novel /n/2|null|null|null|null|Novel 2"), b.install.library())
    }

    /** The runner makes its own engine; the one of [LibraryInstall] is never used. */
    private object UnusedRemote : io.grimoire.reading.sync.SyncRemote {
        override suspend fun register(deviceId: String, device: SyncDevice) = error("Unused")
        override suspend fun push(deviceId: String, clientToken: String, edits: List<io.grimoire.reading.sync.StampedEdit>) =
            error("Unused")
        override suspend fun pull(deviceId: String, cursor: String?, limit: Int) = error("Unused")
    }
}
