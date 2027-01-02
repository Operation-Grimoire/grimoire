package io.grimoire.app.data.backup

import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import io.grimoire.app.data.book.LOCAL_SOURCE_ID
import io.grimoire.app.data.book.PHONE
import io.grimoire.app.data.book.absentChapterAddress
import io.grimoire.app.data.book.computerChapterAddress
import io.grimoire.app.data.book.computerChapterPlace
import io.grimoire.app.data.book.hasLastingAddress
import io.grimoire.app.data.book.isAbsentChapter
import io.grimoire.app.data.book.keepingDoubt
import io.grimoire.app.data.book.passedPages
import io.grimoire.app.data.book.readOnlyHere
import io.grimoire.app.data.book.sourceChapterPlace
import io.grimoire.app.data.local.AppDatabase
import io.grimoire.app.data.local.dao.CHAPTERS_WITH_READING_QUERY
import io.grimoire.app.data.local.dao.ChapterDao
import io.grimoire.app.data.local.dao.OLD_READING_PLACE
import io.grimoire.app.data.local.dao.oldPlaceIds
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
import io.grimoire.app.data.sync.savedNumbers
import io.grimoire.reading.epub.NumberingApp
import io.grimoire.reading.epub.newPagesRead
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
    val known = SourceChapters(sql)
    val passed = passedPages(sql, novelId)
    val oldPlaces = if (passed.isEmpty()) emptySet() else sql.oldPlaceIds(novelId)
    chapterDao().getBackupChaptersOnce(novelId).mapNotNull { c ->
        // What may have been meant for another chapter, or nobody read, is not handed on.
        if (known.isDoubted(c.id) || c.id in passed && c.readProgress <= 0 && c.id !in oldPlaces) return@mapNotNull null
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
            read = c.read && c.id !in passed,
            readProgress = c.readProgress,
            readAnchorItemIndex = c.readAnchorItemIndex,
            readAnchorItemOffset = c.readAnchorItemOffset,
            locked = c.locked,
            firstReadAt = c.firstReadAt,
            wordCount = c.wordCount,
            privateMark = private.marks[c.id]?.takeIf { c.id !in passed } ?: 0,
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
    /** The app that wrote the backup, when it says so. The two numbered the chapters of an EPUB differently. */
    val app: NumberingApp? = null,
    /** Whether the source of the novel has whole EPUB files. Null when it is not installed. */
    val epub: Boolean? = null,
    val progressKind: BackupProgress = BackupProgress.TEXT,
)

internal enum class BackupProgress { LAST_VISIBLE, LAST_VISIBLE_OR_SYNCED, TEXT }

// Format 2 spans both meanings. A local beta build can carry the regular release's code.
internal val BackupFile.progressKind: BackupProgress
    get() {
        val code = if (appVersionCode == 10_006_000 && appVersionName != "1.0.6") {
            val name = appVersionName.substringBefore('+')
            if (!name.startsWith("1.0.6-beta.")) return BackupProgress.TEXT
            val beta = name.substringAfter("1.0.6-beta.").toIntOrNull()?.takeIf { it in 1..999 } ?: return BackupProgress.TEXT
            10_006_000 + beta
        } else appVersionCode
        return when (code) {
            in 1 until 10_006_369 -> BackupProgress.LAST_VISIBLE
            in 10_006_369 until 10_006_415 -> BackupProgress.LAST_VISIBLE_OR_SYNCED
            else -> BackupProgress.TEXT
        }
    }

// The Android backup format has no checkpoints. A restored item is all it can supply at zero.
private val BackupChapter.hasItem: Boolean
    get() = (readAnchorItemIndex ?: 0) != 0 || (readAnchorItemOffset ?: 0) != 0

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
): Int = SupportSyncSql(db).let { sql -> keepingDoubt(sql, novelId) { restoreRows(db, sql, novelId, backup, origin, certain = it) } }

