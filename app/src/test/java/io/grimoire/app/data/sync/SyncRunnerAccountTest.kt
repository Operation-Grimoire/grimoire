package io.grimoire.app.data.sync

import io.grimoire.app.data.local.entity.CategoryEntity
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.reading.sync.Choice
import io.grimoire.reading.sync.DEFAULT_SEED_CHUNK_SIZE
import io.grimoire.reading.sync.ExtensionPlatform
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.HttpSyncRemote
import io.grimoire.reading.sync.Membership
import io.grimoire.reading.sync.MonotonicAnchor
import io.grimoire.reading.sync.NovelSnapshot
import io.grimoire.reading.sync.SyncPause
import io.grimoire.reading.sync.RemoteFailure
import io.grimoire.reading.sync.StampedEdit
import io.grimoire.reading.sync.SyncClock
import io.grimoire.reading.sync.SyncDevice
import io.grimoire.reading.sync.SyncEdit
import io.grimoire.reading.sync.SyncFeatures
import io.grimoire.reading.sync.SyncHttpResponse
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncRemote
import io.grimoire.reading.sync.SyncRemoteException
import io.grimoire.reading.sync.SyncSession
import io.grimoire.reading.sync.SyncSessionProvider
import io.grimoire.reading.sync.SyncSql
import io.grimoire.reading.sync.SyncSqlDatabase
import io.grimoire.reading.sync.SyncTransport
import io.grimoire.reading.sync.queueRepoAdd
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Random

