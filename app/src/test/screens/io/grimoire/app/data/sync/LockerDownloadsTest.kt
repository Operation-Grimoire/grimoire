package io.grimoire.app.data.sync

import android.net.ConnectivityManager
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.work.Configuration
import androidx.work.WorkManager
import io.grimoire.app.auth.account.AccountInfo
import io.grimoire.app.auth.account.AccountProblem
import io.grimoire.app.auth.account.AccountState
import io.grimoire.app.auth.account.AccountSync
import io.grimoire.app.auth.account.FakeIdentity
import io.grimoire.app.data.book.LOCAL_SOURCE_ID
import io.grimoire.app.data.book.SourceShelf
import io.grimoire.app.data.local.entity.CategoryEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.preferences.DataStorePreferenceStore
import io.grimoire.app.data.preferences.HiddenCategoriesPreferences
import io.grimoire.app.data.preferences.LibraryPreferences
import io.grimoire.app.domain.auth.HiddenCategoriesAuthManager
import io.grimoire.app.testing.AndroidJvmTest
import io.grimoire.reading.sync.BookDownload
import io.grimoire.reading.sync.BookLockerRemote
import io.grimoire.reading.sync.BookLockerStatus
import io.grimoire.reading.sync.BookUpload
import io.grimoire.reading.sync.DeletedBookFile
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.LocalBooks
import io.grimoire.reading.sync.NovelFile
import io.grimoire.reading.sync.RemoteFailure
import io.grimoire.reading.sync.SyncDevice
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.SyncRemoteException
import io.grimoire.reading.sync.SyncSchema
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import java.io.File
import java.io.InputStream
import java.util.Optional
import java.util.Random
import java.util.UUID

/** When the system is asked for a run of automatic downloads, and what the settings page is told. */
class LockerDownloadsTest : AndroidJvmTest() {
    private inner class World(val shelf: SourceShelf, val scope: CoroutineScope) {
        val service = StandInRemote()
        var status = BookLockerStatus(true, 0, 1_000_000)
        var during: suspend () -> Unit = {}
        val network = MutableStateFlow(NetworkSnapshot(NetworkState.USABLE))
        private val locker = object : BookLockerRemote {
            override suspend fun status() = status
            override suspend fun prepareUpload(file: NovelFile): BookUpload = error("Not asked")
            override suspend fun upload(file: NovelFile, open: () -> InputStream): Boolean = error("Not asked")
            override suspend fun deleteFile(novelId: String): DeletedBookFile = error("Not asked")
            override suspend fun prepareDownload(novelId: String): BookDownload = error("Not asked")
            override suspend fun download(novelId: String, target: File, expected: NovelFile?): NovelFile {
                during()
                error("No file")
            }
        }
        private val store = DataStorePreferenceStore(PreferenceDataStoreFactory.create(scope = scope) { File(context.cacheDir, "${UUID.randomUUID()}.preferences_pb") })
        val preferences = LibraryPreferences(store)
        private val database = RoomSyncDatabase(shelf.database)
        val runner = SyncRunner(database, scope, SyncDevice(SyncDevice.Platform.ANDROID, "1.0"), { service }, random = Random(1))
        val books = BookLockerSync(database, { locker }, shelf.files::original, shelf.files::place, { _, _ -> error("Not asked") }, { runner.connection?.session })
        val identity = FakeIdentity(AccountState.SignedIn(AccountInfo("owner", "reader@example.com", "Reader")))
        val account = AccountSync(
            identity, runner,
            "https://sync.test", scope, File(context.cacheDir, "${UUID.randomUUID()}"),
        )
        val downloads = LockerDownloads(
            context, shelf.database, books, shelf.files, runner, account, preferences,
            HiddenCategoriesAuthManager(HiddenCategoriesPreferences(store), { error("No sync") }, Dispatchers.Default, Random(1)) {},
            object : SyncNetwork { override val snapshot = network }, Optional.empty(),
        )

        /** A book of the account that is not here. */
        suspend fun book(letter: Char, size: Long = 9, category: Long? = null): NovelEntity {
            val sha = "$letter".repeat(64)
            val url = "epub:sha256:$sha"
            shelf.sql.execute(
                "INSERT INTO sync_novels (id, sourceId, url, inLibrary, membershipRevision, overrides, seq, hlc, generation, fileSha256, fileSize, fileFormat, fileMediaType, fileName) " +
                    "VALUES (?, -1, ?, 1, 1, 0, 1, '1:0:d', 1, ?, ?, 'epub', 'application/epub+zip', 'Book.epub')",
                listOf(LocalBooks.parse(url)!!.novelId, url, sha, size),
            )
            shelf.database.novelDao().upsert(NovelEntity(sourceId = LOCAL_SOURCE_ID, url = url, title = "Book $letter", favorite = true, categoryId = category))
            return shelf.database.novelDao().getBySourceUrl(LOCAL_SOURCE_ID, url)!!
        }

        fun start() {
            downloads.start(scope)
            account.start()
        }
    }

