package io.grimoire.app.data.sync

import io.grimoire.app.data.local.dao.RELEASE_MARK
import io.grimoire.app.data.local.dao.REQUEST_READ
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.reading.sync.ChapterProgress
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.SyncClock
import io.grimoire.reading.sync.SyncDevice
import io.grimoire.reading.sync.SyncEdit
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.SyncSession
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/** What is read in incognito is never sent: not then, not when it is over, and not after a sign-in. */
@OptIn(ExperimentalCoroutinesApi::class)
class PrivateMarksTest {
    private val remote = StandInRemote()
    private val install = LibraryInstall(remote, Random(1), Random(2))
    private val database = install.database
    private val incognito = IncognitoSwitch(database)
    private val novel = install.save(NovelEntity(sourceId = 17, url = "/n/1", title = "Novel 1", favorite = true))
    private val novelId = SyncIds.novelId(17L, "/n/1")
    private var stamp = 1_000L

    init {
        for (n in 1..4) install.save(ChapterEntity(novelId = novel, url = "/c/$n", name = "Chapter $n", chapterNumber = n.toFloat()))
    }

    private fun TestScope.runner() = SyncRunner(
        database = database, scope = backgroundScope, device = SyncDevice(SyncDevice.Platform.ANDROID, "1.0"),
        remoteFor = { remote }, clock = SyncClock.wallOnly { testScheduler.currentTime + 1_700_000_000_000 }, random = Random(1),
    )

    private fun connection(account: String = "owner") = SyncConnection(SyncSession(account, "http://127.0.0.1:1") { "token" })

    /** The reader finishes the chapter. */
    private fun finish(chapter: Int) {
        install.exec("UPDATE chapters SET readProgress = 0.97 WHERE id = ?", chapter.toLong())
        install.exec("UPDATE chapters SET read = 1, firstReadAt = COALESCE(firstReadAt, $PRIVATELY) WHERE id = ? AND read = 0", chapter.toLong())
        install.exec("UPDATE chapters SET readProgress = 1.0 WHERE id = ?", chapter.toLong())
    }

    private fun mark(chapter: Int, read: Boolean) = install.exec("UPDATE chapters SET read = ? WHERE id = ?", if (read) 1L else 0L, chapter.toLong())

    /** What the app does for "mark read" and "mark unread" outside incognito, after the row. */
    private fun ask(chapter: Int, read: Boolean) {
        if (install.long("SELECT COUNT(*) FROM read_requests WHERE chapterId = ? AND onlyHere = 2", chapter.toLong()) == 1L) {
            install.exec("UPDATE chapters SET firstReadAt = ? WHERE id = ?", if (read) OPENLY else null, chapter.toLong())
        }
        mark(chapter, read)
        install.exec(RELEASE_MARK.replace(Regex(":\\w+"), "?"), chapter.toLong())
        install.exec("DELETE FROM read_requests WHERE chapterId = ?", chapter.toLong())
        install.exec(REQUEST_READ.replace(Regex(":\\w+"), "?"), chapter.toLong(), if (read) 1L else 0L, stamp)
    }

    private suspend fun privately(block: () -> Unit) {
        incognito.set(true)
        block()
        incognito.set(false)
    }

    private fun kept(): List<String> =
        database.sql.query("SELECT chapterId, read, at, onlyHere FROM read_requests ORDER BY 1") { "${it.long(0)}|${it.long(1)}|${it.long(2)}|${it.long(3)}" }

    private fun isRead(chapter: Int) = install.long("SELECT read FROM chapters WHERE id = ?", chapter.toLong()) == 1L

    private fun sent(url: String = "/c/1") = remote.sent.map { it.edit }.filterIsInstance<SyncEdit.PutChapterState>().filter { it.chapterUrl == url }

    private fun record(chapter: Int, read: Boolean, progress: Double? = null, url: String = "/c/$chapter") = SyncRecord.ChapterState(
        SyncIds.chapterId(novelId, url), novelId, url, read = read, progress = progress?.let { ChapterProgress(it) },
        seq = ++stamp, hlc = Hlc(1_600_000_000_000 + stamp, 0, "dev_desktop"),
    )

    private suspend fun TestScope.synced() = runner().also { it.start(connection()); runCurrent(); remote.sent.clear() }

    @Test fun aChapterFinishedInIncognitoIsNeverSent() = runTest {
        val runner = synced()
        privately { finish(1) }
        runner.syncNow()
        runCurrent()
        assertEquals(emptyList<SyncEdit>(), sent())
        assertTrue(isRead(1))
        // Nothing that says when, and nothing but the chapter that has to be known.
        assertEquals(listOf("1|1|0|2"), kept())
        // One finished after it goes as always.
        finish(2)
        runner.syncNow()
        runCurrent()
        assertEquals(listOf(true), sent("/c/2").mapNotNull { it.read?.read })
        assertEquals(emptyList<SyncEdit>(), sent())
    }

