package io.grimoire.reading.sync

/** Reads the records [SqlSyncStore] holds, inside a transaction. */
class SyncRecords(private val sql: SyncSql) {
    fun novel(id: String): SyncRecord.Novel? = novels("WHERE id = ?", listOf(id)).firstOrNull()

    /** The novels the service holds in one category. */
    fun novelsIn(categoryId: String): List<SyncRecord.Novel> = novels("WHERE categoryId = ?", listOf(categoryId))

    fun category(id: String): SyncRecord.Category? = categories("WHERE id = ?", listOf(id)).firstOrNull()

    fun chapterState(id: String): SyncRecord.ChapterState? = chapterStates("WHERE id = ?", listOf(id)).firstOrNull()

    /** Stored chapter states for [ids], keyed by chapter sync id. */
    fun chapterStatesByIds(ids: Collection<String>): Map<String, SyncRecord.ChapterState> {
        if (ids.isEmpty()) return emptyMap()
        val result = HashMap<String, SyncRecord.ChapterState>(ids.size)
        for (chunk in ids.chunked(MAX_ARGS)) {
            for (record in chapterStates("WHERE id IN (${chunk.joinToString { "?" }})", chunk)) {
                result[record.chapterId] = record
            }
        }
        return result
    }

    /** Every stored chapter state of a novel. */
    fun chapterStatesOf(novelId: String): List<SyncRecord.ChapterState> = chapterStates("WHERE novelId = ?", listOf(novelId))

    /** The read flags a manual tap follows, including earlier edits still awaiting an answer. */
    fun readChapterUrls(novelId: String, urls: Set<String>): Set<String> {
        if (urls.isEmpty()) return emptySet()
        val read = HashSet<String>()
        val singles = HashMap<String, Long>()
        fun mark(url: String, value: Boolean) {
            if (value) read.add(url) else read.remove(url)
        }
        for (ids in urls.map { SyncIds.chapterId(novelId, it) }.chunked(MAX_ARGS)) {
            val args = ids.joinToString { "?" }
            sql.query("SELECT chapterUrl FROM sync_chapter_states WHERE read = 1 AND id IN ($args)", ids) {
                read.add(it.text(0)!!)
            }
            sql.query(
                "SELECT position, edit FROM sync_outbox WHERE kind = 'CHAPTER_STATE' AND record IN ($args) " +
                    "AND rejection IS NULL ORDER BY position", ids,
            ) { row ->
                val edit = decodeEdit(row.text(1)!!) as SyncEdit.PutChapterState
                edit.read?.let {
                    mark(edit.chapterUrl, it.read)
                    singles[edit.chapterUrl] = row.long(0)!!
                }
            }
        }
        sql.query(
            "SELECT position, edit FROM sync_outbox WHERE kind = 'CHAPTER_MARKS' AND record = ? " +
                "AND rejection IS NULL ORDER BY position", listOf(novelId),
        ) { row ->
            val position = row.long(0)!!
            val edit = decodeEdit(row.text(1)!!) as SyncEdit.PutChapterMarks
            for (chapter in edit.chapters) {
                val url = chapter.chapterUrl
                if (url in urls && position > (singles[url] ?: 0L)) mark(url, edit.read)
            }
        }
        return read
    }

    internal fun chapterStateWithGeneration(id: String): StoredRecord? = sql.query(
        "SELECT id, novelId, chapterUrl, read, firstReadAt, progress, anchor, seq, hlc, chapterTitle, " +
            "chapterNumber, generation FROM sync_chapter_states WHERE id = ?",
        listOf(id),
    ) {
        StoredRecord(
            SyncRecord.ChapterState(
                chapterId = it.text(0)!!, novelId = it.text(1)!!, chapterUrl = it.text(2)!!, read = it.long(3) != 0L,
                firstReadAt = it.long(4), progress = it.double(5)?.let { fraction -> ChapterProgress(fraction, it.text(6)) },
                seq = it.long(7)!!, hlc = decodeHlc(it.text(8)!!), chapterTitle = it.text(9), chapterNumber = it.double(10),
            ),
            it.long(11)!!,
        )
    }.firstOrNull()

