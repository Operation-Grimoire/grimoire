package io.grimoire.reading.sync

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * End-to-end verification of extension repository and installed-extension sync (v5)
 * against the local sync service with `extensions` switched ON, OFF, and OFF after ON.
 * Skipped where `GRIMOIRE_SYNC_SERVICE` is unset or points to a build without `extensions`.
 */
class ExtensionSyncServiceTest {
    private val rng = java.util.Random(42)
    private val validDesktopKey = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
    private val officialAndroidUrl = "https://github.com/Operation-Grimoire/grimoire-extensions/releases/download/latest/index.json"
    private val officialDesktopUrl = "https://github.com/Operation-Grimoire/grimoire-extensions/releases/download/latest/jar-index.json"
    private val customAndroidUrl = "https://extensions.example.org/repos/main/index.json"
    private val customDesktopUrl = "https://extensions.example.org/repos/main/jar-index.json"
    private val customRepoId = (SyncRepoUrls.classify(customAndroidUrl) as SyncRepoUrl.Eligible).repoId
    private val secondAndroidUrl = "https://catalog.example.net/ext/index.json"
    private val secondRepoId = (SyncRepoUrls.classify(secondAndroidUrl) as SyncRepoUrl.Eligible).repoId
    private val officialPkg = "io.grimoire.extension.en.royalroad"
    private val officialSourceId = checkNotNull(SyncRepoUrls.sourceIdForPackage(officialPkg))
    private val customPkg = "io.grimoire.extension.en.customsite"
    private val customSourceId = checkNotNull(SyncRepoUrls.sourceIdForPackage(customPkg))
    private val secondPkg = "io.grimoire.extension.en.secondsite"
    private val secondSourceId = checkNotNull(SyncRepoUrls.sourceIdForPackage(secondPkg))

    private fun startWithExtensionsProbe(features: String, dbFile: File? = null): LocalSyncService {
        assumeTrue("GRIMOIRE_SYNC_SERVICE names no sync service", LocalSyncService.binary != null)
        // First probe whether this binary supports the `extensions` switch at all.
        val service = LocalSyncService.start(features = features, dbFile = dbFile)
        if ("extensions" in features.split(',')) {
            val probe = HttpSyncRemote(service.endpoint, { service.token }, UrlTransport())
            val devId = SyncIds.newDeviceId()
            val supported = try {
                runBlocking {
                    probe.register(devId, SyncDevice(SyncDevice.Platform.ANDROID, "0.9.0", "Probe"))
                    probe.pull(devId, null, 10).features.extensions
                }
            } catch (failure: Throwable) {
                service.close()
                throw failure
            }
            if (!supported) {
                service.close()
                assumeTrue("This build of the service does not support extensions", false)
            }
        }
        return service
    }

    private fun ensureBinarySupportsExtensions() {
        assumeTrue("GRIMOIRE_SYNC_SERVICE names no sync service", LocalSyncService.binary != null)
        val probeFile = File.createTempFile("grimoire-ext-probe-", ".sqlite").also { it.delete() }
        try {
            startWithExtensionsProbe("packing,chapterMarks,pushCursor,blocks,actions,extensions", probeFile).close()
        } finally {
            deleteSqliteFiles(probeFile)
        }
    }

    private fun deleteSqliteFiles(dbFile: File) {
        dbFile.delete()
        File(dbFile.path + "-wal").delete()
        File(dbFile.path + "-shm").delete()
    }