    @Test fun aNewsOfTheChapterFromAnotherDeviceDoesNotPushItOut() = runTest {
        val runner = synced()
        privately { finish(1) }
        remote.changes += record(1, read = false, progress = 0.3)
        runner.syncNow()
        runCurrent()
        assertTrue("It stays read here", isRead(1))
        assertEquals(listOf("1|1|0|2"), kept())
        // Also when the other device is at the very end of it without having marked it.
        remote.changes += record(1, read = false, progress = 1.0)
        runner.syncNow()
        runCurrent()
        runner.syncNow()
        runCurrent()
        assertTrue(isRead(1))
        assertEquals(emptyList<SyncEdit>(), sent())
        // Read there as well, it is no secret any more.
        remote.changes += record(1, read = true)
        runner.syncNow()
        runCurrent()
        assertEquals(emptyList<String>(), kept())
        assertTrue(isRead(1))
        assertEquals(emptyList<SyncEdit>(), sent())
    }

    @Test fun theFirstSyncAfterSigningInDoesNotSendIt() = runTest {
        // Nobody signed in, and none ever was.
        privately { finish(1) }
        finish(2)
        val runner = runner()
        runner.start(connection())
        runCurrent()
        assertEquals(emptyList<SyncEdit>(), sent())
        assertTrue(sent("/c/2").any { it.read?.read == true })

        // Signing out keeps this one thing, and what is read while signed out is kept back too.
        ask(3, read = false)
        runner.leave()
        assertEquals(listOf("1|1|0|2"), kept())
        privately { finish(4) }
        remote.sent.clear()
        runner.start(connection())
        runCurrent()
        assertEquals(emptyList<SyncEdit>(), sent() + sent("/c/4"))

        // The same library for another account.
        runner.leave()
        remote.sent.clear()
        runner.start(connection("another"), takeLibrary = true)
        runCurrent()
        assertTrue(sent("/c/2").any { it.read?.read == true })
        assertEquals(emptyList<SyncEdit>(), sent() + sent("/c/4"))
    }

    @Test fun aQueueThatIsMadeAgainDoesNotHoldIt() = runTest {
        val runner = synced()
        privately { finish(1) }
        runner.stop()
        database.transaction { sql ->
            sql.execute("DELETE FROM sync_outbox")
            LibraryMirror(Random(3)).uninstall(sql)
        }
        remote.sent.clear()
        runner.start(connection())
        runCurrent()
        assertEquals(emptyList<SyncEdit>(), sent())
        // The novel leaves the library and enters it again.
        install.exec("UPDATE novels SET favorite = 0")
        runner.syncNow()
        runCurrent()
        install.exec("UPDATE novels SET favorite = 1")
        runner.syncNow()
        runCurrent()
        assertEquals(emptyList<SyncEdit>(), sent())
    }

    @Test fun itFollowsTheChapterToAnotherAddress() = runTest {
        val runner = synced()
        privately { finish(1) }
        install.exec("UPDATE chapters SET url = '/moved/1', name = 'The first' WHERE id = 1")
        runner.syncNow()
        runCurrent()
        assertEquals(emptyList<SyncEdit>(), sent() + sent("/moved/1"))
        assertEquals(listOf("1|1|0|2"), kept())
        assertTrue(isRead(1))
        // With the chapter goes what is kept of it.
        install.exec("DELETE FROM chapters WHERE id = 1")
        assertEquals(emptyList<String>(), kept())
    }

    @Test fun readingItAgainOutsideIncognitoSendsIt() = runTest {
        remote.serverTime = OPENLY
        val runner = synced()
        privately { finish(1) }
        // Looking into it is not reading it to the end: only the place goes.
        install.exec("UPDATE chapters SET readProgress = 0.4 WHERE id = 1")
        runner.syncNow()
        runCurrent()
        assertEquals(listOf(null to 0.4), sent().map { it.read?.read to it.progress?.fraction })
        assertEquals(listOf("1|1|0|2"), kept())
        remote.sent.clear()
        finish(1)
        runner.syncNow()
        runCurrent()
        assertEquals(listOf(true), sent().map { it.read?.read })
        assertEquals(emptyList<String>(), kept())
        assertTrue("Nor when it was read before", sent().single().firstReadAt!! > PRIVATELY)
    }

    @Test fun markingItOutsideIncognitoSendsIt() = runTest {
        val runner = synced()
        privately { finish(1); finish(2) }
        // "Mark all as read", where it already is.
        ask(1, read = true)
        runner.syncNow()
        runCurrent()
        assertEquals(listOf(true to OPENLY), sent().map { it.read?.read to it.firstReadAt })
        assertEquals(listOf("1|1|$stamp|0", "2|1|0|2"), kept())
        // Marked unread it is as sync has it: nothing to send, and nothing to keep back.
        remote.sent.clear()
        mark(2, read = false)
        assertEquals(1, kept().size)
        runner.syncNow()
        runCurrent()
        assertEquals(emptyList<SyncEdit>(), sent("/c/2"))
    }

