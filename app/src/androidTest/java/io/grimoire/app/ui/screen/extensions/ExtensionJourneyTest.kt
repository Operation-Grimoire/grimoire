package io.grimoire.app.ui.screen.extensions

import android.graphics.Bitmap
import android.os.Build
import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import dagger.hilt.android.EntryPointAccessors
import io.grimoire.app.MainActivity
import io.grimoire.app.R
import io.grimoire.app.auth.account.AccountInfo
import io.grimoire.app.auth.account.AccountState
import io.grimoire.app.auth.account.AccountSyncState
import io.grimoire.app.data.preferences.ExtensionInstallerMode
import io.grimoire.app.data.sync.*
import io.grimoire.app.extension.ExtensionInstallCoordinator
import io.grimoire.app.extension.ExtensionOrigin
import io.grimoire.app.extension.privateext.PrivateExtensionInstaller
import io.grimoire.app.extension.repo.*
import io.grimoire.app.extension.sha256
import io.grimoire.app.testing.IntegrationTestEntryPoint
import io.grimoire.app.ui.screen.settings.account.AccountSettingsContent
import io.grimoire.app.ui.theme.GrimoireTheme
import io.grimoire.reading.sync.*
import io.grimoire.ui.theme.ThemeMode
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/** Two independent app data directories on disposable emulators, one local account.
 * Only the catalog and APK responses are fixtures. The installed APKs are real debug extensions. */
class ExtensionJourneyTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val args = InstrumentationRegistry.getArguments()
    private val api = InstrumentationRegistry.getInstrumentation()
    private val context = api.targetContext
    private val root = File(context.filesDir, "sync-test")
    private val out = File(context.cacheDir, "journey")
    private val account = "sample-reader"
    private val url = "https://books.example.org/index.json"
    private val title = "Reader’s Library"
    private val endpoint = "http://127.0.0.1:18926"
    private var dark by mutableStateOf(false)
    private var settings by mutableStateOf(false)
    private val secret get() = File(root, "session").readText().trim()

    private fun tap(text: String) {
        compose.waitUntil(20_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(text).performClick()
        compose.waitForIdle()
    }

    private fun pictures(name: String) {
        if (args.getString("pictures") != "true") return
        out.mkdirs()
        for (night in listOf(false, true)) {
            compose.runOnIdle { dark = night }
            compose.waitForIdle()
            Thread.sleep(650)
            val bmp = api.uiAutomation.takeScreenshot()
            val file = File(out, name + (if (night) "-dark.png" else "-light.png"))
            file.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bmp.recycle()
        }
        compose.runOnIdle { dark = false }
        compose.waitForIdle()
        Thread.sleep(450)
    }

    private fun undo(client: OkHttpClient, source: SyncRecord.Source) {
        val attempt = SyncIds.newDeviceId().removePrefix("dev_")
        val payload = """{"scope":{"record":{"recordKey":"x#${source.sourceId}","seq":${source.seq},"undoAction":true}},"clientToken":"$attempt"}"""
        val request = Request.Builder().url("$endpoint/v1/restores")
            .header("Authorization", "Bearer $secret")
            .header("crucible-version", HttpSyncRemote.API_VERSION)
            .header("Accept", "application/json")
            .post(payload.toRequestBody("application/json".toMediaType())).build()
        client.newCall(request).execute().use { assertTrue("Undo HTTP ${it.code}", it.isSuccessful) }
    }

    @Test fun syncBetweenInstallations() = runBlocking {
        val role = args.getString("extensionJourney")
        assumeTrue(role == "add" || role == "review")
        check(Build.HARDWARE in setOf("goldfish", "ranchu"))
        val bindings = EntryPointAccessors.fromApplication(context, IntegrationTestEntryPoint::class.java)
        val db = bindings.database()
        val manager = bindings.extensionManager()
        val parser = bindings.extensionPackageParser()
        val store = bindings.privateExtensionStore()
        val prefs = bindings.appPreferences()
        val trust = bindings.extensionTrust()
        val lane = bindings.extensionLane()
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val access = MutableStateFlow(AccountSyncState(AccountState.SignedIn(AccountInfo(account, "reader@example.org", null))))
        val accountAccess = ExtensionOfferAccess(scope, access)
        val calls = AtomicInteger()
        val entries = listOf("caleredhair", "novelbuddy").map { name ->
            val file = File(root, "$name.apk")
            val parsed = requireNotNull(parser.parseArchive(context.packageManager, file))
            RemoteExtension(parsed.label, parsed.packageName, "en", "https://books.example.org",
                parsed.versionCode.toInt(), parsed.versionName, file.name, "https://books.example.org/${file.name}",
                sha256 = file.sha256(), signerSha256 = requireNotNull(parsed.currentSigner))
        }
        assertEquals(1, entries.map { it.signerSha256 }.distinct().size)
        val http = OkHttpClient()
        val local = http.newBuilder().addInterceptor { chain ->
            val request = chain.request()
            val response = when (val address = request.url.toString()) {
                url -> {
                    calls.incrementAndGet()
                    Json.encodeToString(entries).toResponseBody()
                }
                else -> File(root, entries.single { it.url == address }.apk).readBytes().toResponseBody()
            }
            Response.Builder().request(request).code(200).protocol(okhttp3.Protocol.HTTP_1_1)
                .message("OK").body(response).build()
        }.build()
        val fetcher = ExtensionIndexFetcher(context, local)
        val repo = ExtensionRepository(db.repoDao(), bindings.repositoryAccess(), fetcher, manager, prefs)
        val installer = PrivateExtensionInstaller(context, ExtensionInstaller(context, local), store, parser, trust, manager)
        val coordinator = ExtensionInstallCoordinator(context, { prefs }, { installer }, { parser }, { repo }, { trust }, lane,
            io.grimoire.app.domain.auth.HiddenRelock(context) { bindings.hiddenCategories() })
        val runner = SyncRunner(
            RoomSyncDatabase(db), scope, SyncDevice(SyncDevice.Platform.ANDROID, "1.0", "Phone $role"),
            { HttpSyncRemote(endpoint, { secret }, OkHttpSyncTransport(http)) },
            extensionsEnabled = { lane.enabled }, extensionLane = lane,
        )
        val sync = AndroidExtensionSync(lane) { ExtensionOfferInputs(repo, manager, fetcher, coordinator, accountAccess, prefs) }
        scope.launch { sync.state.collect {} }
        val session = SyncConnection(SyncSession(account, endpoint) { secret })
        suspend fun until(message: String, complete: () -> Boolean) {
            repeat(240) {
                if (complete()) return
                delay(125)
            }
            fail("$message, sync ${runner.status.value.javaClass.simpleName}, offers ${sync.state.value?.offers?.size}, " +
                "failure ${(runner.status.value as? SyncStatus.Failed)?.failure}, " +
                "installs ${coordinator.installStates.value.values.map { it.javaClass.simpleName }}")
        }
        suspend fun settled() = withTimeout(30_000) {
            val answer = async(start = CoroutineStart.UNDISPATCHED) { runner.synced.first() }
            assertTrue(runner.syncNow())
            answer.await()
        }
        try {
            manager.awaitReady()
            prefs.defaultReposSeeded.set(true)
            prefs.extensionInstaller.set(ExtensionInstallerMode.PRIVATE)
            db.repoDao().getAllOnce().forEach { db.repoDao().delete(it) }
            assertTrue(manager.installedExtensions.value.isEmpty())
            if (role == "review") {
                bindings.hiddenCategories().setPin("8074")
                db.categoryDao().upsert(io.grimoire.app.data.local.entity.CategoryEntity(
                    id = 7, name = "Private shelf", order = 1, isHidden = true,
                ))
                bindings.hiddenCategories().lock()
            }
            runner.start(session)
            until("Initial pull") { runner.status.value is SyncStatus.Synced && sync.state.value != null }
            assertTrue(sync.state.value!!.choices.enabled)
            val vm = ExtensionsViewModel(repo, coordinator, manager, bindings.appLanguages(), { bindings.githubAuth() }, accountAccess)
            ActivityScenario.launch(MainActivity::class.java).use { activity ->
                activity.onActivity { host ->
                    host.setContent {
                        GrimoireTheme(themeMode = if (dark) ThemeMode.DARK else ThemeMode.LIGHT, dynamicColor = false) {
                            CompositionLocalProvider(LocalExtensionSync provides sync, LocalInstallDialogOpen provides installDialogs(coordinator).visible) {
                                SystemInstallPrompt(host, coordinator)
                                if (settings) {
                                    val status by runner.status.collectAsState()
                                    val accountState by access.collectAsState()
                                    AccountSettingsContent(
                                        accountState.copy(sync = status),
                                        null, { settings = false }, {}, {}, { runner.syncNow() }, {}, {}, {}, {},
                                        offerAccess = accountAccess.state.collectAsState().value,
                                    )
                                } else ExtensionsScreen(viewModel = vm)
                            }
                        }
                    }
                }
                compose.waitForIdle()
                if (role == "add") {
                    assertTrue(vm.addRepo(title, url))
                    until("Local catalog") { repo.items.value.size == 2 }
                    pictures("01-first-phone")
                    coordinator.installBatch(entries, db.repoDao().getAllOnce().single { it.indexUrl == url })
                } else {
                    until("Other phone") { sync.state.value?.offers?.singleOrNull()?.extensions?.size == 2 }
                    assertEquals(0, calls.get())
                    // Repository and screen state arrive separately from the offer list.
                    compose.waitUntil(15_000) { compose.onNodeWithText(title).isDisplayed() }
                    compose.onNodeWithText(title).assertIsDisplayed()
                    pictures("02-other-phone")
                    assertEquals(0, calls.get())
                    tap(title)
                    compose.waitUntil(15000) { compose.onAllNodesWithText(context.getString(R.string.extsync_add_install, 2)).fetchSemanticsNodes().isNotEmpty() }
                    assertEquals(1, calls.get())
                    pictures("03-review")
                    tap(context.getString(R.string.extsync_add_install, 2))
                }
                until("One trust decision") { coordinator.pendingTofu.value != null }
                assertEquals(2, coordinator.pendingTofu.value!!.entries.size)
                pictures(if (role == "add") "01-first-trust" else "04-trust")
                tap(context.getString(R.string.extensions_tofu_trust_install))
                until("Both installed") { coordinator.installStates.value.isEmpty() && manager.installedExtensions.value.size == 2 }
                assertTrue(manager.installedExtensions.value.all { it.info.origin == ExtensionOrigin.PRIVATE })
                assertTrue(trust.trustsKey(url, entries.first().signerSha256!!))
                settled()
                until("Both acknowledged") { lane.state.value?.cloud?.sources?.count { it.installed } == 2 }
                pictures(if (role == "add") "01-first-installed" else "05-installed")
                if (role == "review") {
                    val pkg = entries.first().pkg
                    vm.removeExtension(pkg)
                    until("Removed privately") { manager.findInstalledInfo(pkg) == null }
                    settled()
                    until("Uninstall acknowledged") { lane.state.value!!.cloud.sources.any { it.packageName == pkg && !it.installed } }
                    val removed = lane.state.value!!.cloud.sources.single { it.packageName == pkg }
                    assertNull(removed.repoId)
                    undo(http, removed)
                    settled()
                    until("Undo acknowledged") { lane.state.value!!.cloud.sources.any { it.packageName == pkg && it.installed } }
                    assertNull(manager.findInstalledInfo(pkg))
                    assertTrue(removed.sourceId in lane.state.value!!.choices.dismissed)
                    assertTrue(sync.state.value!!.offers.isEmpty())
                    compose.runOnIdle { settings = true }
                    pictures("06-account")
                    tap(context.getString(R.string.extsync_title))
                    until("Switch off") { !lane.enabled }
                    assertTrue(db.repoDao().getAllOnce().any { it.indexUrl == url })
                    assertNotNull(manager.findInstalledInfo(entries.last().pkg))
                    runner.leave()
                    assertNull(lane.state.value)
                    assertTrue(runner.needsLibraryChoice("another-account"))
                    val other = SyncConnection(SyncSession("another-account", endpoint) { error("No request before choice") })
                    assertTrue(runCatching { runner.start(other) }.exceptionOrNull() is LibraryOwnerException)
                    assertNull(lane.state.value)
                }
            }
        } finally {
            runner.stop()
            scope.cancel()
        }
    }
}
