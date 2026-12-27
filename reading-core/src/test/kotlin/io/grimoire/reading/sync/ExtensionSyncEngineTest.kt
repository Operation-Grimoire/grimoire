package io.grimoire.reading.sync

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.util.Random

/**
 * Checks extension sync scheduling, ownership, retries and recovery.
 * [SqlExtensionSyncEngineTest] runs the exact same suite against real SQLite ([SqliteSyncStore]).
 */
open class ExtensionSyncEngineTest {
    protected open fun newStore(): TestSyncStore = MemorySyncStore()

    private val device = SyncDevice(SyncDevice.Platform.ANDROID, "1.0", "Pixel")
    private val novel = SyncIds.novelId(7, "/n/1")
    private val repoUrlA = "https://github.com/alice/my-exts/releases/download/latest/index.json"
    private val repoUrlD = "https://github.com/alice/my-exts/releases/download/latest/jar-index.json"
    private val repoId = (SyncRepoUrls.classify(repoUrlA) as SyncRepoUrl.Eligible).repoId
    private val officialUrl = "https://github.com/Operation-Grimoire/grimoire-extensions/releases/download/latest/index.json"
    private val keyK = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
    private val pkgRR = "io.grimoire.extension.en.royalroad"
    private val sourceIdRR = checkNotNull(SyncRepoUrls.sourceIdForPackage(pkgRR))
    private val pkgAlice = "com.alice.extension.en.fanfic"
    private val sourceIdAlice = checkNotNull(SyncRepoUrls.sourceIdForPackage(pkgAlice))

    private fun engine(
        store: TestSyncStore,
        remote: SyncRemote,
        wall: () -> Long,
        extensionsEnabled: () -> Boolean = { true },
        seed: Long = 1L,
    ) = SyncEngine(
        account = "owner",
        device = device,
        store = store,
        remote = remote,
        clock = SyncClock.wallOnly(wall),
        random = Random(seed),
        extensionsEnabled = extensionsEnabled,
    )

    @Test fun libraryEditsAlwaysFlushFirstAndExtensionsGoInSeparatePushes() = runBlocking {
        var now = 1_700_000_000_000L
        val service = FakeSyncService { now }.apply { features = SyncFeatures(extensions = true) }
        val store = newStore()
        val eng = engine(store, service.remote, { now })
        // Establish features.extensions = true first.
        eng.sync()
        service.pushes.clear()

        // Queue 45 extension edits BEFORE 2 library edits so extension edits sit at positions 1..45.
        for (i in 1..45) {
            val url = "https://repo$i.example.org/index.json"
            assertNotNull(eng.queueRepoAdd(url, ExtensionPlatform.ANDROID, "Repo $i"))
        }
        eng.queue(SyncEdit.PutCategory("cat_1", "Fantasy", 0, false))
        eng.queue(SyncEdit.PutNovel(novel, 7, "/n/1", Membership(true, 0), NovelSnapshot("Title")))

        eng.sync()

        assertTrue("Expected at least 3 pushes (1 library + 2 extension)", service.pushes.size >= 3)
        // Push #1 MUST hold ONLY the 2 library edits!
        val firstPush = service.pushes[0]
        assertEquals(2, firstPush.edits.size)
        assertTrue(firstPush.edits.none { it.edit.isExtensionEdit })
        // Subsequent pushes MUST hold ONLY extension edits!
        for (push in service.pushes.drop(1)) {
            assertTrue("Extension push must not mix library edits", push.edits.all { it.edit.isExtensionEdit })
        }
        assertTrue(store.outbox.isEmpty())
    }

    @Test fun switchOffDropsWaitingExtensionEditsAndKeepsPullingAndLibrarySyncRunning() = runBlocking {
        var now = 1_700_000_000_000L
        val service = FakeSyncService { now }.apply { features = SyncFeatures(extensions = true) }
        val store = newStore()
        var extOn = true
        val eng = engine(store, service.remote, { now }, extensionsEnabled = { extOn })

        // Another device already added a repo to the account.
        val other = engine(newStore(), service.remote, { now }, seed = 2L)
        other.sync()
        other.queueRepoAdd(repoUrlA, ExtensionPlatform.ANDROID, "Alice")
        other.sync()
        service.pushes.clear()

        // Queue a library edit AND an extension edit while ON, then switch OFF before syncing.
        eng.queue(SyncEdit.PutCategory("cat_1", "Fantasy", 0, false))
        assertNotNull(eng.queueSourceInstall(pkgRR, officialUrl, "Royal Road", "en"))
        extOn = false
        assertNull(eng.queueRepoAdd("https://bob.example.org/index.json", ExtensionPlatform.ANDROID, "Bob"))

        val report = eng.sync()
        assertEquals(1, report.pushed)
        assertTrue("No extension edit may be pushed when switch is OFF", service.pushes.all { p -> p.edits.none { it.edit.isExtensionEdit } })
        assertTrue("Waiting extension edit must be dropped", store.outbox.isEmpty())
        // Existing cloud repo still arrives in pulls!
        val pulledRepo = store.records[RecordRef(RecordKind.REPO, repoId)] as? SyncRecord.Repo
        assertNotNull(pulledRepo)
        assertEquals("Alice", pulledRepo!!.name)
    }

    @Test fun customRepoSourceInstallWaitsForLiveParentWhileOfficialAndOrphanUninstallSendImmediately() = runBlocking {
        var now = 1_700_000_000_000L
        val service = FakeSyncService { now }.apply { features = SyncFeatures(extensions = true) }
        val store = newStore()
        val eng = engine(store, service.remote, { now })
        eng.sync()
        service.pushes.clear()

        // Queue custom-repo source BEFORE parent repo exists on service, plus an official install & an orphan uninstall.
        assertNotNull(eng.queueSourceInstall(pkgAlice, repoUrlA, "Fanfic", "en"))
        assertNotNull(eng.queueSourceInstall(pkgRR, officialUrl, "Royal Road", "en"))
        assertNotNull(eng.queueSourceUninstall("com.orphan.extension.en.old"))

        eng.sync()
        // Official install and orphan uninstall went in push 1; custom-repo install waited (parent not live!).
        assertEquals(1, service.pushes.size)
        assertEquals(
            setOf(sourceIdRR, SyncRepoUrls.sourceIdForPackage("com.orphan.extension.en.old")),
            service.pushes.single().edits.map { it.edit.target.id }.toSet(),
        )
        // Orphan uninstall got not_found and was dropped cleanly (not parked!).
        assertEquals(listOf(sourceIdAlice), store.outbox.values.map { it.edit.target.id })
        assertNull(store.outbox.values.single().rejection)

        // Now another device adds the parent repo on the service; next sync pulls it and sends the waiting child in Round 2!
        val other = engine(newStore(), service.remote, { now }, seed = 2L)
        other.sync()
        other.queueRepoAdd(repoUrlA, ExtensionPlatform.ANDROID, "Alice")
        other.sync()
        service.pushes.clear()

        eng.sync()
        assertEquals(1, service.pushes.size)
        assertEquals(listOf(sourceIdAlice), service.pushes.single().edits.map { it.edit.target.id })
        assertTrue(store.outbox.isEmpty())
        assertTrue((store.records[RecordRef(RecordKind.SOURCE, sourceIdAlice)] as SyncRecord.Source).installed)
    }