private suspend fun ChapterDao.restoreRows(
    db: SupportSQLiteDatabase, sql: SyncSql, novelId: Long, backup: List<BackupChapter>, origin: RestoreOrigin, certain: MutableSet<String>,
): Int {
    val book = requireNotNull(ExchangeBook.read(sql, novelId))
    val safe = book.restorable(sql, backup, origin)
    if (safe.isEmpty()) return 0
    val here = getChaptersOnce(novelId).associateBy { it.url }
    // Only the chapters of an EPUB were numbered by an app.
    val app = origin.app.takeIf { isNumberedEpub(sql, novelId, here.values, safe, origin.epub) }
    val oldPlaces = if (app == null) emptySet() else sql.oldPlaceIds(novelId)
    val matched = inThisEdition(sql, novelId, here.values, safe, app)
    // A backup leaves out what is in doubt, so a mark or place under a lasting address is certain. An old number can hold
    // the same mistake as the mark here. What was read in Incognito does not make the mark here one that others may see.
    safe.zip(matched) { saved, chapter ->
        val public = saved.withoutPrivate(isHere = true)
        if (hasLastingAddress(saved.url) && (public.read || public.readProgress > 0)) certain += chapter.url
    }
    val distinct = onceEach(matched)
    val chapters = if (origin.progressKind == BackupProgress.TEXT) distinct else {
        book.restoreOldPlaces(sql, distinct, here, origin.progressKind)
    }
    val public = chapters.map { c -> mergeBackupChapter(c.withoutPrivate(isHere = c.url in here), here[c.url], novelId) }
    LibraryMirror.supersedeMarkActions(sql, public.mapNotNull { merged ->
        here[merged.url]?.takeIf { it.read != merged.read || it.firstReadAt != merged.firstReadAt }?.id
    })
    SyncIncognito.marking(db, private = false) { restoreChapters(public) }
    LibraryMirror.placesRestored(sql, public.mapNotNull { merged -> here[merged.url]?.takeIf { it.readProgress != merged.readProgress }?.id })
    keepUnlisted(sql, novelId)
    ExchangeBook.read(sql, novelId)
    noteNumbers(sql, novelId, here.values, safe, app, oldPlaces)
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
 * As in MIGRATION_34_35, prefer the old item and pixels to a last-visible percentage.
 * A newer place can be at the title (all three numbers zero). Only fill untouched rows.
 */
private fun ExchangeBook.restoreOldPlaces(
    sql: SyncSql, chapters: List<BackupChapter>, here: Map<String, ChapterEntity>, kind: BackupProgress,
): List<BackupChapter> {
    val touched = sql.query(CHAPTERS_WITH_READING_QUERY.replace(":novelId", "?"), listOf(localId)) { it.long(0)!! }.toHashSet()
    // A place received from another device can have neither history nor a local checkpoint.
    val synced = sql.query(
        "SELECT chapterUrl FROM sync_chapter_states WHERE novelId=? AND progress IS NOT NULL", listOf(wireId),
    ) { it.text(0)!! }.toHashSet()
    return chapters.map { c ->
        val row = here[c.url]
        when {
            // Read marks and dates still merge, even when the local place wins.
            (row != null && row.id in touched) || c.url in synced ->
                c.copy(readProgress = 0f, readAnchorItemIndex = null, readAnchorItemOffset = null)
            c.read && c.readProgress == 1f -> c
            // These betas could receive a place from another device without a local item.
            kind == BackupProgress.LAST_VISIBLE_OR_SYNCED && !c.hasItem -> c
            else -> c.copy(readProgress = 0f)
        }
    }
}

/**
 * Whether the numbers at the end of chapter addresses in the [backup] can be those an app gave the chapters of an EPUB.
 * Websites have such addresses too. Where neither the book here nor its source ([epub]) says it, all chapters have to be as
 * the apps made them: the numbers from 0, the chapters from 1, and no date.
 */
private fun isNumberedEpub(sql: SyncSql, novelId: Long, here: Collection<ChapterEntity>, backup: List<BackupChapter>, epub: Boolean?): Boolean {
    val (source, novelUrl) = sql.query("SELECT sourceId, url FROM novels WHERE id = ?", listOf(novelId)) { it.long(0)!! to it.text(1)!! }.single()
    if (source == LOCAL_SOURCE_ID) return false
    epub?.let { return it }
    if (SourceChapters(sql).has(novelId)) return true
    fun numbered(url: String, number: Float, date: Long) = isAbsentChapter(url) || hasLastingAddress(url) ||
        date == 0L && sourceChapterPlace(novelUrl, url)?.let { it + 1f } == number
    return here.all { numbered(it.url, it.chapterNumber, it.uploadDate) } && backup.all { numbered(it.url, it.chapterNumber, it.uploadDate) }
}

/**
 * The backup can come from another edition of a source EPUB than the one [here], with other chapters at the same
 * addresses. A mark goes to a chapter of that name only: the one at its address, or the only one that has it, when it
 * is more than a number. The others are kept beside the list, as when this device takes another edition.
 */
internal fun ofThisEdition(
    sql: SyncSql, novelId: Long, here: Collection<ChapterEntity>, backup: List<BackupChapter>, app: NumberingApp? = null,
): List<BackupChapter> = onceEach(inThisEdition(sql, novelId, here, backup, app))

/** The same with one for each of the [backup], in its order. */
private fun inThisEdition(
    sql: SyncSql, novelId: Long, here: Collection<ChapterEntity>, backup: List<BackupChapter>, app: NumberingApp?,
): List<BackupChapter> {
    val known = SourceChapters(sql)
    val rows = here.associateBy { it.url }
    val novelUrl = sql.query("SELECT url FROM novels WHERE id = ?", listOf(novelId)) { it.text(0)!! }.single()
    val moved = known.hasLastingAddresses(novelId)
    // An address of an earlier version says which chapter it is by the lists saved with the book, or by its document.
    fun now(chapter: BackupChapter): ChapterEntity? {
        val place = computerChapterPlace(chapter.url)
        return when {
            place != null && moved -> known.chapterAt(novelId, "$novelUrl/$place", chapter.name, hlc = null, writer = NumberingApp.COMPUTER)
            known.isEarlier(novelId, chapter.url) -> known.chapterAt(novelId, chapter.url, chapter.name, hlc = null, writer = app)
            else -> null
        }?.let(rows::get)
    }
    // A number of the computer says nothing before the book has moved: this app counted another way.
    fun ofComputer(chapter: BackupChapter) = if (app == NumberingApp.COMPUTER && !moved) sourceChapterPlace(novelUrl, chapter.url) else null
    if (here.none { known.has(novelId, it.id) } || !moved && here.all { isAbsentChapter(it.url) }) return backup.map { chapter ->
        now(chapter)?.let { chapter.copy(url = it.url, name = it.name, chapterNumber = it.chapterNumber) }
            ?: ofComputer(chapter)?.let { place ->
                val before = here.firstOrNull { computerChapterPlace(it.url) == place && it.name == chapter.name }
                chapter.copy(url = before?.url ?: computerChapterAddress(place))
            } ?: chapter
    }
    // The same backup restored again meets what it left the first time.
    val aside = here.filter { isAbsentChapter(it.url) }.associateByTo(HashMap()) { it.name to it.chapterNumber }.mapValues { it.value.url }
    fun fits(chapter: BackupChapter) = rows[chapter.url]?.takeIf { ofComputer(chapter) == null }
        ?.takeIf { !isAbsentChapter(it.url) && !known.isOfAnother(novelId, it.id, chapter.name, null) }
    val taken = backup.mapNotNullTo(HashSet()) { (fits(it) ?: now(it))?.url }
    return backup.map { chapter ->
        val row = rows[chapter.url]
        val same = fits(chapter) ?: now(chapter) ?: known.named(novelId, chapter.name)?.takeIf(taken::add)?.let(rows::get)
        if (same != null) chapter.copy(url = same.url, name = same.name, chapterNumber = same.chapterNumber)
        else if (row != null && isAbsentChapter(row.url)) chapter
        else chapter.copy(
            url = aside[chapter.name to chapter.chapterNumber] ?: ofComputer(chapter)?.let(::computerChapterAddress)
                // A lasting address says the chapter once the book has moved.
                ?: chapter.url.takeIf { isAbsentChapter(it) || !moved && hasLastingAddress(it) } ?: absentChapterAddress(),
        )
    }
}

/** An earlier version could list one document twice. Of its two entries the one that was read further says how far that was. */
private fun onceEach(backup: List<BackupChapter>): List<BackupChapter> = backup.groupBy { it.url }.values.map { same ->
    same.maxWith(compareBy<BackupChapter> { it.read }.thenBy { !it.isPrivate }.thenBy { it.readProgress }
        .thenBy { it.readProgress == 0f && it.hasItem })
}

/**
 * What a backup with old chapter numbers leaves to be known: that this app counted them, for the day the file of the book
 * comes, or with the file here already, the pages that its app did not list and the reader was past.
 */
private fun noteNumbers(
    sql: SyncSql, novelId: Long, before: Collection<ChapterEntity>, backup: List<BackupChapter>,
    app: NumberingApp?, oldPlaces: Set<Long>,
) {
    val known = SourceChapters(sql)
    val novelUrl = sql.query("SELECT url FROM novels WHERE id = ?", listOf(novelId)) { it.text(0)!! }.single()
    val numbered = backup.filter { sourceChapterPlace(novelUrl, it.url) != null }
    if (app == null || numbered.isEmpty()) return
    if (!known.hasMoved(novelId)) {
        if (app == NumberingApp.COMPUTER) return
        val here = before.filter { it.read || it.readProgress > 0 || it.id in oldPlaces }.mapTo(HashSet()) { it.url }
        for (chapter in numbered) if (chapter.url !in here) sql.execute(
            "INSERT OR REPLACE INTO numbered_marks (chapterId, app) SELECT id, ? FROM chapters WHERE novelId = ? AND url = ?",
            listOf(PHONE, novelId, chapter.url),
        )
        return
    }
    val listed = savedNumbers(sql, novelId)?.of(app)?.mapNotNullTo(HashSet()) { it.address } ?: return
    val rows = sql.query(
        "SELECT c.id, c.url, c.read, c.readProgress > 0 OR $OLD_READING_PLACE " +
            "OR c.firstReadAt IS NOT NULL FROM chapters c JOIN source_chapter_identities k ON k.chapterId = c.id " +
            "WHERE c.novelId = ? AND k.listed = 1 ORDER BY c.chapterNumber, c.id", listOf(novelId),
    ) { NumberedRow(it.long(0)!!, it.text(1)!!, it.long(2) == 1L, it.long(3) == 1L) }
    readOnlyHere(sql, rows.newPagesRead { row -> if (row.url in listed) row.read else null }.filter { !it.read && !it.touched }.map { it.id })
}

private class NumberedRow(val id: Long, val url: String, val read: Boolean, val touched: Boolean)

/**
 * What [ofThisEdition] and a backup with such chapters bring is not in the list. Unless it is all there is of the book: then
 * it is the list, until the file comes.
 */
private fun keepUnlisted(sql: SyncSql, novelId: Long) {
    val rows = sql.query("SELECT id, url FROM chapters WHERE novelId = ?", listOf(novelId)) { it.long(0)!! to it.text(1)!! }
    val moved = SourceChapters(sql).hasLastingAddresses(novelId)
    val listed = listOf<(String) -> Boolean>({ !isAbsentChapter(it) && (moved || !hasLastingAddress(it)) }, { hasLastingAddress(it) }, { true })
        .firstOrNull { kind -> rows.any { kind(it.second) } } ?: return
    if (rows.all { listed(it.second) } && rows.none { isAbsentChapter(it.second) }) return
    for ((id, url) in rows) if (isAbsentChapter(url) || !listed(url)) {
        val flag = if (listed(url)) 1L else 0L
        sql.execute("INSERT OR IGNORE INTO source_chapter_identities (chapterId, text, pictures, titles, listed, others) " +
            "SELECT id, '', '', replace(name, char(10), ' '), ?, '' FROM chapters WHERE id = ?", listOf(flag, id))
        sql.execute("UPDATE source_chapter_identities SET listed = ? WHERE chapterId = ? AND listed != ?", listOf(flag, id, flag))
    }
}
