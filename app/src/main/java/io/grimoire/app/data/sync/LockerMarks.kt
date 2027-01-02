package io.grimoire.app.data.sync

import io.grimoire.app.data.book.LOCAL_SOURCE_ID
import io.grimoire.reading.sync.BookFetchRule
import io.grimoire.reading.sync.BookRest
import io.grimoire.reading.sync.FetchPause
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.SyncSql
import io.grimoire.reading.sync.decodeHlc

/**
 * What automatic downloads remember on this device, in a table outside Room: which file of which book the reader
 * deleted here, which file rests after a failure, and until when all of them wait.
 *
 * A deletion belongs to the book and the file, not to an account. It survives the switch, a sign-out, another account
 * and the book leaving the library. It ends with a download or an import by hand, and does not apply to another file.
 * All other rows end with the sign-out. The rules are in `docs/sync.md`.
 */
internal object LockerMarks {
    private const val DELETED = "deleted"

    /** The first wait was given. Without this row it is a new device, or a new sign-in. */
    private const val BEGUN = "begun"
    private const val PAUSE = "pause"

    /** The book came by itself. The detail is the stamp of what the account said then of where it was read. */
    private const val ARRIVED = "arrived"

    /** A deletion here while the Book Locker's file is not known. A complete pull that brings a record with a file names it. */
    private const val UNKNOWN_FILE = ""

    private const val TABLE =
        "CREATE TABLE IF NOT EXISTS locker_marks (novelId TEXT NOT NULL, sha256 TEXT NOT NULL, state TEXT NOT NULL, tries INTEGER NOT NULL DEFAULT 0, " +
            "since INTEGER NOT NULL DEFAULT 0, until INTEGER, seq INTEGER NOT NULL DEFAULT 0, detail TEXT, PRIMARY KEY (novelId, sha256))"

    /** For a new database. */
    fun install(sql: SyncSql) = sql.execute(TABLE)

    /**
     * Each time the database opens, before anything reads it. A database without the table is one from before automatic
     * downloads: its source books that have chapters, but neither file nor text, were deleted here and stay away, also
     * those out of the library, which can come back. One that came by sync and was never here has no chapters. The
     * record can be older than the deletion, so the first complete pull names its file too.
     */
    fun update(sql: SyncSql, now: () -> Long = System::currentTimeMillis, random: () -> Double = Math::random) {
        if (sql.query("SELECT 1 FROM sqlite_master WHERE type='table' AND name='locker_marks'") { true }.isNotEmpty()) return
        install(sql)
        // The tables of sync can be older than the files in them.
        val isKnown = sql.query("SELECT 1 FROM pragma_table_info('sync_novels') WHERE name='fileSha256'") { true }.isNotEmpty()
        sql.query(
            "SELECT n.sourceId, n.url FROM novels n WHERE n.sourceId!=$LOCAL_SOURCE_ID " +
                "AND EXISTS (SELECT 1 FROM chapters c WHERE c.novelId=n.id) AND NOT EXISTS (SELECT 1 FROM novel_files f WHERE f.novelId=n.id) " +
                "AND n.id NOT IN (SELECT c.novelId FROM chapter_content t JOIN chapters c ON c.id=t.chapterId)",
        ) { it.long(0)!! to it.text(1)!! }.forEach { (source, url) ->
            val novelId = SyncIds.novelId(source, url)
            mark(sql, novelId, UNKNOWN_FILE)
            if (isKnown) cloudFile(sql, novelId)?.let { mark(sql, novelId, it) }
        }
        begin(sql, update = true, now(), random())
    }

    /** Whether this device has all of the account's library. */
    fun isComplete(sql: SyncSql): Boolean =
        sql.query("SELECT 1 FROM sync_state WHERE fullResync=0 AND cursor IS NOT NULL") { true }.isNotEmpty()

