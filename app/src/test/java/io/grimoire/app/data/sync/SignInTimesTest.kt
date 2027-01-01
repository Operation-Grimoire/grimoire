package io.grimoire.app.data.sync

import io.grimoire.app.data.book.bookOf
import io.grimoire.app.data.book.story
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.reading.sync.ChapterProgress
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.Rejection
import io.grimoire.reading.sync.SqlSyncStore
import io.grimoire.reading.sync.SyncSql
import io.grimoire.reading.sync.SyncSqlDatabase
import io.grimoire.reading.sync.SyncEdit
import io.grimoire.reading.sync.SyncFeatures
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.SyncState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Random

/** The time of each mark and place that goes out at a sign-in. The timelines of two devices are in `continue-sync-vectors-first.json`. */
class SignInTimesTest {
    private val clock = TestClock()
    private val t = clock.now
    private val novel = NovelEntity(sourceId = 17, url = "/n/1", title = "One", favorite = true)

    private fun checkQueue(block: LibraryInstall.() -> Unit) {
        val app = LibraryInstall(StandInRemote(), Random(1), Random(2), clock = clock)
        try {
            app.block()
        } finally {
            app.database.close()
        }
    }

    private fun LibraryInstall.enter() {
        clock.now += 60_000
        install()
        sync { saveState(SyncState("owner", "dev_phone")) }
    }

    private fun LibraryInstall.stamps(place: Boolean) = queue().mapNotNull { entry ->
        val edit = entry.edit as? SyncEdit.PutChapterState ?: return@mapNotNull null
        entry.hlc.wallMillis.takeIf { if (place) edit.progress != null else edit.read != null }
    }

    @Test fun aMarkAndAPlaceHaveTheirOwnTimes() = checkQueue {
        val id = save(novel)
        save(ChapterEntity(novelId = id, url = "/c/1", name = "One", read = true, firstReadAt = t, readProgress = .25f))
        open(id, "/c/1", t + 10_000)
        enter()
        assertEquals(listOf(t), stamps(false))
        assertEquals(listOf(t + 10_000), stamps(true))
    }

    @Test fun futureFinishDoesNotInventAFirstReadAtSignIn() = checkQueue {
        val id = save(novel)
        save(ChapterEntity(novelId = id, url = "/c/1", name = "One", read = true, firstReadAt = t + 600_000, readProgress = 1f))
        enter()
        assertEquals(listOf(1577836800000L), stamps(false))
        assertEquals(emptyList<Long>(), edits().filterIsInstance<SyncEdit.PutChapterState>().mapNotNull { it.firstReadAt })
    }

    @Test fun newerOpeningDoesNotDateAnUndatedEnd() = checkQueue {
        val id = save(novel)
        save(ChapterEntity(novelId = id, url = "/c/1", name = "One", read = true, readProgress = 1f))
        open(id, "/c/1", t)
        enter()
        assertEquals(listOf(1577836800000L), stamps(true))
    }

    @Test fun movingFromNumbersBetweenInstallAndCollectionKeepsOpening() = checkQueue {
        val row = novel.copy(id = save(novel))
        val book = bookOf(story("Forest"), story("River"))
        numbered(row, book)
        open(row.id, "/n/1/0", t)
        exec("UPDATE chapters SET readProgress = 0.25 WHERE url = '/n/1/0'")
        enter()
        download(row, book, move = true)
        assertEquals(listOf(t), stamps(true))
    }

    @Test fun aMarkBeforeCollectionDoesNotRedateAnOldPlace() = checkQueue {
        val id = save(novel)
        save(ChapterEntity(novelId = id, url = "/c/1", name = "One", readProgress = .25f))
        open(id, "/c/1", t)
        enter()
        clock.now += 1000
        exec("UPDATE chapters SET read = 1, firstReadAt = ?", clock.now)
        assertEquals(listOf(t), stamps(true))
    }

    @Test fun aWholeListDoesNotOmitDifferentPlaces() = checkQueue {
        val key = SyncIds.novelId(17L, novel.url)
        sync {
            saveState(SyncState("owner", "dev_phone", features = SyncFeatures(chapterMarks = true)))
            for (i in 1..10) {
                val url = "/c/$i"
                put(SyncRecord.ChapterState(SyncIds.chapterId(key, url), key, url, false,
                    progress = ChapterProgress(.5), seq = i.toLong(), hlc = Hlc(t, 0, "dev_other"),
                    chapterTitle = "Ch $i"), 1)
            }
        }
        val id = save(novel)
        for (i in 1..10) {
            save(ChapterEntity(novelId = id, url = "/c/$i", name = "Ch $i", read = true, firstReadAt = t + 2000, readProgress = 1f))
        }
        clock.now += 60_000
        install()
        assertEquals(List(10) { t + 2000 }, stamps(true))
    }

