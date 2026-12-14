package io.grimoire.reading.sync

/**
 * A [SyncStore] in the tables of [SyncSchema]. It keeps the device's sync state, the
 * queue of edits, and each record as the service returned it. It does not touch the
 * app's own tables.
 */
class SqlSyncStore(private val database: SyncSqlDatabase) : SyncStore {
    override suspend fun <T> transaction(block: suspend SyncTransaction.() -> T): T =
        database.transaction { sql -> Transaction(sql).block() }

    private class Transaction(private val sql: SyncSql) : SyncTransaction {
        override suspend fun state(): SyncState? = sql.query(
            "SELECT account, deviceId, cursor, fullResync, generation, floor, lastQueued, accepted, serverTime, " +
                "wallAtServerTime FROM sync_state WHERE id = 1",
        ) {
            SyncState(
                account = it.text(0)!!, deviceId = it.text(1)!!, cursor = it.text(2), fullResync = it.long(3) != 0L,
                generation = it.long(4)!!, floor = it.hlc(5), lastQueued = it.hlc(6), accepted = it.hlc(7),
                serverTime = it.long(8), wallAtServerTime = it.long(9),
            )
        }.firstOrNull()

        override suspend fun saveState(state: SyncState) = sql.execute(
            "INSERT OR REPLACE INTO sync_state (id, account, deviceId, cursor, fullResync, generation, floor, lastQueued, " +
                "accepted, serverTime, wallAtServerTime) VALUES (1, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            listOf(
                state.account, state.deviceId, state.cursor, state.fullResync.flag(), state.generation,
                state.floor?.let(::encodeHlc), state.lastQueued?.let(::encodeHlc), state.accepted?.let(::encodeHlc),
                state.serverTime, state.wallAtServerTime,
            ),
        )

        override suspend fun enqueue(edit: SyncEdit, hlc: Hlc, notBefore: Hlc?): QueuedEdit {
            sql.execute(
                "INSERT INTO sync_outbox (kind, record, edit, hlc, notBefore) VALUES (?, ?, ?, ?, ?)",
                listOf(edit.target.kind.name, edit.target.id, encodeEdit(edit), encodeHlc(hlc), notBefore?.let(::encodeHlc)),
            )
            val position = sql.query("SELECT last_insert_rowid()") { it.long(0)!! }.single()
            return QueuedEdit(position, edit, hlc, notBefore)
        }

        override suspend fun queued(after: Long, limit: Int): List<QueuedEdit> =
            outbox("WHERE position > ? ORDER BY position LIMIT ?", listOf(after, limit.toLong()))

        override suspend fun sendable(limit: Int): List<QueuedEdit> =
            outbox("WHERE rejection IS NULL ORDER BY position LIMIT ?", listOf(limit.toLong()))

        override suspend fun queuedFor(target: RecordRef, after: Long): List<QueuedEdit> =
            outbox("WHERE kind = ? AND record = ? AND position > ? ORDER BY position", listOf(target.kind.name, target.id, after))

        private fun outbox(where: String, args: List<Any?>): List<QueuedEdit> =
            sql.query("SELECT position, edit, hlc, notBefore, batch, rejection FROM sync_outbox $where", args) {
                QueuedEdit(
                    position = it.long(0)!!, edit = decodeEdit(it.text(1)!!), hlc = decodeHlc(it.text(2)!!),
                    notBefore = it.hlc(3), batch = it.text(4), rejection = it.text(5)?.let(::rejection),
                )
            }

        override suspend fun replace(edit: QueuedEdit) {
            sql.execute(
                "UPDATE sync_outbox SET kind = ?, record = ?, edit = ?, hlc = ?, notBefore = ?, batch = ?, rejection = ? " +
                    "WHERE position = ?",
                listOf(
                    edit.edit.target.kind.name, edit.edit.target.id, encodeEdit(edit.edit), encodeHlc(edit.hlc),
                    edit.notBefore?.let(::encodeHlc), edit.batch, edit.rejection?.name, edit.position,
                ),
            )
            check(sql.query("SELECT changes()") { it.long(0) }.single() == 1L) { "No queued edit at ${edit.position}" }
        }

        override suspend fun dequeue(positions: Collection<Long>) {
            for (some in positions.chunked(MAX_ARGUMENTS)) {
                sql.execute("DELETE FROM sync_outbox WHERE position IN (${some.joinToString { "?" }})", some)
            }
        }

