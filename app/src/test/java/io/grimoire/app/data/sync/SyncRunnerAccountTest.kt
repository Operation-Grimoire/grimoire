package io.grimoire.app.data.sync

import io.grimoire.app.data.local.entity.CategoryEntity
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.reading.sync.DEFAULT_SEED_CHUNK_SIZE
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.HttpSyncRemote
import io.grimoire.reading.sync.MonotonicAnchor
import io.grimoire.reading.sync.RemoteFailure
import io.grimoire.reading.sync.StampedEdit
import io.grimoire.reading.sync.SyncClock
import io.grimoire.reading.sync.SyncDevice
import io.grimoire.reading.sync.SyncEdit
import io.grimoire.reading.sync.SyncHttpResponse
import io.grimoire.reading.sync.SyncRemote
import io.grimoire.reading.sync.SyncRemoteException
import io.grimoire.reading.sync.SyncSession
import io.grimoire.reading.sync.SyncSessionProvider
import io.grimoire.reading.sync.SyncSql
import io.grimoire.reading.sync.SyncSqlDatabase
import io.grimoire.reading.sync.SyncTransport
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        phone.leave()
        phone.start(connection)
        runCurrent()
        assertEquals(device, install.text("SELECT deviceId FROM sync_state"))
        phone.leave()

        // The same database restored from a backup onto another phone.
        val restored = runner(installation = "another phone")
        restored.start(connection)
        runCurrent()
        assertTrue(restored.status.value is SyncStatus.Synced)
        val fresh = install.text("SELECT deviceId FROM sync_state")!!
        assertTrue(fresh != device)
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

    @Test fun nothingQueuedForOneAccountIsSentForTheNext() = runTest {
        val kept = addNovel(1)
        val removed = addNovel(2)
        val category = install.save(CategoryEntity(name = "Mine", order = 1))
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
        assertEquals(4L, count("sync_outbox"))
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
        val edits = remote.sent.map { it.edit }
        assertEquals(2, edits.size)
        assertEquals(listOf("/n/1" to true), edits.filterIsInstance<SyncEdit.PutNovel>().map { it.novelUrl to it.membership?.inLibrary })
        assertFalse(remote.sent.single { it.edit is SyncEdit.PutCategory } in first)
        assertEquals(emptySet<SyncEdit>(), edits.toSet() intersect first.map { it.edit }.toSet())
        assertEquals(1, first.map { it.hlc.deviceId }.toSet().size)
        assertFalse(remote.sent.any { it.hlc.deviceId == first.first().hlc.deviceId })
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