    @Test fun readingUnderAnotherOwnerDoesNotReuseThePreviousMoveOutside() = checkQueue {
        val id = save(novel.copy(favorite = false))
        save(ChapterEntity(novelId = id, url = "/c/1", name = "One"))
        enter()
        open(id, "/c/1", clock.now)
        exec("UPDATE chapters SET readProgress = 0.25")
        uninstall()
        // Sign out, add the book and read on before giving the library to another account.
        clock.now += 10_000
        val opened = clock.now
        exec("UPDATE novels SET favorite = 1")
        open(id, "/c/1", opened)
        exec("UPDATE chapters SET readProgress = 0.75")
        LibraryMirror.forgetAccount(database.sql)
        sync { saveState(SyncState("second", "dev_second")) }
        clock.now += 10_000
        install()
        assertEquals(listOf(opened), stamps(true))
    }

    @Test fun aMoveBeforeCollectionDoesNotRedateAnOldFinish() = checkQueue {
        val id = save(novel)
        save(ChapterEntity(novelId = id, url = "/c/1", name = "One", read = true, firstReadAt = t, readProgress = 1f))
        enter()
        clock.now += 1000
        exec("UPDATE chapters SET readProgress = 0.25")
        assertEquals(listOf(t), stamps(false))
        assertEquals(listOf(clock.now), stamps(true))
    }

    /** The phone signs out of an account in which the chapter is finished, and nobody knows since when. */
    private fun LibraryInstall.finishedAtSignOut(): Long {
        val id = save(novel)
        save(ChapterEntity(novelId = id, url = "/c/1", name = "One", read = true, readProgress = 1f))
        enter()
        val key = SyncIds.novelId(17L, novel.url)
        sync {
            put(SyncRecord.ChapterState(SyncIds.chapterId(key, "/c/1"), key, "/c/1", true, progress = ChapterProgress(1.0), seq = 1, hlc = Hlc(t, 0, "dev_phone")), 1)
            saveState(SyncState("owner", "dev_phone", cursor = "1", fullResync = false))
        }
        uninstall()
        exec("DELETE FROM sync_outbox")
        exec("DELETE FROM sync_state")
        clock.now += 10_000
        return id
    }

    @Test fun unreadWhileSignedOutIsSaidAlsoWhenTheChapterIsMovedInBeforeCollection() = checkQueue {
        finishedAtSignOut()
        val tap = clock.now
        exec("UPDATE chapters SET read = 0, readProgress = 0")
        enter()
        exec("UPDATE chapters SET readProgress = 0.25")
        assertEquals(listOf(tap), stamps(false))
        assertEquals(listOf(clock.now), stamps(true))
    }

    @Test fun aNewRowOfAFinishedChapterIsNotMarkedUnread() = checkQueue {
        val id = finishedAtSignOut()
        exec("DELETE FROM chapters")
        save(ChapterEntity(novelId = id, url = "/c/1", name = "One"))
        enter()
        assertEquals(emptyList<Long>(), stamps(false))
        assertEquals(1L, long("SELECT read FROM chapters"))
    }

    /** As many edits as chapters, each with its mark and its place. An earlier version sent the places once more by themselves. */
    @Test fun aBookOfTenThousandFinishedChapters() {
        for (lists in listOf(false, true)) checkQueue {
            val count = 10_000
            val id = save(novel)
            runBlocking {
                database.transaction {
                    for (i in 1..count) {
                        save(ChapterEntity(novelId = id, url = "/c/$i", name = "Ch $i", read = true, firstReadAt = t - i * 1000, readProgress = 1f))
                        open(id, "/c/$i", t - i * 1000 - 500)
                    }
                }
            }
            clock.now += 60_000
            install()
            sync { saveState(SyncState("owner", "dev_phone", features = SyncFeatures(chapterMarks = lists))) }
            val began = System.nanoTime()
            runBlocking { mirror.seed(store) }
            val millis = (System.nanoTime() - began) / 1_000_000
            val queued = sync { queued(0, 3 * count) }.map { it.edit }.filterIsInstance<SyncEdit.PutChapterState>()
            println("Sign-in with $count finished chapters, lists $lists: ${queued.size} edits collected in $millis ms")
            assertEquals(count, queued.size)
            assertEquals(count, queued.count { it.read != null && it.progress != null })
        }
    }