    @Test fun extensionsOffOnNeverEnabledAccountRefusesModernWritesWithExtensionsDisabled() = runBlocking {
        ensureBinarySupportsExtensions()
        val dbFile = File.createTempFile("grimoire-ext-off-", ".sqlite").also { it.delete() }
        try {
            LocalSyncService.start(features = "packing,chapterMarks,pushCursor,blocks,actions", dbFile = dbFile).use { svc ->
                val transport = UrlTransport()
                val remote = HttpSyncRemote(svc.endpoint, { svc.token }, transport)
                val accountRemote = HttpAccountRemote(svc.endpoint, { svc.token }, transport)
                val store = SqliteSyncStore()
                val engine = SyncEngine(
                    account = "owner",
                    device = SyncDevice(SyncDevice.Platform.ANDROID, "0.9.0", "Phone"),
                    store = store,
                    remote = remote,
                    extensionsEnabled = { true },
                )

                // Initial sync: features.extensions is false and usage.repos is absent on a never-enabled account.
                engine.sync()
                assertFalse(store.state!!.features.extensions)
                assertNull(accountRemote.getAccount().usage.repos)

                // Direct modern putRepo and putSource (carrying onlyIfMissing/repoId) receive HTTP 200
                // with per-mutation rejected(id_mismatch, detail = "extensions_disabled").
                val devId = store.state!!.deviceId
                val now = System.currentTimeMillis()
                val direct = remote.push(
                    deviceId = devId,
                    clientToken = SyncIds.random(rng),
                    edits = listOf(
                        StampedEdit(
                            SyncEdit.PutRepo(
                                repoId = customRepoId,
                                added = true,
                                name = "Custom",
                                android = AndroidRepoTarget(customAndroidUrl),
                                onlyIfMissing = false,
                            ),
                            Hlc(now, 0, devId),
                        ),
                        StampedEdit(
                            SyncEdit.PutSource(
                                sourceId = officialSourceId,
                                packageName = officialPkg,
                                installed = true,
                                repoId = SyncRepoUrls.OFFICIAL_REPO_ID,
                                name = "Royal Road",
                                lang = "en",
                                onlyIfMissing = false,
                            ),
                            Hlc(now, 1, devId),
                        ),
                    ),
                )
                assertEquals(2, direct.results.size)
                for (result in direct.results) {
                    assertTrue("Expected Rejected(extensions_disabled) when extensions OFF, got $result", result is EditResult.Rejected)
                    val rejected = result as EditResult.Rejected
                    assertEquals(Rejection.ID_MISMATCH, rejected.reason)
                    assertEquals(ExtensionRefusalCodes.EXTENSIONS_DISABLED, rejected.detail)
                }

                // Engine queues a library novel edit AND an extension edit while features.extensions == false:
                // library edit pushes normally; extension edit waits in outbox (never pushed while feature is false).
                val novelId = SyncIds.novelId(4_812_735_000_123L, "/n/off")
                engine.queue(SyncEdit.PutNovel(novelId, 4_812_735_000_123L, "/n/off", Membership(true, 0), NovelSnapshot("Off Novel")))
                assertNotNull(engine.queueRepoAdd(customAndroidUrl, ExtensionPlatform.ANDROID, name = "Custom"))
                engine.sync()
                assertNotNull(store.records[RecordRef(RecordKind.NOVEL, novelId)])
                assertEquals(1, store.outbox.size)
                assertTrue(store.outbox.values.single().edit is SyncEdit.PutRepo)
                assertNull(store.outbox.values.single().rejection)
            }
        } finally {
            deleteSqliteFiles(dbFile)
        }
    }

