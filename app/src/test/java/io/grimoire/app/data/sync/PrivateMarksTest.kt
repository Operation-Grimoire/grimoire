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

/**
 * Verifies the Incognito sync rules:
 * - Manual read/unread marks made in Incognito are saved and sent like any other (no new `onlyHere` rows).
 * - Places (`readProgress`) and chapter opens (`reading_history`) written during Incognito are still blocked
 *   from syncing as a second lock behind the reader.
 * - Legacy `onlyHere` marks left by older versions or restored from older backups stay protected on the device.
 */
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

    /** The reader finishes the chapter outside Incognito. */
    private fun finish(chapter: Int) {
        install.exec("UPDATE chapters SET readProgress = 0.97 WHERE id = ?", chapter.toLong())
        install.exec("UPDATE chapters SET read = 1, firstReadAt = COALESCE(firstReadAt, $PRIVATELY) WHERE id = ? AND read = 0", chapter.toLong())
        install.exec("UPDATE chapters SET readProgress = 1.0 WHERE id = ?", chapter.toLong())
    }

    /** Seeds a legacy private mark (`onlyHere = 1` or `2`) left behind by an older app version. */
    private suspend fun legacyPrivateMark(
        chapter: Int,
        read: Boolean = true,
        firstReadAt: Long? = if (read) PRIVATELY else null,
        onlyHere: Int = if (firstReadAt != null) LibraryMirror.ONLY_HERE_DATED else 1,
        withPrivateProgress: Boolean = false,
    ) {
        LibraryMirror.watchPrivately(database.sql)
        if (withPrivateProgress) {
            incognito.set(true)
            install.exec("UPDATE chapters SET readProgress = 1.0 WHERE id = ?", chapter.toLong())
            incognito.set(false)
        }
        install.exec(
            "UPDATE chapters SET read = ?, firstReadAt = ? WHERE id = ?",
            if (read) 1L else 0L, firstReadAt, chapter.toLong(),
        )
        SyncIncognito.keepMark(database.support, chapter.toLong(), read, onlyHere)
    }

    private fun mark(chapter: Int, read: Boolean) = install.exec("UPDATE chapters SET read = ? WHERE id = ?", if (read) 1L else 0L, chapter.toLong())

    /** What the app does for manual "mark read" and "mark unread" (both outside and inside Incognito). */
    private fun ask(chapter: Int, read: Boolean, firstReadAt: Long = OPENLY) {
        if (install.long("SELECT COUNT(*) FROM read_requests WHERE chapterId = ? AND onlyHere = 2", chapter.toLong()) == 1L) {
            install.exec("UPDATE chapters SET firstReadAt = ? WHERE id = ?", if (read) firstReadAt else null, chapter.toLong())
        } else if (read) {
            install.exec("UPDATE chapters SET firstReadAt = COALESCE(firstReadAt, ?) WHERE id = ?", firstReadAt, chapter.toLong())
        }
        mark(chapter, read)
        install.exec(RELEASE_MARK.replace(Regex(":\\w+"), "?"), chapter.toLong())
        install.exec("DELETE FROM read_requests WHERE chapterId = ?", chapter.toLong())
        install.exec(REQUEST_READ.replace(Regex(":\\w+"), "?"), chapter.toLong(), if (read) 1L else 0L, stamp)
    }

    private suspend fun inIncognito(block: () -> Unit) {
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

    @Test fun manualMarkInIncognitoIsSentLikeAnyOtherWhileProgressGuardStays() = runTest {
        val runner = synced()
        // Manual mark in Incognito creates NO onlyHere row and sends read + firstReadAt like any other mark.
        inIncognito {
            ask(1, read = true, firstReadAt = OPENLY)
            // Second lock: any progress or history written while Incognito is on stays on the device.
            install.exec("UPDATE chapters SET readProgress = 0.65 WHERE id = 2")
            install.open(novel, "/c/2", OPENLY)
        }
        assertEquals(listOf("1|1|$stamp|0"), kept())
        assertEquals(1L, install.long("SELECT COUNT(*) FROM ${LibraryMirror.INCOGNITO_PROGRESS} WHERE chapterId = 2"))
        runner.syncNow()
        runCurrent()
        assertEquals(listOf(true to OPENLY), sent("/c/1").map { it.read?.read to it.firstReadAt })
        assertEquals(emptyList<SyncEdit>(), sent("/c/2"))
        assertTrue(remote.sent.none { it.edit is SyncEdit.PutResume })
        assertTrue(isRead(1))
    }

    @Test fun manualMarkInIncognitoReleasesLegacyPrivateMarkWithoutLeakingOldDate() = runTest {
        val runner = synced()
        legacyPrivateMark(1, read = true, firstReadAt = PRIVATELY, onlyHere = LibraryMirror.ONLY_HERE_DATED)
        assertEquals(listOf("1|1|0|2"), kept())
        inIncognito {
            ask(1, read = true, firstReadAt = OPENLY)
        }
        runner.syncNow()
        runCurrent()
        assertEquals(listOf(true to OPENLY), sent("/c/1").map { it.read?.read to it.firstReadAt })
        assertEquals(0L, install.long("SELECT COUNT(*) FROM read_requests WHERE chapterId = 1 AND onlyHere > 0"))
    }

    @Test fun aLegacyPrivateMarkIsNeverSent() = runTest {
        val runner = synced()
        legacyPrivateMark(1, withPrivateProgress = true)
        runner.syncNow()
        runCurrent()
        assertEquals(emptyList<SyncEdit>(), sent())
        assertTrue(isRead(1))
        // Nothing that says when, and nothing but the chapter that has to be known.
        assertEquals(listOf("1|1|0|2"), kept())
        // One finished normally goes as always.
        finish(2)
        runner.syncNow()
        runCurrent()
        assertEquals(listOf(true), sent("/c/2").mapNotNull { it.read?.read })
        assertEquals(emptyList<SyncEdit>(), sent())
    }

    @Test fun aNewsOfTheChapterFromAnotherDeviceDoesNotPushLegacyPrivateMarkOut() = runTest {
        val runner = synced()
        legacyPrivateMark(1, withPrivateProgress = true)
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

    @Test fun theFirstSyncAfterSigningInDoesNotSendLegacyPrivateMarks() = runTest {
        // Nobody signed in, and none ever was.
        legacyPrivateMark(1, withPrivateProgress = true)
        finish(2)
        val runner = runner()
        runner.start(connection())
        runCurrent()
        assertEquals(emptyList<SyncEdit>(), sent())
        assertTrue(sent("/c/2").any { it.read?.read == true })

        // Signing out keeps legacy onlyHere rows and drops ordinary read_requests.
        ask(3, read = false)
        runner.leave()
        assertEquals(listOf("1|1|0|2"), kept())
        legacyPrivateMark(4, withPrivateProgress = true)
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

    @Test fun aQueueThatIsMadeAgainDoesNotHoldLegacyPrivateMark() = runTest {
        val runner = synced()
        legacyPrivateMark(1, withPrivateProgress = true)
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

    @Test fun legacyPrivateMarkFollowsTheChapterToAnotherAddress() = runTest {
        val runner = synced()
        legacyPrivateMark(1, withPrivateProgress = true)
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

    @Test fun readingLegacyPrivateChapterAgainOutsideIncognitoSendsIt() = runTest {
        remote.serverTime = OPENLY
        val runner = synced()
        legacyPrivateMark(1, withPrivateProgress = true)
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

    @Test fun markingLegacyPrivateChapterOutsideIncognitoSendsIt() = runTest {
        val runner = synced()
        legacyPrivateMark(1, withPrivateProgress = true)
        legacyPrivateMark(2, withPrivateProgress = true)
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

    @Test fun aLegacyPrivateFirstReadOnAReadChapterIsKeptBackToo() = runTest {
        // Marked read by an older version, or restored: without a time.
        mark(1, read = true)
        val runner = synced()
        legacyPrivateMark(1, read = true, firstReadAt = PRIVATELY, onlyHere = LibraryMirror.ONLY_HERE_DATED)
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

    @Test fun aMovedChapterWithLegacyPrivateUnreadIsNotSentUnderItsNewAddress() = runTest {
        finish(1)
        val runner = synced()
        legacyPrivateMark(1, read = false, firstReadAt = PRIVATELY, onlyHere = 1)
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

    @Test fun aLegacyPrivateDatedUnreadDoesNotSayWhenItWasRead() = runTest {
        legacyPrivateMark(1, read = false, firstReadAt = PRIVATELY, onlyHere = LibraryMirror.ONLY_HERE_DATED)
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

    @Test fun aLegacyPrivateUnreadStaysHereUntilMarkedBack() = runTest {
        finish(1)
        val runner = synced()
        remote.changes += record(1, read = true, progress = 1.0)
        runner.syncNow()
        runCurrent()
        legacyPrivateMark(1, read = false, firstReadAt = PRIVATELY, onlyHere = 1)
        remote.changes += record(1, read = true, progress = 0.5)
        runner.syncNow()
        runCurrent()
        assertTrue(!isRead(1))
        assertEquals(emptyList<SyncEdit>(), sent())
        // Marked back to read by hand (even in Incognito), the legacy row clears.
        inIncognito { mark(1, read = true) }
        assertEquals(emptyList<String>(), kept())
    }

    @Test fun legacyPrivateUnreadSurvivesOfflineProgressBeforeRemoteReadPulls() = runTest {
        val runner = synced()
        // Legacy private unread on a chapter that sync has never held a record for.
        legacyPrivateMark(1, read = false, firstReadAt = null, onlyHere = 1)
        // Offline progress writes (including a second write while a progress-only edit waits) must not clear onlyHere.
        install.exec("UPDATE chapters SET readProgress = 0.3 WHERE id = 1")
        remote.changes += record(1, read = true, progress = 0.2)
        runner.syncNow()
        runCurrent()
        assertTrue("Legacy private unread must survive remote read after offline progress", !isRead(1))
        assertEquals(listOf("1|0|0|1"), kept())
        assertEquals(listOf(null to 0.3), sent("/c/1").map { it.read?.read to it.progress?.fraction })
    }

    @Test fun releasingLegacyPrivateUnreadAdoptsEarlierSyncedFirstReadAt() = runTest {
        val runner = synced()
        legacyPrivateMark(1, read = false, firstReadAt = null, onlyHere = 1)
        remote.changes += record(1, read = true, progress = 1.0).copy(firstReadAt = PRIVATELY)
        runner.syncNow()
        runCurrent()
        assertTrue(!isRead(1))
        // Manually marking read releases onlyHere with a later local timestamp, and must adopt the earlier synced firstReadAt.
        ask(1, read = true, firstReadAt = OPENLY)
        runner.syncNow()
        runCurrent()
        assertEquals(PRIVATELY, install.long("SELECT firstReadAt FROM chapters WHERE id = 1"))
        assertEquals(emptyList<String>(), kept().filter { it.endsWith("|1") || it.endsWith("|2") })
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

    /** `BackupManager` writes the chapter as everybody may know it, and then restores legacy private flags on top. */
    @Test fun whatAnOlderBackupHoldsOfIncognitoComesBackAsPrivate() = runTest {
        val runner = synced()
        val chapter = install.save(ChapterEntity(novelId = novel, url = "/c/9", name = "Chapter 9"))
        database.transaction {
            SyncIncognito.marking(database.support, private = true) {
                install.exec("UPDATE chapters SET read = 1, readProgress = 1.0, firstReadAt = $PRIVATELY WHERE id = ?", chapter)
            }
            SyncIncognito.keepMark(database.support, chapter, read = true, onlyHere = LibraryMirror.ONLY_HERE_DATED)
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

    @Test fun aNovelMovedToAnotherSourceTakesLegacyPrivateMarkAlong() = runTest {
        val runner = synced()
        val target = install.save(NovelEntity(sourceId = 18, url = "/m/1", title = "Novel 1", favorite = true))
        val chapter = install.save(ChapterEntity(novelId = target, url = "/m/c/1", name = "Chapter 1"))
        legacyPrivateMark(1, withPrivateProgress = true)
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
