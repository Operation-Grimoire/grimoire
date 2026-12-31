package io.grimoire.app.data.backup

import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import io.grimoire.app.data.book.absentChapterAddress
import io.grimoire.app.data.book.isAbsentChapter
import io.grimoire.app.data.local.AppDatabase
import io.grimoire.app.data.local.dao.ChapterDao
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.ChapterCopy
import io.grimoire.app.data.sync.ExchangeBook
import io.grimoire.app.data.sync.LibraryMirror
import io.grimoire.reading.Direction
import io.grimoire.reading.Label
import io.grimoire.reading.Outcome
import io.grimoire.reading.Reason
import io.grimoire.reading.decideBackup
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import io.grimoire.app.data.sync.SourceChapters
import io.grimoire.app.data.sync.SupportSyncSql
import io.grimoire.app.data.sync.SyncIncognito
import io.grimoire.reading.sync.SyncSql

/**
 * The chapters of the novel in row [novelId] that something was read of. The reader may be in
 * Incognito right now, so what is private of them is read in the same transaction.
 */
internal suspend fun AppDatabase.backupChapters(
    novelId: Long, review: () -> Unit = {}, omit: (Int) -> Unit = {},
): List<BackupChapter> = withTransaction {
    val sql = SupportSyncSql(openHelper.writableDatabase)
    val book = ExchangeBook.read(sql, novelId) ?: return@withTransaction emptyList()
    // A chapter that simply left the list was never part of this backup format.
    val copies = sql.query(
        "SELECT COUNT(*) FROM chapter_holds WHERE novelId=? AND account IS NULL AND kind='COPY' " +
            "AND reason NOT IN ('SAVED','MARK')", listOf(novelId),
    ) { it.long(0)!!.toInt() }.single()
    if (copies > 0) {
        review()
        omit(copies)
    }
    val private = SyncIncognito.kept(openHelper.writableDatabase, novelId)
    chapterDao().getBackupChaptersOnce(novelId).mapNotNull { c ->
        val decision = decideBackup(Direction.OUT, book.evidence(c.url, expected = c.id,
            privateValue = c.id in private.marks || c.id in private.places))
        if (decision.outcome == Outcome.HOLD || decision.outcome == Outcome.REJECT) {
            omit(1)
            return@mapNotNull null
        }
        BackupChapter(
            url = c.url,
            name = c.name,
            uploadDate = c.uploadDate,
            chapterNumber = c.chapterNumber,
            translator = c.translator,
            read = c.read,
            readProgress = c.readProgress,
            readAnchorItemIndex = c.readAnchorItemIndex,
            readAnchorItemOffset = c.readAnchorItemOffset,
            locked = c.locked,
            firstReadAt = c.firstReadAt,
            wordCount = c.wordCount,
            privateMark = private.marks[c.id] ?: 0,
            privatePlace = c.id in private.places,
        )
    }
}

/**
 * Puts [chapters] back into the novel in row [novelId]. The backup says what of them is private, not
 * whether Incognito is on while it is restored: first everything as everybody may know it, and then
 * what was read in Incognito on top.
 */
internal suspend fun AppDatabase.restoreChapters(
    novelId: Long, chapters: List<BackupChapter>, origin: RestoreOrigin = RestoreOrigin(),
): Int = withTransaction {
    chapterDao().restoreChapters(openHelper.writableDatabase, novelId, chapters, origin)
}

internal data class RestoreOrigin(
    val digest: String = "",
    val index: Int = 0,
    val repeats: Set<String> = emptySet(),
    val importedAt: Long = System.currentTimeMillis(),
    val occurrences: MutableMap<String, Int> = mutableMapOf(),
)

private val copyCodec = Json { allowSpecialFloatingPointValues = true }

/** Review copies keep the original public and private values together. Never fold by URL first. */
internal fun ExchangeBook.restorable(sql: SyncSql, backup: List<BackupChapter>, origin: RestoreOrigin): List<BackupChapter> {
    val counts = backup.groupingBy { it.url }.eachCount()
    return backup.filterIndexed { ordinal, c ->
        val repeated = counts.getValue(c.url) > 1 || c.url in origin.repeats
        val decision = decideBackup(Direction.IN, evidence(c.url, Label(c.name, c.chapterNumber.toDouble()), repeated, c.isPrivate))
        if (decision.outcome in setOf(Outcome.ALLOW, Outcome.PRIVATE_BACKUP)) return@filterIndexed true
        val original = copyCodec.encodeToString(c)
        // Preserve identical siblings within one file, and recognize them across other files.
        val base = "restore:$localId:" + java.util.UUID.nameUUIDFromBytes(original.toByteArray())
        val occurrence = origin.occurrences.getOrDefault(base, 0) + 1
        origin.occurrences[base] = occurrence
        val key = "$base:$occurrence"
        val place = c.privatePlace || c.readProgress > 0 ||
            (c.readAnchorItemIndex ?: 0) > 0 || (c.readAnchorItemOffset ?: 0) > 0
        val payload = ChapterCopy(c.name, c.chapterNumber,
            mark = c.read || c.privateMark > 0 || c.firstReadAt != null || !place,
            place = place, read = c.read, metadata = mapOf("backup" to listOf(mapOf(
                "chapter" to original, "at" to origin.importedAt.toString(), "file" to origin.digest,
                "book" to origin.index.toString(), "entry" to ordinal.toString(),
            ))))
        val reason = if (repeated) Reason.REPEATED else decision.reason
        sql.execute("INSERT OR IGNORE INTO chapter_holds(itemKey,sourceId,novelUrl,url,novelId,kind,reason,privateValue,payload) " +
            "VALUES(?,?,?,?,?,'COPY',?,?,?)",
            listOf(key, source, url, c.url, localId, reason.name, if (c.isPrivate) 1 else 0, copyCodec.encodeToString(payload)))
        false
    }
}

