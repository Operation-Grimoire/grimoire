package io.grimoire.reading.sync

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.util.Random

/** The two clocks and the two devices move independently. SQLite is reopened on the same database. */
class ExtensionRecoveryTest {
    private var now = 1_700_000_000_000L
    private var wall = now
    private val url = "https://repo.example.org/index.json"
    private val desktop = "https://repo.example.org/jar-index.json"
    private val official = "https://github.com/Operation-Grimoire/grimoire-extensions/releases/download/latest/index.json"
    private val id = (SyncRepoUrls.classify(url) as SyncRepoUrl.Eligible).repoId
    private val pkg = "org.example.sample"
    private val sourceId = checkNotNull(SyncRepoUrls.sourceIdForPackage(pkg))
    private val platform = ExtensionPlatform.ANDROID
    private val device = SyncDevice(SyncDevice.Platform.ANDROID, "1")
    private val service = FakeSyncService { now }.apply { features = SyncFeatures(extensions = true, pushCursor = true) }
    private val db = SqliteSyncStore()
    private val local = listOf(LocalExtensionRepo(url, "Repo", platform))
    private val apps = listOf(LocalInstalledExtension(pkg, url))
    private val category = SyncEdit.PutCategory("cat_good", "Good", 0, false)
    private val owner = "owner"
    private var enabled = true
    private var seed = 0L

    private fun engine(store: SyncStore = db, remote: SyncRemote = service.remote, account: String = owner) =
        SyncEngine(account, device, store, remote, SyncClock.wallOnly { wall }, Random(++seed), extensionsEnabled = { enabled })

    private val phone = engine()
    private val other = engine(MemorySyncStore())

    @Test fun nameRetainsItsOwnStampAcrossANewerSlotUpdate() = runBlocking {
        phone.sync()
        other.sync()
        val old = phone.queueRepoAdd(url, platform, "Old")!!
        wall += 5_000
        val renamed = other.queueRepoAdd(desktop, ExtensionPlatform.DESKTOP, "New")!!
        wall += 5_000
        val update = phone.queueRepoAdd(url, platform)!!
        assertEquals(listOf(old, update), db.outbox.values.toList())
        other.sync()
        phone.sync()
        assertEquals("New", service.storedRepo(id)?.name)
        assertEquals(renamed.hlc, service.storedRepo(id)?.nameHlc)
        assertEquals(update.hlc, service.storedRepo(id)?.androidHlc)
    }

    @Test fun failedLiveTimeProbeKeepsTheFrozenRemoval() = runBlocking {
        other.sync()
        other.queueRepoAdd(url, platform)
        other.sync()
        phone.sync()
        wall += 600_000
        phone.queueRepoRemove(url)
        service.loseNextPushAnswer = true
        assertEquals(RemoteFailure.UNAVAILABLE, phone.sync().extensionFailure)
        val frozen = db.outbox.values.single()
        wall += 3_600_000
        now += 3_600_000
        service.failPull = service.pulls + 1
        val resumed = engine(SqliteSyncStore(db.database))
        val failure = resumed.sync()
        assertEquals(RemoteFailure.UNAVAILABLE, failure.extensionFailure)
        assertEquals(frozen, db.outbox.values.single())
        val retry = checkNotNull(failure.extensionRetryAtMillis)
        now += retry - wall
        wall = retry
        resumed.sync()
        assertFalse(service.storedRepo(id)!!.added)
        assertTrue(db.outbox.isEmpty())
    }

    @Test fun correctionCannotReuseAnOlderLibraryTick() = runBlocking {
        phone.sync()
        repeat(3) { phone.queue(category.copy(categoryId = "cat_$it")) }
        wall++
        phone.queue(category)
        phone.sync()
        wall += 600_000
        phone.queueRepoAdd(url, platform)
        phone.sync()
        val stamps = service.pushes.flatMap { it.edits }.map { it.hlc }
        assertEquals(now, stamps.last().wallMillis)
        assertEquals(stamps.size, stamps.toSet().size)
    }

    @Test fun lostCorrectedReplyThenOffCannotReuseATickForADifferentAction() = runBlocking {
        phone.sync()
        wall += 600_000
        phone.queueRepoAdd(url, platform)
        service.beforePush = {
            if (service.pushes.size == 1) {
                service.beforePush = null
                service.loseNextPushAnswer = true
            }
        }
        assertEquals(RemoteFailure.UNAVAILABLE, phone.sync().extensionFailure)
        val add = service.pushes.last().edits.single().hlc
        assertEquals(now, add.wallMillis)
        phone.onExtensionsSwitchChanged(false)
        val resumed = engine(SqliteSyncStore(db.database))
        resumed.onExtensionsSwitchChanged(true)
        wall += 600_000
        resumed.queueRepoRemove(url)
        resumed.sync()
        val remove = service.pushes.last().edits.single().hlc
        assertEquals(now, remove.wallMillis)
        assertTrue(remove > add)
        assertFalse(service.storedRepo(id)!!.added)
    }

    @Test fun switchOffDuringForcedRefreshPreventsSecondHttpPost() = runBlocking {
        var attempts = 0
        lateinit var engine: SyncEngine
        val wire = SyncTransport { req ->
            when (req.method) {
                "PUT" -> SyncHttpResponse(200, "{}")
                "POST" -> {
                    attempts++
                    SyncHttpResponse(401, "{}")
                }
                else -> SyncHttpResponse(200,
                    """{"changes":[],"cursor":"c1.1.0","upToDate":true,"features":{"extensions":true},"serverTime":"2026-12-25T00:00:00Z"}""",
                )
            }
        }
        val remote = HttpSyncRemote.withRefresh("https://sync.example.org", { forced ->
            if (forced) {
                enabled = false
                engine.onExtensionsSwitchChanged(false)
            }
            "user"
        }, wire)
        engine = this@ExtensionRecoveryTest.engine(remote = remote)
        engine.sync()
        engine.queueRepoAdd(url, platform)
        engine.sync()
        assertEquals(1, attempts)
        assertTrue(db.outbox.isEmpty())
    }

    @Test fun offOnDuringRequestInvalidatesTheOldReceiptEvenWithSameAccountAndDevice() = runBlocking {
        phone.sync()
        phone.queueRepoAdd(url, platform)
        service.beforePush = {
            service.beforePush = null
            runBlocking {
                enabled = false
                phone.onExtensionsSwitchChanged(false)
                enabled = true
                phone.onExtensionsSwitchChanged(true)
            }
        }
        phone.sync()
        assertNull(db.state!!.extensionsAccepted)
        assertTrue((db.records[RecordRef(RecordKind.REPO, id)] as SyncRecord.Repo).added)
    }

    @Test fun offOnBeforeQueueTransactionDoesNotCaptureAnOldAction() = runBlocking {
        var hook: (suspend () -> Unit)? = null
        val wrapped = object : SyncStore by db {
            override suspend fun <T> transaction(block: suspend SyncTransaction.() -> T): T {
                hook?.invoke()
                return db.transaction(block)
            }
        }
        val engine = engine(wrapped)
        engine.sync()
        hook = {
            hook = null
            enabled = false
            engine.onExtensionsSwitchChanged(false)
            enabled = true
            engine.onExtensionsSwitchChanged(true)
        }
        assertNull(engine.queueRepoAdd(url, platform))
        engine.sync()
        assertTrue(service.live().isEmpty())
    }