    @Test fun movingAPartlyReadChapterKeepsTheOlderPlaceTime() = checkQueue {
        val row = novel.copy(id = save(novel))
        val book = bookOf(story("Forest"), story("River"))
        numbered(row, book)
        open(row.id, "/n/1/0", t)
        exec("UPDATE chapters SET readProgress = 0.25 WHERE url = '/n/1/0'")
        // A hand mark later on did not change the place.
        exec("UPDATE chapters SET read = 1, firstReadAt = ? WHERE url = '/n/1/0'", t + 20_000)
        enter()
        download(row, book, move = true)
        assertEquals(listOf(t + 20_000), stamps(false))
        assertEquals(listOf(t), stamps(true))
    }

    @Test fun movingBetweenPagesKeepsTheSecondOpeningTime() = checkQueue {
        val row = novel.copy(id = save(novel))
        val book = bookOf(story("Forest"), story("River"))
        numbered(row, book)
        open(row.id, "/n/1/0", t)
        open(row.id, "/n/1/1", t + 10_000)
        exec("UPDATE chapters SET readProgress = 0.25 WHERE url = '/n/1/0'")
        exec("UPDATE chapters SET readProgress = 0.50 WHERE url = '/n/1/1'")
        enter()
        var moved = false
        val between = object : SyncSqlDatabase {
            override suspend fun <T> transaction(block: suspend (SyncSql) -> T): T {
                val result = database.transaction(block)
                if (!moved) {
                    moved = true
                    download(row, book, move = true)
                }
                return result
            }
        }
        runBlocking { mirror.seed(SqlSyncStore(between, mirror), chunkSize = 2) }
        val second = queue().filter { (it.edit as? SyncEdit.PutChapterState)?.progress?.fraction == .5 }
        assertEquals(listOf(t + 10_000), second.map { it.hlc.wallMillis })
    }

    @Test fun correctedClockDoesNotLoseSignedOutUnread() = checkQueue {
        finishedAtSignOut()
        val since = checkNotNull(long("SELECT since FROM sync_signed_out"))
        clock.now += 600_000
        exec("UPDATE chapters SET read = 0, readProgress = 0")
        clock.now -= 600_000
        enter()
        assertEquals(listOf(since), stamps(false))
    }

    @Test fun correctedClockDoesNotLoseSignedOutPlace() = checkQueue {
        val id = finishedAtSignOut()
        val since = checkNotNull(long("SELECT since FROM sync_signed_out"))
        open(id, "/c/1", clock.now + 600_000)
        exec("UPDATE chapters SET readProgress = 0.25")
        enter()
        assertEquals(listOf(since), stamps(true))
    }

    @Test fun changingAccountAfterClearingEpubHistoryLeavesNoPlaceTime() = checkQueue {
        val row = novel.copy(id = save(novel))
        numbered(row, bookOf(story("Forest"), story("River")))
        open(row.id, "/n/1/0", t)
        exec("UPDATE chapters SET readProgress = 0.25 WHERE url = '/n/1/0'")
        enter()
        assertEquals(listOf(t), stamps(true))
        uninstall()
        exec("DELETE FROM sync_outbox")
        exec("DELETE FROM sync_state")
        exec("DELETE FROM reading_history")
        LibraryMirror.forgetAccount(database.sql)
        sync { saveState(SyncState("second", "dev_second")) }
        install()
        assertEquals(listOf(1577836800000L), stamps(true))
    }

    @Test fun settledRetryStillSendsThePlaceWithTheMark() = checkQueue {
        install()
        sync { saveState(SyncState("owner", "dev_phone", cursor = "1", fullResync = false)) }
        val id = save(novel)
        save(ChapterEntity(novelId = id, url = "/c/1", name = "One"))
        sync { dequeue(queued(0, 20).map { it.position }) }
        open(id, "/c/1", clock.now)
        clock.now += 1000
        exec("UPDATE chapters SET readProgress = 0.25")
        sync {
            val place = queued(0, 20).single { it.edit is SyncEdit.PutChapterState }
            replace(place.copy(rejection = Rejection.OTHER))
        }
        clock.now += 1000
        exec("UPDATE chapters SET read = 1, firstReadAt = ?", clock.now)
        assertEquals(listOf(clock.now), stamps(false))
        assertEquals(listOf(clock.now), stamps(true))
    }

    @Test fun takingBackAFutureFinishBeforeCollectionDoesNotGiveItADate() = checkQueue {
        val id = save(novel)
        save(ChapterEntity(novelId = id, url = "/c/1", name = "One", read = true, firstReadAt = t + 600_000, readProgress = 1f))
        enter()
        clock.now += 1000
        exec("UPDATE chapters SET read = 0, readProgress = 0")
        assertEquals(emptyList<Long>(), edits().filterIsInstance<SyncEdit.PutChapterState>().mapNotNull { it.firstReadAt })
    }
}
