package io.grimoire.reading.sync

/** Reads the records [SqlSyncStore] holds, inside a transaction. */
class SyncRecords(private val sql: SyncSql) {
    fun novel(id: String): SyncRecord.Novel? = novels("WHERE id = ?", listOf(id)).firstOrNull()

    /** The novels the service holds in one category. */
    fun novelsIn(categoryId: String): List<SyncRecord.Novel> = novels("WHERE categoryId = ?", listOf(categoryId))

    fun category(id: String): SyncRecord.Category? = categories("WHERE id = ?", listOf(id)).firstOrNull()

    fun chapterState(id: String): SyncRecord.ChapterState? = chapterStates("WHERE id = ?", listOf(id)).firstOrNull()

    /** Where to resume the novel with this id. */
    fun resume(novelId: String): SyncRecord.Resume? = resumes("WHERE id = ?", listOf(novelId)).firstOrNull()

    fun record(ref: RecordRef): SyncRecord? = when (ref.kind) {
        RecordKind.NOVEL -> novel(ref.id)
        RecordKind.CATEGORY -> category(ref.id)
        RecordKind.CHAPTER_STATE -> chapterState(ref.id)
        RecordKind.RESUME -> resume(ref.id)
        RecordKind.SOURCE -> null
    }

    /** Every stored record. */
    fun all(): List<SyncRecord> =
        novels("", emptyList()) + categories("", emptyList()) + chapterStates("", emptyList()) + resumes("", emptyList())

    /** The records stored under a generation older than [generation]. */
    internal fun olderThan(generation: Long): List<SyncRecord> {
        val older = "WHERE generation < ?"
        val than = listOf(generation)
        return novels(older, than) + categories(older, than) + chapterStates(older, than) + resumes(older, than)
    }

    private fun novels(where: String, args: List<Any?>): List<SyncRecord.Novel> = sql.query(
        "SELECT id, sourceId, url, inLibrary, membershipRevision, title, author, coverUrl, sourceName, overrides, " +
            "overrideTitle, overrideAuthor, categoryId, rating, seq, hlc, fileSha256, fileSize, fileFormat, fileMediaType, " +
            "fileName FROM sync_novels $where",
        args,
    ) {
        SyncRecord.Novel(
            novelId = it.text(0)!!, sourceId = it.long(1)!!, novelUrl = it.text(2)!!, inLibrary = it.long(3) != 0L,
            membershipRevision = it.long(4)!!,
            snapshot = it.text(5)?.let { title -> NovelSnapshot(title, it.text(6), it.text(7), it.text(8)) },
            overrides = if (it.long(9) != 0L) NovelOverrides(it.text(10), it.text(11)) else null,
            categoryId = it.text(12), rating = it.long(13)?.toInt(), seq = it.long(14)!!, hlc = decodeHlc(it.text(15)!!),
            file = it.text(16)?.let { sha256 ->
                // A row a later version wrote with a file this one cannot take reads as one with none.
                runCatching { NovelFile(sha256, it.long(17)!!, it.text(18)!!, it.text(19)!!, it.text(20)) }.getOrNull()
            },
        )
    }

    private fun categories(where: String, args: List<Any?>): List<SyncRecord.Category> =
        sql.query("SELECT id, name, ordering, hidden, seq, hlc FROM sync_categories $where", args) {
            SyncRecord.Category(
                categoryId = it.text(0)!!, name = it.text(1)!!, order = it.long(2)!!.toInt(), hidden = it.long(3) != 0L,
                seq = it.long(4)!!, hlc = decodeHlc(it.text(5)!!),
            )
        }

    private fun chapterStates(where: String, args: List<Any?>): List<SyncRecord.ChapterState> = sql.query(
        "SELECT id, novelId, chapterUrl, read, firstReadAt, progress, anchor, seq, hlc, chapterTitle, " +
            "chapterNumber FROM sync_chapter_states $where",
        args,
    ) {
        SyncRecord.ChapterState(
            chapterId = it.text(0)!!, novelId = it.text(1)!!, chapterUrl = it.text(2)!!, read = it.long(3) != 0L,
            firstReadAt = it.long(4), progress = it.double(5)?.let { fraction -> ChapterProgress(fraction, it.text(6)) },
            seq = it.long(7)!!, hlc = decodeHlc(it.text(8)!!), chapterTitle = it.text(9), chapterNumber = it.double(10),
        )
    }

    private fun resumes(where: String, args: List<Any?>): List<SyncRecord.Resume> =
        sql.query("SELECT id, chapterId, anchor, seq, hlc, chapterTitle, chapterNumber FROM sync_resumes $where", args) {
            SyncRecord.Resume(
                novelId = it.text(0)!!, chapterId = it.text(1)!!, anchor = it.text(2), seq = it.long(3)!!,
                hlc = decodeHlc(it.text(4)!!), chapterTitle = it.text(5), chapterNumber = it.double(6),
            )
        }

    internal companion object {
        /** The tables of the kinds this version keeps. */
        val TABLES = RecordKind.entries.mapNotNull(::table)

        fun table(kind: RecordKind): String? = when (kind) {
            RecordKind.NOVEL -> "sync_novels"
            RecordKind.CATEGORY -> "sync_categories"
            RecordKind.CHAPTER_STATE -> "sync_chapter_states"
            RecordKind.RESUME -> "sync_resumes"
            RecordKind.SOURCE -> null
        }
    }
}