    @Test fun outboxCoalescingPreservesRemovalBeforeAddPerPartStampsAndFrozenInFlightRequest() = runBlocking {
        var now = 1_700_000_000_000L
        val service = FakeSyncService { now }.apply { features = SyncFeatures(extensions = true) }
        val store = newStore()
        val eng = engine(store, service.remote, { now })
        eng.sync()

        // 1. Source coalescing: install -> uninstall -> install keeps ONLY newest whole action.
        now += 1_000
        eng.queueSourceInstall(pkgRR, officialUrl, "Royal Road 1", "en")
        now += 1_000
        eng.queueSourceUninstall(pkgRR)
        now += 1_000
        val newest = eng.queueSourceInstall(pkgRR, officialUrl, "Royal Road 2", "en")!!
        // Automatic write must NOT overwrite pending reader action!
        now += 1_000
        assertNull(eng.queueSourceInstall(pkgRR, officialUrl, "Auto", "en", onlyIfMissing = true))
        val sourceEntries = store.outbox.values.filter { it.edit.target.kind == RecordKind.SOURCE }
        assertEquals(listOf(newest.position), sourceEntries.map { it.position })
        assertEquals("Royal Road 2", (sourceEntries.single().edit as SyncEdit.PutSource).name)

        // 2. Repo coalescing: add -> remove -> add_android(N1) -> add_desktop(N2) keeps removal FIRST,
        // then android (name pruned since N2 superseded it) with original stamp, then desktop with N2!
        now += 1_000
        eng.queueRepoAdd(repoUrlA, ExtensionPlatform.ANDROID, "Old")
        now += 1_000
        val rem = eng.queueRepoRemove(repoUrlA)!!
        now += 1_000
        val addA = eng.queueRepoAdd(repoUrlA, ExtensionPlatform.ANDROID, "N1")!!
        now += 1_000
        val addD = eng.queueRepoAdd(repoUrlD, ExtensionPlatform.DESKTOP, "N2", keyK)!!
        // Automatic write must NOT overwrite pending reader actions!
        now += 1_000
        assertNull(eng.queueRepoAdd(repoUrlA, ExtensionPlatform.ANDROID, "Auto", onlyIfMissing = true))

        val repoEntries = store.outbox.values.filter { it.edit.target.kind == RecordKind.REPO }
        assertEquals(3, repoEntries.size)
        // Removal first, with its original stamp.
        assertEquals(rem.hlc, repoEntries[0].hlc)
        assertEquals(false, (repoEntries[0].edit as SyncEdit.PutRepo).added)
        // Android write second, with its original stamp and pruned name (never merged with Desktop stamp!).
        assertEquals(addA.hlc, repoEntries[1].hlc)
        val prunedA = repoEntries[1].edit as SyncEdit.PutRepo
        assertEquals(AndroidRepoTarget(repoUrlA), prunedA.android)
        assertNull(prunedA.desktop)
        assertNull(prunedA.name)
        // Desktop write third, with its original stamp and "N2".
        assertEquals(addD.hlc, repoEntries[2].hlc)
        val keptD = repoEntries[2].edit as SyncEdit.PutRepo
        assertEquals(DesktopRepoTarget(repoUrlD, keyK), keptD.desktop)
        assertEquals("N2", keptD.name)

        // Sync sends removal, android, and desktop in separate sequential pushes (never violating order).
        service.pushes.clear()
        eng.sync()
        assertTrue(store.outbox.isEmpty())
        val finalRepo = store.records[RecordRef(RecordKind.REPO, repoId)] as SyncRecord.Repo
        assertTrue(finalRepo.added)
        assertEquals(AndroidRepoTarget(repoUrlA), finalRepo.android)
        assertEquals(DesktopRepoTarget(repoUrlD, keyK), finalRepo.desktop)
        assertEquals("N2", finalRepo.name)

        // 3. M13 guard: add_android(name="KeepMe") followed by add_android(name=null) never leaves a name-only write!
        now += 1_000
        eng.queueRepoAdd(repoUrlA, ExtensionPlatform.ANDROID, "KeepMe")
        now += 1_000
        eng.queueRepoAdd(repoUrlA, ExtensionPlatform.ANDROID, null)
        val m13Entries = store.outbox.values.filter { it.edit.target.kind == RecordKind.REPO }
        for (entry in m13Entries) {
            val e = entry.edit as SyncEdit.PutRepo
            assertTrue("Must never create name-only PutRepo", e.android != null || e.desktop != null)
        }
        eng.sync()
        assertEquals("KeepMe", (store.records[RecordRef(RecordKind.REPO, repoId)] as SyncRecord.Repo).name)
    }

    @Test fun frozenInFlightRequestSurvivesFeatureDisappearingAndResumesWithExactSameClientToken() = runBlocking {
        var now = 1_700_000_000_000L
        val service = FakeSyncService { now }.apply { features = SyncFeatures(extensions = true) }
        val store = newStore()
        val eng = engine(store, service.remote, { now })
        eng.sync()
        service.pushes.clear()

        // Queue a repo add and lose the HTTP answer after server applies it -> request stays frozen in-flight!
        eng.queueRepoAdd(repoUrlA, ExtensionPlatform.ANDROID, "Alice")
        service.loseNextPushAnswer = true
        assertEquals(RemoteFailure.UNAVAILABLE, eng.sync().extensionFailure)
        now += 5_000

        val frozen = store.outbox.values.single()
        val frozenToken = checkNotNull(frozen.batch)
        // Queue a newer removal for the same repo while the first request is in-flight -> frozen stays untouched!
        now += 1_000
        eng.queueRepoRemove(repoUrlA)
        assertEquals(2, store.outbox.size)
        assertEquals(frozenToken, store.outbox.values.first().batch)

        // Service turns extensions OFF before the retry; a pull observes features.extensions = false!
        service.features = SyncFeatures(extensions = false)
        assertNotNull(eng.fetch())
        assertFalse(store.state!!.features.extensions)
        // Frozen request MUST still be untouched with the exact same token while features.extensions == false!
        service.pushes.clear()
        eng.queue(SyncEdit.PutCategory("cat_1", "Lib", 0, false))
        eng.sync()
        assertEquals(1, service.pushes.size) // Only library push ran!
        assertEquals(frozenToken, store.outbox.values.first().batch)

        // Service turns extensions ON again -> engine resumes the EXACT SAME frozen token & body, then sends removal!
        service.features = SyncFeatures(extensions = true)
        service.pushes.clear()
        eng.sync()
        assertEquals(frozenToken, service.pushes[0].token)
        assertEquals(1, service.pushes[0].edits.size)
        assertEquals(true, (service.pushes[0].edits.single().edit as SyncEdit.PutRepo).added)
        // Removal waiting behind it ran in push #2 with a new token!
        assertEquals(2, service.pushes.size)
        assertNotEquals(frozenToken, service.pushes[1].token)
        assertEquals(false, (service.pushes[1].edits.single().edit as SyncEdit.PutRepo).added)
        assertTrue(store.outbox.isEmpty())
        assertFalse((store.records[RecordRef(RecordKind.REPO, repoId)] as SyncRecord.Repo).added)
    }

