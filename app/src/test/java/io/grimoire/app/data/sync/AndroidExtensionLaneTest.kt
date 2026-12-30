package io.grimoire.app.data.sync

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import io.grimoire.app.auth.account.AccountInfo
import io.grimoire.app.auth.account.AccountState
import io.grimoire.app.auth.account.AccountSyncState
import io.grimoire.app.data.local.entity.RepoEntity
import io.grimoire.app.data.preferences.ExtensionChoices
import io.grimoire.app.data.preferences.ExtensionSyncPreferences
import io.grimoire.app.extension.InstallSelection
import io.grimoire.app.extension.StagedExtension
import io.grimoire.app.extension.repo.RemoteExtension
import io.grimoire.app.ui.screen.extensions.DismissedOffer
import io.grimoire.app.ui.screen.extensions.ExtensionOfferAccess
import io.grimoire.app.ui.screen.extensions.ExtensionSyncState
import io.grimoire.app.ui.screen.extensions.OfferAccess
import io.grimoire.app.ui.screen.extensions.observeExtensionOffers
import io.grimoire.app.ui.screen.extensions.projectOffers
import io.grimoire.reading.sync.*
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.util.Random

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class AndroidExtensionLaneTest {
    private val remote = StandInRemote()
    private val install = LibraryInstall(remote, Random(1), Random(2))
    private val db = install.database
    private val url = "https://books.example.org/a/index.json"
    private val repo = RepoEntity(1, "Books", url)
    private val id = (SyncRepoUrls.classify(url) as SyncRepoUrl.Eligible).repoId
    private val pkg = "io.grimoire.extension.en.sample"
    private val saved = object : DataStore<Preferences> {
        override val data = MutableStateFlow(emptyPreferences())
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences) =
            transform(data.value).also { data.value = it }
    }
    private val prefs = ExtensionSyncPreferences(saved)
    private val inventory = object : ExtensionInventory {
        override suspend fun repositories() = listOf(repo)
        override suspend fun installed() = listOf(LocalInstalledExtension(pkg, url))
        override fun absent(pkg: String) = true
        override fun matches(pkg: String, version: Long, signer: String) = false
    }
    private var cancelled = 0
    private var wakes = 0
    private val approved = mutableSetOf<Pair<String, String>>()
    private val lane = AndroidExtensionLane(db, prefs, { inventory }, { address, key -> approved += address to key }) { cancelled++; it.job.cancel() }
    private val store = SqlSyncStore(db)
    private fun engine(extensionFeature: Boolean = false) = SyncEngine(
        "owner", SyncDevice(SyncDevice.Platform.ANDROID, "1.0"), store,
        object : SyncRemote by remote {
            override suspend fun pull(deviceId: String, cursor: String?, limit: Int) =
                remote.pull(deviceId, cursor, limit).copy(features = SyncFeatures(extensions = extensionFeature))
        }, extensionsEnabled = { lane.enabled },
    )

    private fun TestScope.runner(remoteFor: (SyncSession) -> SyncRemote = { remote }) = SyncRunner(
        db, backgroundScope, SyncDevice(SyncDevice.Platform.ANDROID, "1.0"), remoteFor,
        extensionLane = lane, extensionsEnabled = { lane.enabled },
    )

    private val connection = SyncConnection(SyncSession("owner", "http://127.0.0.1:1") { "token" })

    private fun staged(version: Int = 1, origin: RepoEntity = repo): StagedExtension {
        val entry = RemoteExtension("Books", pkg, "en", "https://books.example.org", version, "$version",
            "books.apk", "https://books.example.org/books.apk")
        return StagedExtension(InstallSelection(entry, origin, false, true), java.io.File("unused"), "", "key")
    }

    @Test fun showAgainDoesNotTakeBackARemovalThatCameInBetween() = runBlocking {
        lane.open("owner", engine(), false) {}
        val owner = lane.state.value!!.owner
        lane.dismiss(owner, setOf(source))
        val old = dismissedOffers(listOf(repo)).dismissed.single()
        // Between the list on the screen and the tap.
        lane.removed(lane.capture(), pkg)
        lane.restore(owner, setOf(old.token))
        assertTrue(source in prefs.choices.first().dismissed)
        assertTrue(dismissedOffers(listOf(repo)).offers.isEmpty())
    }

    @Test fun aDismissedOfferIsListedOnlyWhileShowAgainWouldShowIt() = runBlocking {
        lane.open("owner", engine(), false) {}
        val owner = lane.state.value!!.owner
        lane.dismiss(owner, setOf(source))
        fun project(catalog: List<RemoteExtension>?) = projectOffers(
            lane.state.value!!.copy(cloud = ExtensionCloud(listOf(books), listOf(reader))),
            listOf(repo), emptySet(), OfferAccess("owner"), emptyMap(),
        ) { catalog }
        // Without the catalogue of the repository there is no offer to show.
        assertTrue(project(null).dismissed.isEmpty())
        assertTrue(project(emptyList()).dismissed.isEmpty())
        assertEquals(setOf(source), prefs.choices.first().turnedDown)
        val listing = listOf(RemoteExtension("Reader", pkg, "en", "https://books.example.org", 1, "1", "a.apk", "https://books.example.org/a.apk"))
        assertEquals(listOf(source), project(listing).dismissed.map { it.token })
        lane.restore(owner, setOf(source))
        assertEquals(listOf(pkg), project(listing).offers.single().extensions.map { it.pkg })
    }

    @Test fun anExtensionWaitsUntilItsDismissedRepositoryIsWantedAgain() = runBlocking {
        lane.open("owner", engine(), false) {}
        val owner = lane.state.value!!.owner
        lane.dismiss(owner, setOf(source))
        lane.dismiss(owner, setOf(id))
        // The extension alone would bring nothing: its repository is not offered.
        assertEquals(listOf(id), dismissedOffers().dismissed.map { it.token })
        lane.restore(owner, setOf(id))
        assertEquals(listOf(source), dismissedOffers().dismissed.map { it.token })
    }

    @Test fun showAgainFromTheListOfAnEarlierSessionDoesNothing() = runBlocking {
        val engine = engine()
        lane.open("owner", engine, false) {}
        lane.dismiss(lane.state.value!!.owner, setOf(id))
        val old = dismissedOffers().dismissed.single()
        assertSame(lane.state.value!!.owner, old.owner)
        lane.close(engine)
        lane.open("owner", engine(), false) {}
        assertNotSame(old.owner, lane.state.value!!.owner)
        lane.restore(old.owner!!, setOf(old.token))
        assertEquals(setOf(id), prefs.choices.first().turnedDown)
    }

    @Test fun reconnectKeepsAnOpenInstallerAndUsesTheReplacementEngineOnReturn() = runTest {
        val runner = runner()
        runner.start(connection)
        val ticket = lane.capture()
        val apk = staged()
        lane.prepare(ticket, apk)
        runner.start(SyncSessionProvider { SyncSession("owner", "http://127.0.0.1:2") { "new" } })
        val session = lane.state.value!!
        assertSame(ticket.owner, session.owner)
        assertTrue(session.owner.installs.job.isActive)
        assertEquals(ticket.attempt, install.text("SELECT attempt FROM extension_pending"))
        assertNull(ticket.engine!!.captureExtensionAction())
        lane.installed(ticket, apk)
        assertEquals(1, db.rows("extension_origins").size)
        assertTrue(db.rows("extension_pending").isEmpty())
        assertTrue(store.transaction { (queuedExtensions(0, 10).single().edit as SyncEdit.PutSource).installed })

        accountKnowsPackage()
        val removal = lane.capture()
        lane.prepareRemoval(removal, pkg)
        runner.start(connection)
        assertEquals(removal.attempt, install.text("SELECT attempt FROM extension_pending"))
        lane.removed(removal, pkg)
        assertFalse(store.transaction { (queuedExtensions(0, 10).last().edit as SyncEdit.PutSource).installed })
        assertTrue(SyncRepoUrls.sourceIdForPackage(pkg) in prefs.choices.first().dismissed)
        runner.leave()
        assertFalse(session.owner.installs.job.isActive)
    }

    @Test fun failedReconnectKeepsLocalConfirmationUntilLeave() = runTest {
        var offline = false
        val runner = runner { check(!offline); remote }
        runner.start(connection)
        val ticket = lane.capture()
        lane.prepare(ticket, staged())
        offline = true
        assertTrue(runCatching { runner.start(connection) }.isFailure)
        assertTrue(ticket.owner!!.installs.job.isActive)
        lane.installed(ticket, staged())
        assertTrue(store.transaction { (queuedExtensions(0, 10).single().edit as SyncEdit.PutSource).installed })
        runner.leave()
        assertNull(lane.state.value)
        assertFalse(ticket.owner.installs.job.isActive)
    }

    @Test fun rejectedTokenThenSameAccountRetryKeepsTheReadersInstall() = runTest {
        val runner = runner()
        remote.failures.add(RemoteFailure.SIGNED_OUT)
        runner.start(connection)
        val ticket = lane.capture()
        lane.prepare(ticket, staged())
        runCurrent()
        assertEquals(RemoteFailure.SIGNED_OUT, (runner.status.value as SyncStatus.Failed).failure)
        assertTrue(runner.syncNow())
        runCurrent()
        assertTrue(runner.status.value is SyncStatus.Synced)
        assertSame(ticket.owner, lane.state.value!!.owner)
        assertTrue(ticket.owner!!.installs.job.isActive)
        assertEquals(ticket.attempt, install.text("SELECT attempt FROM extension_pending"))
        lane.installed(ticket, staged())
        assertTrue(store.transaction { (queuedExtensions(0, 10).single().edit as SyncEdit.PutSource).installed })
        runner.stop()
        assertFalse(ticket.owner.installs.job.isActive)
    }

    @Test fun leaveRollsBackTheJournalAndKeepsChoicesUntilTheRetryCommits() = runTest {
        val runner = runner()
        runner.start(connection)
        lane.repository(lane.capture(), null, repo) { true }
        lane.dismiss(lane.state.value!!.owner, setOf(id))
        val before = prefs.choices.first()
        assertEquals(ExtensionChoices(true, true, setOf(id), turnedDown = setOf(id)), before)
        install.exec("INSERT INTO extension_pending VALUES(?, 'owner', ?, 'key', 1, 0, 'pending')", pkg, url)
        install.exec("CREATE TRIGGER fail_leave BEFORE DELETE ON sync_state BEGIN SELECT RAISE(ABORT, 'busy'); END")
        assertTrue(runCatching { runner.leave() }.isFailure)
        assertEquals(before, prefs.choices.first())
        assertEquals("pending", install.text("SELECT attempt FROM extension_pending"))
        assertEquals("owner", install.text("SELECT account FROM sync_state"))
        install.exec("DROP TRIGGER fail_leave")
        runner.leave()
        assertEquals(ExtensionChoices(), prefs.choices.first())
        assertTrue(db.rows("extension_pending").isEmpty())
    }

    @Test fun signedOutAndDisabledSessionsCollectNoOfferOrAccountInputs() = runTest {
        val access = MutableStateFlow(AccountSyncState(AccountState.SignedIn(AccountInfo("owner", null, null))))
        val accountAccess = ExtensionOfferAccess(backgroundScope, access, lane.state.map { it?.choices?.enabled == true })
        val catalogs = MutableStateFlow(Unit)
        var starts = 0
        var rendered: ExtensionSyncState? = null
        backgroundScope.launch {
            lane.state.observeExtensionOffers { session ->
                starts++
                catalogs.map { ExtensionSyncState(session.owner.account, session.choices) }
            }.collect { rendered = it }
        }
        backgroundScope.launch { accountAccess.state.collect() }
        fun assertIdle() {
            runCurrent()
            assertEquals(0, catalogs.subscriptionCount.value)
            assertEquals(0, access.subscriptionCount.value)
            assertFalse(accountAccess.state.value?.allows("owner") == true)
        }
        assertIdle()
        assertNull(rendered)
        val next = engine()
        lane.open("owner", next, restored = true) {}
        assertIdle()
        assertEquals(ExtensionChoices(), rendered!!.choices)
        assertEquals(0, starts)
        lane.answer(lane.state.value!!.owner, true)
        runCurrent()
        assertEquals(1, catalogs.subscriptionCount.value)
        assertEquals(1, access.subscriptionCount.value)
        assertTrue(accountAccess.state.value!!.allows("owner"))
        lane.answer(lane.state.value!!.owner, false)
        assertIdle()
        assertEquals(ExtensionChoices(false, true), rendered!!.choices)
        lane.answer(lane.state.value!!.owner, true)
        runCurrent()
        lane.close(next)
        assertIdle()
        assertNull(rendered)
    }

    @Test fun aDisabledColdStartNeverOpensTheExtensionDatabaseOrInventory() = runBlocking {
        val unused = object : SyncSqlDatabase {
            override suspend fun <T> transaction(block: suspend (SyncSql) -> T): T = error("unexpected database access")
        }
        val disabled = AndroidExtensionLane(unused, prefs, { error("inventory") }, { _, _ -> fail() }) { fail() }
        fun coldEngine() = SyncEngine("owner", SyncDevice(SyncDevice.Platform.ANDROID, "1.0"),
            SqlSyncStore(unused), remote, extensionsEnabled = { disabled.enabled })
        prefs.bind("owner", restored = false)
        prefs.answer(false)
        disabled.open("owner", coldEngine(), restored = true) {}
        disabled.open("owner", coldEngine(), restored = true) {}
        assertEquals(ExtensionChoices(false, true), disabled.state.value!!.choices)
        assertNull(disabled.capture().action)
    }

    @Test fun interruptedSwitchOffIsCleanedBeforeAnyUploadCanResume() = runBlocking {
        val first = engine()
        lane.open("owner", first, false) {}
        lane.repository(lane.capture(), null, repo) { true }
        lane.prepare(lane.capture(), staged())
        prefs.answer(false) // Process stopped before the database cleanup.
        lane.close(first)
        lane.open("owner", engine(), true) {}
        assertFalse(lane.enabled)
        lane.answer(lane.state.value!!.owner, true)
        assertTrue(lane.enabled)
        assertTrue(db.rows("extension_pending").isEmpty())
        assertTrue(db.rows("sync_extension_outbox").isEmpty())
    }

    @Test fun upgradeKeepsOffAndBindsAnswerDismissalsAndPendingWorkToOneAccount() = runBlocking {
        val engine = engine()
        lane.open("owner", engine, restored = true) { wakes++ }
        val initial = lane.state.value!!
        assertEquals(ExtensionChoices(), initial.choices)
        lane.answer(initial.owner, false)
        lane.close(engine)
        lane.open("owner", engine, restored = true) { wakes++ }
        assertEquals(ExtensionChoices(false, true), lane.state.value!!.choices)
        lane.answer(lane.state.value!!.owner, true)
        assertEquals(1, wakes)
        val old = lane.capture()
        lane.dismiss(old.owner!!, setOf(id))
        assertTrue(id in prefs.choices.first().dismissed)
        lane.answer(old.owner, false)
        lane.answer(lane.state.value!!.owner, true)
        assertTrue(lane.repository(old, null, repo) { true })
        assertTrue(db.rows("sync_extension_outbox").isEmpty())
        lane.close(engine)
        lane.clearChoices()
        assertEquals(ExtensionChoices(), prefs.choices.first())
        lane.open("other", engine(), restored = false) {}
        assertEquals(ExtensionChoices(true, true), lane.state.value!!.choices)
        assertTrue(cancelled >= 4)
    }

    @Test fun offlineActionSharesTheLocalCommitAndNoFailedWriteQueuesAnything() = runBlocking {
        val engine = engine()
        lane.open("owner", engine, restored = false) { wakes++ }
        assertFalse(lane.repository(lane.capture(), null, repo) { false })
        assertTrue(db.rows("sync_extension_outbox").isEmpty())
        assertTrue(lane.repository(lane.capture(), null, repo) {
            db.sql.execute("INSERT INTO repos(name,indexUrl,enabled,addedAt) VALUES(?,?,1,1)", listOf(repo.name, url))
            true
        })
        assertEquals(1, db.rows("repos").size)
        assertEquals(1, db.rows("sync_extension_outbox").size)
        assertTrue(remote.calls.isEmpty())
        val ticket = lane.capture()
        lane.repository(ticket, repo, null) { db.sql.execute("DELETE FROM repos"); true }
        assertTrue(id in prefs.choices.first().dismissed)
        assertTrue(store.transaction { queuedExtensions(0, 10).single().edit is SyncEdit.PutRepo })
        lane.repository(lane.capture(), null, repo) { true }
        assertFalse(id in prefs.choices.first().dismissed)
        lane.answer(lane.state.value!!.owner, false)
        assertTrue(db.rows("sync_extension_outbox").isEmpty())
    }

    @Test fun noFeatureLeavesFirstUploadDueAndACompletedEnabledPullWakesItOnce() = runBlocking {
        val old = engine()
        lane.open("owner", old, restored = false) { wakes++ }
        lane.afterSync(old, old.sync())
        assertEquals(0, wakes)
        assertTrue(db.rows("sync_extension_outbox").isEmpty())
        lane.close(old)
        val next = engine(true)
        lane.open("owner", next, restored = true) { wakes++ }
        lane.afterSync(next, next.sync())
        assertEquals(1, wakes)
        assertEquals(2, db.rows("sync_extension_outbox").size)
    }

    @Test fun projectionNeverFetchesAndOnlyOffersDirectInstallFromTheOfficialCatalog() = runBlocking {
        val engine = engine()
        lane.open("owner", engine, false) {}
        val stamp = Hlc(100, 0, "dev_" + "a".repeat(26))
        val source = SyncRecord.Source(SyncRepoUrls.sourceIdForPackage(pkg)!!, pkg, true, 2, stamp, id)
        val parent = SyncRecord.Repo(id, true, "Books", AndroidRepoTarget(url), seq = 1, hlc = stamp)
        val cloud = ExtensionCloud(listOf(parent), listOf(source))
        val session = lane.state.value!!.copy(cloud = cloud)
        val ownerAccess = OfferAccess("owner")
        val review = projectOffers(session, emptyList(), emptySet(), ownerAccess, emptyMap()) { error("not enrolled") }
        assertTrue(review.offers.single().newRepo)
        val item = RemoteExtension("Reader", pkg, "en", "https://books.example.org", 1, "1", "a.apk", "https://books.example.org/a.apk")
        val direct = projectOffers(session, listOf(repo), emptySet(), ownerAccess, emptyMap()) { listOf(item) }
        assertFalse(direct.offers.single().direct)
        val bound = direct.offers.single().binding!!
        assertTrue(bound.current(session))
        assertTrue(bound.current(session.copy(cloud = cloud.copy(sources = listOf(source.copy(seq = 10, name = "New label"))))))
        assertFalse(bound.current(session.copy(cloud = cloud.copy(sources = listOf(source.copy(repoId = "official"))))))
        assertFalse(bound.current(session.copy(cloud = cloud.copy(sources = listOf(source.copy(packageName = "other.pkg"))))))
        assertFalse(bound.current(session.copy(cloud = cloud.copy(repos = emptyList()))))
        assertFalse(bound.current(session.copy(cloud = cloud.copy(sources = listOf(source.copy(installed = false))))))
        for (access in listOf(null, OfferAccess(null), OfferAccess("other"))) {
            assertTrue(projectOffers(session, listOf(repo), emptySet(), access, emptyMap()) { error("wrong account") }.offers.isEmpty())
        }
        val official = repo.copy(id = 2, indexUrl = io.grimoire.app.extension.repo.ExtensionRepository.DEFAULT_REPO_INDEX_URL)
        assertTrue(projectOffers(session, listOf(official), emptySet(), ownerAccess, emptyMap()) { null }.offers.isEmpty())
        val result = projectOffers(session, listOf(official), emptySet(), ownerAccess, emptyMap()) { listOf(item) }
        assertTrue(result.offers.any { it.official && it.direct })
        assertTrue(result.offers.none { !it.official && it.extensions.isNotEmpty() })
    }

    @Test fun optionalQueueFailureRollsBackBothWritesThenCommitsJustTheLocalChange() = runBlocking {
        val engine = engine()
        lane.open("owner", engine, false) {}
        install.exec("CREATE TRIGGER fail_extension_push BEFORE INSERT ON sync_extension_outbox " +
            "BEGIN SELECT RAISE(ABORT, 'unavailable'); END")
        var attempts = 0
        assertTrue(lane.repository(lane.capture(), null, repo) {
            attempts++
            install.exec("INSERT INTO repos(name,indexUrl,enabled,addedAt) VALUES(?,?,1,1)", repo.name, url)
            true
        })
        assertEquals(2, attempts)
        assertEquals(1, db.rows("repos").size)
        assertTrue(db.rows("sync_extension_outbox").isEmpty())
        assertTrue(db.rows("sync_state").isEmpty())
    }

    @Test fun delayedResultsCannotReplaceNewerOriginsEvenAfterTheNewAttemptHasCommitted() = runBlocking {
        lane.open("owner", engine(), false) {}
        val old = lane.capture()
        lane.prepare(old, staged())
        val removal = lane.capture()
        lane.prepareRemoval(removal, pkg)
        val latest = staged(2, repo.copy(indexUrl = "https://books.example.org/b/index.json"))
        val next = lane.capture()
        lane.prepare(next, latest)
        lane.installed(next, latest)
        assertTrue(db.rows("extension_pending").isEmpty())
        lane.installed(old, staged())
        lane.removed(removal, pkg)
        assertEquals(2L, install.long("SELECT version FROM extension_origins"))
        assertEquals(latest.repo.indexUrl, install.text("SELECT address FROM extension_origins"))
        val edit = store.transaction { queuedExtensions(0, 10).single().edit as SyncEdit.PutSource }
        assertEquals((SyncRepoUrls.classify(latest.repo.indexUrl) as SyncRepoUrl.Eligible).repoId, edit.repoId)
        assertTrue(prefs.choices.first().dismissed.isEmpty())
    }

    @Test fun staleCancellationCannotConsumeTheRetryAndOffStillRemembersLocalUninstall() = runBlocking {
        lane.open("owner", engine(), false) {}
        val first = lane.capture()
        lane.prepareRemoval(first, pkg)
        val second = lane.capture()
        lane.prepareRemoval(second, pkg)
        lane.discard(first, pkg)
        lane.removed(first, pkg)
        assertEquals(second.attempt, install.text("SELECT attempt FROM extension_pending"))
        assertTrue(db.rows("sync_extension_outbox").isEmpty())
        lane.answer(second.owner!!, false)
        lane.removed(lane.capture(), pkg)
        assertTrue(SyncRepoUrls.sourceIdForPackage(pkg) in lane.state.value!!.choices.dismissed)
        assertTrue(db.rows("sync_extension_outbox").isEmpty())
    }

    private suspend fun accountKnowsPackage() = store.transaction {
        val stamp = Hlc(100, 0, "dev_" + "a".repeat(26))
        put(SyncRecord.Source(SyncRepoUrls.sourceIdForPackage(pkg)!!, pkg, true, 2, stamp, id), 1)
    }

    @Test fun accountRemovalNeedsNeitherAReceiptNorAWorkingJournal() = runBlocking {
        val noOrigin = object : ExtensionInventory by inventory {
            override suspend fun installed() = listOf(LocalInstalledExtension(pkg, null))
        }
        val restarted = AndroidExtensionLane(db, prefs, { noOrigin }, { _, _ -> fail() }) { it.job.cancel() }
        val first = engine()
        lane.open("owner", first, false) {}
        accountKnowsPackage()
        lane.removed(lane.capture(), pkg) // The optional prepare call failed.
        val edit = store.transaction { queuedExtensions(0, 10).single().edit as SyncEdit.PutSource }
        assertFalse(edit.installed)
        assertNull(edit.repoId)
        store.transaction { dequeueExtensions(queuedExtensions(0, 10).map { it.position }) }

        lane.close(first)
        val next = SyncEngine("owner", SyncDevice(SyncDevice.Platform.ANDROID, "1.0"), store, remote,
            extensionsEnabled = { restarted.enabled })
        restarted.open("owner", next, true) {}
        restarted.prepareRemoval(restarted.capture(), pkg)
        assertEquals(pkg, install.text("SELECT pkg FROM extension_pending"))
        restarted.close(next)
        lane.open("owner", engine(), true) {}
        assertFalse(store.transaction { (queuedExtensions(0, 10).single().edit as SyncEdit.PutSource).installed })
        assertTrue(db.rows("extension_pending").isEmpty())
    }

    @Test fun noRemovalLeavesTheDeviceForAnUnknownOrNeverSentPackage() = runBlocking {
        lane.open("owner", engine(), false) {}
        val ticket = lane.capture()
        lane.prepareRemoval(ticket, pkg)
        lane.removed(ticket, pkg)
        assertTrue(db.rows("sync_extension_outbox").isEmpty())
        lane.installed(lane.capture(), staged())
        assertEquals(1, db.rows("sync_extension_outbox").size)
        lane.removed(lane.capture(), pkg)
        assertTrue(db.rows("sync_extension_outbox").isEmpty())
        assertTrue(SyncRepoUrls.sourceIdForPackage(pkg) in prefs.choices.first().dismissed)
    }

    @Test fun anUnansweredUploadKeepsItsTokenAndIsFollowedByRemoval() = runBlocking {
        lane.open("owner", engine(), false) {}
        lane.installed(lane.capture(), staged())
        store.transaction { replace(queuedExtensions(0, 10).single().copy(batch = "frozen")) }
        lane.removed(lane.capture(), pkg)
        val edits = store.transaction { queuedExtensions(0, 10) }
        assertEquals("frozen", edits.first().batch)
        assertEquals(listOf(true, false), edits.map { (it.edit as SyncEdit.PutSource).installed })
    }

    @Test fun recoveryGrantsOnlyTheVerifiedKeyAtTheExactStillEnabledAddress() = runBlocking {
        val installed = object : ExtensionInventory by inventory {
            override fun matches(pkg: String, version: Long, signer: String) =
                pkg == this@AndroidExtensionLaneTest.pkg && version == 1L && signer == "key"
        }
        val recovering = AndroidExtensionLane(db, prefs, { installed }, { address, key -> approved += address to key }) {
            it.job.cancel()
        }
        suspend fun restart(address: String?, enabled: Boolean = true, key: String = "key", version: Long = 1) {
            install.exec("DELETE FROM repos")
            if (address != null) install.exec("INSERT INTO repos(name,indexUrl,enabled,addedAt) VALUES('Books',?,?,1)",
                address, if (enabled) 1L else 0L)
            install.exec("INSERT INTO extension_pending VALUES(?, 'owner', ?, ?, ?, 0, 'approved')", pkg, url, key, version)
            val next = SyncEngine("owner", SyncDevice(SyncDevice.Platform.ANDROID, "1.0"), store, remote,
                extensionsEnabled = { recovering.enabled })
            recovering.open("owner", next, false) {}
            assertTrue(db.rows("extension_pending").isEmpty())
            recovering.close(next)
        }
        restart(null)
        restart(url, enabled = false)
        restart(url.replace("index.json", "jar-index.json"))
        restart(url, key = "changed")
        restart(url, version = 2)
        assertTrue(approved.isEmpty())
        assertTrue(db.rows("extension_origins").isEmpty())
        restart(url)
        assertEquals(setOf(url to "key"), approved)
        assertEquals(1, db.rows("extension_origins").size)
        assertTrue(store.transaction { (queuedExtensions(0, 10).single().edit as SyncEdit.PutSource).installed })
    }

    @Test fun preexistingCopyCannotConfirmAnInterruptedReinstall() = runBlocking {
        lane.open("owner", engine(), false) {}
        val apk = staged()
        lane.prepare(lane.capture(), apk.copy(selection = apk.selection.copy(reinstall = true)))
        assertTrue(db.rows("extension_pending").isEmpty())
    }

    @Test fun disablingMovingOrRemovingRetiresPendingApprovalsEvenIfTheAddressComesBack() = runBlocking {
        lane.open("owner", engine(), false) {}
        for (change in listOf(repo.copy(enabled = false), repo.copy(indexUrl = "$url.new"), null)) {
            lane.prepare(lane.capture(), staged())
            assertEquals(1, db.rows("extension_pending").size)
            assertTrue(lane.repository(lane.capture(), repo, change) { true })
            assertTrue(db.rows("extension_pending").isEmpty())
        }
    }

    @Test fun interruptedJournalChecksTheDeviceAndNeverRunsForAnotherOwner() = runBlocking {
        accountKnowsPackage()
        val next = engine()
        lane.open("owner", next, false) {}
        lane.prepareRemoval(lane.capture(), pkg)
        lane.close(next)
        install.exec("INSERT INTO extension_pending VALUES('unknown.pkg','owner',?,'other',1,0,'old')", url)
        lane.open("owner", engine(), true) {}
        assertTrue(db.rows("extension_pending").isEmpty())
        assertTrue(SyncRepoUrls.sourceIdForPackage(pkg) in lane.state.value!!.choices.dismissed)
        val edit = store.transaction { queuedExtensions(0, 10).single().edit as SyncEdit.PutSource }
        assertFalse(edit.installed)
        assertNull(edit.repoId)
    }

    @Test fun disablingIsLocalAndChangingAnAddressCommitsBothSidesOfTheMove() = runBlocking {
        lane.open("owner", engine(), false) {}
        assertTrue(lane.repository(lane.capture(), repo, repo.copy(enabled = false)) { true })
        assertTrue(db.rows("sync_extension_outbox").isEmpty())
        val moved = repo.copy(indexUrl = "https://books.example.org/b/index.json")
        assertTrue(lane.repository(lane.capture(), repo, moved) { true })
        val edits = store.transaction { queuedExtensions(0, 10).map { it.edit as SyncEdit.PutRepo } }
        assertEquals(listOf(false, true), edits.map { it.added })
        assertEquals(id, edits.first().repoId)
        assertNotEquals(edits.first().repoId, edits.last().repoId)
        assertEquals(setOf(id), lane.state.value!!.choices.dismissed)
    }

    private val source = SyncRepoUrls.sourceIdForPackage(pkg)!!
    private val stamp = Hlc(100, 0, "dev_" + "a".repeat(26))
    private val books = SyncRecord.Repo(id, true, "Books", AndroidRepoTarget(url), seq = 1, hlc = stamp)
    private val reader = SyncRecord.Source(source, pkg, true, 2, stamp, id, name = "Reader")

    private suspend fun dismissedOffers(
        repos: List<RepoEntity> = emptyList(), access: OfferAccess? = OfferAccess("owner"), installed: Set<String> = emptySet(),
    ) = projectOffers(
        lane.state.value!!.copy(cloud = ExtensionCloud(listOf(books), listOf(reader))), repos, installed, access, emptyMap(),
    ) { listOf(RemoteExtension("Reader", pkg, "en", "https://books.example.org", 1, "1", "a.apk", "https://books.example.org/a.apk")) }

    @Test fun aDismissedRepositoryIsListedByItsHostUntilTheReaderWantsItAgain() = runBlocking {
        lane.open("owner", engine(), false) {}
        val owner = lane.state.value!!.owner
        assertTrue(dismissedOffers().dismissed.isEmpty())
        lane.dismiss(owner, setOf(id))
        val state = dismissedOffers()
        assertTrue(state.offers.isEmpty())
        assertEquals(listOf(DismissedOffer(id, "Books", "books.example.org", owner = owner)), state.dismissed)
        lane.restore(owner, setOf(id))
        assertEquals(ExtensionChoices(true, true), prefs.choices.first())
        assertEquals("Books", dismissedOffers().offers.single().name)
        assertTrue(dismissedOffers().dismissed.isEmpty())
    }

    @Test fun aDismissedExtensionIsListedWithItsRepositoryAndNotOnceItIsHere() = runBlocking {
        lane.open("owner", engine(), false) {}
        lane.dismiss(lane.state.value!!.owner, setOf(source))
        assertEquals(listOf(DismissedOffer(source, "Reader", "Books", "en", lane.state.value!!.owner)), dismissedOffers(listOf(repo)).dismissed.map { it.copy(lang = "en") })
        assertTrue(dismissedOffers(listOf(repo), installed = setOf(pkg)).dismissed.isEmpty())
        assertTrue(dismissedOffers(listOf(repo.copy(enabled = false))).dismissed.isEmpty())
    }

    @Test fun dismissedOffersFollowTheRuleOfTheOffers() = runBlocking {
        lane.open("owner", engine(), false) {}
        val owner = lane.state.value!!.owner
        lane.dismiss(owner, setOf(id))
        for (access in listOf(null, OfferAccess(null), OfferAccess("other"))) {
            assertTrue(dismissedOffers(access = access).dismissed.isEmpty())
            assertTrue(dismissedOffers().visibleDismissed(access).isEmpty())
        }
        assertEquals(1, dismissedOffers().visibleDismissed(OfferAccess("owner")).size)
        lane.answer(owner, false)
        assertTrue(dismissedOffers().dismissed.isEmpty())
    }

    @Test fun whatTheReaderRemovedHereIsNoDismissedOfferEvenIfAnotherDeviceHasIt() = runBlocking {
        lane.open("owner", engine(), false) {}
        val owner = lane.state.value!!.owner
        lane.dismiss(owner, setOf(source))
        lane.removed(lane.capture(), pkg)
        lane.repository(lane.capture(), repo, null) { true }
        val state = dismissedOffers()
        assertEquals(setOf(id, source), state.choices.dismissed)
        assertTrue(state.offers.isEmpty())
        assertTrue(state.dismissed.isEmpty())
        assertTrue(dismissedOffers(listOf(repo)).dismissed.isEmpty())
        // Dismissing an offer later is the reader's newer word.
        lane.dismiss(owner, setOf(id))
        assertEquals(listOf(id), dismissedOffers().dismissed.map { it.token })
    }

    private suspend fun storedBefore(vararg tokens: String) {
        val key = androidx.datastore.preferences.core.stringSetPreferencesKey("local_extension_dismissals")
        saved.updateData { it.toMutablePreferences().apply { this[key] = tokens.toSet() } }
    }

    @Test fun entriesFromBeforeAreSortedOnceByACompletePullOfAnEnabledAccount() = runBlocking {
        val gone = "src_gone"
        prefs.bind("owner", false)
        storedBefore(id, source, gone)
        val engine = engine(true)
        lane.open("owner", engine, true) {}
        assertEquals(setOf(id, source, gone), lane.state.value!!.choices.unsorted)
        assertTrue(dismissedOffers().dismissed.isEmpty())
        val before = prefs.choices.first()

        // Nothing is known of the account while the switch is off.
        lane.answer(lane.state.value!!.owner, false)
        lane.afterSync(engine, engine.sync())
        assertEquals(before.unsorted, prefs.choices.first().unsorted)
        lane.answer(lane.state.value!!.owner, true)

        val pull = engine.sync()
        // A sync that only sent something says nothing about the whole account.
        lane.afterSync(engine, pull.copy(completedPull = false))
        assertEquals(before.unsorted, prefs.choices.first().unsorted)

        // The account has the repository. The extension's removal is still waiting to be sent.
        store.transaction { put(books, 1); put(reader, 1) }
        lane.removed(lane.capture(), "other.pkg")
        store.transaction { queueSourceUninstall(pkg) }
        lane.afterSync(engine, pull)
        val sorted = prefs.choices.first()
        assertEquals(setOf(id), sorted.turnedDown)
        assertTrue(sorted.unsorted.isEmpty())
        assertTrue(sorted.dismissed.containsAll(setOf(id, source, gone)))

        // Later news of the account changes nothing any more.
        store.transaction { dequeueExtensions(queuedExtensions(0, 10).map { it.position }) }
        lane.afterSync(engine, pull)
        assertEquals(setOf(id), prefs.choices.first().turnedDown)
    }
}