    private fun world(test: suspend World.() -> Unit) = runBlocking {
        runCatching { WorkManager.initialize(context, Configuration.Builder().build()) }
        // The device of these tests is on mobile data.
        val networks = context.getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION") shadowOf(networks).setActiveNetworkInfo(networks.getNetworkInfo(ConnectivityManager.TYPE_WIFI))
        val scope = CoroutineScope(Job() + Dispatchers.IO)
        SourceShelf(context).use { shelf ->
            try {
                SyncSchema.upgrade(shelf.sql)
                shelf.sql.execute(LOCKER_FILES)
                shelf.sql.execute("INSERT OR REPLACE INTO sync_state(id,account,deviceId,cursor,fullResync,generation) VALUES(1,'owner','d','c',0,1)")
                // The first wait is over.
                LockerMarks.begin(shelf.sql, now = 0, random = 0.0)
                World(shelf, scope).test()
            } finally {
                scope.cancel()
                NAMES.forEach { WorkManager.getInstance(context).cancelUniqueWork(it).result.get() }
            }
        }
    }

    private fun isQueued(name: String) = WorkManager.getInstance(context).getWorkInfosForUniqueWork(name).get().any { !it.state.isFinished }

    private suspend fun await(condition: () -> Boolean) = withTimeout(10_000) { while (!condition()) delay(20) }

    @Test fun anUnansweredLibraryChoiceStopsAllWorkUntilTheAnswer() = world {
        shelf.sql.execute("DELETE FROM sync_state")
        shelf.sql.execute(LibrarySyncSchema.OWNER)
        shelf.sql.execute("INSERT OR REPLACE INTO sync_owner(id,account) VALUES(1,'previous')")
        start()
        await { account.state.value.libraryChoice }
        withTimeout(2_000) {
            assertTrue(downloads.lookForNews())
            assertTrue(downloads.lookNow())
            assertTrue(downloads.run())
        }
        await { NAMES.none(::isQueued) }
        assertTrue(service.calls.isEmpty())
        val sha = "b".repeat(64)
        val url = "epub:sha256:$sha"
        service.changes += SyncRecord.Novel(LocalBooks.parse(url)!!.novelId, LocalBooks.SOURCE_ID, url, true, 1,
            seq = 1, hlc = Hlc(1, 0, "other"), file = NovelFile(sha, 9L, "epub", "application/epub+zip", "Book.epub"))
        account.takeLibrary("owner")
        await { runner.live.value != null && isQueued(LockerDownloads.LOOK_NAME) }
        await { isQueued(LockerDownloads.NAME) }
        assertEquals(1, WorkManager.getInstance(context).getWorkInfosForUniqueWork(LockerDownloads.LOOK_NAME)
            .get().count { !it.state.isFinished })
        val request = CompletableDeferred<Unit>()
        during = { request.complete(Unit); awaitCancellation() }
        val run = scope.launch { downloads.run() }
        withTimeout(10_000) { request.await() }
        run.cancel()
        run.join()
    }

    @Test fun aDispatchedLookWaitsForAnOrdinaryRestore() = world {
        book('a')
        val look = scope.async(start = CoroutineStart.UNDISPATCHED) { downloads.lookNow() }
        assertFalse(look.isCompleted)
        account.start()
        assertTrue(withTimeout(10_000) { look.await() })
        await { isQueued(LockerDownloads.NAME) }
    }

    @Test fun aPendingSignOutCancelsWorkEvenIfTheIdentityRemains() = world {
        start()
        await { isQueued(LockerDownloads.LOOK_NAME) }
        identity.clearFailure = AccountProblem.STORAGE
        account.signOutAsync().join()
        await { account.state.value.signOutPending && NAMES.none(::isQueued) }
        assertTrue(account.state.value.account is AccountState.SignedIn)
        assertTrue(withTimeout(2_000) { downloads.lookForNews() })
    }