    @Test fun sessionInvalidationIgnoresLateHttpReplyEvenOnSameAccount() = runBlocking {
        var now = 1_700_000_000_000L
        val service = FakeSyncService { now }.apply { features = SyncFeatures(extensions = true) }
        val store = newStore()
        var extOn = true
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        val blockingRemote = object : SyncRemote by service.remote {
            override suspend fun push(
                deviceId: String,
                clientToken: String,
                edits: List<StampedEdit>,
            ): PushResponse = push(deviceId, clientToken, edits, null, null, null)

            override suspend fun push(
                deviceId: String,
                clientToken: String,
                edits: List<StampedEdit>,
                hiddenLock: StampedHiddenLock?,
                cursor: String?,
                chapterMarks: ChapterMarks?,
            ): PushResponse {
                val answer = service.remote.push(deviceId, clientToken, edits, hiddenLock, cursor, chapterMarks)
                if (edits.any { it.edit.isExtensionEdit }) {
                    started.complete(Unit)
                    release.await()
                }
                return answer
            }
        }
        val eng = engine(store, blockingRemote, { now }, extensionsEnabled = { extOn })
        eng.sync()

        eng.queueRepoAdd(repoUrlA, ExtensionPlatform.ANDROID, "Alice")
        val syncing = async { eng.sync() }
        started.await()

        // Reader toggles switch OFF (or signs out and back in to the same account) while push is in-flight!
        extOn = false
        eng.onExtensionsSwitchChanged(false)
        assertTrue(store.outbox.isEmpty())

        // Release the late HTTP reply: engine MUST ignore it (not update extensionsAccepted from late reply).
        release.complete(Unit)
        syncing.await()
        assertNull("Late reply must not advance extensionsAccepted", store.state?.extensionsAccepted)
        // Pull reconciled the already-committed repo on the service!
        assertTrue((store.records[RecordRef(RecordKind.REPO, repoId)] as SyncRecord.Repo).added)
    }

    @Test fun refusalCodesReposSourcesNotFoundAndExtensionsDisabledNeverBlockLibrarySync() = runBlocking {
        var now = 1_700_000_000_000L
        val service = FakeSyncService { now }.apply {
            features = SyncFeatures(extensions = true)
            maxRepos = 1
            maxSources = 1
        }
        val store = newStore()
        val eng = engine(store, service.remote, { now })
        eng.sync()

        // Fill repo cap (1) and source cap (1).
        eng.queueRepoAdd(repoUrlA, ExtensionPlatform.ANDROID, "Repo 1")
        eng.queueSourceInstall(pkgRR, officialUrl, "Royal Road", "en")
        eng.sync()

        // Queue a library edit + 2nd repo (over repo cap) + 2nd source (over source cap).
        val repo2Url = "https://bob.example.org/index.json"
        val repo2Id = (SyncRepoUrls.classify(repo2Url) as SyncRepoUrl.Eligible).repoId
        val pkg2 = "io.grimoire.extension.en.novelfull"
        val source2Id = checkNotNull(SyncRepoUrls.sourceIdForPackage(pkg2))
        eng.queue(SyncEdit.PutCategory("cat_ok", "Library Keeps Going", 0, false))
        eng.queueRepoAdd(repo2Url, ExtensionPlatform.ANDROID, "Repo 2")
        eng.queueSourceInstall(pkg2, officialUrl, "NovelFull", "en")

        val report = eng.sync()
        assertNotNull("Library edit must succeed despite extension quotas", store.records[RecordRef(RecordKind.CATEGORY, "cat_ok")])
        assertEquals(
            setOf(
                ExtensionLimitRefusal(RecordRef(RecordKind.REPO, repo2Id), ExtensionLimitRefusal.Kind.REPOS),
                ExtensionLimitRefusal(RecordRef(RecordKind.SOURCE, source2Id), ExtensionLimitRefusal.Kind.SOURCES),
            ),
            report.extensionLimitRefusals.toSet(),
        )
        // Quota refusals complete their attempt cleanly (dequeued, never counted in generic report.rejected,
        // and never resurrected by retryRejected or on subsequent syncs).
        assertEquals(0, report.rejected)
        assertTrue(store.outbox.isEmpty())
        assertEquals(0, eng.retryRejected())
        service.pushes.clear()
        val second = eng.sync()
        assertTrue("Completed quota refusals must not retry on every sync", service.pushes.isEmpty())
        assertFalse(second.unsent)

        // Now raise limits and trigger a new reader action -> replaces parked refusal and succeeds!
        service.maxRepos = 50
        service.maxSources = 500
        eng.queueRepoAdd(repo2Url, ExtensionPlatform.ANDROID, "Repo 2 Retry")
        eng.queueSourceInstall(pkg2, officialUrl, "NovelFull Retry", "en")
        eng.sync()
        assertTrue(store.outbox.isEmpty())
        assertTrue((store.records[RecordRef(RecordKind.REPO, repo2Id)] as SyncRecord.Repo).added)
        assertTrue((store.records[RecordRef(RecordKind.SOURCE, source2Id)] as SyncRecord.Source).installed)

        // extensions_disabled: drops automatic writes, keeps reader action with ORIGINAL HLC (not parked!),
        // resends with a NEW clientToken and ORIGINAL HLC when features.extensions returns!
        service.features = SyncFeatures(extensions = false)
        // Engine still believes features.extensions == true until it hits extensions_disabled on push.
        now += 1_000
        val readerEdit = eng.queueRepoRemove(repo2Url)!!
        val autoEdit = eng.queueSourceInstall("io.grimoire.extension.en.allnovel", officialUrl, "AllNovel", "en", onlyIfMissing = true)!!
        val originalHlc = readerEdit.hlc
        service.pushes.clear()

        eng.sync()
        val firstToken = service.pushes.single().token
        assertFalse(store.state!!.features.extensions)
        // Automatic write was dropped; reader action stayed waiting with ORIGINAL HLC and rejection == null!
        assertEquals(listOf(readerEdit.position), store.outbox.values.map { it.position })
        assertNull(store.outbox.values.single().rejection)
        assertNull(store.outbox.values.single().batch)
        assertEquals(originalHlc, store.outbox.values.single().hlc)
        assertFalse(autoEdit.position in store.outbox)

        // Service turns extensions ON again -> pulls feature, resends reader action with NEW token and ORIGINAL HLC!
        service.features = SyncFeatures(extensions = true)
        service.pushes.clear()
        eng.sync()
        assertEquals(1, service.pushes.size)
        assertNotEquals(firstToken, service.pushes.single().token)
        assertEquals(originalHlc, service.pushes.single().edits.single().hlc)
        assertTrue(store.outbox.isEmpty())
        assertFalse((store.records[RecordRef(RecordKind.REPO, repo2Id)] as SyncRecord.Repo).added)
    }

