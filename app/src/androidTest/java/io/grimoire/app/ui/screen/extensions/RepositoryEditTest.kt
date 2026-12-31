package io.grimoire.app.ui.screen.extensions

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import dagger.hilt.android.EntryPointAccessors
import io.grimoire.app.data.local.AppDatabase
import io.grimoire.app.data.local.entity.RepoEntity
import io.grimoire.app.extension.repo.ExtensionIndexFetcher
import io.grimoire.app.extension.repo.ExtensionRepository
import io.grimoire.app.extension.repo.RemoteExtension
import io.grimoire.app.extension.repo.RepositoryAccess
import io.grimoire.app.testing.IntegrationTestEntryPoint
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class RepositoryEditTest {
    @Test fun aSlowIndexCannotPutADisabledRepositoryBackOnScreen() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val bindings = EntryPointAccessors.fromApplication(context, IntegrationTestEntryPoint::class.java)
        val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val cache = File(context.cacheDir, "index-${UUID.randomUUID()}")
        val requested = CompletableDeferred<Unit>()
        val respond = CountDownLatch(1)
        val item = RemoteExtension("Sample", "test.slow.source", "en", "https://example.org",
            1, "1", "source.apk", "https://example.org/source.apk")
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            requested.complete(Unit)
            check(respond.await(30, TimeUnit.SECONDS))
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(Json.encodeToString(listOf(item)).toResponseBody()).build()
        }.build()
        try {
            val dao = database.repoDao()
            val fetcher = ExtensionIndexFetcher(cache, client)
            val repository = ExtensionRepository(dao, RepositoryAccess(dao, bindings.extensionTrust()),
                fetcher, bindings.extensionManager(), bindings.appPreferences())
            dao.insert(RepoEntity(name = "Slow", indexUrl = "https://example.org/index.json"))
            val first = async(Dispatchers.Default) { repository.refresh() }
            try {
                withTimeout(30_000) { requested.await() }
                assertTrue(repository.updateRepo(dao.getEnabled().single().copy(enabled = false)))
                repository.refresh()
                assertFalse(repository.isFetching.value)
                assertFalse(repository.items.value.any { it.packageName == item.pkg })
            } finally {
                respond.countDown()
            }
            first.await()
            assertTrue(dao.getEnabled().isEmpty())
            assertNull(fetcher.loadCached("https://example.org/index.json"))
            assertTrue(repository.failedRepos.value.isEmpty())
            assertFalse(repository.isFetching.value)
            assertFalse(repository.items.value.any { it.packageName == item.pkg })
        } finally {
            database.close()
            cache.deleteRecursively()
        }
    }
}