    @Test fun appTransactionUsesTheSessionFromWhenTheReaderActed() = runBlocking {
        phone.sync()
        val ticket = phone.captureExtensionAction()!!
        phone.onExtensionsSwitchChanged(false)
        phone.onExtensionsSwitchChanged(true)
        val stale = runCatching { db.transaction { ticket.queue(this) { queueRepoAdd(url, platform) } } }
        assertTrue(stale.exceptionOrNull() is SessionAbortedException)
        assertTrue(db.outbox.isEmpty())
        val fresh = phone.captureExtensionAction()!!
        db.transaction {
            assertNotNull(fresh.queue(this) { queueRepoAdd(url, platform) })
        }
        assertEquals(1, db.outbox.size)
    }

    @Test fun newSignInCanCommitReaderActionsBeforeAnySyncOrNetworkAccess() = runBlocking {
        val store = SqlSyncStore(db.database)
        val offline = engine(store)
        val add = offline.captureExtensionAction()!!
        val install = offline.captureExtensionAction()!!
        store.transactionWithSql { sql, sync ->
            sql.execute("CREATE TABLE local_actions (step INTEGER PRIMARY KEY)")
            sql.execute("INSERT INTO local_actions VALUES (1)")
            assertNotNull(add.queue(sync) { queueRepoAdd(url, platform, clock = SyncClock.wallOnly { wall }) })
            assertNotNull(install.queue(sync) { queueSourceInstall(pkg, url, clock = SyncClock.wallOnly { wall }) })
        }
        assertTrue(service.calls.isEmpty())
        assertEquals(owner, db.state!!.account)
        assertEquals(2, db.outbox.size)
        val resumed = engine(SqliteSyncStore(db.database))
        resumed.sync()
        assertEquals(2, service.live().size)
        assertTrue(db.outbox.isEmpty())
        assertEquals(0, resumed.seedExtensionsAfterPull(local, apps).queued)
        db.database.transaction {
            assertEquals(1L, it.query("SELECT COUNT(*) FROM local_actions") { row -> row.long(0) }.single())
        }
    }

    @Test fun unexpectedWipeKeepsTheReadersRemovalButTheOldEngineCannotDispatchIt() = runBlocking {
        phone.sync()
        phone.queueRepoAdd(url, platform)
        phone.sync()
        val oldDevice = db.state!!.deviceId
        val store = SqlSyncStore(db.database)
        val ticket = phone.captureExtensionAction()!!
        store.clear()
        store.transactionWithSql { sql, sync ->
            sql.execute("CREATE TABLE local_removal (step INTEGER PRIMARY KEY)")
            sql.execute("INSERT INTO local_removal VALUES (1)")
            assertNotNull(ticket.queue(sync) { queueRepoRemove(url, clock = SyncClock.wallOnly { wall + 1 }) })
        }
        val fresh = db.state!!
        assertNotEquals(oldDevice, fresh.deviceId)
        assertEquals(fresh.deviceId, db.outbox.values.single().hlc.deviceId)
        val before = service.calls.size
        assertTrue(runCatching { phone.sync() }.exceptionOrNull() is SyncAccountException)
        assertEquals(before, service.calls.size)
        db.database.transaction {
            assertEquals(1L, it.query("SELECT COUNT(*) FROM local_removal") { row -> row.long(0) }.single())
        }
        engine(store).sync()
        assertFalse(service.storedRepo(id)!!.added)
        assertTrue(db.outbox.isEmpty())
    }

    @Test fun compoundActionAfterWipeCommitsAllEditsUnderOneFreshDevice() = runBlocking {
        phone.sync()
        val old = db.state!!.deviceId
        val store = SqlSyncStore(db.database)
        val clock = SyncClock.wallOnly { wall }
        val add = phone.captureExtensionAction()!!
        val packages = listOf(pkg, "org.example.second")
        val installs = packages.map { phone.captureExtensionAction()!! }
        store.clear()
        store.transactionWithSql { sql, sync ->
            sql.execute("CREATE TABLE local_actions (step TEXT PRIMARY KEY)")
            sql.execute("INSERT INTO local_actions VALUES ('add')")
            assertNotNull(add.queue(sync) { queueRepoAdd(url, platform, clock = clock) })
            for ((index, name) in packages.withIndex()) {
                sql.execute("INSERT INTO local_actions VALUES (?)", listOf(name))
                // A store decorator must see the same provisional state as the bare transaction.
                val transaction = if (index == 0) sync else object : SyncTransaction by sync {}
                assertNotNull(installs[index].queue(transaction) { queueSourceInstall(name, url, clock = clock) })
            }
        }
        db.database.transaction {
            assertEquals(3L, it.query("SELECT COUNT(*) FROM local_actions") { row -> row.long(0) }.single())
        }
        val fresh = db.state!!.deviceId
        assertNotEquals(old, fresh)
        assertEquals(3, db.outbox.size)
        assertTrue(db.outbox.values.all { it.hlc.deviceId == fresh })
        val before = service.calls.size
        assertTrue(runCatching { phone.sync() }.exceptionOrNull() is SyncAccountException)
        assertEquals(before, service.calls.size)
        val reopened = engine(store)
        reopened.sync()
        reopened.sync()
        assertEquals(3, service.live().size)
        assertEquals(3, service.pushes.sumOf { it.edits.size })
        assertTrue(db.outbox.isEmpty())
    }

    @Test fun memoryTransactionDiscardsTheProvisionalDeviceOnRollbackAndAfterCommit() = runBlocking {
        val store = MemorySyncStore()
        val offline = engine(store)
        val clock = SyncClock.wallOnly { wall }
        suspend fun writeBoth(rollback: Boolean) {
            val add = offline.captureExtensionAction()!!
            val install = offline.captureExtensionAction()!!
            store.transaction {
                val decorated = object : SyncTransaction by this {}
                assertNotNull(add.queue(decorated) { queueRepoAdd(url, platform, clock = clock) })
                assertNotNull(install.queue(this) { queueSourceInstall(pkg, url, clock = clock) })
                if (rollback) throw Crash()
            }
        }
        assertTrue(runCatching { writeBoth(rollback = true) }.exceptionOrNull() is Crash)
        assertNull(store.state)
        writeBoth(rollback = false)
        val first = store.state!!.deviceId
        offline.sync()
        store.clear()
        writeBoth(rollback = false)
        assertNotEquals(first, store.state!!.deviceId)
        assertEquals(2, store.outbox.size)
        assertTrue(runCatching { offline.sync() }.exceptionOrNull() is SyncAccountException)
    }

