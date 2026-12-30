package io.grimoire.app.ui.screen.extensions

import android.os.Build
import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import dagger.hilt.android.EntryPointAccessors
import io.grimoire.app.MainActivity
import io.grimoire.app.R
import io.grimoire.app.auth.account.AccountInfo
import io.grimoire.app.auth.account.AccountState
import io.grimoire.app.auth.account.AccountSyncState
import io.grimoire.app.data.download.ChapterDownloadStatus
import io.grimoire.app.data.local.entity.CategoryEntity
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.sync.RoomSyncDatabase
import io.grimoire.app.extension.repo.ExtensionIndexFetcher
import io.grimoire.app.extension.repo.ExtensionRepository
import io.grimoire.app.extension.repo.RemoteExtension
import io.grimoire.app.testing.IntegrationTestEntryPoint
import io.grimoire.app.ui.screen.settings.account.AccountSettingsContent
import io.grimoire.app.ui.theme.GrimoireTheme
import io.grimoire.reading.sync.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/** Run in order in separate processes on the offline emulator. Only the first process gets a pull. */
class LockedOfferTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val url = "https://catalog.example.org/index.json"
    private val repository = "Example catalog"
    private val entry = RemoteExtension("Stories", "io.grimoire.extension.en.stories", "en", "https://example.org",
        1, "1", "one.apk", "https://catalog.example.org/one.apk")
    private val shelf = "Private shelf"
    private val book = "Private book"

    @Test fun offersArriveWhileLocked() = checkOffers(firstRun = true)
    @Test fun lockedOffersSurviveProcessRestart() = checkOffers(firstRun = false)

    private fun checkOffers(firstRun: Boolean) = runBlocking {
        check(InstrumentationRegistry.getArguments().getString("integrationFixtures") == "true")
        check(Build.HARDWARE in setOf("goldfish", "ranchu"))
        val bindings = EntryPointAccessors.fromApplication(context, IntegrationTestEntryPoint::class.java)
        val db = bindings.database()
        val hidden = bindings.hiddenCategories()
        val prefs = bindings.appPreferences()
        if (firstRun) {
            bindings.onboarding().done.set(true)
            prefs.defaultReposSeeded.set(true)
            db.repoDao().getAllOnce().forEach { db.repoDao().delete(it) }
            hidden.setPin("8074")
            db.categoryDao().upsert(CategoryEntity(id = 7, name = shelf, order = 1, isHidden = true))
            db.novelDao().upsert(NovelEntity(id = 1, sourceId = 9, url = "/book", title = book, favorite = true, categoryId = 7))
            db.chapterDao().insertAll(listOf(ChapterEntity(novelId = 1, url = "/one", name = "Private chapter",
                downloadStatus = ChapterDownloadStatus.DOWNLOADED.ordinal)))
            hidden.lock()
        }
        suspend fun checkPrivateContent() {
            assertTrue(hidden.hasPin.first())
            assertFalse(hidden.isUnlocked.value)
            assertTrue(db.categoryDao().getAllOnce().any { it.isHidden && it.name == shelf })
            assertEquals(book, db.novelDao().getById(1)?.title)
            assertEquals(1, db.chapterDao().getDownloadedCount(false).first())
            assertEquals(0, db.chapterDao().getDownloadedCount(true).first())
            for (text in listOf(shelf, book, "Private chapter")) {
                compose.onNodeWithText(text, substring = true, useUnmergedTree = true).assertDoesNotExist()
                compose.onNodeWithContentDescription(text, substring = true, useUnmergedTree = true).assertDoesNotExist()
            }
        }

        val owner = "reader"
        val signedIn = AccountSyncState(AccountState.SignedIn(AccountInfo(owner, null, null)))
        val lane = bindings.extensionLane()
        val remote = object : SyncRemote {
            override suspend fun register(deviceId: String, device: SyncDevice) = Unit
            override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>): PushResponse =
                error("No upload expected")
            override suspend fun pull(deviceId: String, cursor: String?, limit: Int): PullResponse {
                check(firstRun)
                val stamp = Hlc(100, 0, "dev_" + "a".repeat(26))
                val id = (SyncRepoUrls.classify(url) as SyncRepoUrl.Eligible).repoId
                return PullResponse(listOf(
                    SyncRecord.Repo(id, true, repository, AndroidRepoTarget(url), seq = 1, hlc = stamp),
                    SyncRecord.Source(SyncRepoUrls.sourceIdForPackage(entry.pkg)!!, entry.pkg, true, 2, stamp, id, name = entry.name),
                ), "c", true, 100, features = SyncFeatures(extensions = true))
            }
        }
        val engine = SyncEngine(owner, SyncDevice(SyncDevice.Platform.ANDROID, "1.0"),
            SqlSyncStore(RoomSyncDatabase(db)), remote, extensionsEnabled = { lane.enabled })
        lane.open(owner, engine, restored = !firstRun) {}
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val access = ExtensionOfferAccess(scope, flowOf(signedIn),
            lane.state.map { it?.choices?.enabled == true })
        val requests = AtomicInteger()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            check(chain.request().url.toString() == url)
            requests.incrementAndGet()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(Json.encodeToString(listOf(entry)).toResponseBody()).build()
        }.build()
        val indexes = ExtensionIndexFetcher(context, client)
        val manager = bindings.extensionManager()
        val repos = ExtensionRepository(db.repoDao(), bindings.repositoryAccess(), indexes, manager, prefs)
        val settings = mutableStateOf(false)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { activity ->
                activity.onActivity { host ->
                    val sync = AndroidExtensionSync(lane) { ExtensionOfferInputs(repos, manager, indexes, host.installs, access, prefs) }
                    host.setContent {
                        GrimoireTheme {
                            CompositionLocalProvider(LocalExtensionSync provides sync) {
                                if (settings.value) {
                                    AccountSettingsContent(signedIn, null, {}, {}, {}, {}, {}, {}, {}, {},
                                        offerAccess = access.state.collectAsState().value)
                                } else ExtensionCatalog(sync, access.state) {}
                            }
                        }
                    }
                }
                fun waitFor(text: String) = compose.waitUntil(15_000) {
                    compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
                }
                if (firstRun) {
                    compose.onNodeWithText(repository).assertDoesNotExist()
                    checkPrivateContent()
                    lane.afterSync(engine, engine.sync())
                }
                waitFor(repository)
                compose.onNodeWithText(repository).assertIsDisplayed()
                checkPrivateContent()
                activity.moveToState(Lifecycle.State.CREATED)
                activity.moveToState(Lifecycle.State.RESUMED)
                compose.onNodeWithText(repository).assertIsDisplayed()
                checkPrivateContent()
                assertEquals(0, requests.get())
                hidden.unlock()
                compose.waitForIdle()
                hidden.lock()
                compose.onNodeWithText(repository).assertIsDisplayed().performClick()
                waitFor(entry.name)
                hidden.unlock()
                compose.waitForIdle()
                hidden.lock()
                compose.onNodeWithText(entry.name).assertIsOn()
                checkPrivateContent()
                assertEquals(1, requests.get())
                assertNull(manager.findInstalledInfo(entry.pkg))
                assertTrue(db.repoDao().getAllOnce().none { it.indexUrl == url })
                if (!firstRun) {
                    compose.onNodeWithText(context.getString(R.string.extsync_no)).performClick()
                    compose.runOnIdle { settings.value = true }
                    val row = context.getString(R.string.extsync_dismissed)
                    waitFor(row)
                    compose.onNodeWithText(row).performScrollTo().performClick()
                    val spoken = listOf(context.getString(R.string.extsync_repository), repository, "catalog.example.org")
                        .joinToString(", ")
                    compose.onNodeWithContentDescription(spoken).assertExists()
                    hidden.unlock()
                    compose.waitForIdle()
                    hidden.lock()
                    compose.onNodeWithContentDescription(spoken).assertExists()
                    checkPrivateContent()
                }
            }
        } finally {
            lane.close(engine)
            scope.cancel()
        }
    }
}
