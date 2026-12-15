package io.grimoire.app.data.sync

import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.reading.sync.LocalSyncService
import io.grimoire.reading.sync.RemoteFailure
import io.grimoire.reading.sync.HttpSyncRemote
import io.grimoire.reading.sync.SyncDevice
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
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.util.Random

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

    private inner class Device {
        val install = LibraryInstall(UnusedRemote, Random(++seed), Random(++seed))
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 16)
        val runner = SyncRunner(
            database = install.database,
            scope = scope,
            device = SyncDevice(SyncDevice.Platform.ANDROID, "1.0"),
            remoteFor = { HttpSyncRemote(it.endpoint, { it.token }, OkHttpSyncTransport(client)) },
            changes = changes,
            random = Random(++seed),
            settleMillis = 50,
        )

        /** Waits for a sync that finishes after [after] and returns its status. */
        fun synced(after: Long): SyncStatus = runBlocking {
            withTimeout(30_000) {
                runner.status.first { (it is SyncStatus.Synced && it.at > after) || (it is SyncStatus.Failed && it.at > after) }
            }
        }

        fun syncNow(): SyncStatus {
            val asked = System.currentTimeMillis()
            assertTrue(runner.syncNow())
            return synced(asked)
        }
    }

    private fun connection(token: String = checkNotNull(service).token) =
        SyncConnection(checkNotNull(service).endpoint, token, "owner")

    private fun novel(n: Int) = NovelEntity(sourceId = 17, url = "/n/$n", title = "Novel $n", favorite = true)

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

    /** The runner makes its own engine; the one of [LibraryInstall] is never used. */
    private object UnusedRemote : io.grimoire.reading.sync.SyncRemote {
        override suspend fun register(deviceId: String, device: SyncDevice) = error("Unused")
        override suspend fun push(deviceId: String, clientToken: String, edits: List<io.grimoire.reading.sync.StampedEdit>) =
            error("Unused")
        override suspend fun pull(deviceId: String, cursor: String?, limit: Int) = error("Unused")
    }
}