/** The runner and the account: whose session it uses, what it does when the account refuses, and what is left for the next one. */
@OptIn(ExperimentalCoroutinesApi::class)
class SyncRunnerAccountTest {
    private val remote = StandInRemote()
    private val install = LibraryInstall(remote, Random(1), Random(2))
    private val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 16)
    private val connection = connection("owner")
    private val other = connection("someone else")

    private fun connection(account: String) = SyncConnection(SyncSession(account, ENDPOINT) { "token" }, INTERVAL)

    private fun TestScope.runner(
        database: SyncSqlDatabase = install.database,
        clock: SyncClock = SyncClock.wallOnly { testScheduler.currentTime },
        anchors: AnchorStore = AnchorStore.None,
        installation: String = "",
        remoteFor: (SyncSession) -> SyncRemote = { remote },
    ) = SyncRunner(
        database, backgroundScope, SyncDevice(SyncDevice.Platform.ANDROID, "1.0"), remoteFor, changes, clock, anchors, Random(), SETTLE,
    ) { installation }

    private fun count(table: String): Long = install.long("SELECT COUNT(*) FROM $table")!!
    private fun triggers(): Long = count("sqlite_master WHERE type = 'trigger' AND name LIKE 'sync_capture_%'")
    private fun addNovel(n: Int) = install.save(NovelEntity(sourceId = 17, url = "/n/$n", title = "Novel $n", favorite = true))

    private suspend fun SyncRunner.assertAsksBeforeTaking(connection: SyncConnection) {
        try {
            start(connection)
            fail("Took another account's library unasked")
        } catch (_: LibraryOwnerException) {
        }
        assertEquals(SyncStatus.Off, status.value)
        assertEquals(0L, triggers())
        assertEquals(0L, count("sync_state"))
    }

    @Test fun sameAccountReturnsWithPullFirstAndRemembersAnOfflineRemoval() = runTest {
        val id = addNovel(1)
        val runner = runner()
        // The stand-in rejects every push. Pull the book to establish its account membership.
        remote.changes += SyncRecord.Novel(
            SyncIds.novelId(17L, "/n/1"), 17L, "/n/1", true, 1, seq = 1, hlc = Hlc(1, 0, "dev_other"),
        )
        runner.start(connection)
        runCurrent()
        assertEquals(1L, count("sync_novels WHERE inLibrary = 1"))
        install.exec("UPDATE novels SET favorite = 0 WHERE id = ?", id)
        runner.leave()
        runner.start(connection)
        assertEquals(1L, install.long("SELECT pullFirst FROM sync_state"))
        assertEquals(id, install.long("SELECT novelId FROM sync_removed_novels"))
        runner.leave()
        runner.start(other, takeLibrary = true)
        assertEquals(0L, count("sync_removed_novels"))
    }

    @Test fun removingWhileSignedOutSendsOnlyThePrivateMoveAtSignIn() = runTest {
        val runner = runner(clock = SyncClock.SYSTEM)
        val novel = SyncIds.novelId(17L, "/n/1")
        remote.serverTime = System.currentTimeMillis()
        remote.changes += SyncRecord.Novel(novel, 17L, "/n/1", true, 7, seq = 1, hlc = Hlc(1, 0, "dev_other"))
        runner.start(connection)
        runCurrent()
        runner.leave()
        val hidden = install.save(CategoryEntity(name = "Private", isHidden = true))
        install.exec("UPDATE novels SET categoryId = ?", hidden)
        install.exec("UPDATE novels SET favorite = 0")
        runner.start(connection)
        val edits = install.edits()
        val category = edits.first() as SyncEdit.PutCategory
        assertEquals(true, category.hidden)
        val move = edits.filterIsInstance<SyncEdit.PutNovel>().single()
        assertNull(move.membership)
        assertEquals(Choice.Set(category.categoryId), move.category)
        runner.leave()
    }

    @Test fun changingOwnerForgetsRemovedBooksAndPendingMarksButKeepsPrivateDates() = runTest {
        val id = addNovel(1)
        val chapter = install.save(ChapterEntity(novelId = id, url = "/c/1", name = "C1", chapterNumber = 1f))
        val runner = runner()
        runner.start(connection)
        runCurrent()
        install.exec("INSERT INTO sync_pending_reconcile VALUES('chp_old', 'nvl_old', '/c/1')")
        install.exec("INSERT INTO sync_removed_novels VALUES(?, 'nvl_old')", id)
        install.exec("INSERT INTO sync_removed_places VALUES(?, '/c/1', 0.25)", id)
        install.exec("INSERT INTO sync_mark_actions(id, novelLocalId, read, at) VALUES(1, ?, 0, 123)", id)
        install.exec("INSERT INTO sync_mark_action_chapters VALUES(1, ?, 0)", chapter)
        install.exec("UPDATE chapters SET read = 1, firstReadAt = 1234567 WHERE id = ?", chapter)
        SyncIncognito.keepMark(install.database.support, chapter, true, LibraryMirror.ONLY_HERE_DATED)
        runner.leave()
        runner.assertAsksBeforeTaking(other)
        for (table in listOf("sync_mark_actions", "sync_mark_action_chapters", "sync_removed_novels", "sync_removed_places", "sync_pending_reconcile")) {
            assertEquals(table, 0L, count(table))
        }
        runner.start(other, takeLibrary = true)
        runCurrent()
        assertEquals(1L, count("read_requests WHERE onlyHere = 2"))
        assertEquals(0L, count("sync_chapter_states WHERE firstReadAt = 1234567"))
        assertTrue(remote.sent.none { "1234567" in it.toString() })
        runner.leave()
    }

    @Test fun anotherAccountGetsWhatWasReadForTheLastOneWithItsOwnTime() = runTest {
        val start = 1_700_000_000_000L
        // The new account's place is from before or after the opening here.
        for ((n, theirs) in listOf(1 to start + 1_000, 2 to start + 20_000)) {
            val id = addNovel(n)
            val novelId = SyncIds.novelId(17L, "/n/$n")
            for (c in listOf(2, 5)) install.save(ChapterEntity(novelId = id, url = "/c/$c", name = "Chapter $c", chapterNumber = c.toFloat()))
            val runner = runner(clock = SyncClock.wallOnly { start + 30_000 + testScheduler.currentTime })
            remote.serverTime = start + 30_000 + testScheduler.currentTime
            install.open(id, "/c/2", start + 10_000)
            runner.start(connection("before $n"), takeLibrary = true)
            runCurrent()
            advanceTimeBy(5_000)
            runner.leave()
            remote.sent.clear()
            remote.serverTime = start + 30_000 + testScheduler.currentTime
            remote.changes += SyncRecord.Resume(novelId, SyncIds.chapterId(novelId, "/c/5"), seq = 1, hlc = Hlc(theirs, 0, "dev_other"), chapterTitle = "Chapter 5", chapterNumber = 5.0)
            runner.start(connection("after $n"), takeLibrary = true)
            runCurrent()
            val sent = remote.sent.filter { (it.edit as? SyncEdit.PutResume)?.novelId == novelId }.map { (it.edit as SyncEdit.PutResume).chapterId to it.hlc.wallMillis }
            val expected = if (theirs < start + 10_000) listOf(SyncIds.chapterId(novelId, "/c/2") to start + 10_000) else emptyList()
            assertEquals("place of the account at $theirs", expected, sent.distinct())
            runner.leave()
        }
    }

    @Test fun returningPrunesUnmappedCategoriesThenRemovesUnconfirmedOnes() = runTest {
        val runner = runner()
        runner.start(connection)
        runCurrent()
        val stamp = Hlc(1, 0, "dev_other")
        install.sync {
            put(SyncRecord.Category("cat_a", "Local deletion", 1, false, 1, stamp), 1)
            put(SyncRecord.Category("cat_b", "Expired tombstone", 2, false, 2, stamp), 4)
        }
        runner.leave()
        assertEquals(0L, count("sync_categories"))
        assertEquals(2L, count("saved_sync_categories"))
        install.exec("DELETE FROM categories WHERE name = 'Local deletion'")
        remote.hold = kotlinx.coroutines.CompletableDeferred()
        runner.start(connection)
        runCurrent()
        assertEquals(2, remote.pulls())
        assertEquals(0L, count("sync_categories WHERE id = 'cat_a'"))
        assertEquals(1L, count("sync_categories WHERE id = 'cat_b' AND generation = 0"))
        assertTrue(remote.sent.isEmpty())
        remote.hold!!.complete(Unit)
        runCurrent()
        assertTrue(runner.status.value is SyncStatus.Synced)
        assertEquals(0L, count("categories WHERE isDefault = 0"))
        assertEquals(0L, count("sync_categories"))
    }

    @Test fun aSavedDeviceIsReusedOnlyByTheInstallThatSavedIt() = runTest {
        addNovel(1)
        val phone = runner(installation = "phone")
        phone.start(connection)
        runCurrent()
        val device = install.text("SELECT deviceId FROM sync_state")!!
        val correction = Hlc(1, 64_512, device)
        install.sync { saveState(state()!!.copy(extensionsAccepted = correction)) }
        phone.leave()
        phone.start(connection)
        runCurrent()
        assertEquals(device, install.text("SELECT deviceId FROM sync_state"))
        install.sync { assertEquals(correction, state()!!.extensionsAccepted) }
        phone.leave()

        // The same database restored from a backup onto another phone.
        val restored = runner(installation = "another phone")
        restored.start(connection)
        runCurrent()
        assertTrue(restored.status.value is SyncStatus.Synced)
        val fresh = install.text("SELECT deviceId FROM sync_state")!!
        assertTrue(fresh != device)
        install.sync { assertNull(state()!!.extensionsAccepted) }
        assertEquals(0L, count("sqlite_master WHERE name = 'saved_sync_state'"))
    }

    @Test fun aSignOutKeepsLabelsAndPlacesAndReadsWhatAnOlderVersionKept() = runTest {
        val runner = runner()
        val stamp = Hlc(1, 0, "dev_other")
        suspend fun signOutWithRecords() {
            runner.start(connection)
            runCurrent()
            install.sync {
                put(SyncRecord.ChapterState("chp_1", "nvl_1", "/c/1", true, seq = 1, hlc = stamp, chapterTitle = "One", chapterNumber = 1.0), 1)
                put(SyncRecord.Resume("nvl_1", "chp_1", null, 2, stamp, "One", 1.0), 1)
            }
            runner.leave()
        }
        signOutWithRecords()
        assertEquals(0L, count("sync_resumes"))
        remote.hold = kotlinx.coroutines.CompletableDeferred()
        runner.start(connection)
        runCurrent()
        assertEquals(1L, count("sync_chapter_states WHERE chapterTitle = 'One' AND chapterNumber = 1 AND generation = 0"))
        assertEquals(1L, count("sync_resumes WHERE chapterTitle = 'One' AND generation = 0"))
        remote.hold!!.complete(Unit)
        remote.hold = null
        runCurrent()

        // Signed out before the update: no labels, and no table of resumes.
        signOutWithRecords()
        for (column in listOf("chapterTitle", "chapterNumber")) install.exec("ALTER TABLE saved_sync_chapter_states DROP COLUMN $column")
        install.exec("DROP TABLE saved_sync_resumes")
        remote.hold = kotlinx.coroutines.CompletableDeferred()
        runner.start(connection)
        runCurrent()
        assertEquals(1L, count("sync_chapter_states WHERE read = 1 AND chapterTitle IS NULL"))
        assertEquals(0L, count("sync_resumes"))
        remote.hold!!.complete(Unit)
        runCurrent()
        assertTrue(runner.status.value is SyncStatus.Synced)
    }

    @Test fun theLibraryOfAnAccountThatLeftIsNotTakenUnasked() = runTest {
        addNovel(1)
        val runner = runner()
        runner.start(connection)
        runCurrent()
        runner.leave()
        runner.assertAsksBeforeTaking(other)

        // The account it was synced for comes back without a question.
        runner.start(connection)
        runCurrent()
        assertTrue(runner.status.value is SyncStatus.Synced)
        runner.leave()

        // Once another account took it, the first one is asked in turn.
        runner.start(other, takeLibrary = true)
        runCurrent()
        assertTrue(runner.status.value is SyncStatus.Synced)
        runner.leave()
        runner.assertAsksBeforeTaking(connection)
    }

    @Test fun nothingQueuedForOneAccountIsSentForTheNext() = accountTransfer(hidden = false)

    @Test fun aHiddenBookEntersEachAccountWithItsCategoryInTheSameEdit() = accountTransfer(hidden = true)

    private fun accountTransfer(hidden: Boolean) = runTest {
        fun novel(n: Int) = SyncEdit.PutNovel(SyncIds.novelId(17L, "/n/$n"), 17L, "/n/$n")
        fun membership(n: Int) = novel(n).copy(membership = Membership(true, 0), snapshot = NovelSnapshot("Novel $n"))
        fun transferred(id: String) = buildList {
            add(SyncEdit.PutCategory(id, "Mine", 1, hidden))
            val choice = Choice.Set(id)
            if (hidden) {
                add(membership(1).copy(category = choice))
            } else {
                add(membership(1))
                add(novel(1).copy(category = choice))
            }
        }
        val kept = addNovel(1)
        val removed = addNovel(2)
        val category = install.save(CategoryEntity(name = "Mine", order = 1, isHidden = hidden))
        install.exec("UPDATE novels SET categoryId = ? WHERE id = ?", category, kept)
        val runner = runner()
        // The first account never gets through: everything it did stays queued.
        repeat(2) { remote.failures.add(RemoteFailure.UNAVAILABLE) }
        runner.start(connection)
        runCurrent()
        install.exec("UPDATE novels SET favorite = 0 WHERE id = ?", removed)
        runner.syncNow()
        runCurrent()
        val first = remote.sent.toList()
        val firstCategory = checkNotNull(install.categoryId(category))
        val outbox = install.queue()
        assertEquals(
            transferred(firstCategory) + listOf(membership(2), novel(2).copy(membership = Membership(false, 0))),
            outbox.map { it.edit },
        )
        val firstDevice = first.map { it.hlc.deviceId }.distinct().single()
        assertTrue(outbox.all { it.hlc.deviceId == firstDevice })
        if (!hidden) assertEquals(1_577_836_800_000L, outbox[2].hlc.wallMillis)
        val library = install.library()
        runner.leave()
        assertEquals(0L, count("sync_outbox"))
        assertEquals(library, install.library())

        // An account that does not take the library gets nothing at all.
        remote.sent.clear()
        remote.calls.clear()
        runner.assertAsksBeforeTaking(other)
        runCurrent()
        assertEquals(emptyList<String>(), remote.calls)

        // One that takes it gets the library as it is, in edits of its own.
        runner.start(other, takeLibrary = true)
        runCurrent()
        val secondCategory = checkNotNull(install.categoryId(category))
        assertFalse(firstCategory == secondCategory)
        assertEquals(transferred(secondCategory), remote.sent.map { it.edit })
        val secondDevice = remote.sent.map { it.hlc.deviceId }.distinct().single()
        assertFalse(firstDevice == secondDevice)
        assertTrue(remote.sent.none { it in first })
        if (!hidden) assertEquals(1_577_836_800_000L, remote.sent[2].hlc.wallMillis)
    }

    @Test fun anAccountThatTakesNoSyncHaltsItAndKeepsTheQueue() = runTest {
        val halting = listOf(RemoteFailure.ACCOUNT_NOT_PROVISIONED, RemoteFailure.ACCOUNT_DELETING, RemoteFailure.ACCOUNT_UNAVAILABLE)
        for ((n, failure) in halting.withIndex()) {
            remote.calls.clear()
            val novel = addNovel(n)
            val runner = runner()
            remote.failures.add(failure)
            runner.start(connection)
            runCurrent()
            assertEquals(SyncStatus.Failed(failure, failure.name, testScheduler.currentTime, null), runner.status.value)
            assertEquals(listOf("register", "push 1"), remote.calls)

            // Neither time nor a change tries again, and what was queued is still there, not set aside.
            install.exec("UPDATE novels SET userRating = 5 WHERE id = ?", novel)
            changes.emit(Unit)
            advanceTimeBy(INTERVAL * 3)
            assertEquals(listOf("register", "push 1"), remote.calls)
            assertEquals(1L, count("sync_outbox WHERE rejection IS NULL"))

            // Once the account takes syncs, a person's request sends all of it.
            remote.calls.clear()
            assertTrue(runner.syncNow())
            runCurrent()
            assertTrue(runner.status.value is SyncStatus.Synced)
            assertEquals(listOf("push 1", "push 1", "pull"), remote.calls)
            runner.stop()
            install.exec("DELETE FROM sync_outbox")
        }
    }

    @Test fun theWaitTheServiceAsksForIsKeptUnlessAPersonAsks() = runTest {
        val runner = runner()
        remote.refusal = SyncRemoteException(RemoteFailure.UNAVAILABLE, "busy", retryAfterSeconds = 120)
        runner.start(connection)
        runCurrent()
        assertEquals(SyncStatus.Failed(RemoteFailure.UNAVAILABLE, "busy", 0, 120_000), runner.status.value)

        // Longer than the runner's own first wait. Neither a change nor a nudge cuts it short.
        remote.refusal = SyncRemoteException(RemoteFailure.UNAVAILABLE, "busy", retryAfterSeconds = 120)
        runner.nudge()
        runner.refresh()
        advanceTimeBy(120_000)
        assertEquals(1, remote.pulls())
        runCurrent()
        assertEquals(2, remote.pulls())

        // A person is tried for once.
        assertTrue(runner.syncNow())
        runCurrent()
        assertEquals(3, remote.pulls())
        assertTrue(runner.status.value is SyncStatus.Synced)
    }

    @Test fun aShortWaitTheServiceAsksForDoesNotShortenTheBackoff() = runTest {
        val runner = runner()
        remote.refusal = SyncRemoteException(RemoteFailure.UNAVAILABLE, "busy", retryAfterSeconds = 3)
        runner.start(connection)
        runCurrent()
        assertEquals(SyncRunner.RETRY_BASE, (runner.status.value as SyncStatus.Failed).next)
        advanceTimeBy(3_001)
        assertEquals(1, remote.pulls())
        // The service's wait is over: a person is heard.
        assertTrue(runner.syncNow())
        runCurrent()
        assertEquals(2, remote.pulls())
    }

    @Test fun aWaitBeyondReasonIsBounded() {
        assertEquals(0L, SyncRunner.heldFor(null))
        assertEquals(0L, SyncRunner.heldFor(-1))
        assertEquals(7_000L, SyncRunner.heldFor(7))
        assertEquals(SyncRunner.MAX_HELD, SyncRunner.heldFor(Long.MAX_VALUE))
    }

    @Test fun eachRefusalGetsItsOwnReasonAcrossRestartAndRenewal() = runTest {
        var allowance: Long? = 0
        var paused = true
        var answers = 0
        val transport = SyncTransport { request ->
            when {
                request.method == "PUT" -> SyncHttpResponse(200, "{}")
                request.url.endsWith("/v1/account") -> {
                    answers++
                    SyncHttpResponse(200, """{"account":{"status":"active","createdAt":"now","entitlements":{"devices":$allowance},
                        "usage":{"novels":0,"chapterStates":0,"categories":0,"sources":0,"devices":1}}}""")
                }
                paused -> SyncHttpResponse(402, """{"quotaCode":"devices"}""")
                else -> SyncHttpResponse(200, """{"changes":[],"cursor":"c","upToDate":true,"serverTime":"2026-01-01T00:00:00Z"}""")
            }
        }
        fun newRunner() = runner { HttpSyncRemote.withRefresh(it.endpoint, it::idToken, transport) }
        val first = newRunner()
        first.start(connection)
        runCurrent()
        assertEquals(SyncPause.PLAN_ENDED, (first.status.value as SyncStatus.Failed).pause)
        val device = install.text("SELECT deviceId FROM sync_state")
        first.stop()

        allowance = null
        val restarted = newRunner()
        assertEquals(SyncStatus.Off, restarted.status.value)
        restarted.start(connection)
        runCurrent()
        assertEquals(SyncPause.UNKNOWN, (restarted.status.value as SyncStatus.Failed).pause)
        allowance = 4
        restarted.syncNow()
        runCurrent()
        assertEquals(SyncPause.DEVICE, (restarted.status.value as SyncStatus.Failed).pause)
        paused = false
        restarted.syncNow()
        runCurrent()
        assertTrue(restarted.status.value is SyncStatus.Synced)
        assertEquals(device, restarted.live.value?.deviceId)
        assertEquals(3, answers)
    }

    @Test fun theStatusNamesTheLimitTheAccountIsAt() = runTest {
        val runner = runner()
        remote.refusal = SyncRemoteException(RemoteFailure.QUOTA_EXCEEDED, "full", quotaCode = "device_limit")
        runner.start(connection)
        runCurrent()
        assertEquals(SyncStatus.Failed(RemoteFailure.QUOTA_EXCEEDED, "full", 0, null, "device_limit"), runner.status.value)
        assertNull(runner.live.value)
    }

    @Test fun nobodySignedInStartsNothing() = runTest {
        val runner = runner()
        assertFalse(runner.start(SyncSessionProvider { null }, INTERVAL))
        runCurrent()
        assertEquals(SyncStatus.Off, runner.status.value)
        assertEquals(0L, triggers())
        assertEquals(emptyList<String>(), remote.calls)
    }

    @Test fun aSessionGivesNoTokenOnceAnotherAccountIsSignedIn() = runTest {
        fun session(account: String) = SyncSession(account, ENDPOINT) { "token of $account" }
        var signedIn: SyncSession? = session("owner")
        lateinit var used: SyncSession
        val runner = runner { used = it; remote }
        assertTrue(runner.start({ signedIn }, INTERVAL))
        runCurrent()
        assertEquals("owner", runner.connection?.account)
        assertEquals("token of owner", used.idToken())

        signedIn = session("someone else")
        assertEquals(null, used.idToken())
        assertEquals(null, used.idToken(forceRefresh = true))
        signedIn = null
        assertEquals(null, used.idToken())
        signedIn = session("owner")
        assertEquals("token of owner", used.idToken())
    }

    @Test fun aRefusedTokenIsRefreshedOnceAndTheSyncGoesOn() = runTest {
        val tokens = ArrayList<String>()
        val transport = SyncTransport { request ->
            tokens += request.headers.getValue("authorization")
            when {
                request.headers["authorization"] != "Bearer fresh" ->
                    SyncHttpResponse(403, """{"__type":"AccessDeniedException","reason":"unauthenticated","message":"old"}""")
                request.method == "PUT" -> SyncHttpResponse(200, "{}")
                else -> SyncHttpResponse(200, """{"changes":[],"cursor":"c","upToDate":true,"serverTime":"2026-01-01T00:00:00Z"}""")
            }
        }
        var current = "old"
        val session = SyncSession("owner", ENDPOINT) { force -> if (force) current = "fresh"; current }
        val runner = runner { HttpSyncRemote.withRefresh(it.endpoint, it::idToken, transport) }
        runner.start(SyncConnection(session, INTERVAL))
        runCurrent()
        assertTrue("${runner.status.value}", runner.status.value is SyncStatus.Synced)
        assertEquals(listOf("Bearer old", "Bearer fresh", "Bearer fresh"), tokens)
    }

    @Test fun aLargeLibraryIsQueuedInShortTransactions() = runTest {
        repeat(NOVELS) { n ->
            val id = addNovel(n)
            repeat(READ + 5) { c ->
                install.save(ChapterEntity(novelId = id, url = "/n/$n/c/$c", name = "$c", chapterNumber = c.toFloat(), read = c < READ))
            }
        }
        // How many edits each transaction queued.
        val queued = ArrayList<Long>()
        val counting = object : SyncSqlDatabase {
            override suspend fun <T> transaction(block: suspend (SyncSql) -> T): T = install.database.transaction { sql ->
                val before = count("sync_outbox")
                block(sql).also { (count("sync_outbox") - before).takeIf { it > 0 }?.let(queued::add) }
            }
        }
        remote.failures.add(RemoteFailure.ACCOUNT_NOT_PROVISIONED)
        val runner = runner(counting)
        runner.start(connection)
        runCurrent()
        assertEquals(NOVELS * (READ + 1L), queued.sum())
        assertTrue("$queued", queued.max() <= DEFAULT_SEED_CHUNK_SIZE)
        assertEquals(0L, count("sync_changes"))

        remote.sent.clear()
        runner.syncNow()
        runCurrent()
        assertEquals(NOVELS * (READ + 1), remote.sent.map { it.edit }.toSet().size)

        // After it, one change is one edit.
        remote.sent.clear()
        install.exec("DELETE FROM sync_outbox")
        install.exec("UPDATE chapters SET read = 1 WHERE url = '/n/1/c/${READ + 1}'")
        changes.emit(Unit)
        advanceTimeBy(SETTLE + 1)
        assertEquals(listOf("/n/1/c/${READ + 1}"), remote.sent.map { (it.edit as SyncEdit.PutChapterState).chapterUrl })
    }

    @Test fun theAnchorIsKeptForTheNextRunAndForgottenAtSignOut() = runTest {
        var saved: MonotonicAnchor? = null
        val anchors = object : AnchorStore {
            override fun load() = saved
            override fun save(anchor: MonotonicAnchor?) { saved = anchor }
        }
        val clock = AndroidSyncClock({ testScheduler.currentTime + 1_000 }, { testScheduler.currentTime + 50 }, { 4 })
        val runner = runner(clock = clock, anchors = anchors)
        runner.start(connection)
        runCurrent()
        assertEquals(MonotonicAnchor(0, 1_000, 50, 4), saved)
        runner.stop()
        assertEquals(MonotonicAnchor(0, 1_000, 50, 4), saved)
        runner.leave()
        assertEquals(null, saved)
    }

    @Test fun theNextRunTakesUpTheSavedAnchor() = runTest {
        var saved: MonotonicAnchor? = null
        val anchors = object : AnchorStore {
            override fun load() = saved
            override fun save(anchor: MonotonicAnchor?) { saved = anchor }
        }
        var wall = 10 * HOUR
        var elapsed = 5 * HOUR
        fun clock() = AndroidSyncClock({ wall }, { elapsed }, { 4 })
        val before = runner(clock = clock(), anchors = anchors)
        before.start(connection)
        runCurrent()
        before.stop()
        // The stand-in service says it is 0 o'clock. Ten minutes later the wall clock was set back an hour.
        elapsed += 10 * MINUTE
        wall += 10 * MINUTE - HOUR

        addNovel(1)
        install.exec("UPDATE sync_changes SET at = ?", wall)
        runner(clock = clock(), anchors = anchors).start(connection)
        runCurrent()
        assertEquals(10 * MINUTE, remote.sent.single().hlc.wallMillis)
    }

    @Test fun theNextStartOffersRefusedEditsAgain() = runTest {
        addNovel(1)
        val runner = runner()
        runner.start(connection)
        runCurrent()
        assertEquals(1L, count("sync_outbox WHERE rejection IS NOT NULL"))
        runner.syncNow()
        runCurrent()
        assertEquals(listOf("register", "push 1", "pull", "pull"), remote.calls)
        runner.stop()

        remote.calls.clear()
        runner.start(connection)
        runCurrent()
        assertEquals(listOf("register", "push 1", "pull"), remote.calls)
    }

    @Test fun aFirstSyncCutOffInTheMiddleOfANovelIsTakenUpAgain() = runTest {
        val read = DEFAULT_SEED_CHUNK_SIZE * 2 + 10
        val id = addNovel(1)
        repeat(read) { c ->
            install.save(ChapterEntity(novelId = id, url = "/n/1/c/$c", name = "$c", chapterNumber = c.toFloat(), read = true))
        }
        var broken = true
        // Fails, and rolls back, the second transaction that queues anything.
        val failing = object : SyncSqlDatabase {
            override suspend fun <T> transaction(block: suspend (SyncSql) -> T): T = install.database.transaction { sql ->
                val before = count("sync_outbox")
                block(sql).also { if (broken && before > 0 && count("sync_outbox") > before) error("cut off") }
            }
        }
        val first = runner(failing)
        first.start(connection)
        runCurrent()
        val queued = count("sync_outbox")
        assertTrue("$queued", queued in 1..DEFAULT_SEED_CHUNK_SIZE.toLong())
        assertEquals(emptyList<StampedEdit>(), remote.sent)
        first.stop()

        broken = false
        remote.failures.add(RemoteFailure.ACCOUNT_NOT_PROVISIONED)
        runner(failing).start(connection)
        runCurrent()
        assertEquals(read + 1L, count("sync_outbox"))
        assertEquals(0L, count("sync_changes"))
        remote.sent.clear()
        runner(failing).start(connection)
        runCurrent()
        val chapters = remote.sent.mapNotNull { (it.edit as? SyncEdit.PutChapterState)?.chapterUrl }
        assertEquals((0 until read).map { "/n/1/c/$it" }.toSet(), chapters.toSet())
        assertEquals(read, chapters.size)
    }

    @Test fun switchingAccountsWithEmptyLibraryAndOnlyCustomRepoStillAsksBeforeSyncing() = runTest {
        // Library is completely empty (0 novels, 0 categories, 0 chapters); only a custom repo exists locally.
        install.exec(
            "INSERT INTO repos (name, indexUrl, enabled, addedAt) VALUES ('Custom', 'https://extensions.example.org/index.json', 1, 1000)",
        )
        assertEquals(0L, count("novels"))
        assertEquals(0L, count("chapters"))
        val runner = runner()
        runner.start(connection)
        runCurrent()
        runner.leave()

        remote.calls.clear()
        val other = SyncConnection(SyncSession("other-account", ENDPOINT) { "token" }, INTERVAL)
        try {
            runner.start(other, takeLibrary = false)
            fail("Expected LibraryOwnerException even when the library is empty")
        } catch (_: LibraryOwnerException) {
        }
        assertEquals("No push or pull may run before the reader answers", emptyList<String>(), remote.calls)

        // Accepting transfers ownership to the new account and starts syncing cleanly.
        runner.start(other, takeLibrary = true)
        runCurrent()
        assertEquals(listOf("register", "pull"), remote.calls)
    }

    @Test fun signOutClearsSyncReposAndSourcesAndRestoresBaselineOnlyForSameAccount() = runTest {
        val runner = runner()
        val stamp = Hlc(1, 0, "dev_other")
        runner.start(connection)
        runCurrent()
        install.sync {
            put(
                SyncRecord.Repo(
                    "rep_bowt24kcltoivpdkqkxubj5ho3",
                    added = true,
                    name = "Alice",
                    android = io.grimoire.reading.sync.AndroidRepoTarget("https://github.com/alice/my-exts/releases/download/latest/index.json"),
                    seq = 1,
                    hlc = stamp,
                ),
                1,
            )
            put(
                SyncRecord.Source(
                    "1274264049194160859",
                    "io.grimoire.extension.en.royalroad",
                    installed = true,
                    seq = 2,
                    hlc = stamp,
                    repoId = "official",
                    name = "Royal Road",
                    lang = "en",
                ),
                1,
            )
        }
        assertEquals(1L, count("sync_repos"))
        assertEquals(1L, count("sync_sources"))

        runner.leave()
        assertEquals(0L, count("sync_repos"))
        assertEquals(0L, count("sync_sources"))

        // Returning to same account restores baseline at generation 0 until full pull completes.
        remote.hold = kotlinx.coroutines.CompletableDeferred()
        runner.start(connection)
        runCurrent()
        assertEquals(1L, count("sync_repos WHERE generation = 0"))
        assertEquals(1L, count("sync_sources WHERE generation = 0"))
        remote.hold!!.complete(Unit)
        remote.hold = null
        runCurrent()
        assertEquals(0L, count("sync_repos"))
        assertEquals(0L, count("sync_sources"))

        // Different account clears any saved baselines completely.
        install.sync {
            put(SyncRecord.Repo("rep_bowt24kcltoivpdkqkxubj5ho3", added = false, seq = 3, hlc = stamp), 1)
        }
        runner.leave()
        runner.start(other, takeLibrary = true)
        runCurrent()
        assertEquals(0L, count("sync_repos"))
        assertEquals(0L, count("sync_sources"))
    }

    @Test fun failedExtensionPushDoesNotDelayALibraryWakeOrPolluteGenericRejections() = runTest {
        val available = SyncFeatures(extensions = true)
        val service = object : SyncRemote by remote {
            override suspend fun pull(deviceId: String, cursor: String?, limit: Int) =
                remote.pull(deviceId, cursor, limit).copy(features = available)

            override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>) =
                remote.push(deviceId, clientToken, edits).copy(features = available)
        }
        val runner = SyncRunner(
            database = install.database,
            scope = backgroundScope,
            device = SyncDevice(SyncDevice.Platform.ANDROID, "0.9.0"),
            remoteFor = { service },
            changes = changes,
            clock = SyncClock.wallOnly { testScheduler.currentTime },
            extensionsEnabled = { true },
        )
        runner.start(connection)
        runCurrent()
        install.sync { queueRepoAdd("https://sample.example.org/index.json", ExtensionPlatform.ANDROID) }
        remote.pushRefusals += SyncRemoteException(RemoteFailure.UNAVAILABLE, retryAfterSeconds = 120)
        runner.syncNow()
        runCurrent()
        val first = runner.status.value as SyncStatus.Synced
        assertEquals(0, first.rejected)
        assertEquals(120_000L, first.report.extensionRetryAtMillis)
        addNovel(1)
        changes.emit(Unit)
        advanceTimeBy(30_000L)
        runCurrent()
        assertTrue(remote.sent.any { it.edit is SyncEdit.PutNovel })
        assertEquals(1, remote.sent.count { it.edit is SyncEdit.PutRepo })
        advanceTimeBy(90_000L)
        runCurrent()
        val retried = runner.status.value as SyncStatus.Synced
        assertEquals(2, remote.sent.count { it.edit is SyncEdit.PutRepo })
        assertEquals(1, retried.report.extensionRejected)
        assertEquals(count("sync_outbox WHERE rejection IS NOT NULL").toInt(), retried.rejected)
    }

    @Test fun blockedOrRefusedExtensionEditsNeverCountAsGenericSyncProblemsOrWaitingWork() = runTest {
        val network = MutableStateFlow(NetworkSnapshot(NetworkState.USABLE, 1L))
        val runner = SyncRunner(
            database = install.database,
            scope = backgroundScope,
            device = SyncDevice(SyncDevice.Platform.ANDROID, "0.9.0"),
            remoteFor = { remote },
            changes = changes,
            clock = SyncClock.wallOnly { testScheduler.currentTime },
            network = object : SyncNetwork { override val snapshot = network },
            extensionsEnabled = { true },
        )
        runner.start(connection)
        runCurrent()
        // Advertise extensions feature and queue a custom-repo child install whose parent repo is NOT live,
        // plus a rejected row in the extension queue.
        val missingRepoUrl = "https://missing.example.org/index.json"
        val missingRepoId = (io.grimoire.reading.sync.SyncRepoUrls.classify(missingRepoUrl) as io.grimoire.reading.sync.SyncRepoUrl.Eligible).repoId
        val pkg = "io.grimoire.extension.en.blocked"
        val sourceId = checkNotNull(io.grimoire.reading.sync.SyncRepoUrls.sourceIdForPackage(pkg))
        install.sync {
            saveState(checkNotNull(state()).copy(features = io.grimoire.reading.sync.SyncFeatures(extensions = true)))
            val blocked = enqueue(
                SyncEdit.PutSource(sourceId, pkg, installed = true, repoId = missingRepoId, onlyIfMissing = false),
                Hlc(10, 0, state()!!.deviceId),
                null,
            )
            val rejectedExt = enqueue(
                SyncEdit.PutRepo(missingRepoId, added = true, android = io.grimoire.reading.sync.AndroidRepoTarget(missingRepoUrl)),
                Hlc(11, 0, state()!!.deviceId),
                null,
            )
            replace(rejectedExt.copy(rejection = io.grimoire.reading.sync.Rejection.INVALID))
            assertNotNull(blocked)
        }

        // Syncing must report rejected == 0 in generic SyncStatus.Synced (extension refusals never pollute library status).
        runner.syncNow()
        runCurrent()
        val synced = runner.status.value as SyncStatus.Synced
        assertEquals(0, synced.rejected)

        // Going offline must report waiting == false because the blocked custom-repo child cannot be sent yet.
        network.value = NetworkSnapshot(NetworkState.OFFLINE, 2L)
        runCurrent()
        val offline = runner.status.value as SyncStatus.Offline
        assertFalse("Blocked custom-repo child install must not count as actionable waiting work", offline.waiting)
    }

    private companion object {
        const val MINUTE = 60_000L
        const val HOUR = 60 * MINUTE
        const val ENDPOINT = "http://127.0.0.1:1"
        const val INTERVAL = 600_000L
        const val SETTLE = 5_000L
        const val NOVELS = 12
        const val READ = 90
    }
}