    @Test fun aFirstReadThatAReadChapterGetsInIncognitoIsKeptBackToo() = runTest {
        // Marked read by an older version, or restored: without a time.
        mark(1, read = true)
        val runner = synced()
        privately { install.exec("UPDATE chapters SET firstReadAt = $PRIVATELY WHERE id = 1") }
        runner.syncNow()
        runCurrent()
        assertEquals(emptyList<SyncEdit>(), sent())
        assertEquals(listOf("1|1|0|2"), kept())
        // The place it is read at later goes alone.
        install.exec("UPDATE chapters SET readProgress = 0.4 WHERE id = 1")
        runner.syncNow()
        runCurrent()
        assertEquals(listOf(null to null), sent().map { it.read?.read to it.firstReadAt })
    }

    @Test fun aMovedChapterMarkedUnreadInIncognitoIsNotSentUnderItsNewAddress() = runTest {
        finish(1)
        val runner = synced()
        privately { mark(1, read = false) }
        install.exec("UPDATE chapters SET url = '/moved/1' WHERE id = 1")
        runner.syncNow()
        runCurrent()
        assertEquals(emptyList<SyncEdit>(), sent("/moved/1").filter { it.read != null || it.firstReadAt != null })
        // Another device brings the chapter under the new address, still read: it stays as it was marked here.
        remote.changes += record(1, read = true, url = "/moved/1")
        runner.syncNow()
        runCurrent()
        assertTrue(!isRead(1))
        assertEquals(listOf("1|0|0|1"), kept())
    }

    @Test fun aChapterMarkedReadAndUnreadInIncognitoDoesNotSayWhenItWasRead() = runTest {
        privately { finish(1); mark(1, read = false) }
        val runner = synced()
        runner.syncNow()
        runCurrent()
        assertEquals(emptyList<Long>(), remote.sent.map { it.edit }.filterIsInstance<SyncEdit.PutChapterState>().mapNotNull { it.firstReadAt })
        // Read for the first time as far as anybody knows.
        install.exec("UPDATE chapters SET read = 1, firstReadAt = COALESCE(firstReadAt, $OPENLY) WHERE id = 1")
        runner.syncNow()
        runCurrent()
        assertEquals(listOf(OPENLY), sent().mapNotNull { it.firstReadAt })
    }

    @Test fun aMarkOfUnreadInIncognitoStaysHereToo() = runTest {
        finish(1)
        val runner = synced()
        remote.changes += record(1, read = true, progress = 1.0)
        runner.syncNow()
        runCurrent()
        privately { mark(1, read = false) }
        remote.changes += record(1, read = true, progress = 0.5)
        runner.syncNow()
        runCurrent()
        assertTrue(!isRead(1))
        assertEquals(emptyList<SyncEdit>(), sent())
        // Marked back in incognito, there is nothing left to keep.
        privately { mark(1, read = true) }
        assertEquals(emptyList<String>(), kept())
    }

    @Test fun whatSyncWritesDuringIncognitoIsNotTakenForPrivate() = runTest {
        val runner = synced()
        incognito.set(true)
        remote.changes += record(1, read = true)
        runner.syncNow()
        runCurrent()
        incognito.set(false)
        assertTrue(isRead(1))
        assertEquals(emptyList<String>(), kept())
    }

    /** `BackupManager` writes the chapter as everybody may know it, and then this on top, for a chapter that is new here too. */
    @Test fun whatABackupHoldsOfIncognitoComesBackAsPrivate() = runTest {
        val runner = synced()
        val chapter = install.save(ChapterEntity(novelId = novel, url = "/c/9", name = "Chapter 9"))
        database.transaction {
            SyncIncognito.marking(database.support, private = true) {
                install.exec("UPDATE chapters SET read = 1, readProgress = 1.0, firstReadAt = $PRIVATELY WHERE id = ?", chapter)
            }
        }
        assertEquals(false, SyncIncognito.isOn(database.support))
        val kept = SyncIncognito.kept(database.support, novel)
        assertEquals(mapOf(chapter to 2), kept.marks)
        assertEquals(setOf(chapter), kept.places)
        runner.syncNow()
        runCurrent()
        assertEquals(emptyList<SyncEdit>(), sent("/c/9"))
        assertTrue(isRead(chapter.toInt()))
    }

    @Test fun aNovelMovedToAnotherSourceTakesItAlong() = runTest {
        val runner = synced()
        val target = install.save(NovelEntity(sourceId = 18, url = "/m/1", title = "Novel 1", favorite = true))
        val chapter = install.save(ChapterEntity(novelId = target, url = "/m/c/1", name = "Chapter 1"))
        privately { finish(1) }
        install.exec("UPDATE chapters SET read = 1, firstReadAt = 1700000000000, readProgress = 1.0 WHERE id = ?", chapter)
        SyncIncognito.follow(database.support, 1, chapter)
        runner.syncNow()
        runCurrent()
        assertEquals(emptyList<SyncEdit>(), sent("/m/c/1") + sent())
    }

    private companion object {
        const val PRIVATELY = 1_699_000_000_000
        const val OPENLY = 1_700_000_000_000
    }
}