    /** An unread state without a place, or a previously finished chapter now marked unread.
     * A mere progress report at zero on a new chapter is no evidence of a reset. */
    fun lastUnreadAt(novelId: String): Long? = sql.query("SELECT MAX($READING_AT) $UNREAD", listOf(novelId)) { it.long(0) }.single()

    /** The same, of the chapters that [counts]. */
    fun lastUnreadAt(novelId: String, counts: (SyncRecord.ChapterState) -> Boolean): Long? =
        sql.query("SELECT id, $READING_AT $UNREAD ORDER BY 2 DESC", listOf(novelId)) { it.text(0)!! to it.long(1) }
            .firstOrNull { (id, _) -> chapterState(id)?.let(counts) == true }?.second

    /**
     * The stamps, as [encodeHlc] writes them, of all that is stored or still queued for the chapters at [urls],
     * and of where the novel is resumed when that is at one of them. For an app that is about to give these
     * addresses to other chapters: what has one of these stamps is not about those. Only what [isOf] says, by
     * address and title, is about the chapter there now: another device can be ahead.
     */
    fun chapterStamps(novelId: String, urls: Collection<String>, isOf: (String, String?) -> Boolean): Map<String, Set<String>> {
        val stamps = urls.associateWith { HashSet<String>() }
        val urlOf = urls.associateBy { SyncIds.chapterId(novelId, it) }
        fun add(url: String?, title: String?, hlc: String) {
            if (url != null && url in stamps && isOf(url, title)) stamps.getValue(url) += hlc
        }
        for (record in chapterStatesByIds(urlOf.keys).values) add(record.chapterUrl, record.chapterTitle, encodeHlc(record.hlc))
        resume(novelId)?.let { add(urlOf[it.chapterId], it.chapterTitle, encodeHlc(it.hlc)) }
        // Edits of single chapters are kept under the chapter, the others under the novel.
        for (ids in urlOf.keys.chunked(MOST_ARGUMENTS)) {
            sql.query("SELECT edit, hlc FROM sync_outbox WHERE kind = ? AND record IN (${ids.joinToString { "?" }})",
                listOf(RecordKind.CHAPTER_STATE.name) + ids) { it.text(0)!! to it.text(1)!! }.forEach { (text, hlc) ->
                (decodeEdit(text) as? SyncEdit.PutChapterState)?.let { add(it.chapterUrl, it.chapterTitle, hlc) }
            }
        }
        sql.query("SELECT edit, hlc FROM sync_outbox WHERE record = ?", listOf(novelId)) { it.text(0)!! to it.text(1)!! }.forEach { (text, hlc) ->
            when (val edit = decodeEdit(text)) {
                is SyncEdit.PutChapterMarks -> edit.chapters.forEach { add(it.chapterUrl, it.chapterTitle, hlc) }
                is SyncEdit.PutResume -> add(urlOf[edit.chapterId], edit.chapterTitle, hlc)
                else -> Unit
            }
        }
        return stamps
    }

