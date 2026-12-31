package io.grimoire.app.data.reading

import io.grimoire.app.data.local.AppDatabase
import io.grimoire.app.data.local.dao.UNLISTED_CHAPTERS
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.sync.ExchangeBook
import io.grimoire.app.data.sync.hasChapterProtection
import io.grimoire.app.data.sync.LibraryMirror
import io.grimoire.app.data.sync.RoomSyncDatabase
import io.grimoire.app.data.sync.SourceChapters
import io.grimoire.reading.place.effectivePlace
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncLimits
import io.grimoire.reading.sync.SyncRecords
import io.grimoire.reading.sync.SyncSql
import io.grimoire.reading.sync.SyncState
import javax.inject.Inject

/** Local history uses the phone clock. A synced resume uses the service clock. */
internal data class ContinueTiming(val markedAt: Long? = null, val serviceOffset: Long = 0L)

class ContinueResets @Inject constructor(private val database: AppDatabase) {
    // Even marking an already-unread chapter writes a receipt.
    internal val changes = database.invalidationTracker.createFlow("reading_state_receipts", "novels")

    internal suspend fun times(source: Long, url: String, chapters: List<ChapterEntity>): ContinueTiming {
        val id = chapters.firstOrNull()?.novelId ?: return ContinueTiming()
        val checkReset = chapters.all { !it.read && effectivePlace(it.read, it.readProgress.toDouble()) == 0.0 }
        return RoomSyncDatabase(database).transaction { sql -> times(sql, id, source, url, checkReset) }
    }

    internal companion object {
        // read_requests is temporary and only used with sync. Keep one timestamp independent
        // of the account, including when a book is marked unread while signed out.
        fun install(sql: SyncSql) {
            sql.execute("CREATE TABLE IF NOT EXISTS continue_resets(" +
                "novelId INTEGER PRIMARY KEY REFERENCES novels(id) ON DELETE CASCADE, markedAt INTEGER NOT NULL)")
        }

        fun remember(sql: SyncSql, novelId: Long, at: Long) {
            install(sql)
            sql.execute(
                "INSERT OR REPLACE INTO continue_resets(novelId,markedAt) SELECT ?,? " +
                    "WHERE NOT EXISTS (SELECT 1 FROM continue_resets WHERE novelId=? AND markedAt BETWEEN ? AND ?) " +
                    "AND NOT EXISTS (SELECT 1 FROM chapters WHERE novelId=? AND (read=1 OR (readProgress>0 AND readProgress<1)) " +
                    // What another edition left here is not in the list the reader marked unread.
                    "AND id NOT IN ($UNLISTED_CHAPTERS))",
                listOf(novelId, at, novelId, at, System.currentTimeMillis(), novelId),
            )
        }

        fun times(
            sql: SyncSql, novelId: Long, source: Long, url: String, checkReset: Boolean = true,
            now: Long = System.currentTimeMillis(), hasLocalResets: Boolean = true,
        ): ContinueTiming {
            val state = sql.query("SELECT account,deviceId,serverTime,wallAtServerTime FROM sync_state WHERE id=1") {
                SyncState(it.text(0)!!, it.text(1)!!, serverTime = it.long(2), wallAtServerTime = it.long(3))
            }.firstOrNull()
            val shift = state?.time(0) ?: 0L
            if (!checkReset) return ContinueTiming(serviceOffset = shift)
            // A corrected clock must not leave a future reset ahead of the next opening.
            val local = if (!hasLocalResets) null else sql.query("SELECT markedAt FROM continue_resets WHERE novelId=? AND markedAt<=?",
                listOf(novelId, now)) { it.long(0) }.firstOrNull()
            val wire = LibraryMirror.wireSource(source, url)
            val remote = if (state != null && wire != null && SyncLimits.url(url) != null) {
                val id = SyncIds.novelId(wire, url)
                val chapters = SourceChapters(sql)
                val book = if (sql.hasChapterProtection()) ExchangeBook.read(sql, novelId, persist = false) else null
                val sourceBook = chapters.has(novelId)
                SyncRecords(sql).lastUnreadAt(id) { record ->
                    book?.accepts(record) != false && when {
                        !sourceBook -> true
                        // The book has moved, and the next sync has yet to say this at the new address.
                        chapters.isEarlier(novelId, record.chapterUrl) ->
                            chapters.chapterAt(novelId, record.chapterUrl, record.chapterTitle, record.hlc) != null
                        else -> !chapters.isOfAnother(novelId, id, record.chapterId, record.chapterTitle, record.hlc)
                    }
                }
            } else null
            return ContinueTiming(listOfNotNull(local, remote?.minus(shift)).maxOrNull(), shift)
        }
    }
}