    @Test fun clockAheadFormulaRecoversOriginalInstantWithoutAdvancingToLibraryAcceptedAndPausesIfStillAhead() = runBlocking {
        // Real server time = 10:00:00; device clock is 10 minutes ahead (10:10:00).
        var serverNow = 1_700_000_000_000L
        var deviceNow = serverNow + 10 * 60 * 1_000L
        val service = FakeSyncService { serverNow }.apply { features = SyncFeatures(extensions = true) }
        val store = newStore()
        val eng = engine(store, service.remote, { deviceNow })

        // First establish state with serverTime unknown (or simulate offline clock jump after sync).
        // Let's seed state with a newer library accepted stamp at 10:01:30 (within window when server is 10:00:00),
        // while extensionsAccepted is null, to verify extension restamp NEVER jumps to library accepted!
        eng.sync()
        // Advance server & device together, then jump device clock +10 min ahead before queueing extension edit.
        val tActionServer = serverNow + 60_000L
        val tLibraryAccepted = Hlc(tActionServer + 90_000L, 0, store.state!!.deviceId)
        store.transaction {
            val s = checkNotNull(state())
            saveState(s.copy(accepted = tLibraryAccepted, serverTime = null, wallAtServerTime = null, floor = null, lastQueued = null))
        }

        // Device clock is 10 min fast at action time.
        deviceNow = tActionServer + 10 * 60 * 1_000L
        val queued = eng.queueRepoAdd(repoUrlA, ExtensionPlatform.ANDROID, "Alice")!!
        assertEquals(deviceNow, queued.queuedWallMillis)
        assertEquals(deviceNow, queued.hlc.wallMillis)

        // 3 minutes pass on BOTH clocks; sync runs at serverNow = tActionServer + 3 min!
        serverNow = tActionServer + 3 * 60 * 1_000L
        deviceNow += 3 * 60 * 1_000L
        service.pushes.clear()
        eng.sync()

        assertEquals(2, service.pushes.size) // 1st rejected clock_ahead, 2nd accepted with new clientToken!
        assertNotEquals(service.pushes[0].token, service.pushes[1].token)
        val resentHlc = service.pushes[1].edits.single().hlc
        // serverNow (tActionServer + 3m) - elapsed (3m) == tActionServer! NOT tLibraryAccepted (+90s)!
        assertEquals(tActionServer, resentHlc.wallMillis)
        assertTrue("Extension restamp must not advance to library accepted", resentHlc < tLibraryAccepted)

        // Pause case: if extensionsAccepted is ALREADY > serverNow + MAX_AHEAD_MILLIS, pause cleanly without parking!
        val futureAccepted = Hlc(serverNow + 5 * 60 * 1_000L, 0, store.state!!.deviceId)
        store.transaction {
            val s = checkNotNull(state())
            saveState(s.copy(extensionsAccepted = futureAccepted, serverTime = null, wallAtServerTime = null))
        }
        deviceNow = serverNow + 10 * 60 * 1_000L
        eng.queueRepoRemove(repoUrlA)
        val pausedReport = eng.sync()
        assertTrue("Paused clock_ahead extension must report unsent", pausedReport.unsent)
        assertEquals(1, store.outbox.size)
        assertNull("Paused clock_ahead edit must not be parked", store.outbox.values.single().rejection)
        assertNull(store.outbox.values.single().batch)

        val attempts = service.pushes.size
        assertTrue(eng.hasPending())
        assertTrue(eng.sync().unsent)
        assertTrue(eng.fetch()!!.unsent)
        assertEquals(attempts, service.pushes.size)

        // Once server clock catches up into window, next sync delivers it cleanly!
        serverNow = futureAccepted.wallMillis + 1_000L
        deviceNow = serverNow
        val resumed = eng.sync()
        assertFalse(resumed.unsent)
        assertTrue(store.outbox.isEmpty())
    }

    @Test fun forcedFullPullDropsOnlyNeverSentAutomaticWritesAndPreservesSeededFlagAndReaderActions() = runBlocking {
        var now = 1_700_000_000_000L
        val service = FakeSyncService { now }.apply { features = SyncFeatures(extensions = true) }
        val store = newStore()
        val eng = engine(store, service.remote, { now })
        eng.sync()

        // Complete first upload once so extensionsSeeded = true.
        val seeded = eng.seedExtensionsAfterPull(
            repos = listOf(LocalExtensionRepo(repoUrlA, "Alice", ExtensionPlatform.ANDROID)),
            extensions = listOf(LocalInstalledExtension(pkgRR, officialUrl, "Royal Road", "en")),
        )
        assertTrue(seeded.completed)
        assertTrue(store.state!!.extensionsSeeded)

        // Queue a never-sent automatic write AND a reader action, then force CURSOR_EXPIRED before pushing!
        // Disable extensions temporarily on engine so pushExtensions doesn't flush before pull hits CURSOR_EXPIRED.
        store.transaction {
            saveState(checkNotNull(state()).copy(features = SyncFeatures(extensions = false)))
        }
        val autoEdit = eng.queueSourceInstall("io.grimoire.extension.en.novelfull", officialUrl, "NF", "en", onlyIfMissing = true)!!
        val readerEdit = eng.queueSourceInstall("io.grimoire.extension.en.allnovel", officialUrl, "AllNovel", "en", onlyIfMissing = false)!!
        service.reset() // Forces CURSOR_EXPIRED!
        service.features = SyncFeatures(extensions = false) // Keep off during full pull so we inspect outbox right after pull.

        val report = eng.sync()
        assertTrue(report.fullResync)
        // Automatic write was dropped; reader action SURVIVED; extensionsSeeded stayed TRUE!
        assertFalse(autoEdit.position in store.outbox)
        assertTrue(readerEdit.position in store.outbox)
        assertTrue("Forced full pull must not reset completed extensionsSeeded", store.state!!.extensionsSeeded)

        // Calling seedExtensionsAfterPull again does NOT re-seed!
        service.features = SyncFeatures(extensions = true)
        val again = eng.seedExtensionsAfterPull(
            repos = listOf(LocalExtensionRepo("https://extra.example.org/index.json", "Extra", ExtensionPlatform.ANDROID)),
            extensions = emptyList(),
        )
        assertTrue(again.completed)
        assertEquals(0, again.queued)
    }

    @Test fun seedExtensionsAfterPullStaysDueWhenDisabledOrInterruptedAndCompletesOnLimitRefusal() = runBlocking {
        var now = 1_700_000_000_000L
        val service = FakeSyncService { now }.apply { features = SyncFeatures(extensions = false) }
        val store = newStore()
        val eng = engine(store, service.remote, { now })

        val localRepos = listOf(
            LocalExtensionRepo(repoUrlA, "Alice", ExtensionPlatform.ANDROID),
            LocalExtensionRepo("https://bob.example.org/index.json", "Bob", ExtensionPlatform.ANDROID),
            LocalExtensionRepo("http://lan.local/index.json", "LocalOnly", ExtensionPlatform.ANDROID),
        )
        val localExts = listOf(
            LocalInstalledExtension(pkgRR, officialUrl, "Royal Road", "en"),
            LocalInstalledExtension(pkgAlice, repoUrlA, "Fanfic", "en"),
            LocalInstalledExtension("com.bob.extension.en.story", "https://bob.example.org/index.json", "BobStory", "en"),
            LocalInstalledExtension("com.lan.extension.en.priv", "http://lan.local/index.json", "LanPriv", "en"),
        )

        // 1. Before first pull: does nothing, stays due.
        val beforePull = eng.seedExtensionsAfterPull(localRepos, localExts)
        assertFalse(beforePull.completed)
        assertEquals(0, beforePull.queued)

        // 2. After pull while features.extensions == false: does nothing, stays due!
        eng.sync()
        val whileOff = eng.seedExtensionsAfterPull(localRepos, localExts)
        assertFalse(whileOff.completed)
        assertEquals(0, whileOff.queued)
        assertFalse(store.state!!.extensionsSeeded)

        // 3. Turn feature ON, cap repos at 1 (so Bob hits 50-repo limit!), and interrupt first push with network error!
        service.features = SyncFeatures(extensions = true)
        service.maxRepos = 1
        eng.sync() // observes features.extensions = true
        service.failPushes += RemoteFailure.UNAVAILABLE
        val failed = eng.seedExtensionsAfterPull(localRepos, localExts)
        assertEquals(RemoteFailure.UNAVAILABLE, failed.report?.extensionFailure)
        now = checkNotNull(failed.report?.extensionRetryAtMillis)
        assertFalse("Interrupted seed must stay due (extensionsSeeded = false)", store.state!!.extensionsSeeded)

        // 4. Retry seedExtensionsAfterPull -> Alice + RR + Fanfic upload, Bob hits repos limit (and Bob's child stays local!),
        // limit refusal counts as an answer -> extensionsSeeded becomes TRUE!
        val completed = eng.seedExtensionsAfterPull(localRepos, localExts)
        assertTrue(completed.completed)
        assertTrue(store.state!!.extensionsSeeded)
        assertTrue(store.outbox.isEmpty())
        assertTrue((store.records[RecordRef(RecordKind.REPO, repoId)] as SyncRecord.Repo).added)
        assertTrue((store.records[RecordRef(RecordKind.SOURCE, sourceIdRR)] as SyncRecord.Source).installed)
        assertTrue((store.records[RecordRef(RecordKind.SOURCE, sourceIdAlice)] as SyncRecord.Source).installed)
        val bobId = (SyncRepoUrls.classify("https://bob.example.org/index.json") as SyncRepoUrl.Eligible).repoId
        assertNull("Over-limit repo must not be stored live", store.records[RecordRef(RecordKind.REPO, bobId)])
        assertNull(
            "Child extension of over-limit repo must not be uploaded",
            store.records[RecordRef(RecordKind.SOURCE, SyncRepoUrls.sourceIdForPackage("com.bob.extension.en.story")!!)],
        )
        // First upload NEVER sends removals or uninstalls!
        assertTrue(
            service.pushes.flatMap { it.edits }.none {
                (it.edit as? SyncEdit.PutRepo)?.added == false || (it.edit as? SyncEdit.PutSource)?.installed == false
            },
        )
    }