    @Test fun extensionsOnEndToEndSeedSlotFillRemovalReconcilerAndAccountEndpoints() = runBlocking {
        val dbFile = File.createTempFile("grimoire-ext-on-", ".sqlite").also { it.delete() }
        try {
            startWithExtensionsProbe("packing,chapterMarks,pushCursor,blocks,actions,extensions", dbFile).use { svc ->
                val wireA = UrlTransport()
                val wireB = UrlTransport()
                val remoteA = HttpSyncRemote(svc.endpoint, { svc.token }, wireA)
                val remoteB = HttpSyncRemote(svc.endpoint, { svc.token }, wireB)
                val accountRemote = HttpAccountRemote(svc.endpoint, { svc.token }, wireA)

                val storeA = SqliteSyncStore()
                val storeB = SqliteSyncStore()
                val engineA = SyncEngine(
                    account = "owner",
                    device = SyncDevice(SyncDevice.Platform.ANDROID, "0.9.0", "Phone"),
                    store = storeA,
                    remote = remoteA,
                    extensionsEnabled = { true },
                )
                val engineB = SyncEngine(
                    account = "owner",
                    device = SyncDevice(SyncDevice.Platform.DESKTOP_LINUX, "0.9.0", "Desktop"),
                    store = storeB,
                    remote = remoteB,
                    extensionsEnabled = { true },
                )

                // Initial pull on A learns features.extensions == true.
                engineA.sync()
                assertTrue(storeA.state!!.features.extensions)

                // Seed strictly after completed pull: custom repo + custom extension + official extension + local-only (ignored).
                val seedResult = engineA.seedExtensionsAfterPull(
                    repos = listOf(
                        LocalExtensionRepo(customAndroidUrl, "Custom Repo", ExtensionPlatform.ANDROID),
                        LocalExtensionRepo("http://127.0.0.1:8080/index.json", "Local", ExtensionPlatform.ANDROID),
                    ),
                    extensions = listOf(
                        LocalInstalledExtension(officialPkg, officialAndroidUrl, name = "Royal Road", lang = "en"),
                        LocalInstalledExtension(customPkg, customAndroidUrl, name = "Custom Site", lang = "en"),
                        LocalInstalledExtension("io.grimoire.extension.en.local", "http://127.0.0.1:8080/index.json", name = "Local"),
                    ),
                )
                assertTrue("First upload must complete cleanly", seedResult.completed)
                assertEquals(3, seedResult.queued)
                assertTrue(storeA.state!!.extensionsSeeded)
                assertTrue(storeA.outbox.isEmpty())

                val repoAfterSeed = storeA.records[RecordRef(RecordKind.REPO, customRepoId)] as SyncRecord.Repo
                assertTrue(repoAfterSeed.added)
                assertEquals("Custom Repo", repoAfterSeed.name)
                assertEquals(customAndroidUrl, repoAfterSeed.android?.indexUrl)
                assertNull(repoAfterSeed.desktop)
                val androidSlotHlc = repoAfterSeed.hlc

                val customSrc = storeA.records[RecordRef(RecordKind.SOURCE, customSourceId)] as SyncRecord.Source
                assertTrue(customSrc.installed)
                assertEquals(customRepoId, customSrc.repoId)
                assertEquals("Custom Site", customSrc.name)
                assertEquals("en", customSrc.lang)

                // Verify GET /v1/account usage.repos and GET /v1/extensions.
                val usage = accountRemote.getAccount().usage
                assertEquals(1L, usage.repos)
                assertEquals(2L, usage.sources)
                val listed = accountRemote.listExtensions()
                assertFalse(listed.hasHiddenContent)
                assertEquals(listOf(customRepoId), listed.repos.map { it.repoId })
                assertEquals(setOf(officialSourceId, customSourceId), listed.sources.map { it.sourceId }.toSet())

                // Desktop B pulls -> sees repo + 2 extensions; reconciler produces Review offer for sibling jar-index.json.
                engineB.sync()
                val planBefore = ExtensionSyncReconciler.plan(
                    platform = ExtensionPlatform.DESKTOP,
                    extensionsEnabled = true,
                    hiddenLocked = false,
                    cloudRepos = storeB.records.values.filterIsInstance<SyncRecord.Repo>(),
                    cloudSources = storeB.records.values.filterIsInstance<SyncRecord.Source>(),
                    localRepos = listOf(ReconcilerLocalRepo(officialDesktopUrl, enabled = true)),
                    localInstalledPackages = emptySet(),
                )
                val reviewRows = planBefore.rows.filterIsInstance<ExtensionOfferRow.Review>()
                val directRows = planBefore.rows.filterIsInstance<ExtensionOfferRow.Direct>()
                assertEquals(1, reviewRows.size)
                assertEquals(customDesktopUrl, reviewRows.single().targetUrl)
                assertEquals(listOf(officialPkg), directRows.flatMap { it.extensions }.map { it.packageName })

                // Desktop B fills its missing platform slot (onlyIfMissing = true):
                // Per v5 M4, desktop slot inherits Android's platform stamp (hlc unchanged, seq advances!).
                Thread.sleep(50)
                val filledCount = engineB.fillMissingPlatformSlots(
                    listOf(
                        LocalExtensionRepo(
                            indexUrl = customDesktopUrl,
                            platform = ExtensionPlatform.DESKTOP,
                            name = "Desktop Name Ignored Since Name Present",
                            publicKey = validDesktopKey,
                        ),
                    ),
                )
                assertEquals(1, filledCount)
                engineB.sync()
                val repoAfterFill = storeB.records[RecordRef(RecordKind.REPO, customRepoId)] as SyncRecord.Repo
                assertEquals(customAndroidUrl, repoAfterFill.android?.indexUrl)
                assertEquals(customDesktopUrl, repoAfterFill.desktop?.indexUrl)
                assertEquals(validDesktopKey, repoAfterFill.desktop?.publicKey)
                assertEquals("Custom Repo", repoAfterFill.name)
                assertEquals("M4 stamp inheritance: RepoRecord.hlc stays at Android's platform stamp", androidSlotHlc, repoAfterFill.hlc)
                assertTrue("seq must advance on slot fill", repoAfterFill.seq > repoAfterSeed.seq)

                // Phone A pulls and replaces cached row by newer seq even though hlc is unchanged!
                engineA.sync()
                val repoOnA = storeA.records[RecordRef(RecordKind.REPO, customRepoId)] as SyncRecord.Repo
                assertEquals(customDesktopUrl, repoOnA.desktop?.indexUrl)
                assertEquals(validDesktopKey, repoOnA.desktop?.publicKey)
                assertEquals(repoAfterFill.seq, repoOnA.seq)

                // Hidden category flips GET /v1/extensions hasHiddenContent to true.
                engineA.queue(SyncEdit.PutCategory(SyncIds.newCategoryId(), "Private Shelf", order = 1, hidden = true))
                engineA.sync()
                assertTrue(accountRemote.listExtensions().hasHiddenContent)

                // Phone A removes the repo: wire record is stripped (added=false, name=null, android=null, desktop=null).
                Thread.sleep(50)
                assertNotNull(engineA.queueRepoRemove(customAndroidUrl))
                engineA.sync()
                val removedRepo = storeA.records[RecordRef(RecordKind.REPO, customRepoId)] as SyncRecord.Repo
                assertFalse(removedRepo.added)
                assertNull(removedRepo.name)
                assertNull(removedRepo.android)
                assertNull(removedRepo.desktop)

                // Removing an absent repo and uninstalling an absent source return not_found and are dropped cleanly (M6, M11).
                assertNotNull(engineA.queueRepoRemove(secondAndroidUrl))
                assertNotNull(engineA.queueSourceUninstall(secondPkg))
                engineA.sync()
                assertTrue("not_found removals/uninstalls must be cleanly dropped", storeA.outbox.isEmpty())
                assertNull(storeA.records[RecordRef(RecordKind.REPO, secondRepoId)])
                assertNull(storeA.records[RecordRef(RecordKind.SOURCE, secondSourceId)])

                // Direct wire checks for M12 (install without repoId) and M13 (name-only PutRepo):
                // Client-side serializer refuses both locally (Finding 3), AND the live service also rejects both with id_mismatch.
                val devIdA = storeA.state!!.deviceId
                val hlcBase = System.currentTimeMillis() + 500
                try {
                    pushJson(
                        devIdA,
                        SyncIds.random(rng),
                        listOf(StampedEdit(SyncEdit.PutRepo(repoId = secondRepoId, added = true, name = "Name Only", onlyIfMissing = false), Hlc(hlcBase, 0, devIdA))),
                    )
                    fail("Client wire encoder must refuse name-only PutRepo locally")
                } catch (_: IllegalArgumentException) {
                }
                val rawBody = """
                    {
                      "clientToken": "${SyncIds.random(rng)}",
                      "deviceId": "$devIdA",
                      "mutations": [
                        {"putRepo":{"repoId":"$secondRepoId","added":true,"name":"Name Only","onlyIfMissing":false,"hlc":{"wallMillis":$hlcBase,"counter":0,"deviceId":"$devIdA"}}},
                        {"putSource":{"sourceId":"$secondSourceId","packageName":"$secondPkg","installed":true,"name":"Missing Repo","onlyIfMissing":false,"hlc":{"wallMillis":$hlcBase,"counter":1,"deviceId":"$devIdA"}}}
                      ]
                    }
                """.trimIndent()
                val rawResp = wireA.send(
                    SyncHttpRequest(
                        method = "POST",
                        url = "${svc.endpoint}/v1/sync/push",
                        headers = mapOf(
                            "authorization" to "Bearer ${svc.token}",
                            "crucible-version" to "2026-12-01",
                            "accept" to "application/json",
                            "content-type" to "application/json",
                        ),
                        body = rawBody,
                    ),
                )
                assertEquals(rawResp.body, 200, rawResp.status)
                val badRes = readPush(kotlinx.serialization.json.Json.parseToJsonElement(rawResp.body) as kotlinx.serialization.json.JsonObject)
                assertEquals(2, badRes.results.size)
                for (res in badRes.results) {
                    assertTrue("Expected Rejected(id_mismatch) for M12/M13, got $res", res is EditResult.Rejected)
                    val rejected = res as EditResult.Rejected
                    assertEquals(Rejection.ID_MISMATCH, rejected.reason)
                }
            }
        } finally {
            deleteSqliteFiles(dbFile)
        }
    }