/** Both passes and the private markers belong to the caller's restore transaction. */
internal suspend fun ChapterDao.restoreChapters(
    db: SupportSQLiteDatabase, novelId: Long, backup: List<BackupChapter>, origin: RestoreOrigin = RestoreOrigin(),
): Int {
    val sql = SupportSyncSql(db)
    val book = requireNotNull(ExchangeBook.read(sql, novelId))
    val safe = book.restorable(sql, backup, origin)
    if (safe.isEmpty()) return 0
    val here = getChaptersOnce(novelId).associateBy { it.url }
    val chapters = ofThisEdition(sql, novelId, here.values, safe)
    val public = chapters.map { c -> mergeBackupChapter(c.withoutPrivate(isHere = c.url in here), here[c.url], novelId) }
    LibraryMirror.supersedeMarkActions(sql, public.mapNotNull { merged ->
        here[merged.url]?.takeIf { it.read != merged.read || it.firstReadAt != merged.firstReadAt }?.id
    })
    SyncIncognito.marking(db, private = false) { restoreChapters(public) }
    keepUnlisted(sql, novelId)
    ExchangeBook.read(sql, novelId)
    val private = chapters.filter { it.isPrivate }.ifEmpty { return chapters.size }
    val rows = getChaptersOnce(novelId).associateBy { it.url }
    val beforePrivateChangeId = LibraryMirror.maxChangeId(sql)
    val privateUpdates = private.mapNotNull { c ->
        rows[c.url]?.let { row ->
            val merged = mergePrivate(c, row, isNew = c.url !in here)
            if (merged != row) Triple(c, row, merged) else null
        }
    }
    LibraryMirror.supersedeMarkActions(sql, privateUpdates.mapNotNull { (_, before, merged) ->
        before.id.takeIf { before.read != merged.read || before.firstReadAt != merged.firstReadAt }
    })
    SyncIncognito.marking(db, private = true) {
        upsertAll(privateUpdates.map { it.third })
    }
    // An already-read chapter can acquire only a private date. That write also
    // fires the read trigger and needs exactly the same protection as a new read.
    for ((c, before, merged) in privateUpdates) {
        val addedDate = merged.firstReadAt != null && merged.firstReadAt != before.firstReadAt
        if (c.privateMark > 0 && (merged.read != before.read || addedDate)) {
            val onlyHere = if (addedDate) LibraryMirror.ONLY_HERE_DATED else 1
            SyncIncognito.keepMark(db, before.id, merged.read, onlyHere, afterChangeId = beforePrivateChangeId)
        }
    }
    // A chapter that was unread here before the restore did not change, so no private write ran on it.
    private.filter { it.privateMark > 0 && !it.read && here[it.url]?.read != true }.forEach {
        SyncIncognito.keepUnread(db, rows.getValue(it.url).id)
    }
    return chapters.size
}

/**
 * The backup can come from another edition of a source EPUB than the one [here], with other chapters at the same
 * addresses. A mark goes to a chapter of that name only: the one at its address, or the only one that has it, when it
 * is more than a number. The others are kept beside the list, as when this device takes another edition.
 */
internal fun ofThisEdition(sql: SyncSql, novelId: Long, here: Collection<ChapterEntity>, backup: List<BackupChapter>): List<BackupChapter> {
    val known = SourceChapters(sql)
    if (here.none { known.has(novelId, it.id) }) return backup
    val rows = here.associateBy { it.url }
    // The same backup restored again meets what it left the first time.
    val aside = here.filter { isAbsentChapter(it.url) }.associateByTo(HashMap()) { it.name to it.chapterNumber }.mapValues { it.value.url }
    fun fits(chapter: BackupChapter) = rows[chapter.url]
        ?.takeIf { !isAbsentChapter(it.url) && !known.isOfAnother(novelId, it.id, chapter.name, null) }
    val taken = backup.mapNotNullTo(HashSet()) { fits(it)?.url }
    return backup.map { chapter ->
        val row = rows[chapter.url]
        val same = fits(chapter) ?: known.named(novelId, chapter.name)?.takeIf(taken::add)?.let(rows::get)
        if (same != null) chapter.copy(url = same.url, name = same.name, chapterNumber = same.chapterNumber)
        else if (row != null && isAbsentChapter(row.url)) chapter
        else chapter.copy(url = aside[chapter.name to chapter.chapterNumber] ?: chapter.url.takeIf(::isAbsentChapter) ?: absentChapterAddress())
    }
}

/** What [ofThisEdition] and a backup with such chapters bring is not in the list. */
private fun keepUnlisted(sql: SyncSql, novelId: Long) = sql.execute(
    "INSERT OR IGNORE INTO source_chapter_identities (chapterId, text, pictures, titles, listed, others) " +
        "SELECT id, '', '', replace(name, char(10), ' '), 0, '' FROM chapters WHERE novelId = ? AND url GLOB 'absent:*'",
    listOf(novelId),
)