    @Test fun aDispatchedLookStopsOnRestoreFailure() = world {
        downloads.start(scope)
        val look = scope.async(start = CoroutineStart.UNDISPATCHED) { downloads.lookNow() }
        assertFalse(look.isCompleted)
        identity.restoreFailure = AccountProblem.STORAGE
        account.start()
        await { account.state.value.restoreFailed }
        assertTrue(withTimeout(2_000) { look.await() })
        assertTrue(service.calls.isEmpty())
        identity.restoreFailure = null
        account.retryRestore()
        await { runner.live.value != null && isQueued(LockerDownloads.LOOK_NAME) }
    }

    /** The plan can have ended. What the library knew before is enough to look. */
    @Test fun aFirstSyncThatFailsStillLooks() = world {
        book('a')
        service.refusal = SyncRemoteException(RemoteFailure.QUOTA_EXCEEDED, quotaCode = "devices")
        start()
        await { isQueued(LockerDownloads.NAME) }
    }

    /** The system stops the run, and the switch is back on before all of it has ended. */
    @Test fun aLookDuringTheEndOfARunIsNotLost() = world {
        book('a')
        start()
        await { isQueued(LockerDownloads.NAME) }
        val begun = CompletableDeferred<Unit>()
        val ends = CompletableDeferred<Unit>()
        during = { begun.complete(Unit); withContext(NonCancellable) { ends.await() } }
        val run = scope.launch { downloads.run() }
        withTimeout(10_000) { begun.await() }
        preferences.autoDownloadLockerBooks.set(false)
        await { !isQueued(LockerDownloads.NAME) }
        run.cancel()
        preferences.autoDownloadLockerBooks.set(true)
        await { isQueued(LockerDownloads.LOOK_NAME) }
        delay(300)
        ends.complete(Unit)
        run.join()
        await { isQueued(LockerDownloads.LATER_NAME) }
    }

    /** The system says so only after a moment, and the call would go on over mobile data. */
    @Test fun aRunEndsWithTheWiFi() = world {
        book('a')
        start()
        await { isQueued(LockerDownloads.NAME) }
        val begun = CompletableDeferred<Unit>()
        during = { begun.complete(Unit); awaitCancellation() }
        val run = scope.launch { downloads.run() }
        withTimeout(10_000) { begun.await() }
        val networks = context.getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION") shadowOf(networks).setActiveNetworkInfo(networks.getNetworkInfo(ConnectivityManager.TYPE_MOBILE))
        network.value = NetworkSnapshot(NetworkState.USABLE, 1)
        withTimeout(10_000) { run.join() }
        assertTrue(books.transfers.value.isEmpty())
    }

    @Test fun anAccountWithoutABookLockerIsLeftAlone() = world {
        book('a')
        start()
        await { isQueued(LockerDownloads.LOOK_NAME) && isQueued(LockerDownloads.NAME) }
        status = BookLockerStatus(false)
        assertTrue(books.refreshStatus())
        await { NAMES.none(::isQueued) }
        // A paused plan takes no more files, and still gives them.
        status = BookLockerStatus(true, 20, 0)
        assertTrue(books.refreshStatus())
        await { isQueued(LockerDownloads.LOOK_NAME) }
    }

    @Test fun theLineOfAFullDeviceGoesWithTheLastBookThatMayBeNamed() = world {
        val huge = 1_000_000_000_000_000L
        val open = book('a', huge)
        shelf.database.categoryDao().upsert(CategoryEntity(id = 7, name = "Private", isHidden = true))
        book('b', huge, category = 7)
        val line = MutableStateFlow<Boolean?>(null)
        scope.launch { downloads.isAlmostFull.collect { line.value = it } }
        start()
        withTimeout(10_000) { line.first { it == true } }
        assertFalse("Nothing that fits", isQueued(LockerDownloads.NAME))
        shelf.database.novelDao().upsert(open.copy(favorite = false))
        withTimeout(10_000) { line.first { it == false } }
    }

    private companion object {
        val NAMES = listOf(LockerDownloads.NAME, LockerDownloads.LATER_NAME, LockerDownloads.LOOK_NAME)
    }
}
