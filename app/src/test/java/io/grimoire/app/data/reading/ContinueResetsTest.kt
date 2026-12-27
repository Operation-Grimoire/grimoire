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