    /**
     * Takes back what waits to be sent of the chapters at [urls] and belongs to no push yet, for an app that is about to
     * give these addresses to other chapters, or to none. The app says again what counts, at the address where the
     * chapter is now. Where to resume goes along to what [now] gives for an address and the title it was opened by, with
     * the title and number from there, and stays unsent without one.
     *
     * A push has to be repeated as it was, because it may have arrived. So its edits stay, with the old address. Their
     * title says which chapter they are of.
     */
    fun withdraw(novelId: String, urls: Set<String>, now: (String, String?) -> ChapterMark?) {
        val urlOf = urls.associateBy { SyncIds.chapterId(novelId, it) }
        fun waiting(where: String, args: List<Any?>) =
            sql.query("SELECT position, edit, unchangedIndices FROM sync_outbox WHERE batch IS NULL AND $where", args) {
                Triple(it.long(0)!!, decodeEdit(it.text(1)!!), it.text(2))
            }
        fun delete(position: Long) = sql.execute("DELETE FROM sync_outbox WHERE position = ?", listOf(position))
        for (ids in urlOf.keys.chunked(MOST_ARGUMENTS)) {
            waiting("kind = ? AND record IN (${ids.joinToString { "?" }})", listOf(RecordKind.CHAPTER_STATE.name) + ids).forEach { delete(it.first) }
        }
        for ((position, edit, unchanged) in waiting("record = ?", listOf(novelId))) when (edit) {
            is SyncEdit.PutChapterMarks -> {
                val gone = edit.chapters.indices.filterTo(HashSet()) { edit.chapters[it].chapterUrl in urls }
                if (gone.size == edit.chapters.size) delete(position)
                else if (gone.isNotEmpty()) {
                    val mask = remapUnchangedMaskAfterRemoval(unchanged, edit.chapters.size, gone)
                    sql.execute(
                        "UPDATE sync_outbox SET edit = ?, requestEpoch = CASE WHEN ? IS NULL THEN NULL ELSE requestEpoch END, unchangedIndices = ? WHERE position = ?",
                        listOf(encodeEdit(edit.copy(chapters = edit.chapters.filterIndexed { index, _ -> index !in gone })), mask, mask, position),
                    )
                }
            }
            is SyncEdit.PutResume -> urlOf[edit.chapterId]?.let { url ->
                val next = now(url, edit.chapterTitle)
                if (next == null) delete(position)
                else {
                    val moved = edit.copy(chapterId = SyncIds.chapterId(novelId, next.chapterUrl), chapterTitle = next.chapterTitle, chapterNumber = next.chapterNumber)
                    sql.execute("UPDATE sync_outbox SET edit = ? WHERE position = ?", listOf(encodeEdit(moved), position))
                }
            }
            else -> Unit
        }
    }

    /** What waits to be sent of the chapters at [urls], each with its stamp. */
    fun queuedChapters(novelId: String, urls: Set<String>): List<Pair<SyncEdit.PutChapterState, Hlc>> {
        fun edits(where: String, args: List<Any?>) =
            sql.query("SELECT edit, hlc FROM sync_outbox WHERE $where", args) { decodeEdit(it.text(0)!!) to decodeHlc(it.text(1)!!) }
        val singles = urls.map { SyncIds.chapterId(novelId, it) }.chunked(MOST_ARGUMENTS).flatMap { ids ->
            edits("kind = ? AND record IN (${ids.joinToString { "?" }})", listOf(RecordKind.CHAPTER_STATE.name) + ids)
        }
        return singles.mapNotNull { (edit, hlc) -> (edit as? SyncEdit.PutChapterState)?.let { it to hlc } } +
            edits("kind = ? AND record = ?", listOf("CHAPTER_MARKS", novelId)).flatMap { (edit, hlc) ->
                (edit as SyncEdit.PutChapterMarks).chapters.filter { it.chapterUrl in urls }.map { mark -> edit.asSingle(mark) to hlc }
            }
    }

    /** Where to resume the novel with this id. */
    fun resume(novelId: String): SyncRecord.Resume? = resumes("WHERE id = ?", listOf(novelId)).firstOrNull()

    fun repo(repoId: String): SyncRecord.Repo? = repos("WHERE id = ?", listOf(repoId)).firstOrNull()

    /** Every stored custom extension repository record. */
    fun repos(): List<SyncRecord.Repo> = repos("", emptyList())

    fun source(sourceId: String): SyncRecord.Source? = sources("WHERE id = ?", listOf(sourceId)).firstOrNull()

    /** Every stored installed-extension record. */
    fun sources(): List<SyncRecord.Source> = sources("", emptyList())