    @Test fun extensionsOffAfterOnStopsWritesKeepsReadsAndResumesWhenReenabled() = runBlocking {
        ensureBinarySupportsExtensions()
        val dbFile = File.createTempFile("grimoire-ext-off-after-on-", ".sqlite").also { it.delete() }
        try {
            val storeA = SqliteSyncStore()
            val storeB = SqliteSyncStore()
            val wireA = UrlTransport()
            val wireB = UrlTransport()
            var endpoint = ""
            var token = ""
            var localSwitchA = true

            fun engine(store: SqliteSyncStore, wire: UrlTransport, enabled: () -> Boolean) = SyncEngine(
                account = "owner",
                device = SyncDevice(SyncDevice.Platform.ANDROID, "0.9.0", "Phone"),
                store = store,
                remote = HttpSyncRemote(endpoint, { token }, wire),
                extensionsEnabled = enabled,
            )

            val savedReplayToken = SyncIds.random(rng)
            val savedReplayEdit: StampedEdit

            // Phase 1: extensions ON — populate one repo + one source, then queue new edits offline before switch-off.
            startWithExtensionsProbe("packing,chapterMarks,pushCursor,blocks,actions,extensions", dbFile).use { svc ->
                endpoint = svc.endpoint
                token = svc.token
                val a = engine(storeA, wireA) { localSwitchA }
                a.sync()
                assertTrue(storeA.state!!.features.extensions)

                // Send one direct push with known token to test fresh-features replay in Phase 2.
                val devId = storeA.state!!.deviceId
                savedReplayEdit = StampedEdit(
                    SyncEdit.PutRepo(
                        repoId = customRepoId,
                        added = true,
                        name = "Phase 1 Repo",
                        android = AndroidRepoTarget(customAndroidUrl),
                        onlyIfMissing = false,
                    ),
                    Hlc(System.currentTimeMillis(), 0, devId),
                )
                val firstPush = HttpSyncRemote(endpoint, { token }, wireA).push(devId, savedReplayToken, listOf(savedReplayEdit))
                assertTrue(firstPush.features.extensions)
                assertNotNull(a.queueSourceInstall(officialPkg, officialAndroidUrl, "Royal Road", "en"))
                a.sync()

                // Queue new reader edits + one automatic write offline while A still believes features.extensions == true.
                assertNotNull(a.queueRepoAdd(secondAndroidUrl, ExtensionPlatform.ANDROID, name = "Queued While On", onlyIfMissing = false))
                assertNotNull(a.queueSourceInstall(secondPkg, officialAndroidUrl, "Second", "en", onlyIfMissing = false))
                assertNotNull(a.queueSourceInstall(customPkg, customAndroidUrl, "Auto Dropped", "en", onlyIfMissing = true))
            }

            val queuedBeforeOff = storeA.outbox.values.filter { !it.edit.isAutomaticExtensionWrite }
            val originalHlcs = queuedBeforeOff.associate { it.edit.target to it.hlc }
            assertEquals(2, originalHlcs.size)

            // Phase 2: restart SAME DB with extensions OFF!
            LocalSyncService.start(features = "packing,chapterMarks,pushCursor,blocks,actions", dbFile = dbFile).use { svcOff ->
                endpoint = svcOff.endpoint
                token = svcOff.token
                val a = engine(storeA, wireA) { localSwitchA }
                val b = engine(storeB, wireB) { true }
                val accountRemote = HttpAccountRemote(endpoint, { token }, wireA)

                // Repeated push with Phase 1 clientToken MUST return fresh features (extensions == false)!
                val replay = HttpSyncRemote(endpoint, { token }, wireA).push(
                    storeA.state!!.deviceId, savedReplayToken, listOf(savedReplayEdit),
                )
                assertFalse("Repeated push must compute fresh features (extensions=false)", replay.features.extensions)

                // First sync on A while it still thinks features.extensions == true:
                // its extension push receives per-mutation extensions_disabled; automatic write is dropped,
                // reader edits stay parked with original HLCs and cleared tokens, and features.extensions becomes false.
                a.sync()
                assertFalse(storeA.state!!.features.extensions)
                assertEquals(2, storeA.outbox.size)
                for (entry in storeA.outbox.values) {
                    assertNull("extensions_disabled must not permanently reject entry", entry.rejection)
                    assertNull("clientToken must be cleared so resend uses a new token", entry.batch)
                    assertEquals("Original HLC must be preserved across extensions_disabled", originalHlcs[entry.edit.target], entry.hlc)
                }

                // Library sync continues unblocked while extensions are disabled.
                val novelId = SyncIds.novelId(4_812_735_000_123L, "/n/phase2")
                a.queue(SyncEdit.PutNovel(novelId, 4_812_735_000_123L, "/n/phase2", Membership(true, 0), NovelSnapshot("Phase 2")))
                a.sync()
                assertNotNull("Library sync must succeed when extensions are disabled", storeA.records[RecordRef(RecordKind.NOVEL, novelId)])
                assertEquals(2, storeA.outbox.size)

                // Reads continue while OFF: fresh Device B pulls Phase 1 repo & source, and GET /v1/account + /v1/extensions work!
                b.sync()
                assertFalse(storeB.state!!.features.extensions)
                assertTrue((storeB.records[RecordRef(RecordKind.REPO, customRepoId)] as SyncRecord.Repo).added)
                assertTrue((storeB.records[RecordRef(RecordKind.SOURCE, officialSourceId)] as SyncRecord.Source).installed)
                assertEquals(1L, accountRemote.getAccount().usage.repos)
                assertEquals(1, accountRemote.listExtensions().repos.size)
            }

            // Phase 3: restart SAME DB with extensions ON again — parked reader edits land with new token and original HLCs!
            startWithExtensionsProbe("packing,chapterMarks,pushCursor,blocks,actions,extensions", dbFile).use { svcOn ->
                endpoint = svcOn.endpoint
                token = svcOn.token
                val a = engine(storeA, wireA) { localSwitchA }
                val b = engine(storeB, wireB) { true }

                a.sync()
                assertTrue(storeA.state!!.features.extensions)
                assertTrue("Parked reader edits must flush once extensions return", storeA.outbox.isEmpty())
                val repo2 = storeA.records[RecordRef(RecordKind.REPO, secondRepoId)] as SyncRecord.Repo
                assertTrue(repo2.added)
                assertEquals(originalHlcs[RecordRef(RecordKind.REPO, secondRepoId)], repo2.hlc)
                val src2 = storeA.records[RecordRef(RecordKind.SOURCE, secondSourceId)] as SyncRecord.Source
                assertTrue(src2.installed)
                assertEquals(originalHlcs[RecordRef(RecordKind.SOURCE, secondSourceId)], src2.hlc)

                // Turning local switch OFF on A drops unsent extension edits while continuing to pull B's new extension records!
                assertNotNull(a.queueSourceUninstall(secondPkg))
                assertEquals(1, storeA.outbox.size)
                localSwitchA = false
                a.onExtensionsSwitchChanged(false)
                assertTrue("Turning local switch OFF must drop unsent extension edits", storeA.outbox.isEmpty())

                // B installs customPkg and syncs; A (with local switch OFF) still pulls it into sync_sources!
                b.sync()
                assertNotNull(b.queueSourceInstall(customPkg, customAndroidUrl, "From B", "en"))
                b.sync()
                a.sync()
                val pulledOnA = storeA.records[RecordRef(RecordKind.SOURCE, customSourceId)] as SyncRecord.Source
                assertTrue(pulledOnA.installed)
                assertEquals("From B", pulledOnA.name)
            }
        } finally {
            deleteSqliteFiles(dbFile)
        }
    }

