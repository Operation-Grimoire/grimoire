package io.grimoire.app.data.backup

import io.grimoire.app.data.reading.ContinueResets
import io.grimoire.reading.sync.SyncSql
import io.grimoire.reading.sync.SyncSqlRow
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Read the old tables on the migration connection. No Room DAO or sync installation during upgrade. */
internal class RecoverySnapshot(
    private val sql: SyncSql,
    preferences: List<BackupPreference>,
    appCode: Int,
    appName: String,
    private val warn: (String) -> Unit = {},
) {
    private val tables = sql.query("SELECT name FROM sqlite_master WHERE type='table'") { it.text(0)!! }.toSet()
    val header = BackupFile(
        createdAt = System.currentTimeMillis(),
        appVersionCode = appCode,
        appVersionName = appName,
        preferences = preferences,
        categories = sql.query("SELECT name, `order`, isDefault, isHidden, id FROM categories ORDER BY `order`") {
            BackupCategory(it.text(0)!!, it.int(1), it.flag(2), it.flag(3), it.long(4))
        },
        repos = sql.query("SELECT name, indexUrl, enabled, addedAt FROM repos ORDER BY addedAt") {
            BackupRepo(it.text(0)!!, it.text(1)!!, it.flag(2), it.long(3)!!)
        },
        nuBookmarks = sql.query("SELECT slug, url, title, coverUrl, addedAt FROM nu_bookmarks ORDER BY addedAt DESC") {
            BackupNuBookmark(it.text(0)!!, it.text(1)!!, it.text(2)!!, it.text(3), it.long(4)!!)
        },
    )
    private val categories = header.categories.associateBy { it.ref }
    private val hasPlaces = "sync_incognito_progress" in tables
    private val privatePlace = if (hasPlaces) "p.chapterId IS NOT NULL" else "0"
    private val join = if (hasPlaces) "LEFT JOIN sync_incognito_progress p ON p.chapterId=c.id" else ""

    private val hasState = """
        (c.read=1 OR c.readProgress!=0 OR c.firstReadAt IS NOT NULL
        OR c.readAnchorItemIndex!=0 OR c.readAnchorItemOffset!=0 OR r.chapterId IS NOT NULL OR $privatePlace
        OR c.id IN (SELECT chapterId FROM reading_checkpoints) OR c.id IN (SELECT chapterId FROM kept_places)
        OR c.id IN (SELECT chapterId FROM reading_states))
    """
    private val withMarks = "chapters c LEFT JOIN read_requests r ON r.chapterId=c.id $join"

    /** Preserve every eligible occurrence, including repeated links and private unread marks. */
    private fun chapters(id: Long) = sql.query("""
        SELECT c.url, c.name, c.uploadDate, c.chapterNumber, c.translator, c.read, c.readProgress,
               c.readAnchorItemIndex, c.readAnchorItemOffset, c.locked, c.firstReadAt, c.wordCount,
               COALESCE(r.onlyHere,0), $privatePlace
        FROM $withMarks WHERE c.novelId=? AND $hasState
        ORDER BY c.chapterNumber, c.id
    """, listOf(id)) {
        BackupChapter(
            url = it.text(0)!!, name = it.text(1)!!, uploadDate = it.long(2)!!,
            chapterNumber = it.finite(3) ?: -1f, translator = it.text(4), read = it.flag(5),
            readProgress = it.finite(6) ?: 0f, readAnchorItemIndex = it.int(7),
            readAnchorItemOffset = it.int(8), locked = it.flag(9), firstReadAt = it.long(10),
            wordCount = it.int(11), privateMark = it.int(12), privatePlace = it.flag(13),
        )
    }

    fun books(): Sequence<BackupNovel> {
        val books = sql.query("""
            SELECT id, sourceId, url, title, thumbnailUrl, author, description, genres, status, favorite,
                   lastUpdated, chapterSortOrder, categoryId, lastReadAt, rating, ratingCount, userRating,
                   notifyOnNewChapters, notifyOnNewLockedChapters, autoDownloadNewChapters, language,
                   readerTextAlign, customCoverUrl, overrideTitle, overrideAuthor, overrideDescription,
                   overrideStatus, overrideGenres
            FROM novels WHERE favorite=1 OR id IN (SELECT c.novelId FROM $withMarks WHERE $hasState) ORDER BY id
        """) {
            it.long(0)!! to BackupNovel(
                sourceId = it.long(1)!!, url = it.text(2)!!, title = it.text(3)!!, thumbnailUrl = portableCover(it.text(4)),
                author = it.text(5), description = it.text(6), genres = it.text(7)!!, status = it.int(8),
                favorite = it.flag(9), lastUpdated = it.long(10)!!, chapterSortOrder = it.int(11),
                categoryRef = it.long(12), categoryName = categories[it.long(12)]?.name, lastReadAt = it.long(13)!!,
                rating = it.finite(14), ratingCount = it.long(15)?.toInt(), userRating = it.long(16)?.toInt(),
                notifyOnNewChapters = it.flag(17), notifyOnNewLockedChapters = it.flag(18),
                autoDownloadNewChapters = it.flag(19), language = it.text(20), readerTextAlign = it.int(21),
                customCoverUrl = portableCover(it.text(22)), overrideTitle = it.text(23), overrideAuthor = it.text(24),
                overrideDescription = it.text(25), overrideStatus = it.long(26)?.toInt(), overrideGenres = it.text(27),
            )
        }
        return books.asSequence().map { (id, book) ->
            val rows = chapters(id)
            val reset = if (rows.any { it.read || it.readProgress > 0f && it.readProgress < 1f } || "sync_state" !in tables) null
            else ContinueResets.times(sql, id, book.sourceId, book.url, hasLocalResets = "continue_resets" in tables).markedAt
            book.copy(chapters = rows, markedUnreadAt = reset)
        }
    }

    private val reported = mutableSetOf<String>()
    fun unusual(problem: String) {
        if (reported.add(problem)) warn(problem)
    }

    private fun SyncSqlRow.finite(column: Int) = double(column)?.toFloat()?.takeIf {
        if (!it.isFinite()) unusual("Unrepresentable number in backup")
        it.isFinite()
    }
    private fun SyncSqlRow.int(column: Int) = long(column)!!.toInt()
    private fun SyncSqlRow.flag(column: Int) = long(column) == 1L
}

