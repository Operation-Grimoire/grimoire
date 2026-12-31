package io.grimoire.app.data.local

import androidx.room.withTransaction
import io.grimoire.app.data.libraryupdate.asStoredRow
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.ChapterHold
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.reading.Ledger
import io.grimoire.reading.NovelKey
import io.grimoire.reading.Reason
import io.grimoire.reading.Row
import io.grimoire.reading.checkLinks
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal val NovelEntity.chapterBook get() = NovelKey(sourceId, url)

/** Preserve observations from earlier visits even if the corresponding chapters have disappeared. */
internal suspend fun AppDatabase.classifyChapters(book: NovelEntity, rows: List<ChapterEntity>): Ledger = withTransaction {
    val dao = chapterProtectionDao()
    if (book.sourceId == 0L || novelDao().original(book.id) != null) return@withTransaction Ledger()
    val key = book.chapterBook
    val before = dao.ledger(key)
    val classified = checkLinks(rows.map { it.asStoredRow() }, emptyList(), before).onRefusal
    dao.saveChanges(key, before, classified)
    classified
}

internal fun Ledger.restricted(url: String): Boolean {
    val fact = urls[url]
    return url.isBlank() || url.trimStart().startsWith('#') || fact?.permanent != null || fact?.verifying == true
}

@Serializable
internal data class ChapterCopy(
    val name: String,
    val number: Float,
    val mark: Boolean,
    val place: Boolean,
    val read: Boolean,
    val metadata: Map<String, List<Map<String, String?>>>,
    val version: Int = 1,
)

internal data class ReviewChapter(
    val id: Long, val url: String, val hasText: Boolean, val reason: Reason, val copy: ChapterCopy,
)

internal fun ChapterHold.review() = ReviewChapter(id, url, bodyId != null, Reason.valueOf(reason),
    copyJson.decodeFromString<ChapterCopy>(payload))

internal fun ChapterHold.withoutDownload(): String {
    val data = review().copy
    return copyJson.encodeToString(data.copy(metadata = data.metadata - "chapter_download_state"))
}

private val copyJson = Json { allowSpecialFloatingPointValues = true }

/** Called inside the refresh transaction. Bodies never cross a cursor window. */
internal suspend fun AppDatabase.setAside(
    book: NovelEntity, chapter: ChapterEntity, row: Row, reason: Reason, occurrence: Int,
) {
    val dao = chapterProtectionDao()
    val body = if (row.body) dao.keepBody(book.id, chapter.id, chapter.url) else null
    val db = openHelper.writableDatabase
    val metadata = mutableMapOf<String, List<Map<String, String?>>>()
    fun keep(table: String, column: String = "chapterId") {
        db.query("SELECT * FROM $table WHERE $column=?", arrayOf(chapter.id)).use { rows ->
            val columns = rows.columnNames
            val values = buildList<Map<String, String?>> {
                while (rows.moveToNext()) add(buildMap {
                    for ((i, name) in columns.withIndex()) {
                        if (name in setOf("queueOrder", "activeAttemptId", "activeOwner", "baseRevision", "downloadStatus")) continue
                        put(name, rows.getString(i))
                    }
                })
            }
            if (values.isNotEmpty()) metadata[table] = values
        }
    }
    keep("chapters", "id")
    for (table in listOf("reading_checkpoints", "reading_states", "reading_state_receipts", "read_requests",
        "kept_places", "chapter_download_state", "reading_history", "library_updates")) keep(table)
    if (db.query("SELECT 1 FROM sqlite_master WHERE name='sync_incognito_progress'").use { it.moveToFirst() }) {
        keep("sync_incognito_progress")
    }
    val copy = ChapterCopy(chapter.name, chapter.chapterNumber, row.mark, row.place, chapter.read, metadata)
    // Repeating the same listing with new row IDs must not multiply identical copies.
    val fields = listOf(book.id, chapter.url, chapter.name, chapter.chapterNumber, occurrence, body,
        chapter.read, chapter.firstReadAt, chapter.readProgress, chapter.readAnchorItemIndex, chapter.readAnchorItemOffset)
    val key = "copy:" + UUID.nameUUIDFromBytes(fields.joinToString { "${it.toString().length}:$it" }.toByteArray())
    if (dao.find(key) != null) return
    dao.insert(ChapterHold(
        itemKey = key, sourceId = book.sourceId, novelUrl = book.url, url = chapter.url, novelId = book.id,
        chapterId = chapter.id, kind = if (row.place || row.mark) "COPY" else "TEXT",
        reason = reason.name, account = null, privateValue = true, payload = copyJson.encodeToString(copy), bodyId = body,
    ))
}