    @Test fun interleavedNameAndSlotUpdatesRetainTheirOriginalTimesOnTheService() = runBlocking {
        val database = File.createTempFile("extension-name-", ".sqlite").also { it.delete() }
        try {
            startWithExtensionsProbe("extensions,pushCursor", database).use { service ->
                val remote = HttpSyncRemote(service.endpoint, { service.token }, UrlTransport())
                var wall = System.currentTimeMillis()
                fun engine() = SyncEngine(
                    "owner", SyncDevice(SyncDevice.Platform.ANDROID, "1"), SqliteSyncStore(), remote,
                    SyncClock.wallOnly { wall }, extensionsEnabled = { true },
                )
                val a = engine()
                val b = engine()
                a.sync()
                b.sync()
                a.queueRepoAdd(customAndroidUrl, ExtensionPlatform.ANDROID, "Old")
                wall += 5_000
                val newer = b.queueRepoAdd(customDesktopUrl, ExtensionPlatform.DESKTOP, "New")!!
                wall += 5_000
                val latest = a.queueRepoAdd(customAndroidUrl, ExtensionPlatform.ANDROID)!!
                assertTrue(latest.hlc > newer.hlc)
                b.sync()
                a.sync()
                val repo = HttpAccountRemote(service.endpoint, { service.token }, UrlTransport()).listExtensions().repos.single()
                assertEquals("New", repo.name)
                assertEquals(latest.hlc, repo.hlc)
            }
        } finally {
            deleteSqliteFiles(database)
        }
    }