    /**
     * The reader deletes the book here: the file that was [here], the one that the record names, and the one that the
     * Book Locker just said it [holds]. Without [known], its record may be older than what it holds.
     */
    fun deleted(sql: SyncSql, novelId: String, here: String?, known: Boolean, holds: String? = null) {
        sql.execute("DELETE FROM locker_marks WHERE novelId=? AND state NOT IN ('$DELETED', '$ARRIVED')", listOf(novelId))
        val files = setOfNotNull(here, holds, cloudFile(sql, novelId), UNKNOWN_FILE.takeIf { !known || !isComplete(sql) })
        for (file in files) mark(sql, novelId, file)
    }

    private fun cloudFile(sql: SyncSql, novelId: String): String? =
        sql.query("SELECT fileSha256 FROM sync_novels WHERE id=?", listOf(novelId)) { it.text(0) }.singleOrNull()

    private fun mark(sql: SyncSql, novelId: String, sha256: String) =
        sql.execute("INSERT OR REPLACE INTO locker_marks (novelId, sha256, state) VALUES (?, ?, '$DELETED')", listOf(novelId, sha256))

    /** The reader asks for the book, or brings it. That counts, whatever comes of it. */
    fun byHand(sql: SyncSql, novelId: String) =
        sql.execute("DELETE FROM locker_marks WHERE novelId=? AND novelId!=''", listOf(novelId))

    /** What the reader deleted here. Each tap on a book ends its marks, so after one it is what they deleted since. */
    fun isDeletedHere(sql: SyncSql, novelId: String): Boolean =
        sql.query("SELECT 1 FROM locker_marks WHERE novelId=? AND state='$DELETED' LIMIT 1", listOf(novelId)) { true }.isNotEmpty()

    /**
     * After a pull to its end: names the files of books that were deleted while the record was not known. One that this
     * account has no file of stays as it is, for the account that has.
     */
    fun settle(sql: SyncSql) {
        if (!isComplete(sql)) return
        sql.execute(
            "INSERT OR REPLACE INTO locker_marks (novelId, sha256, state) SELECT s.id, s.fileSha256, '$DELETED' FROM locker_marks m " +
                "JOIN sync_novels s ON s.id=m.novelId WHERE m.state='$DELETED' AND m.sha256='$UNKNOWN_FILE' AND s.fileSha256 IS NOT NULL",
        )
        sql.execute(
            "DELETE FROM locker_marks WHERE state='$DELETED' AND sha256='$UNKNOWN_FILE' " +
                "AND novelId IN (SELECT id FROM sync_novels WHERE fileSha256 IS NOT NULL)",
        )
    }

    /** In the transaction that forgets the account. Only what the reader deleted stays. */
    fun signedOut(sql: SyncSql) {
        install(sql)
        sql.execute("DELETE FROM locker_marks WHERE state!='$DELETED'")
    }

    /** SQL for a book of `sync_novels` [record] whose file was deleted here. */
    fun isDeleted(record: String) =
        "EXISTS (SELECT 1 FROM locker_marks m WHERE m.novelId=$record.id AND m.state='$DELETED' AND m.sha256 IN ($record.fileSha256, '$UNKNOWN_FILE'))"

    /**
     * The detail of an unreadable book is a [BookFileProblem]. The answer to a download can come late: it says nothing
     * of a file that was deleted meanwhile, nor of another record: that of the next account has another number.
     */
    fun rest(sql: SyncSql, novelId: String, sha256: String, rest: BookRest) = sql.execute(
        "INSERT OR REPLACE INTO locker_marks (novelId, sha256, state, tries, since, seq, detail) SELECT ?, ?, ?, ?, ?, ?, ? " +
            "WHERE EXISTS (SELECT 1 FROM sync_novels WHERE id=? AND seq=?) AND NOT EXISTS (SELECT 1 FROM locker_marks WHERE novelId=? AND state='$DELETED' AND sha256 IN (?, '$UNKNOWN_FILE'))",
        listOf(novelId, sha256, rest.reason.name, rest.tries.toLong(), rest.since, rest.recordSeq, rest.detail, novelId, rest.recordSeq, novelId, sha256),
    )