    @Test fun pendingDeviceCannotBeUsedByAnotherSessionOrSurviveReplacementInsideTheTransaction() = runBlocking {
        val store = SqlSyncStore(db.database)
        for (swapDevice in listOf(false, true)) {
            val add = phone.captureExtensionAction()!!
            val install = (if (swapDevice) phone else engine(store)).captureExtensionAction()!!
            val error = runCatching {
                store.transactionWithSql { _, sync ->
                    add.queue(sync) { queueRepoAdd(url, platform) }
                    if (swapDevice) sync.saveState(sync.state()!!.copy(deviceId = "another"))
                    install.queue(sync) { queueSourceInstall(pkg, url) }
                }
            }
            assertTrue(error.exceptionOrNull() is SyncAccountException)
            assertNull(db.state)
            assertTrue(db.outbox.isEmpty())
        }
    }

    @Test fun failedCommitCannotBindAnEngineToARolledBackDevice() = runBlocking {
        var failCommit = true
        val rejecting = object : SyncSqlDatabase by db.database {
            override suspend fun <T> transaction(block: suspend (SyncSql) -> T): T =
                db.database.transaction { sql ->
                    block(sql).also { if (failCommit) throw Crash() }
                }
        }
        val store = SqlSyncStore(rejecting)
        val offline = engine(store)
        assertTrue(runCatching { offline.sync() }.exceptionOrNull() is Crash)
        assertNull(db.state)
        val first = offline.captureExtensionAction()!!
        val second = offline.captureExtensionAction()!!
        val rollback = runCatching {
            store.transactionWithSql { _, sync ->
                first.queue(sync) { queueRepoAdd(url, platform) }
                second.queue(sync) { queueSourceInstall(pkg, url) }
            }
        }
        assertTrue(rollback.exceptionOrNull() is Crash)
        assertNull(db.state)
        assertTrue(db.outbox.isEmpty())
        failCommit = false
        offline.sync()
        assertNotNull(db.state)
        assertNotNull(offline.queueRepoAdd(url, platform))
    }

    @Test fun offlineRestartBindsEveryReaderActionInTheLocalSqlTransaction() = runBlocking {
        phone.sync()
        phone.seedExtensionsAfterPull(emptyList(), emptyList())
        db.database.transaction { it.execute("CREATE TABLE local_actions (step INTEGER PRIMARY KEY)") }
        val writes = listOf<suspend SyncTransaction.() -> QueuedEdit?>(
            { queueRepoAdd(url, platform) }, { queueRepoRemove(url) }, { queueRepoRemoveById(id) },
            { queueSourceInstall(pkg, url) }, { queueSourceUninstall(pkg) },
        )
        for ((step, write) in writes.withIndex()) {
            val store = SqlSyncStore(db.database)
            val ticket = engine(store).captureExtensionAction()!!
            val saved = store.transactionWithSql { sql, sync ->
                sql.execute("INSERT INTO local_actions VALUES (?)", listOf(step.toLong()))
                ticket.queue(sync, write)!!
            }
            assertEquals(saved, db.outbox[saved.position])
        }
        db.database.transaction {
            assertEquals(writes.size.toLong(), it.query("SELECT COUNT(*) FROM local_actions") { row -> row.long(0) }.single())
        }
    }

    @Test fun expiredOrWrongOwnerTicketRollsBackLocalAndSyncWritesButLocalOnlyCommits() = runBlocking {
        phone.sync()
        val store = SqlSyncStore(db.database)
        db.database.transaction { it.execute("CREATE TABLE local_actions (step INTEGER)") }
        suspend fun apply(ticket: ExtensionAction, write: suspend SyncTransaction.() -> QueuedEdit?) =
            store.transactionWithSql { sql, sync ->
                sql.execute("INSERT INTO local_actions VALUES (1)")
                ticket.queue(sync, write)
            }
        val wrong = engine(store, account = "other").captureExtensionAction()!!
        assertTrue(runCatching { apply(wrong) { queueRepoAdd(url, platform) } }.exceptionOrNull() is SyncAccountException)
        val stale = phone.captureExtensionAction()!!
        phone.onExtensionsSwitchChanged(false)
        phone.onExtensionsSwitchChanged(true)
        assertTrue(runCatching { apply(stale) { queueRepoAdd(url, platform) } }.exceptionOrNull() is SessionAbortedException)
        val fresh = phone.captureExtensionAction()!!
        val interrupted = runCatching {
            apply(fresh) { queueRepoAdd(url, platform).also { enabled = false } }
        }
        assertTrue(interrupted.exceptionOrNull() is SessionAbortedException)
        enabled = true
        assertNull(apply(phone.captureExtensionAction()!!) { queueRepoAdd(official, platform) })
        assertTrue(db.outbox.isEmpty())
        db.database.transaction {
            assertEquals(1L, it.query("SELECT COUNT(*) FROM local_actions") { row -> row.long(0) }.single())
        }
    }

    @Test fun libraryResponseAndNextChunkCannotCrossAccounts() = runBlocking {
        val second = FakeSyncService { now }.apply { features = SyncFeatures(extensions = true) }
        val replacement = engine(db, second.remote, "replacement")
        phone.sync()
        phone.queue(category)
        service.beforePush = {
            service.beforePush = null
            runBlocking {
                phone.invalidateExtensionSession()
                db.clear()
                replacement.sync()
                replacement.queue(category.copy(categoryId = "cat_new"))
                Unit
            }
        }
        phone.sync()
        assertEquals(setOf(category.target), service.live().keys)
        assertTrue(db.records.isEmpty())
        assertEquals("cat_new", db.outbox.values.single().edit.target.id)
        val edits = sequence {
            yield(category)
            runBlocking {
                replacement.invalidateExtensionSession()
                db.clear()
                engine().sync()
            }
            yield(SyncEdit.PutRepo(id, true, android = AndroidRepoTarget(url)))
        }
        assertEquals(1, replacement.queueChunked(edits.asIterable(), 1))
        assertEquals(owner, db.state!!.account)
        assertTrue(db.outbox.isEmpty())
    }

    @Test fun parserTransportAndServerErrorsNeverContainAddressesOrParserCauses() = runBlocking {
        val bad = """{"repo":{"android":{"indexUrl":"$url""""
        fun safe(error: Throwable?) {
            assertNotNull(error)
            assertFalse(generateSequence(error) { it.cause }.any { url in it.message.orEmpty() })
        }
        safe(runCatching { decodeEdit(bad) }.exceptionOrNull())
        safe(runCatching { decodeHlc(url) }.exceptionOrNull())
        for (wire in listOf(
            SyncTransport { SyncHttpResponse(200, bad) },
            SyncTransport { SyncHttpResponse(500, """{"message":"$url","reason":"$url"}""") },
            SyncTransport { throw java.io.IOException(url) },
        )) {
            val remote = HttpSyncRemote("https://sync.example.org", { "token" }, wire)
            safe(runCatching { remote.pull("d", null, 1) }.exceptionOrNull())
        }
    }