    @Test fun undoingTheFirstRepoAndInstallDoesNotOfferOrSeedEitherAgain() = runBlocking {
        val db = File.createTempFile("extension-undo-", ".sqlite").also { it.delete() }
        try {
            startWithExtensionsProbe("extensions,pushCursor,actions", db).use { service ->
                val store = SqliteSyncStore()
                val wire = UrlTransport()
                val remote = HttpSyncRemote(service.endpoint, { service.token }, wire)
                fun device() = SyncEngine(
                    "owner", SyncDevice(SyncDevice.Platform.ANDROID, "1"),
                    SqliteSyncStore(store.database), remote, extensionsEnabled = { true },
                )
                val first = device()
                first.sync()
                first.queueRepoAdd(customAndroidUrl, ExtensionPlatform.ANDROID, "First")
                first.queueSourceInstall(officialPkg, officialAndroidUrl, "First", "en")
                first.sync()
                val added = store.records.values.single { it is SyncRecord.Repo }
                val installed = store.records.values.single { it is SyncRecord.Source }
                val control = SyncHttpClient(service.endpoint, { service.token }, wire, canRefresh = false)
                for ((key, seq) in listOf("g#$customRepoId" to added.seq, "x#$officialSourceId" to installed.seq)) {
                    val undo = buildJsonObject {
                        put("clientToken", SyncIds.random(rng))
                        putJsonObject("scope") {
                            putJsonObject("record") {
                                put("recordKey", key)
                                put("seq", seq)
                                put("undoAction", true)
                            }
                        }
                    }
                    control.call("POST", "/v1/restores", undo)
                }
                first.fetch()
                val inactive = store.records
                val repo = inactive.getValue(added.ref) as SyncRecord.Repo
                val source = inactive.getValue(installed.ref) as SyncRecord.Source
                assertEquals(SyncRecord.Repo(customRepoId, false, seq = repo.seq, hlc = repo.hlc), repo)
                assertEquals(SyncRecord.Source(officialSourceId, officialPkg, false, source.seq, source.hlc), source)
                assertTrue(repo.seq > added.seq && source.seq > installed.seq)
                val before = wire.requests.count { it.method == "POST" }
                val resumed = device()
                resumed.fetch()
                val offers = store.transaction {
                    ExtensionSyncReconciler.plan(
                        ExtensionPlatform.ANDROID, true, false, storedRepos(), storedSources(),
                        listOf(ReconcilerLocalRepo(officialAndroidUrl)), emptySet(),
                    )
                }
                assertTrue(offers.isEmpty)
                val repos = listOf(LocalExtensionRepo(customAndroidUrl, "First", ExtensionPlatform.ANDROID))
                val result = resumed.seedExtensionsAfterPull(repos, listOf(LocalInstalledExtension(officialPkg, officialAndroidUrl)))
                assertTrue(result.completed)
                assertEquals(0, result.queued)
                assertEquals(0, resumed.fillMissingPlatformSlots(repos))
                resumed.sync()
                assertEquals(before, wire.requests.count { it.method == "POST" })
                assertEquals(inactive, store.records)
                assertTrue(store.outbox.isEmpty())
            }
        } finally {
            deleteSqliteFiles(db)
        }
    }