    /** The rests, by sync id and file. */
    fun rests(sql: SyncSql): Map<Pair<String, String>, BookRest> = sql.query(
        "SELECT novelId, sha256, state, tries, since, seq FROM locker_marks WHERE novelId!='' AND state NOT IN ('$DELETED', '$ARRIVED')",
    ) { row ->
        val reason = BookRest.Reason.entries.firstOrNull { it.name == row.text(2) } ?: return@query null
        (row.text(0)!! to row.text(1)!!) to BookRest(reason, row.long(3)!!.toInt(), row.long(4)!!, row.long(5)!!)
    }.filterNotNull().toMap()

    /** What the page of a book says of its automatic download: only what the reader can do something about. */
    fun problem(sql: SyncSql, novelId: String, sha256: String): BookFileProblem? {
        val (rest, detail) = sql.query("SELECT state, tries, detail FROM locker_marks WHERE novelId=? AND sha256=?", listOf(novelId, sha256)) {
            (it.text(0) to it.long(1)) to it.text(2)
        }.singleOrNull() ?: return null
        return when (rest.first) {
            BookRest.Reason.WRONG_FILE.name -> BookFileProblem.DAMAGED.takeIf { (rest.second ?: 0L) > 1L }
            BookRest.Reason.UNREADABLE.name -> BookFileProblem.entries.firstOrNull { it.name == detail } ?: BookFileProblem.UNREADABLE
            else -> null
        }
    }

    fun pause(sql: SyncSql): FetchPause? = sql.query("SELECT detail, tries, since, until FROM locker_marks WHERE novelId='' AND sha256='$PAUSE'") { row ->
        FetchPause.Reason.entries.firstOrNull { it.name == row.text(0) }?.let { FetchPause(it, row.long(1)!!.toInt(), row.long(2)!!, row.long(3)) }
    }.singleOrNull()

    fun setPause(sql: SyncSql, pause: FetchPause?) {
        sql.execute("DELETE FROM locker_marks WHERE novelId='' AND sha256='$PAUSE'")
        if (pause != null) sql.execute(
            "INSERT INTO locker_marks (novelId, sha256, state, tries, since, until, detail) VALUES ('', '$PAUSE', '$PAUSE', ?, ?, ?, ?)",
            listOf(pause.tries.toLong(), pause.since, pause.until, pause.reason.name),
        )
    }

    /** Before the first automatic download of a device or of a sign-in, so that many devices do not ask at once. */
    fun begin(sql: SyncSql, update: Boolean = false, now: Long, random: Double) {
        if (sql.query("SELECT 1 FROM locker_marks WHERE novelId='' AND sha256='$BEGUN'") { true }.isNotEmpty()) return
        sql.execute("INSERT INTO locker_marks (novelId, sha256, state) VALUES ('', '$BEGUN', '$BEGUN')")
        setPause(sql, BookFetchRule.beginning(update, now, random))
    }

    /** The book comes by itself: in the transaction that stores its chapters. */
    fun arrived(sql: SyncSql, novelId: String) = sql.execute(
        "INSERT OR REPLACE INTO locker_marks (novelId, sha256, state, detail) SELECT id, '$ARRIVED', '$ARRIVED', hlc FROM sync_resumes WHERE id=?",
        listOf(novelId),
    )

    /**
     * Whether [resume] was there before its book came by itself. Continue follows it then, but that the file came is no
     * news for History, nor for the order of the library.
     */
    fun isOldNews(sql: SyncSql, resume: SyncRecord.Resume): Boolean =
        sql.query("SELECT detail FROM locker_marks WHERE novelId=? AND sha256='$ARRIVED'", listOf(resume.novelId)) { it.text(0) }
            .singleOrNull()?.let { resume.hlc <= decodeHlc(it) } == true
}