    @Test fun fillMissingPlatformSlotsAndCachedRowFollowsNewerSeqEvenWithUnchangedHlc() = runBlocking {
        var now = 1_700_000_000_000L
        val service = FakeSyncService { now }.apply { features = SyncFeatures(extensions = true) }

        // Phone adds repo with android slot only.
        val phoneStore = newStore()
        val phone = engine(phoneStore, service.remote, { now })
        phone.sync()
        phone.queueRepoAdd(repoUrlA, ExtensionPlatform.ANDROID, "Alice")
        phone.sync()
        val phoneRepoBefore = phoneStore.records[RecordRef(RecordKind.REPO, repoId)] as SyncRecord.Repo
        assertNull(phoneRepoBefore.desktop)

        // Desktop pulls, sees live repo missing desktop slot -> fillMissingPlatformSlots queues onlyIfMissing=true!
        val desktopStore = newStore()
        val desktop = SyncEngine(
            account = "owner",
            device = SyncDevice(SyncDevice.Platform.DESKTOP_LINUX, "1.0", "PC"),
            store = desktopStore,
            remote = service.remote,
            clock = SyncClock.wallOnly { now },
            random = Random(2),
            extensionsEnabled = { true },
        )
        desktop.sync()
        val filled = desktop.fillMissingPlatformSlots(
            listOf(LocalExtensionRepo(repoUrlD, "Alice PC", ExtensionPlatform.DESKTOP, keyK)),
        )
        assertEquals(1, filled)
        assertTrue((desktopStore.outbox.values.single().edit as SyncEdit.PutRepo).onlyIfMissing)
        now += 10_000
        desktop.sync()

        // M4: Desktop slot inherited Phone's HLC (unchanged!), while seq advanced!
        val desktopRepoAfter = desktopStore.records[RecordRef(RecordKind.REPO, repoId)] as SyncRecord.Repo
        assertEquals(DesktopRepoTarget(repoUrlD, keyK), desktopRepoAfter.desktop)
        assertEquals(phoneRepoBefore.hlc, desktopRepoAfter.hlc)
        assertTrue(desktopRepoAfter.seq > phoneRepoBefore.seq)

        // Phone pulls: cached row MUST update on newer seq even though RepoRecord.hlc is unchanged!
        phone.sync()
        val phoneRepoAfter = phoneStore.records[RecordRef(RecordKind.REPO, repoId)] as SyncRecord.Repo
        assertEquals(DesktopRepoTarget(repoUrlD, keyK), phoneRepoAfter.desktop)
        assertEquals(desktopRepoAfter.seq, phoneRepoAfter.seq)

        // Filling again queues 0 (slot already present).
        assertEquals(0, desktop.fillMissingPlatformSlots(listOf(LocalExtensionRepo(repoUrlD, "Alice PC", ExtensionPlatform.DESKTOP, keyK))))

        // Removed repo is NEVER filled!
        now += 5_000
        phone.queueRepoRemove(repoUrlA)
        phone.sync()
        desktop.sync()
        assertEquals(0, desktop.fillMissingPlatformSlots(listOf(LocalExtensionRepo(repoUrlD, "Alice PC", ExtensionPlatform.DESKTOP, keyK))))
    }

    @Test fun desktopReplaceSuppressionPersistsAcrossRestartsAndForcedPullsUntilOffThenOn() = runBlocking {
        var now = 1_700_000_000_000L
        val service = FakeSyncService { now }.apply { features = SyncFeatures(extensions = true) }

        // Cloud already has a live repo missing the desktop slot.
        val phone = engine(newStore(), service.remote, { now })
        phone.sync()
        phone.queueRepoAdd(repoUrlA, ExtensionPlatform.ANDROID, "Alice")
        phone.sync()

        val desktopStore = newStore()
        var desktopExtOn = true
        fun makeDesktop() = SyncEngine(
            account = "owner",
            device = SyncDevice(SyncDevice.Platform.DESKTOP_LINUX, "1.0", "PC"),
            store = desktopStore,
            remote = service.remote,
            clock = SyncClock.wallOnly { now },
            random = Random(3),
            extensionsEnabled = { desktopExtOn },
        )

        val d1 = makeDesktop()
        d1.suppressAutomaticExtensionUploads()
        d1.sync()

        // Restart engine instance + forced full pull: suppression MUST persist!
        service.reset()
        val d2 = makeDesktop()
        d2.sync()
        assertTrue(desktopStore.state!!.extensionsSeedSuppressed)

        val localRepos = listOf(LocalExtensionRepo(repoUrlD, "Alice", ExtensionPlatform.DESKTOP, keyK))
        val localExts = listOf(LocalInstalledExtension(pkgRR, officialUrl, "Royal Road", "en"))
        assertFalse(d2.seedExtensionsAfterPull(localRepos, localExts).completed)
        assertEquals(0, d2.fillMissingPlatformSlots(localRepos))

        // Explicit reader action STILL uploads while suppressed!
        val manual = d2.queueSourceInstall(pkgRR, officialUrl, "Royal Road", "en")
        assertNotNull(manual)
        d2.sync()
        assertTrue((desktopStore.records[RecordRef(RecordKind.SOURCE, sourceIdRR)] as SyncRecord.Source).installed)

        // Turning switch OFF and ON again lifts suppression so first upload & slot fill run!
        desktopExtOn = false
        d2.onExtensionsSwitchChanged(false)
        assertFalse(desktopStore.state!!.extensionsSeedSuppressed)
        desktopExtOn = true
        d2.onExtensionsSwitchChanged(true)
        val seeded = d2.seedExtensionsAfterPull(localRepos, localExts)
        assertTrue(seeded.completed)
        assertEquals(DesktopRepoTarget(repoUrlD, keyK), (desktopStore.records[RecordRef(RecordKind.REPO, repoId)] as SyncRecord.Repo).desktop)
    }

    @Test fun malformedExtensionEditIsIsolatedAndNeverBlocksLibrarySync() = runBlocking {
        var now = 1_700_000_000_000L
        val service = FakeSyncService { now }.apply {
            features = SyncFeatures(extensions = true)
            unreadable = { it is SyncEdit.PutRepo && it.name == "BAD" }
        }
        val store = newStore()
        val eng = engine(store, service.remote, { now })
        eng.sync()

        // Queue a malformed repo edit, a good repo edit, and a library edit.
        val goodUrl = "https://good.example.org/index.json"
        val goodId = (SyncRepoUrls.classify(goodUrl) as SyncRepoUrl.Eligible).repoId
        eng.queueRepoAdd(repoUrlA, ExtensionPlatform.ANDROID, "BAD")
        eng.queueRepoAdd(goodUrl, ExtensionPlatform.ANDROID, "GOOD")
        eng.queue(SyncEdit.PutCategory("cat_lib", "Library", 0, false))

        val report = eng.sync()
        assertNotNull("Library edit must succeed", store.records[RecordRef(RecordKind.CATEGORY, "cat_lib")])
        assertTrue("Good repo edit must succeed", (store.records[RecordRef(RecordKind.REPO, goodId)] as SyncRecord.Repo).added)
        assertEquals(0, report.rejected)
        assertEquals(1, report.extensionRejected)
        assertEquals(Rejection.INVALID, store.outbox.values.single().rejection)
        assertEquals(repoId, store.outbox.values.single().edit.target.id)
    }