    @Test fun replaceSuppressesEveryAutomaticEntryPointAndSurvivesRestart() = runBlocking {
        phone.sync()
        phone.queueRepoAdd(url, platform, onlyIfMissing = true)
        phone.suppressAutomaticExtensionUploads()
        val restarted = engine(SqliteSyncStore(db.database))
        val auto = SyncEdit.PutRepo(id, true, android = AndroidRepoTarget(url), onlyIfMissing = true)
        assertNull(restarted.queueRepoAdd(url, platform, onlyIfMissing = true))
        assertNull(restarted.queueSourceInstall(pkg, official, onlyIfMissing = true))
        assertNull(db.transaction { queue(auto, wall) })
        assertTrue(runCatching { restarted.queue(auto) }.isFailure)
        assertEquals(0, restarted.queueChunked(listOf(auto)))
        db.transaction { enqueue(auto, Hlc(now, 0, checkNotNull(state()).deviceId), null) }
        restarted.sync()
        assertTrue(service.live().isEmpty())
        assertTrue(db.state!!.extensionsSeedSuppressed)
        assertNotNull(restarted.queueRepoAdd(url, platform))
    }

    @Test fun replaceRetiresFrozenAutomaticRequestsAndPreservesEveryReaderStamp() = runBlocking {
        phone.sync()
        phone.queueRepoAdd(url, platform, onlyIfMissing = true)
        val reader = phone.queueSourceInstall(pkg, official)!!
        service.failPushes += RemoteFailure.UNAVAILABLE
        phone.sync()
        val old = service.pushes.single()
        assertEquals(2, old.edits.size)
        val restarted = engine(SqliteSyncStore(db.database))
        restarted.suppressAutomaticExtensionUploads()
        assertEquals(reader, db.outbox.values.single())
        restarted.queueRepoAdd(desktop, ExtensionPlatform.DESKTOP)
        restarted.sync()
        val sent = service.pushes.last()
        assertNotEquals(old.token, sent.token)
        assertEquals(reader.hlc, sent.edits.first().hlc)
        assertTrue(sent.edits.none { it.edit.isAutomaticExtensionWrite })
        assertTrue(db.outbox.isEmpty())
    }

    @Test fun replaceDuringAutomaticDispatchDrainsBeforeAnExplicitAction() = runBlocking {
        phone.sync()
        phone.queueRepoAdd(url, platform, onlyIfMissing = true)
        service.beforePush = {
            service.beforePush = null
            runBlocking { phone.suppressAutomaticExtensionUploads() }
        }
        phone.sync()
        assertTrue(db.outbox.isEmpty())
        assertTrue(db.state!!.extensionsSeedSuppressed)
        phone.queueSourceInstall(pkg, official)
        phone.sync()
        assertTrue(db.outbox.isEmpty())
        assertTrue(service.pushes.last().edits.single().edit is SyncEdit.PutSource)
    }

    @Test fun interruptedOffResetsEvenSuppressionAlone() = runBlocking {
        phone.sync()
        phone.suppressAutomaticExtensionUploads()
        assertFalse(db.state!!.extensionsActive)
        enabled = false
        val reopened = engine(SqliteSyncStore(db.database))
        reopened.fetch()
        assertFalse(db.state!!.extensionsSeedSuppressed)
        enabled = true
        reopened.onExtensionsSwitchChanged(true)
        assertTrue(reopened.seedExtensionsAfterPull(local, apps).completed)
        assertEquals(2, service.live().size)
    }

    @Test fun omittedAddedOnReaderRepoIsALiveParentForFirstUpload() = runBlocking {
        phone.sync()
        phone.queue(SyncEdit.PutRepo(id, added = null, android = AndroidRepoTarget(url), onlyIfMissing = false))
        assertEquals(1, phone.seedExtensionsAfterPull(local, apps).queued)
        assertEquals(2, service.live().size)
    }

    @Test fun transientRetryCannotFreezeForDaysAfterWallClockCorrection() = runBlocking {
        phone.sync()
        wall += 2 * 86_400_000L
        phone.queueRepoAdd(url, platform)
        service.failPushes += RemoteFailure.UNAVAILABLE
        assertEquals(wall + 5_000L, phone.sync().extensionRetryAtMillis)
        val frozen = service.pushes.single()
        wall = now
        val restarted = engine(SqliteSyncStore(db.database))
        assertNull(restarted.fetch()!!.extensionRetryAtMillis)
        assertTrue(restarted.hasPending())
        restarted.sync()
        assertEquals(frozen, service.pushes[1])
        assertTrue(db.outbox.isEmpty())
    }