        override suspend fun put(record: SyncRecord, generation: Long) = when (record) {
            is SyncRecord.Novel -> sql.execute(
                "INSERT OR REPLACE INTO sync_novels (id, sourceId, url, inLibrary, membershipRevision, title, author, " +
                    "coverUrl, sourceName, overrides, overrideTitle, overrideAuthor, categoryId, rating, seq, hlc, " +
                    "generation) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                listOf(
                    record.novelId, record.sourceId, record.novelUrl, record.inLibrary.flag(), record.membershipRevision,
                    record.snapshot?.title, record.snapshot?.author, record.snapshot?.coverUrl, record.snapshot?.sourceName,
                    (record.overrides != null).flag(), record.overrides?.title, record.overrides?.author,
                    record.categoryId, record.rating?.toLong(), record.seq, encodeHlc(record.hlc), generation,
                ),
            )
            is SyncRecord.Category -> sql.execute(
                "INSERT OR REPLACE INTO sync_categories (id, name, ordering, hidden, seq, hlc, generation) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?)",
                listOf(
                    record.categoryId, record.name, record.order.toLong(), record.hidden.flag(), record.seq,
                    encodeHlc(record.hlc), generation,
                ),
            )
            is SyncRecord.ChapterState -> sql.execute(
                "INSERT OR REPLACE INTO sync_chapter_states (id, novelId, chapterUrl, read, firstReadAt, progress, anchor, " +
                    "seq, hlc, generation) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                listOf(
                    record.chapterId, record.novelId, record.chapterUrl, record.read.flag(), record.firstReadAt,
                    record.progress?.fraction, record.progress?.anchor, record.seq, encodeHlc(record.hlc), generation,
                ),
            )
            is SyncRecord.Deleted, is SyncRecord.Other -> throw IllegalArgumentException("Not a record to store: ${record.ref}")
        }

        override suspend fun remove(ref: RecordRef) {
            sql.execute("DELETE FROM ${table(ref.kind) ?: return} WHERE id = ?", listOf(ref.id))
        }

        override suspend fun removeOlderThan(generation: Long) {
            for (table in TABLES) sql.execute("DELETE FROM $table WHERE generation < ?", listOf(generation))
        }
    }

    internal companion object {
        /** SQLite takes at most 999 arguments in one statement before version 3.32. */
        private const val MAX_ARGUMENTS = 500
        private val TABLES = listOf("sync_novels", "sync_categories", "sync_chapter_states")

        private fun table(kind: RecordKind): String? = when (kind) {
            RecordKind.NOVEL -> "sync_novels"
            RecordKind.CATEGORY -> "sync_categories"
            RecordKind.CHAPTER_STATE -> "sync_chapter_states"
            RecordKind.RESUME, RecordKind.SOURCE -> null
        }

        private fun Boolean.flag(): Long = if (this) 1 else 0

        private fun SyncSqlRow.hlc(column: Int): Hlc? = text(column)?.let(::decodeHlc)

        /** A reason written by a newer version reads as [Rejection.OTHER]. */
        private fun rejection(name: String): Rejection = Rejection.entries.firstOrNull { it.name == name } ?: Rejection.OTHER

        /** Every stored record. */
        internal fun records(sql: SyncSql): List<SyncRecord> =
            sql.query(
                "SELECT id, sourceId, url, inLibrary, membershipRevision, title, author, coverUrl, sourceName, overrides, " +
                    "overrideTitle, overrideAuthor, categoryId, rating, seq, hlc FROM sync_novels",
            ) {
                SyncRecord.Novel(
                    novelId = it.text(0)!!, sourceId = it.long(1)!!, novelUrl = it.text(2)!!, inLibrary = it.long(3) != 0L,
                    membershipRevision = it.long(4)!!,
                    snapshot = it.text(5)?.let { title -> NovelSnapshot(title, it.text(6), it.text(7), it.text(8)) },
                    overrides = if (it.long(9) != 0L) NovelOverrides(it.text(10), it.text(11)) else null,
                    categoryId = it.text(12), rating = it.long(13)?.toInt(), seq = it.long(14)!!, hlc = decodeHlc(it.text(15)!!),
                )
            } + sql.query("SELECT id, name, ordering, hidden, seq, hlc FROM sync_categories") {
                SyncRecord.Category(
                    categoryId = it.text(0)!!, name = it.text(1)!!, order = it.long(2)!!.toInt(), hidden = it.long(3) != 0L,
                    seq = it.long(4)!!, hlc = decodeHlc(it.text(5)!!),
                )
            } + sql.query(
                "SELECT id, novelId, chapterUrl, read, firstReadAt, progress, anchor, seq, hlc FROM sync_chapter_states",
            ) {
                SyncRecord.ChapterState(
                    chapterId = it.text(0)!!, novelId = it.text(1)!!, chapterUrl = it.text(2)!!, read = it.long(3) != 0L,
                    firstReadAt = it.long(4), progress = it.double(5)?.let { fraction -> ChapterProgress(fraction, it.text(6)) },
                    seq = it.long(7)!!, hlc = decodeHlc(it.text(8)!!),
                )
            }
    }
}