    @Test fun invalidatedEngineDoesNotTouchReplacementAccountStoreOrRetryAfterOff() = runBlocking {
        // Part B review Finding 1: (a) late response after invalidateExtensionSession + account switch must not
        // pull into or send from the new account's store; (b) DEVICE_NOT_REGISTERED retry after OFF must not re-send.
        var now = 1_700_000_000_000L
        val svcA = FakeSyncService { now }.apply { features = SyncFeatures(extensions = true) }
        val svcB = FakeSyncService { now }.apply { features = SyncFeatures(extensions = true) }
        val store = newStore()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val blockingRemoteA = object : SyncRemote by svcA.remote {
            override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>): PushResponse =
                push(deviceId, clientToken, edits, null, null, null)
            override suspend fun push(
                deviceId: String,
                clientToken: String,
                edits: List<StampedEdit>,
                hiddenLock: StampedHiddenLock?,
                cursor: String?,
                chapterMarks: ChapterMarks?,
            ): PushResponse {
                started.complete(Unit)
                release.await()
                return svcA.remote.push(deviceId, clientToken, edits, hiddenLock, cursor, chapterMarks)
            }
        }
        val engA = SyncEngine("accountA", SyncDevice(SyncDevice.Platform.ANDROID, "0.9.0"), store, blockingRemoteA, SyncClock.wallOnly { now }, Random(1), extensionsEnabled = { true })
        engA.sync()
        engA.queueRepoAdd(repoUrlA, ExtensionPlatform.ANDROID, "From A")

        val jobA = async { engA.sync() }
        started.await()
        // Sign out A, clear store, sign in B on same store, queue B's repo!
        engA.invalidateExtensionSession(dropEdits = true)
        store.clear()
        val engB = SyncEngine("accountB", SyncDevice(SyncDevice.Platform.ANDROID, "0.9.0"), store, svcB.remote, SyncClock.wallOnly { now }, Random(2), extensionsEnabled = { true })
        engB.sync()
        val bUrl = "https://b-only.example.org/index.json"
        val bId = (SyncRepoUrls.classify(bUrl) as SyncRepoUrl.Eligible).repoId
        engB.queueRepoAdd(bUrl, ExtensionPlatform.ANDROID, "From B")

        release.complete(Unit)
        jobA.await()
        // Account B's repo must NEVER have been sent to svcA, and A's repo must NOT be written into B's store!
        assertNull("Account B repo must never reach Account A service", svcA.record(RecordRef(RecordKind.REPO, bId)))
        assertNull("Account A repo must not be written into Account B store", store.records[RecordRef(RecordKind.REPO, repoId)])
        assertEquals("accountB", store.state?.account)
        assertEquals(1, store.outbox.size)
        assertEquals(bId, store.outbox.values.single().edit.target.id)