internal enum class RecoveryStep { WRITING, FLUSHED, VERIFIED, PUBLISHED, MIGRATED }

private val json = Json { encodeDefaults = true }

// UTF-8 replaces an isolated surrogate. JSON escapes preserve each UTF-16 code unit.
private fun String.jsonBytes(snapshot: RecoverySnapshot): ByteArray {
    if (none { it.isSurrogate() }) return toByteArray()
    return buildString {
        for ((i, c) in this@jsonBytes.withIndex()) {
            if (c.isHighSurrogate() && this@jsonBytes.getOrNull(i + 1)?.isLowSurrogate() != true ||
                c.isLowSurrogate() && this@jsonBytes.getOrNull(i - 1)?.isHighSurrogate() != true
            ) snapshot.unusual("Incomplete character in backup")
            if (c.isSurrogate()) append("\\u").append(c.code.toString(16)) else append(c)
        }
    }.toByteArray()
}

/** Standard v2 JSON, with a line per book so verification also needs only one book at a time. */
internal fun writeRecovery(snapshot: RecoverySnapshot, file: File, step: (RecoveryStep) -> Unit = {}) {
    val temp = File(file.parentFile, file.name + ".tmp")
    try {
        val header = json.encodeToString(snapshot.header)
        val marker = "\"novels\":[]"
        check(marker in header)
        val prefix = header.substringBefore(marker) + "\"novels\":["
        val end = "]" + header.substringAfter(marker)
        // Fingerprint the canonical JSON so verification need not keep the entire library in memory.
        val digest = MessageDigest.getInstance("SHA-256")
        val books = mutableListOf<ByteArray>()
        FileOutputStream(temp).use { raw ->
            GZIPOutputStream(raw.buffered()).use { zip ->
                fun line(text: String) {
                    zip.write(text.jsonBytes(snapshot))
                    zip.write(10)
                }
                line(prefix)
                step(RecoveryStep.WRITING)
                for (book in snapshot.books()) {
                    if (books.isNotEmpty()) zip.write(','.code)
                    val bytes = json.encodeToString(book).jsonBytes(snapshot)
                    books.add(digest.digest(bytes))
                    zip.write(bytes)
                    zip.write(10)
                }
                line(end)
                zip.finish()
                zip.flush()
                raw.fd.sync()
            }
        }
        step(RecoveryStep.FLUSHED)
        GZIPInputStream(temp.inputStream().buffered()).bufferedReader().use { reader ->
            val start = reader.readLine()
            books.forEachIndexed { index, expected ->
                val line = requireNotNull(reader.readLine())
                check(line.startsWith(',') == (index > 0))
                val book = json.decodeFromString<BackupNovel>(line.removePrefix(","))
                check(expected.contentEquals(digest.digest(json.encodeToString(book).jsonBytes(snapshot))))
            }
            val suffix = reader.readLine()
            check(json.decodeFromString<BackupFile>(start + suffix) == snapshot.header)
            check(reader.readLine() == null)
        }
        step(RecoveryStep.VERIFIED)
        Files.move(temp.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        step(RecoveryStep.PUBLISHED)
    } finally {
        temp.delete()
    }
}