    fun record(ref: RecordRef): SyncRecord? = when (ref.kind) {
        RecordKind.NOVEL -> novel(ref.id)
        RecordKind.CATEGORY -> category(ref.id)
        RecordKind.CHAPTER_STATE -> chapterState(ref.id)
        RecordKind.RESUME -> resume(ref.id)
        RecordKind.REPO -> repo(ref.id)
        RecordKind.SOURCE -> source(ref.id)
    }

    /** Every stored record. */
    fun all(): List<SyncRecord> =
        novels("", emptyList()) + categories("", emptyList()) + chapterStates("", emptyList()) +
            resumes("", emptyList()) + repos("", emptyList()) + sources("", emptyList())

    /** The records stored under a generation older than [generation]. */
    internal fun olderThan(generation: Long): List<SyncRecord> {
        val older = "WHERE generation < ?"
        val than = listOf(generation)
        return novels(older, than) + categories(older, than) + chapterStates(older, than) +
            resumes(older, than) + repos(older, than) + sources(older, than)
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

    private fun repos(where: String, args: List<Any?>): List<SyncRecord.Repo> = sql.query(
        "SELECT id, added, name, androidUrl, desktopUrl, desktopPublicKey, seq, hlc FROM sync_repos $where",
        args,
    ) {
        val stamp = it.extensionStamp(7) ?: return@query SyncRecord.Repo(
            it.text(0)!!, false, null, null, null, it.long(6)!!, Hlc(0, 0, ""),
        )
        SyncRecord.Repo(
            repoId = it.text(0)!!,
            added = it.long(1) != 0L,
            name = it.text(2),
            android = it.text(3)?.let(::AndroidRepoTarget),
            desktop = it.text(4)?.let { url -> DesktopRepoTarget(url, it.text(5)) },
            seq = it.long(6)!!,
            hlc = stamp,
        )
    }

    private fun sources(where: String, args: List<Any?>): List<SyncRecord.Source> = sql.query(
        "SELECT id, packageName, installed, repoId, name, lang, seq, hlc FROM sync_sources $where",
        args,
    ) {
        val stamp = it.extensionStamp(7) ?: return@query SyncRecord.Source(
            it.text(0)!!, it.text(1)!!, false, it.long(6)!!, Hlc(0, 0, ""),
        )
        SyncRecord.Source(
            sourceId = it.text(0)!!,
            packageName = it.text(1)!!,
            installed = it.long(2) != 0L,
            repoId = it.text(3),
            name = it.text(4),
            lang = it.text(5),
            seq = it.long(6)!!,
            hlc = stamp,
        )
    }

    internal companion object {
        private const val MAX_ARGS = 500

        // NULL on a new mark or place and on older databases. The first part of encodeHlc
        // is service wall time. Save it separately only when replacing an unchanged place.
        private const val UNREAD = "FROM sync_chapter_states WHERE novelId=? AND read=0 " +
            "AND (progress IS NULL OR firstReadAt IS NOT NULL OR progress>=1)"
        private const val MOST_ARGUMENTS = 900

        const val READING_AT = "COALESCE(readingAt, CAST(hlc AS INTEGER))"

        /** The tables of the kinds this version keeps. */
        val TABLES = RecordKind.entries.mapNotNull(::table) + "sync_extension_tombstones"

        fun table(kind: RecordKind): String? = when (kind) {
            RecordKind.NOVEL -> "sync_novels"
            RecordKind.CATEGORY -> "sync_categories"
            RecordKind.CHAPTER_STATE -> "sync_chapter_states"
            RecordKind.RESUME -> "sync_resumes"
            RecordKind.REPO -> "sync_repos"
            RecordKind.SOURCE -> "sync_sources"
        }
    }
}

/**
 * A damaged optional cache row must not block a library sweep or become a missing target
 * eligible for first upload. Retain identity and sequence as inactive until a fresh record
 * arrives. The placeholder stamp is read-only and never used to order a new edit.
 */
internal fun SyncSqlRow.extensionStamp(column: Int): Hlc? = try {
    text(column)?.let(::decodeHlc)
} catch (_: IllegalArgumentException) {
    null
}