        // (b) DEVICE_NOT_REGISTERED retry after local switch OFF must NOT re-register or re-send!
        val svcC = FakeSyncService { now }.apply { features = SyncFeatures(extensions = true) }
        val storeC = newStore()
        var enabledC = true
        val engC = SyncEngine("owner", SyncDevice(SyncDevice.Platform.ANDROID, "0.9.0"), storeC, svcC.remote, SyncClock.wallOnly { now }, Random(3), extensionsEnabled = { enabledC })
        engC.sync()
        engC.queueRepoAdd(repoUrlA, ExtensionPlatform.ANDROID, "Repo C")
        svcC.forgetDevices()
        svcC.beforePush = {
            svcC.beforePush = null
            enabledC = false
            runBlocking { engC.onExtensionsSwitchChanged(false) }
        }
        engC.sync()
        // First push attempt hit DEVICE_NOT_REGISTERED and tripped beforePush -> switch OFF; retry must NOT fire!
        assertEquals(1, svcC.pushes.size)
        assertTrue(svcC.live().isEmpty())
    }

    @Test fun quotaRefusedAddDoesNotResurrectAfterRemovalOrRetryRejected() = runBlocking {
        // Part B review Finding 2: frozen add hits quota while reader queues removal -> removal gets not_found,
        // quota attempt completes (dequeued), retryRejected() does not resurrect add when capacity returns!
        var now = 1_700_000_000_000L
        val service = FakeSyncService { now }.apply {
            features = SyncFeatures(extensions = true)
            maxRepos = 0
            maxSources = 0
        }
        val store = newStore()
        val eng = engine(store, service.remote, { now })
        eng.sync()
        eng.queueRepoAdd(repoUrlA, ExtensionPlatform.ANDROID, "Repo")
        eng.queueSourceInstall(pkgRR, officialUrl, "RR", "en")
        service.beforePush = {
            service.beforePush = null
            runBlocking {
                eng.queueRepoRemove(repoUrlA)
                eng.queueSourceUninstall(pkgRR)
            }
        }
        val report = eng.sync()
        assertEquals(0, report.rejected)
        assertEquals(2, report.extensionLimitRefusals.size)
        assertTrue(store.transaction { extensionLimitRefusals() }.isEmpty())
        assertTrue(store.outbox.isEmpty())

        service.maxRepos = 50
        service.maxSources = 500
        assertEquals(0, eng.retryRejected())
        eng.sync()
        assertTrue("Removed repo/source must never resurrect after capacity returns", service.live().isEmpty())
    }

    @Test fun rawUnsafeExtensionEditsAreRejectedWithoutErasingGoodEditsOrLeakingUrls() = runBlocking {
        // Part B review Finding 3 + URL-in-exceptions privacy rule:
        // Raw unsafe edits (userinfo/private URLs, payload on removal, name-only, malformed parent, switch OFF)
        // are rejected before coalescing/wire without erasing existing good edits and without leaking full URLs.
        var now = 1_700_000_000_000L
        val service = FakeSyncService { now }.apply { features = SyncFeatures(extensions = true) }
        val store = newStore()
        var enabled = true
        val eng = engine(store, service.remote, { now }, extensionsEnabled = { enabled })
        eng.sync()

        val good = eng.queueRepoAdd(repoUrlA, ExtensionPlatform.ANDROID, "Good")!!
        val secretUrl = "https://user:supersecret@nas.local/secret-token-xyz/index.json?api_key=leak"

        // Bad removal carrying a secret URL must throw without erasing the good queued add and without leaking URL/token!
        val ex1 = try {
            eng.queue(SyncEdit.PutRepo(repoId, added = false, android = AndroidRepoTarget(secretUrl)))
            fail("Expected rejection of payload-bearing removal")
            null
        } catch (e: IllegalArgumentException) {
            e
        }!!
        assertFalse("Exception must never contain secret path/token", ex1.message.orEmpty().contains("supersecret"))
        assertFalse("Exception must never contain secret path/token", ex1.message.orEmpty().contains("secret-token-xyz"))
        assertEquals("Good edit must stay intact after invalid queue attempt", listOf(good.position), store.outbox.keys.toList())

        // Wire encoder also refuses invalid PutRepo and never leaks the URL in its exception message.
        val ex2 = try {
            pushJson(store.state!!.deviceId, "tok", listOf(StampedEdit(SyncEdit.PutRepo(repoId, added = true, android = AndroidRepoTarget(secretUrl)), Hlc(now, 0, store.state!!.deviceId))))
            fail("Expected wire rejection of non-eligible URL")
            null
        } catch (e: IllegalArgumentException) {
            e
        }!!
        assertFalse(ex2.message.orEmpty().contains("supersecret"))
        assertFalse(ex2.message.orEmpty().contains("secret-token-xyz"))

        // Corrupt JSON in SyncWire / SyncCodec must not echo full secret URL in exception messages.
        val wireEx = try {
            readPull(kotlinx.serialization.json.Json.parseToJsonElement("""{"changes":[{"repo":{"repoId":"$repoId","added":true,"android":"$secretUrl","seq":1,"hlc":{"wallMillis":1,"counter":0,"deviceId":"d"}}}],"cursor":"c1.1.1","upToDate":true,"serverTime":"2026-12-25T00:00:00Z"}""") as kotlinx.serialization.json.JsonObject)
            fail("Expected wire decode error")
            null
        } catch (e: IllegalArgumentException) {
            e
        }!!
        assertFalse("Wire error must not echo full URL", wireEx.message.orEmpty().contains("secret-token-xyz"))

        val codecEx = try {
            decodeEdit("""{"format":1,"type":"repo","id":"$repoId","added":true,"android":"$secretUrl","onlyIfMissing":false}""")
            fail("Expected codec decode error")
            null
        } catch (e: IllegalArgumentException) {
            e
        }!!
        assertFalse("Codec error must not echo full URL", codecEx.message.orEmpty().contains("secret-token-xyz"))

        // queueChunked filters bad extension edits without dropping unrelated library edits.
        val queuedChunked = eng.queueChunked(
            listOf(
                SyncEdit.PutRepo(repoId, added = false, name = "Bad Name On Removal"),
                SyncEdit.PutSource(sourceIdRR, pkgRR, installed = true, repoId = "not_a_valid_repo_id"),
                SyncEdit.PutCategory("cat_ok", "Kept", 0, false),
            ),
        )
        assertEquals(1, queuedChunked)
        assertTrue(store.outbox.values.any { it.edit is SyncEdit.PutCategory })

        // Generic queue refuses extension edits when local switch is OFF.
        enabled = false
        try {
            eng.queue(SyncEdit.PutRepo(repoId, added = true, android = AndroidRepoTarget(repoUrlA)))
            fail("Expected rejection when switch is OFF")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test fun firstUploadHandlesRemovedParentLocalOrphanDeferredSeedAndForcedFullPull() = runBlocking {
        // Part B review Findings 4 & 5:
        // (a) Child of a cloud-removed custom repo is NOT queued -> seed completes cleanly.
        var now = 1_700_000_000_000L
        val service = FakeSyncService { now }.apply { features = SyncFeatures(extensions = true) }
        val store = newStore()
        val eng = engine(store, service.remote, { now })
        eng.sync()
        eng.queueRepoAdd(repoUrlA, ExtensionPlatform.ANDROID, "Repo A")
        eng.sync()
        eng.queueRepoRemove(repoUrlA)
        eng.sync()
        service.maxRepos = 0
        val capUrl = "https://cap.example.org/index.json"
        val res1 = eng.seedExtensionsAfterPull(
            repos = listOf(LocalExtensionRepo(repoUrlA, "Repo A", ExtensionPlatform.ANDROID), LocalExtensionRepo(capUrl, "Cap", ExtensionPlatform.ANDROID)),
            extensions = listOf(LocalInstalledExtension(pkgAlice, repoUrlA, "Custom", "en")),
        )
        assertTrue("Seed must complete even when one repo is removed and another hits cap", res1.completed)
        assertTrue("No orphaned automatic child may remain stuck", store.outbox.isEmpty())
        assertFalse(eng.hasPending())

        // (b) Local orphan (custom repo live on cloud but absent locally) is NOT uploaded automatically!
        val svc2 = FakeSyncService { now }.apply { features = SyncFeatures(extensions = true) }
        val st2 = newStore()
        val e2 = engine(st2, svc2.remote, { now })
        e2.sync()
        e2.queueRepoAdd(repoUrlA, ExtensionPlatform.ANDROID, "Repo A")
        e2.sync()
        val res2 = e2.seedExtensionsAfterPull(
            repos = emptyList(),
            extensions = listOf(LocalInstalledExtension(pkgAlice, repoUrlA, "Orphan", "en")),
        )
        assertTrue(res2.completed)
        assertNull("Orphaned local extension without local repo must not upload", svc2.record(RecordRef(RecordKind.SOURCE, sourceIdAlice)))

        // (c) Deferred seed (pushNow = false) hitting quota marks extensionsSeeded atomically inside sync()!
        val svc3 = FakeSyncService { now }.apply {
            features = SyncFeatures(extensions = true)
            maxRepos = 0
        }
        val st3 = newStore()
        val e3 = engine(st3, svc3.remote, { now })
        e3.sync()
        val deferred = e3.seedExtensionsAfterPull(listOf(LocalExtensionRepo(repoUrlA, "R", ExtensionPlatform.ANDROID)), emptyList(), pushNow = false)
        assertFalse(deferred.completed)
        assertEquals(1, deferred.queued)
        e3.sync()
        assertTrue("Deferred seed must mark extensionsSeeded atomically on quota answer", st3.state!!.extensionsSeeded)
        svc3.pushes.clear()
        val again = e3.seedExtensionsAfterPull(listOf(LocalExtensionRepo(repoUrlA, "R", ExtensionPlatform.ANDROID)), emptyList(), pushNow = false)
        assertTrue(again.completed)
        assertEquals(0, again.queued)

        // (d) Forced full pull (CURSOR_EXPIRED during look()) drops never-sent automatic seed edits -> NOT completed!
        val svc4 = FakeSyncService { now }.apply { features = SyncFeatures(extensions = true) }
        val st4 = newStore()
        val e4 = engine(st4, svc4.remote, { now })
        e4.sync()
        svc4.reset()
        val novelId = SyncIds.novelId(17L, "/n/1")
        e4.queue(SyncEdit.PutResume(novelId, SyncIds.chapterId(novelId, "/c/1")))
        val forced = e4.seedExtensionsAfterPull(listOf(LocalExtensionRepo(repoUrlA, "R", ExtensionPlatform.ANDROID)), emptyList())
        assertFalse("Forced full pull discarding automatic edits must NOT mark seed complete", forced.completed)
        assertFalse(st4.state!!.extensionsSeeded)
        assertFalse(st4.state!!.extensionsSeedInFlight)
    }

    @Test fun extensionChurnInvalidBatchAndFailureNeverStarveLibraryOrIncomingPulls() = runBlocking {
        // Part B review Finding 6: (a) churning extension writes yield to library edits & pull;
        // (b) one unnamed invalid edit isolates only itself and resumes batching;
        // (c) failed or mismatched extension push still runs incoming pull!
        var now = 1_700_000_000_000L
        val service = FakeSyncService { now }.apply { features = SyncFeatures(extensions = true, pushCursor = true) }
        val store = newStore()
        val eng = engine(store, service.remote, { now })
        eng.sync()
        eng.queueRepoAdd(repoUrlA, ExtensionPlatform.ANDROID, "0")
        var churn = 0
        service.beforePush = {
            if (++churn <= 20) {
                runBlocking {
                    if (churn == 1) eng.queue(SyncEdit.PutCategory("cat_churn", "New", 0, false))
                    eng.queueRepoAdd(repoUrlA, ExtensionPlatform.ANDROID, "$churn")
                }
            }
        }
        eng.sync()
        assertNotNull("Library edit must not be starved by extension churn", store.records[RecordRef(RecordKind.CATEGORY, "cat_churn")])
        assertTrue("Pull must run despite extension churn", service.pulls >= 2)

        // (b) 50 repos with repo 0 bad -> isolates repo 0 and batches remaining 49 in <= 6 pushes (not 51)!
        val svc2 = FakeSyncService { now }.apply {
            features = SyncFeatures(extensions = true)
            unreadable = { it is SyncEdit.PutRepo && it.name == "bad" }
        }
        val st2 = newStore()
        val e2 = engine(st2, svc2.remote, { now })
        e2.sync()
        repeat(50) { i ->
            e2.queueRepoAdd("https://r$i.example.org/index.json", ExtensionPlatform.ANDROID, if (i == 0) "bad" else "ok")
        }
        e2.sync()
        assertTrue("Unnamed invalid batch must resume batching after isolating bad edit (pushes=${svc2.pushes.size})", svc2.pushes.size <= 6)
        assertEquals(49, svc2.live().size)

        // (c) Extension push UNAVAILABLE still runs incoming pull and keeps in-flight token frozen!
        val svc3 = FakeSyncService { now }.apply { features = SyncFeatures(extensions = true) }
        val st3 = newStore()
        val e3 = engine(st3, svc3.remote, { now })
        val other = engine(newStore(), svc3.remote, { now }, seed = 2L)
        e3.sync()
        e3.queueRepoAdd(repoUrlA, ExtensionPlatform.ANDROID, "A")
        other.sync()
        other.queue(SyncEdit.PutCategory("cat_incoming", "Incoming", 0, false))
        other.sync()
        svc3.failPushes += RemoteFailure.UNAVAILABLE
        assertEquals(RemoteFailure.UNAVAILABLE, e3.sync().extensionFailure)
        assertNotNull("Incoming library pull must still run when extension push fails", st3.records[RecordRef(RecordKind.CATEGORY, "cat_incoming")])
        assertNotNull("In-flight extension batch token must stay frozen", st3.outbox.values.single().batch)

        // (d) Mismatched result target refuses to dequeue or corrupt store, and still pulls!
        val svc4 = FakeSyncService { now }.apply { features = SyncFeatures(extensions = true) }
        val st4 = newStore()
        val wrongRemote = object : SyncRemote by svc4.remote {
            override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>): PushResponse =
                push(deviceId, clientToken, edits, null, null, null)
            override suspend fun push(
                deviceId: String,
                clientToken: String,
                edits: List<StampedEdit>,
                hiddenLock: StampedHiddenLock?,
                cursor: String?,
                chapterMarks: ChapterMarks?,
            ): PushResponse {
                val wrongRecord = SyncRecord.Source(sourceIdRR, pkgRR, true, 1, edits.single().hlc, repoId = SyncRepoUrls.OFFICIAL_REPO_ID)
                return PushResponse(
                    results = listOf(EditResult.Accepted(EditResult.Outcome.APPLIED, wrongRecord)),
                    serverTime = now,
                    features = SyncFeatures(extensions = true),
                )
            }
        }
        val e4 = engine(st4, wrongRemote, { now })
        e4.sync()
        e4.queueRepoAdd(repoUrlA, ExtensionPlatform.ANDROID, "Repo")
        assertEquals(RemoteFailure.UNAVAILABLE, e4.sync().extensionFailure)
        assertEquals("Original PutRepo must stay in outbox on mismatched result", 1, st4.outbox.size)
        assertNull("Wrong Source record must not be stored", st4.records[RecordRef(RecordKind.SOURCE, sourceIdRR)])
    }

    @Test fun staleClockReplayHlcCollisionPausedWaitAndStaleFillCoalescing() = runBlocking {
        // Part B review Finding 7 + staleFill:
        // (a) Replayed clock_ahead 1 hour later probes live serverTime so newer removal wins over other device's add!
        var now = 1_700_000_000_000L
        var wall = now
        val service = FakeSyncService { now }.apply { features = SyncFeatures(extensions = true) }
        val stA = newStore()
        val stB = newStore()
        val engA = engine(stA, service.remote, { wall }, seed = 1L)
        val engB = engine(stB, service.remote, { now }, seed = 2L)
        engB.sync(); engB.queueRepoAdd(repoUrlA, ExtensionPlatform.ANDROID, "B"); engB.sync()
        engA.sync()

        wall += 600_000L // Phone A clock +10 min ahead
        engA.queueRepoRemove(repoUrlA)
        service.loseNextPushAnswer = true
        runCatching { engA.sync() }
        // 1 hour passes on both clocks before retry replays cached clock_ahead with 1-hour-old serverTime!
        wall += 3_600_000L
        now += 3_600_000L
        engA.sync()
        assertFalse(
            "Replayed clock_ahead must use live serverTime so newer removal wins",
            (service.record(RecordRef(RecordKind.REPO, repoId)) as SyncRecord.Repo).added,
        )

        // (b) Same-millisecond clock_ahead restamp must NOT emit identical full HLC as earlier library edit!
        val svc2 = FakeSyncService { now }.apply { features = SyncFeatures(extensions = true) }
        val st2 = newStore()
        var wall2 = now
        val e2 = engine(st2, svc2.remote, { wall2 })
        e2.sync()
        e2.queue(SyncEdit.PutCategory("cat_col", "Test", 0, false))
        e2.sync()
        val libHlc = svc2.pushes.last().edits.single().hlc
        wall2 += 600_000L
        e2.queueRepoAdd(repoUrlA, ExtensionPlatform.ANDROID, "Col")
        e2.sync()
        val extHlc = svc2.pushes.last().edits.single().hlc
        assertNotEquals("Restamped extension HLC must never collide with earlier library HLC", libHlc, extHlc)
        assertEquals(libHlc.wallMillis, extHlc.wallMillis)

        // (c) Paused clock_ahead waits without spamming pushes on repeated syncs until serverTime advances!
        val svc3 = FakeSyncService { now }.apply { features = SyncFeatures(extensions = true) }
        val st3 = newStore()
        var wall3 = now
        val e3 = engine(st3, svc3.remote, { wall3 })
        e3.sync()
        st3.transaction {
            val s = checkNotNull(state())
            saveState(s.copy(extensionsAccepted = Hlc(now + 300_000L, 0, s.deviceId)))
        }
        wall3 += 600_000L
        e3.queueRepoAdd(repoUrlA, ExtensionPlatform.ANDROID, "Paused")
        svc3.pushes.clear()
        repeat(3) { e3.sync() }
        assertTrue("Paused clock_ahead must not spam pushes on every sync (pushes=${svc3.pushes.size})", svc3.pushes.size <= 1)

        // (d) staleFill: a newer fill drops stale automatic metadata with its obsolete slot.
        val svc4 = FakeSyncService { now }.apply { features = SyncFeatures(extensions = true) }
        val st4 = newStore()
        val e4 = engine(st4, svc4.remote, { now })
        e4.sync()
        val keyA = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
        val keyB = "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBA="
        e4.queueRepoAdd(repoUrlD, ExtensionPlatform.DESKTOP, "A", keyA, onlyIfMissing = true)
        e4.queueRepoAdd(repoUrlD, ExtensionPlatform.DESKTOP, null, keyB, onlyIfMissing = true)
        assertEquals(1, st4.outbox.size)
        e4.sync()
        val storedRepo = svc4.record(RecordRef(RecordKind.REPO, repoId)) as SyncRecord.Repo
        assertNull(storedRepo.name)
        assertEquals(keyB, storedRepo.desktop?.publicKey)
        assertEquals(1, svc4.pushes.size)
    }
}

/** Runs every [ExtensionSyncEngineTest] test against real SQLite ([SqliteSyncStore]). */
class SqlExtensionSyncEngineTest : ExtensionSyncEngineTest() {
    override fun newStore(): TestSyncStore = SqliteSyncStore()
}