    @Test fun readerInterruptsLocalBackoffButRespectsServerHoldAcrossRestart() = runBlocking {
        phone.sync()
        phone.queueRepoAdd(url, platform)
        service.failPushes += RemoteFailure.UNAVAILABLE
        phone.sync()
        phone.queueSourceInstall(pkg, official)
        assertTrue(phone.hasPending())
        phone.sync()
        assertTrue(db.outbox.isEmpty())

        val remote = object : SyncRemote by service.remote {
            override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>): PushResponse =
                throw SyncRemoteException(RemoteFailure.UNAVAILABLE, retryAfterSeconds = 60)
            override suspend fun push(
                deviceId: String, clientToken: String, edits: List<StampedEdit>, hiddenLock: StampedHiddenLock?,
                cursor: String?, chapterMarks: ChapterMarks?,
            ): PushResponse = push(deviceId, clientToken, edits)
        }
        phone.queueRepoRemove(url)
        assertEquals(wall + 60_000, engine(remote = remote).sync().extensionRetryAtMillis)
        val resumed = engine(SqliteSyncStore(db.database))
        resumed.queueSourceUninstall(pkg)
        assertFalse(resumed.hasPending())
        wall -= 7_200_000
        assertEquals(wall + 60_000, resumed.sync().extensionRetryAtMillis)
        wall += 60_000
        resumed.sync()
        assertTrue(db.outbox.isEmpty())
    }

    @Test fun liveRecordsRetireLimitNoticesAndAllowMissingSlotFills() = runBlocking {
        phone.sync()
        service.maxRepos = 0
        service.maxSources = 0
        val pc = listOf(LocalExtensionRepo(desktop, "Repo", ExtensionPlatform.DESKTOP))
        phone.seedExtensionsAfterPull(pc, listOf(LocalInstalledExtension(pkg, official)))
        assertEquals(2, db.transaction { extensionLimitRefusals() }.size)
        service.maxRepos = 50
        service.maxSources = 500
        other.sync()
        other.queueRepoAdd(url, platform)
        other.queueSourceInstall(pkg, official)
        other.sync()
        phone.fetch()
        val resumed = engine(SqliteSyncStore(db.database))
        assertTrue(db.transaction { extensionLimitRefusals() }.isEmpty())
        assertEquals(1, resumed.fillMissingPlatformSlots(pc))
        resumed.sync()
        assertEquals(desktop, service.storedRepo(id)!!.desktop!!.indexUrl)
        assertEquals(0, resumed.fillMissingPlatformSlots(pc))
    }

    @Test fun delayedLimitReceiptCannotReinstateANoticeAfterALivePull() = runBlocking {
        phone.sync()
        service.maxRepos = 0
        service.loseNextPushAnswer = true
        val pc = listOf(LocalExtensionRepo(desktop, "Repo", ExtensionPlatform.DESKTOP))
        phone.seedExtensionsAfterPull(pc, emptyList())
        assertNotNull(db.outbox.values.single().batch)
        service.maxRepos = 50
        other.sync()
        other.queueRepoAdd(url, platform)
        other.sync()
        phone.fetch()
        wall += 5_001
        val resumed = engine(SqliteSyncStore(db.database))
        assertTrue(resumed.sync().extensionLimitRefusals.isEmpty())
        assertTrue(db.transaction { extensionLimitRefusals() }.isEmpty())
        assertEquals(1, resumed.fillMissingPlatformSlots(pc))
    }

    @Test fun clockProbeAfterAResetUsesFreshTimeWithoutAStaleCursor() = runBlocking {
        phone.sync()
        wall += 600_000
        phone.queueRepoAdd(url, platform)
        service.loseNextPushAnswer = true
        phone.sync()
        service.reset()
        wall += 6_000
        val probes = mutableListOf<String?>()
        val remote = object : SyncRemote by service.remote {
            override suspend fun pull(deviceId: String, cursor: String?, limit: Int): PullResponse {
                if (limit == 1) probes += cursor
                return service.remote.pull(deviceId, cursor, limit)
            }
        }
        val resumed = engine(SqliteSyncStore(db.database), remote)
        assertNull(resumed.sync().extensionFailure)
        assertEquals(listOf<String?>(null), probes)
        assertTrue(db.outbox.isEmpty())
    }

    @Test fun seedAndSlotFillRejectInvalidOrConflictingAliasesInEitherOrder() = runBlocking {
        val unsigned = LocalExtensionRepo(desktop, "Repo", ExtensionPlatform.DESKTOP)
        val alias = "https://REPO.example.org:443/jar-index.json"
        val key = SyncRepoUrls.encodeDesktopPublicKey(ByteArray(32))
        for (pin in listOf("broken", key)) {
            val pinned = unsigned.copy(indexUrl = alias, publicKey = pin)
            for (rows in listOf(listOf(pinned, unsigned), listOf(unsigned, pinned))) {
                val pc = engine(MemorySyncStore())
                pc.sync()
                assertEquals(0, pc.seedExtensionsAfterPull(rows, apps, pushNow = false).queued)
                assertFalse(pc.hasPending())
            }
        }
        phone.sync()
        phone.queueRepoAdd(url, platform)
        phone.sync()
        for (pin in listOf("broken", key)) {
            val pinned = unsigned.copy(indexUrl = alias, publicKey = pin)
            assertEquals(0, phone.fillMissingPlatformSlots(listOf(unsigned, pinned)))
            assertEquals(0, phone.fillMissingPlatformSlots(listOf(pinned, unsigned)))
        }
        assertEquals(1, phone.fillMissingPlatformSlots(listOf(unsigned, unsigned.copy(indexUrl = alias))))
    }

    @Test fun emptyPullAndCursorOnlyPushHaveDistinctReports() = runBlocking {
        val empty = phone.sync()
        assertEquals(0, empty.pulled)
        assertTrue(empty.completedPull)
        phone.queueRepoAdd(url, platform)
        val skipped = phone.sync()
        assertEquals(0, skipped.pulled)
        assertFalse(skipped.completedPull)
        assertTrue(phone.fetch()!!.completedPull)
    }

    @Test fun mixedFrozenTokensFinishAutomaticSeedAndParkOnlyReaderEdits() = runBlocking {
        phone.sync()
        phone.seedExtensionsAfterPull(local, emptyList(), pushNow = false)
        phone.queueSourceInstall(pkg, official)
        db.transaction { queuedExtensions(0, 10).forEach { replace(it.copy(batch = "token-" + it.position)) } }
        val report = phone.sync()
        assertEquals(1, report.extensionRejected)
        assertEquals(Rejection.INVALID, db.outbox.values.single().rejection)
        assertTrue(db.state!!.extensionsSeeded)
        assertEquals(1, db.transaction { extensionAnswers() }.size)
        assertTrue(service.pushes.isEmpty())
    }

    @Test fun httpOwnerCheckRunsOncePerSendIncludingForcedRefresh() = runBlocking {
        enabled = false
        var reads = 0
        var sends = 0
        val sql = object : SyncSqlDatabase by db.database {
            override suspend fun <T> read(block: (SyncSql) -> T): T {
                reads++
                return db.database.read(block)
            }
        }
        val remote = HttpSyncRemote.withRefresh("https://sync.example.org", { "token" }, SyncTransport { request ->
            sends++
            when {
                sends == 1 -> SyncHttpResponse(401, "{}")
                request.method == "PUT" -> SyncHttpResponse(200, "{}")
                else -> SyncHttpResponse(200,
                    """{"changes":[],"cursor":"c1.1.0","upToDate":true,"serverTime":"2026-12-25T00:00:00Z"}""",
                )
            }
        })
        engine(SqlSyncStore(sql), remote).sync()
        assertEquals(3, sends)
        assertEquals(sends, reads)
    }

    @Test fun corruptOptionalCacheDoesNotBlockLibrarySweepWithAMirror() = runBlocking {
        phone.sync()
        val stamp = Hlc(now, 0, "device")
        db.transaction {
            put(SyncRecord.Repo(id, true, android = AndroidRepoTarget(url), seq = 1, hlc = stamp), 0)
            put(SyncRecord.Source(sourceId, pkg, true, 2, stamp, id), 0)
            saveState(state()!!.copy(cursor = null, fullResync = true, generation = 1))
        }
        db.database.transaction {
            it.execute("UPDATE sync_repos SET hlc = 'broken'")
            it.execute("UPDATE sync_sources SET hlc = 'broken'")
        }
        assertEquals(0, phone.fillMissingPlatformSlots(local))
        assertFalse(db.records.values.filterIsInstance<SyncRecord.Repo>().single().added)
        assertFalse(db.records.values.filterIsInstance<SyncRecord.Source>().single().installed)
        val mirror = object : SyncMirror {
            override suspend fun collect(sql: SyncSql, sync: SyncTransaction) = Unit
            override suspend fun stored(sql: SyncSql, sync: SyncTransaction, record: SyncRecord) = Unit
            override suspend fun removed(sql: SyncSql, sync: SyncTransaction, record: SyncRecord) = Unit
            override suspend fun settle(sql: SyncSql) = Unit
        }
        enabled = false
        val restarted = engine(SqlSyncStore(db.database, mirror))
        restarted.queue(category)
        restarted.sync()
        assertEquals(setOf(category.target), db.records.keys)
    }

    @Test fun partialSeedRemembersLimitsThroughRestartAndForcedScan() = runBlocking {
        phone.sync()
        service.maxRepos = 0
        service.failPush = 2
        val repos = List(41) { LocalExtensionRepo("https://r$it.example.org/index.json", "R", platform) }
        val first = phone.seedExtensionsAfterPull(repos, emptyList())
        assertFalse(first.completed)
        assertEquals(40, db.transaction { extensionLimitRefusals() }.size)
        val frozen = service.pushes.last()
        service.maxRepos = 50
        service.reset()
        wall += 6_000
        val restarted = engine(SqliteSyncStore(db.database))
        restarted.fetch()
        val resumed = restarted.seedExtensionsAfterPull(repos, emptyList())
        assertTrue(resumed.completed)
        assertEquals(0, resumed.queued)
        assertEquals(listOf(40, 1, 1), service.pushes.map { it.edits.size })
        assertEquals(frozen, service.pushes.last())
        assertEquals(1, service.live().size)
        assertEquals(40, db.transaction { extensionLimitRefusals() }.size)
    }

    @Test fun cancelUnsentAutomaticChildOnRemovalButKeepItBehindAReadd() = runBlocking {
        phone.sync()
        phone.queueRepoAdd(url, platform)
        phone.sync()
        phone.seedExtensionsAfterPull(local, apps, pushNow = false)
        phone.queueRepoRemove(url)
        phone.sync()
        assertNull(service.storedSource(sourceId))
        phone.onExtensionsSwitchChanged(false)
        phone.onExtensionsSwitchChanged(true)
        phone.queueRepoAdd(url, platform)
        phone.sync()
        phone.queueRepoRemove(url)
        phone.queueRepoAdd(url, platform)
        assertTrue(phone.seedExtensionsAfterPull(local, apps).completed)
        assertTrue(service.storedSource(sourceId)!!.installed)
    }

    @Test fun replayedRemovalDoesNotUndoANewerPulledParentBeforeTheNextPull() = runBlocking {
        other.sync()
        other.queueRepoAdd(url, platform)
        other.sync()
        phone.sync()
        wall += 1_000
        phone.queueRepoRemove(url)
        service.loseNextPushAnswer = true
        phone.sync()
        other.fetch()
        wall += 1_000
        other.queueRepoAdd(url, platform)
        other.sync()
        phone.fetch()
        val newer = db.records.getValue(RecordRef(RecordKind.REPO, id))
        phone.seedExtensionsAfterPull(local, apps, pushNow = false)
        wall += 5_000
        var observed: SyncRecord? = null
        var attempts = 0
        service.beforePush = {
            if (++attempts == 2) observed = db.records[newer.ref]
        }
        engine(SqliteSyncStore(db.database)).sync()
        assertEquals(newer, observed)
        assertTrue(service.storedSource(sourceId)!!.installed)
        assertTrue(db.state!!.extensionsSeeded)
    }

    @Test fun damagedExtensionRowsDoNotBlockLibraryOrChangeAFrozenBody() = runBlocking {
        phone.sync()
        phone.queueRepoAdd(url, platform)
        phone.queueSourceInstall(pkg, official)
        service.failPushes += RemoteFailure.UNAVAILABLE
        phone.sync()
        val token = db.outbox.values.first().batch!!
        db.database.transaction {
            it.execute("UPDATE sync_extension_outbox SET edit = '{' WHERE kind = 'REPO'")
            it.execute("UPDATE sync_state SET extensionsAccepted = 'damaged'")
        }
        wall += 5_000
        phone.queue(category)
        val incoming = category.copy(categoryId = "cat_incoming")
        other.sync()
        other.queue(incoming)
        other.sync()
        phone.sync()
        assertTrue(category.target in service.live())
        assertTrue(incoming.target in db.records)
        assertEquals(1, service.pushes.count { it.token == token })
        assertEquals(2L, db.database.transaction { sql ->
            sql.query("SELECT count(*) FROM sync_extension_outbox WHERE damaged = 1") { it.long(0)!! }.single()
        })
    }

    @Test fun libraryActionAfterFreezeButBeforeDispatchStillRunsFirst() = runBlocking {
        lateinit var engine: SyncEngine
        var token: String? = null
        val store = object : SyncStore by db {
            override suspend fun <T> transaction(block: suspend SyncTransaction.() -> T): T {
                val result = db.transaction(block)
                if (token == null) {
                    db.outbox.values.firstOrNull { it.edit.isExtensionEdit && it.batch != null }?.let {
                        token = it.batch
                        engine.queue(category)
                    }
                }
                return result
            }
        }
        engine = this@ExtensionRecoveryTest.engine(store)
        engine.sync()
        engine.queueRepoAdd(url, platform)
        engine.sync()
        assertEquals(category, service.pushes.first().edits.single().edit)
        assertNotNull(token)
        assertEquals(token, service.pushes.last().token)
        assertTrue(db.outbox.isEmpty())
    }

    @Test fun aStalledExtensionRequestYieldsToANewLibraryAction() = runBlocking {
        val started = CompletableDeferred<String>()
        val remote = object : SyncRemote by service.remote {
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
                if (edits.first().edit.isExtensionEdit && started.complete(clientToken)) awaitCancellation()
                return service.remote.push(deviceId, clientToken, edits, hiddenLock, cursor, chapterMarks)
            }
        }
        val engine = engine(remote = remote)
        engine.sync()
        engine.queueRepoAdd(url, platform)
        withTimeout(10_000) {
            val running = async { engine.sync() }
            val token = started.await()
            engine.queue(category)
            running.await()
            assertEquals(category, service.pushes.first().edits.single().edit)
            assertEquals(token, service.pushes.last().token)
        }
        assertTrue(db.outbox.isEmpty())
    }

    @Test fun firstExtensionSelectionYieldsToLibraryAndFailureNeverHoldsAnotherPush() = runBlocking {
        var armed = false
        var pending = false
        val store = object : SyncStore by db {
            override suspend fun <T> transaction(block: suspend SyncTransaction.() -> T): T = db.transaction {
                if (pending) {
                    pending = false
                    queue(category, wall)
                }
                val delegate = this
                block(object : SyncTransaction by delegate {
                    override suspend fun sendable(limit: Int): List<QueuedEdit> {
                        val batch = delegate.sendable(limit)
                        if (batch.isEmpty() && armed) {
                            armed = false
                            pending = true
                        }
                        return batch
                    }
                })
            }
        }
        val engine = engine(store)
        engine.sync()
        engine.queueRepoAdd(url, platform)
        armed = true
        val later = category.copy(categoryId = "cat_later")
        service.beforePush = {
            if (service.pushes.lastOrNull()?.edits?.first()?.edit == category) {
                service.beforePush = null
                service.failPushes += RemoteFailure.UNAVAILABLE
                runBlocking { engine.queue(later) }
            }
        }
        val result = engine.sync()
        assertEquals(RemoteFailure.UNAVAILABLE, result.extensionFailure)
        assertEquals(listOf(category.target, RecordRef(RecordKind.REPO, id), later.target),
            service.pushes.map { it.edits.single().edit.target })
        assertNotNull(db.outbox.values.single().batch)
        assertEquals(0, result.rejected)
    }

    @Test fun unnamedInvalidAtTheEndDoesNotRestartIsolationEveryRound() = runBlocking {
        phone.sync()
        repeat(41) { phone.queueSourceInstall("org.example.waiting$it", url) }
        service.unreadable = { it is SyncEdit.PutRepo && it.name == "bad" }
        repeat(50) { i -> phone.queueRepoAdd("https://r$i.example.org/index.json", platform, if (i == 39) "bad" else "ok") }
        var parked = 0
        repeat(2) {
            val report = engine(SqliteSyncStore(db.database)).sync()
            assertEquals(0, report.rejected)
            parked += report.extensionRejected
        }
        assertEquals(1, parked)
        assertEquals(49, service.live().size)
        assertTrue("pushes = ${service.pushes.size}", service.pushes.size <= 12)
    }

    @Test fun disabledAndSuppressedSeedsDoNotScheduleAnotherPull() = runBlocking {
        phone.queueChunked(emptyList())
        phone.seedExtensionsAfterPull(local, apps)
        assertEquals(0, service.pulls)
        phone.sync()
        service.features = SyncFeatures()
        phone.fetch()
        val pulls = service.pulls
        repeat(2) { assertNull(phone.seedExtensionsAfterPull(local, apps).report) }
        phone.suppressAutomaticExtensionUploads()
        assertNull(phone.seedExtensionsAfterPull(local, apps).report)
        assertEquals(pulls, service.pulls)
    }
    @Test fun restartAfterSavingOffBeforeTheCallbackDiscardsWaitingWork() = runBlocking {
        phone.sync()
        phone.queueRepoAdd(url, platform)
        enabled = false
        val reopened = engine(SqliteSyncStore(db.database))
        reopened.fetch()
        assertTrue(db.outbox.isEmpty())
        enabled = true
        reopened.onExtensionsSwitchChanged(true)
        reopened.sync()
        assertTrue(service.live().isEmpty())
    }

    @Test fun offDoesNotReadExtensionStateOrRescanTheLibraryPerPage() = runBlocking {
        enabled = false
        var reads = 0
        var pages = 0
        val store = object : SyncStore by db {
            override suspend fun <T> transaction(block: suspend SyncTransaction.() -> T): T = db.transaction {
                val delegate = this
                block(object : SyncTransaction by delegate {
                    override suspend fun queued(after: Long, limit: Int): List<QueuedEdit> =
                        delegate.queued(after, limit).also { reads += it.size }
                    override suspend fun storedRepos(): List<SyncRecord.Repo> = error("Read repository cache while off")
                    override suspend fun queuedExtensions(after: Long, limit: Int): List<QueuedEdit> = error("Read optional queue while off")
                    override suspend fun extensionAttempt(): ExtensionAttempt = error("Read optional retry while off")
                })
            }
        }
        val remote = object : SyncRemote by service.remote {
            override suspend fun pull(deviceId: String, cursor: String?, limit: Int): PullResponse {
                pages++
                return PullResponse(changes = emptyList(), cursor = "c1.1.$pages", upToDate = pages == 4, serverTime = now)
            }
        }
        val engine = engine(store, remote)
        val edits = sequence {
            repeat(600) {
                if (it == 201) assertEquals(200, db.outbox.size)
                yield(category.copy(categoryId = "cat_$it"))
            }
        }
        engine.queueChunked(edits.asIterable(), 200)
        engine.fetch()
        assertEquals(4, pages)
        assertTrue("Read $reads library rows", reads <= 600)
    }

    private class Crash : RuntimeException()

    @Test fun everyFirstUploadCommitCanBeTheLastBeforeRestart() = runBlocking {
        val cap = "https://cap.example.org/index.json"
        val repos = local + LocalExtensionRepo(cap, "Cap", platform)
        val target = RecordRef(RecordKind.REPO, (SyncRepoUrls.classify(cap) as SyncRepoUrl.Eligible).repoId)
        for (fetchFirst in listOf(false, true)) {
            var completed = false
            for (cut in 1..100) {
                var commits = 0
                val store = SqliteSyncStore()
                val account = FakeSyncService { now }.apply {
                    features = SyncFeatures(extensions = true)
                    maxRepos = 1
                }
                val crashable = object : SyncStore by store {
                    override suspend fun <T> transaction(block: suspend SyncTransaction.() -> T): T {
                        val result = store.transaction(block)
                        if (++commits == cut) throw Crash()
                        return result
                    }
                }
                val first = engine(crashable, account.remote)
                try {
                    first.sync()
                    first.seedExtensionsAfterPull(repos, apps)
                    completed = true
                    break
                } catch (_: Crash) {
                    // Recreate both the engine and SQL adapter, keeping only committed state.
                }
                val reopened = SqliteSyncStore(store.database)
                val next = engine(reopened, account.remote)
                if (fetchFirst) next.fetch() else next.sync()
                next.seedExtensionsAfterPull(repos, apps)
                next.sync()
                val tokens = account.pushes.filter { batch -> batch.edits.any { it.edit.target == target } }.map { it.token }
                val context = "cut $cut, fetchFirst $fetchFirst"
                assertEquals(context, 1, tokens.distinct().size)
                assertEquals(context, 1, reopened.transaction { extensionLimitRefusals() }.size)
                assertTrue(context, reopened.outbox.isEmpty() && reopened.state!!.extensionsSeeded)
                assertTrue(context, account.storedSource(sourceId)?.installed == true)
            }
            assertTrue(completed)
        }
    }

    @Test fun legacyRepoAndSourceTombstonesSurviveRestartAndPreventAFirstUpload() = runBlocking {
        val hlc = """{"wallMillis":$now,"counter":0,"deviceId":"other"}"""
        val deletions = """
            {"tombstone":{"kind":"repo","id":"$id","seq":3,"hlc":$hlc}},
            {"tombstone":{"kind":"source","id":"$sourceId","seq":4,"hlc":$hlc}}
        """
        val live = """
            {"repo":{"repoId":"$id","added":true,"android":{"indexUrl":"$url"},"seq":1,"hlc":$hlc}},
            {"source":{"sourceId":"$sourceId","packageName":"$pkg","repoId":"official","installed":true,"seq":2,"hlc":$hlc}}
        """
        val pages = ArrayDeque(listOf(live to 2, deletions to 4, "" to 4))
        val transport = SyncTransport { request ->
            when (request.method) {
                "PUT" -> SyncHttpResponse(200, "{}")
                "GET" -> {
                    val (rows, seq) = pages.removeFirst()
                    SyncHttpResponse(200, """{"changes":[$rows],"cursor":"c1.1.$seq","upToDate":true,
                        "serverTime":"2026-12-25T00:00:00Z","features":{"extensions":true}}""")
                }
                else -> error("An undone record must not be sent automatically")
            }
        }
        val remote = HttpSyncRemote("https://sync.example.org", { "token" }, transport)
        val first = engine(remote = remote)
        first.fetch()
        assertEquals(2, db.records.size)
        first.fetch()
        first.onExtensionsSwitchChanged(false)
        first.onExtensionsSwitchChanged(true)
        val resumed = engine(SqliteSyncStore(db.database), remote)
        resumed.fetch()
        db.transaction {
            assertTrue(stored(RecordRef(RecordKind.REPO, id))?.record is SyncRecord.Deleted)
            assertTrue(stored(RecordRef(RecordKind.SOURCE, sourceId))?.record is SyncRecord.Deleted)
            val plan = ExtensionSyncReconciler.plan(
                platform, true, false, storedRepos(), storedSources(), listOf(ReconcilerLocalRepo(official)), emptySet(),
            )
            assertTrue(plan.isEmpty)
        }
        assertTrue(db.records.isEmpty())
        val result = resumed.seedExtensionsAfterPull(local, listOf(LocalInstalledExtension(pkg, official)))
        assertTrue(result.completed)
        assertEquals(0, result.queued)
        assertEquals(0, resumed.fillMissingPlatformSlots(local))
        assertFalse(resumed.hasPending())
        assertTrue(db.outbox.isEmpty())
        // An explicit reader action still has to work.
        assertNotNull(resumed.queueRepoAdd(url, platform))
        assertNotNull(resumed.queueSourceInstall(pkg, official))
    }

    @Test fun undoBetweenSeedAndSendDropsOnlyUnsentAutomaticWrites() = runBlocking {
        for (plain in listOf(false, true)) {
            db.clear()
            val current = engine()
            current.sync()
            val installed = listOf(LocalInstalledExtension(pkg, official), LocalInstalledExtension("org.example.child", url))
            assertEquals(3, current.seedExtensionsAfterPull(local, installed, pushNow = false).queued)
            val stamp = Hlc(now, 2, "other")
            val records = listOf(
                SyncRecord.Repo(id, false, seq = 1, hlc = stamp),
                SyncRecord.Source(sourceId, pkg, false, 2, stamp),
            )
            db.transaction {
                for (row in records) put(if (plain) SyncRecord.Deleted(row.ref, row.seq, stamp) else row, state()!!.generation)
            }
            current.sync()
            assertTrue(service.pushes.isEmpty())
            assertTrue(db.state!!.extensionsSeeded)
            assertTrue(db.outbox.isEmpty())
        }
    }

    @Test fun disconnectedDeviceStopsAfterOneRefreshAndSameOwnerResumesTheFrozenPush() = runBlocking {
        var disconnected = true
        var refreshes = 0
        var pulls = 0
        val posts = mutableListOf<String>()
        val stamp = """{"wallMillis":$now,"counter":1,"deviceId":"other"}"""
        val row = """{"repo":{"repoId":"$id","added":true,"android":{"indexUrl":"$url"},"seq":1,"hlc":$stamp}}"""
        val common = """"features":{"extensions":true},"serverTime":"2026-12-25T00:00:00Z""""
        val transport = SyncTransport { request ->
            when (request.method) {
                "PUT" -> SyncHttpResponse(200, "{}")
                "GET" -> {
                    pulls++
                    val changes = if (disconnected) "" else row
                    val seq = if (disconnected) 0 else 1
                    SyncHttpResponse(200, """{"changes":[$changes],"cursor":"c1.1.$seq","upToDate":true,$common}""")
                }
                else -> {
                    posts += checkNotNull(request.body)
                    if (disconnected) SyncHttpResponse(403, """{"__type":"AccessDeniedException","reason":"unauthenticated"}""")
                    else SyncHttpResponse(200, """{"results":[{"applied":{"record":$row}}],$common}""")
                }
            }
        }
        val remote = HttpSyncRemote.withRefresh("https://sync.example.org", { forced ->
            if (forced) refreshes++
            if (disconnected) "old" else "current"
        }, transport)
        val initial = engine(remote = remote)
        initial.sync()
        val before = pulls
        initial.queueRepoAdd(url, platform)
        val failure = runCatching { initial.sync() }.exceptionOrNull()
        assertEquals(RemoteFailure.SIGNED_OUT, (failure as SyncRemoteException).failure)
        assertEquals(1, refreshes)
        assertEquals(2, posts.size)
        assertEquals(before, pulls)
        val frozen = db.outbox.values.single()
        assertNotNull(frozen.batch)
        assertNull(frozen.rejection)
        assertEquals(0L, db.transaction { extensionAttempt().retryAtMillis })

        // Stopping the runner while reauthenticating keeps the store of the same owner.
        initial.invalidateExtensionSession(dropEdits = false)
        disconnected = false
        val signedIn = engine(SqliteSyncStore(db.database), remote)
        signedIn.sync()
        assertEquals(3, posts.size)
        assertEquals(1, posts.distinct().size)
        assertEquals(1, refreshes)
        assertTrue(db.outbox.isEmpty())
        assertTrue((db.records[frozen.edit.target] as SyncRecord.Repo).added)
    }

    @Test fun pausedAccountOnExtensionPushHaltsKeepsFrozenPushAndResendsExactBatch() = runBlocking {
        var paused = true
        var pulls = 0
        val posts = mutableListOf<String>()
        val stamp = """{"wallMillis":$now,"counter":1,"deviceId":"other"}"""
        val row = """{"repo":{"repoId":"$id","added":true,"android":{"indexUrl":"$url"},"seq":1,"hlc":$stamp}}"""
        val common = """"features":{"extensions":true},"serverTime":"2026-12-25T00:00:00Z""""
        val transport = SyncTransport { request ->
            when (request.method) {
                "PUT" -> SyncHttpResponse(200, "{}")
                "GET" -> {
                    if (request.url.endsWith("/v1/account")) return@SyncTransport SyncHttpResponse(402, """{"quotaCode":"devices"}""")
                    pulls++
                    val changes = if (paused) "" else row
                    val seq = if (paused) 0 else 1
                    SyncHttpResponse(200, """{"changes":[$changes],"cursor":"c1.1.$seq","upToDate":true,$common}""")
                }
                else -> {
                    posts += checkNotNull(request.body)
                    if (paused) {
                        SyncHttpResponse(
                            402,
                            """{"__type":"ServiceQuotaExceededException","quotaCode":"devices","message":"paused"}""",
                        )
                    } else {
                        SyncHttpResponse(200, """{"results":[{"applied":{"record":$row}}],$common}""")
                    }
                }
            }
        }
        val remote = HttpSyncRemote.withRefresh("https://sync.example.org", { "current" }, transport)
        val initial = engine(remote = remote)
        initial.sync()
        val before = pulls
        initial.queueRepoAdd(url, platform)
        val failure = runCatching { initial.sync() }.exceptionOrNull() as SyncRemoteException
        assertEquals(RemoteFailure.QUOTA_EXCEEDED, failure.failure)
        assertEquals("devices", failure.quotaCode)
        assertEquals(SyncPause.UNKNOWN, failure.pause)
        assertEquals(1, posts.size)
        assertEquals(before, pulls)
        val frozen = db.outbox.values.single()
        assertNotNull(frozen.batch)
        assertNull(frozen.rejection)
        assertEquals(0L, db.transaction { extensionAttempt().retryAtMillis })

        paused = false
        val resumed = engine(SqliteSyncStore(db.database), remote)
        resumed.sync()
        assertEquals(2, posts.size)
        assertEquals(1, posts.distinct().size)
        assertTrue(db.outbox.isEmpty())
        assertTrue((db.records[frozen.edit.target] as SyncRecord.Repo).added)
    }

    @Test fun aPendingLibraryReconciliationFinishesBeforeAnExtensionUpload() = runBlocking {
        phone.sync()
        db.transaction {
            addPendingReconcile(listOf(PendingReconcileChapter("chapter", "novel", "/local")))
        }
        phone.queueRepoAdd(url, platform)
        var reconcilePendingAtPush: Boolean? = null
        service.beforePush = {
            reconcilePendingAtPush = runBlocking { db.transaction { hasPendingReconcile() } }
        }
        phone.sync()
        assertEquals(false, reconcilePendingAtPush)
        assertTrue(db.outbox.isEmpty())
    }
}
