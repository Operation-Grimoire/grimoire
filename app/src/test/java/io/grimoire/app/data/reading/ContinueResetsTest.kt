package io.grimoire.app.data.reading

import io.grimoire.app.data.backup.BackupNovel
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.sync.LibraryInstall
import io.grimoire.app.data.sync.StandInRemote
import io.grimoire.reading.sync.ChapterProgress
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncRecord
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import java.util.Random

class ContinueResetsTest {
    private val phone = LibraryInstall(StandInRemote(), Random(1), Random(2))
    private val sql = phone.database.sql.also { ContinueResets.install(it) }
    private val id = phone.save(NovelEntity(sourceId = 7, url = "/book", title = "Reading", favorite = true))
    private val wire = SyncIds.novelId(7, "/book")
    private val chapters = (1..4).map {
        ChapterEntity(novelId = id, url = "/$it", name = "Chapter $it", chapterNumber = it.toFloat(), locked = it == 1)
            .also { row -> phone.save(row) }
    }

    private fun target(opened: Long, synced: Boolean = false): String? {
        val resume = if (synced) SyncRecord.Resume(wire, SyncIds.chapterId(wire, "/4"), seq = 1, hlc = Hlc(opened, 0, "other")) else null
        val resolved = resolveResume(7, "/book", chapters, "/4", opened, resume,
            timing = ContinueResets.times(sql, id, 7, "/book"))
        return selectContinueChapter(chapters, resolved)?.url
    }

    @Test fun markAllUnreadStartsAtTheFirstUnlockedChapterEvenWithAnAnchoredFirstParagraph() {
        phone.open(id, "/4", 1000)
        phone.exec("UPDATE chapters SET read=1")
        phone.exec("UPDATE chapters SET readProgress=0,readAnchorItemIndex=1 WHERE url='/4'")
        phone.checkpoint(phone.long("SELECT id FROM chapters WHERE url='/4'")!!)
        phone.exec("UPDATE chapters SET read=0")
        ContinueResets.remember(sql, id, 2000L)
        val timing = ContinueResets.times(sql, id, 7, "/book")
        assertEquals(2000L, timing.markedAt)
        val rows = chapters.map { if (it.url == "/4") it.copy(readAnchorItemIndex = 1) else it }
        val resume = resolveResume(7, "/book", rows, "/4", 1000, null, timing = timing)
        assertEquals("/2", selectContinueChapter(rows, resume)?.url)
    }

    @Test fun signedOutResetOneByOneSurvivesBackupAndLeavesHistoryIntact() {
        phone.open(id, "/4", 1000)
        phone.exec("UPDATE chapters SET read=1, readProgress=1")
        for (i in 1..4) {
            phone.exec("UPDATE chapters SET read=0 WHERE url=?", "/$i")
            ContinueResets.remember(sql, id, 1000L + i)
            if (i < 4) assertNull(ContinueResets.times(sql, id, 7, "/book").markedAt)
        }
        assertEquals("/2", target(1000))
        assertEquals("/4", phone.text("SELECT chapterUrl FROM reading_history"))
        val backup = BackupNovel(7, "/book", "Reading", markedUnreadAt = ContinueResets.times(sql, id, 7, "/book").markedAt)
        val restored = Json.decodeFromString<BackupNovel>(Json.encodeToString(backup))
        phone.exec("DELETE FROM continue_resets")
        assertEquals("/4", target(1000))
        ContinueResets.remember(sql, id, requireNotNull(restored.markedUnreadAt))
        assertEquals("/2", target(1000))
        assertEquals("/4", target(1005))
        assertNull(Json.decodeFromString<BackupNovel>("""{"sourceId":7,"url":"/book","title":"Reading"}""").markedUnreadAt)
    }

    @Test fun aNewLabelWithoutAChangedMarkDoesNotResetTheBookAgain() {
        phone.exec("INSERT INTO sync_state(id,account,deviceId,fullResync,generation) VALUES(1,'a','here',0,1)")
        val prior = SyncRecord.ChapterState(SyncIds.chapterId(wire, "/1"), wire, "/1", read = false,
            seq = 1, hlc = Hlc(1000, 0, "other"), chapterTitle = "Original")
        phone.sync { put(prior, 1) }
        assertEquals("/4", target(1500))
        phone.sync { put(prior.copy(hlc = Hlc(2000, 0, "other"), seq = 2, chapterTitle = "New label"), 1) }
        assertEquals("/4", target(1500))
    }