    @Test fun firstListingHonorsTheCombinedPageSizeAndIncludesSingleKindPages() = runBlocking {
        val db = File.createTempFile("extension-pages-", ".sqlite").also { it.delete() }
        try {
            startWithExtensionsProbe("extensions,pushCursor", db).use { service ->
                val wire = UrlTransport()
                val store = SqliteSyncStore()
                val engine = SyncEngine(
                    "owner", SyncDevice(SyncDevice.Platform.ANDROID, "1"), store,
                    HttpSyncRemote(service.endpoint, { service.token }, wire), extensionsEnabled = { true },
                )
                engine.sync()
                repeat(3) { engine.queueRepoAdd("https://r$it.example.org/index.json", ExtensionPlatform.ANDROID) }
                repeat(4) { engine.queueSourceInstall("org.example.reader$it", officialAndroidUrl) }
                engine.sync()
                val listing = HttpAccountRemote(service.endpoint, { service.token }, wire)
                val seen = mutableSetOf<RecordRef>()
                val tokens = mutableSetOf<String?>()
                var token: String? = null
                var singleKind = false
                do {
                    assertTrue(tokens.add(token))
                    assertTrue(tokens.size <= 8)
                    val page = listing.listExtensions(token, maxResults = 2)
                    assertTrue(page.repos.size + page.sources.size <= 2)
                    if (page.repos.isEmpty() != page.sources.isEmpty()) singleKind = true
                    for (repo in page.repos) assertTrue(seen.add(repo.ref))
                    for (source in page.sources) assertTrue(seen.add(source.ref))
                    token = page.nextToken
                } while (token != null)
                assertTrue(singleKind)
                assertTrue(tokens.size >= 4)
                assertEquals(7, seen.size)
                assertEquals(store.records.keys, seen)
            }
        } finally {
            deleteSqliteFiles(db)
        }
    }
}