    @Test fun aMarkAfterALabelStillResetsAndLaterLabelsKeepItsServiceTime() {
        phone.exec("INSERT INTO sync_state(id,account,deviceId,fullResync,generation,serverTime,wallAtServerTime) " +
            "VALUES(1,'a','here',0,1,310000,10000)")
        val read = SyncRecord.ChapterState(SyncIds.chapterId(wire, "/1"), wire, "/1", read = true,
            firstReadAt = 300000, progress = ChapterProgress(1.0), seq = 1, hlc = Hlc(300000, 0, "other"))
        val named = read.copy(chapterNumber = 1.5, seq = 2, hlc = Hlc(301000, 0, "other"))
        val marked = named.copy(read = false, seq = 3, hlc = Hlc(302000, 0, "other"))
        phone.sync { put(read, 1); put(named, 1); put(marked, 1) }
        assertEquals("/2", target(1500))
        assertEquals("/4", target(2500))

        phone.exec("UPDATE sync_state SET wallAtServerTime=11000")
        phone.sync { put(marked.copy(chapterNumber = 2.0, seq = 4, hlc = Hlc(304000, 0, "other")), 1) }
        assertEquals("/2", target(2500))
        assertEquals("/4", target(3500))
        assertEquals("/2", target(301500, synced = true))
        assertEquals("/4", target(302500, synced = true))
    }

    @Test fun aPartialPlacePreventsResetUntilThePlaceChangesWithTheLabel() {
        phone.exec("INSERT INTO sync_state(id,account,deviceId,fullResync,generation) VALUES(1,'a','here',0,1)")
        val partial = SyncRecord.ChapterState(SyncIds.chapterId(wire, "/1"), wire, "/1", read = false,
            firstReadAt = 500, progress = ChapterProgress(0.4), seq = 1, hlc = Hlc(1000, 0, "other"))
        phone.sync { put(partial, 1) }
        val timing = ContinueResets.times(sql, id, 7, "/book")
        val rows = chapters.map { if (it.url == "/1") it.copy(readProgress = 0.4f) else it }
        val resume = resolveResume(7, "/book", rows, "/4", 800, null, timing = timing)
        assertEquals("/4", selectContinueChapter(rows, resume)?.url)

        val reset = partial.copy(progress = ChapterProgress(0.0), chapterTitle = "One", seq = 2, hlc = Hlc(2000, 0, "other"))
        phone.sync { put(reset, 1) }
        assertEquals("/2", target(1500))
        phone.sync { put(reset.copy(chapterTitle = "First", seq = 3, hlc = Hlc(3000, 0, "other")), 1) }
        assertEquals("/4", target(2500))
    }

    @Test fun aCorrectedWallClockDoesNotLeaveAResetInTheFuture() {
        ContinueResets.remember(sql, id, 100_000)
        assertNull(ContinueResets.times(sql, id, 7, "/book", now = 90_000).markedAt)
    }

    @Test fun openingWinnerAndResetUseOneClockEvenWhenThePhoneIsFiveMinutesOff() {
        fun pick(history: Long, service: Long, shift: Long, reset: Long, pending: Boolean = false): String? {
            val remote = SyncRecord.Resume(wire, SyncIds.chapterId(wire, "/4"), seq = 1, hlc = Hlc(service, 0, "other"))
            val resume = resolveResume(7, "/book", chapters, "/3", history, remote, hasPendingLocalResume = pending,
                timing = ContinueTiming(reset, shift))
            return selectContinueChapter(chapters, resume)?.url
        }
        assertEquals("/3", pick(120_000, 401_000, 300_000, 110_000))
        assertEquals("/4", pick(401_000, 120_000, -300_000, 410_000))
        assertEquals("/2", pick(401_000, 120_000, -300_000, 410_000, pending = true))
    }

    @Test fun aSlowPhoneComparesItsOwnResetAndASyncedResetWithTheRightClock() {
        phone.exec("INSERT INTO sync_state(id,account,deviceId,fullResync,generation,serverTime,wallAtServerTime) VALUES(1,'a','here',0,1,9000,1000)")
        ContinueResets.remember(sql, id, 1200)
        assertEquals("/2", target(9100, synced = true))
        assertEquals("/4", target(9300, synced = true))
        fun report(progress: ChapterProgress?) = phone.sync {
            put(SyncRecord.ChapterState(SyncIds.chapterId(wire, "/4"), wire, "/4", read = false,
                progress = progress, seq = 2, hlc = Hlc(9700, 0, "other")), 1)
        }
        report(ChapterProgress(0.0))
        assertEquals("/4", target(1500))
        report(null)
        assertEquals("/2", target(1500))
        assertEquals("/4", target(1800))
    }
}
