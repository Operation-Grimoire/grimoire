package io.grimoire.reading.sync

/**
 * A [SyncStore] in the tables of [SyncSchema]. It keeps the device's sync state, the
 * queue of edits, and each record as the service returned it. It does not touch the
 * app's own tables; a [mirror] does that, in the same transactions.
 */
class SqlSyncStore(private val database: SyncSqlDatabase, private val mirror: SyncMirror? = null) : SyncStore {
    override suspend fun <T> transaction(block: suspend SyncTransaction.() -> T): T = database.transaction { sql ->
        val transaction = Transaction(sql, mirror)
        mirror?.collect(sql, transaction)
        transaction.block().also { mirror?.settle(sql) }
    }

    override suspend fun clear() = database.transaction { sql ->
        for (table in SyncSchema.TABLES) sql.execute("DELETE FROM $table")
    }

    /**
     * Runs bounded seeding transactions with direct access to [SyncSql] and
     * [SyncTransaction], repeating while [step] returns true. Does not run [mirror]
     * hooks per chunk so a platform mirror can seed a large library in short
     * transactions without re-scanning change tables on every chunk.
     *
     * Returns the number of chunk transactions executed.
     */
    suspend fun seedInChunks(
        chunkSize: Int = DEFAULT_SEED_CHUNK_SIZE,
        step: suspend (sql: SyncSql, sync: SyncTransaction, limit: Int) -> Boolean,
    ): Int {
        require(chunkSize > 0) { "Chunk size must be positive" }
        var chunks = 0
        while (true) {
            val more = database.transaction { sql ->
                step(sql, Transaction(sql, mirror = null), chunkSize)
            }
            chunks++
            if (!more) return chunks
        }
    }

    private class Transaction(private val sql: SyncSql, private val mirror: SyncMirror?) : SyncTransaction {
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

        override suspend fun unanswered(): List<QueuedEdit> =
            outbox("WHERE batch IS NOT NULL AND rejection IS NULL ORDER BY position", emptyList())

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

        override suspend fun put(record: SyncRecord, generation: Long) {
            val previous = (record as? SyncRecord.ChapterState)?.takeIf { mirror != null }?.let { SyncRecords(sql).chapterState(it.chapterId) }
            write(record, generation)
            mirror?.stored(sql, this, record, previous)
        }

        private fun write(record: SyncRecord, generation: Long) = when (record) {
            is SyncRecord.Novel -> sql.execute(
                "INSERT OR REPLACE INTO sync_novels (id, sourceId, url, inLibrary, membershipRevision, title, author, " +
                    "coverUrl, sourceName, overrides, overrideTitle, overrideAuthor, categoryId, rating, seq, hlc, " +
                    "generation, fileSha256, fileSize, fileFormat, fileMediaType, fileName) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                listOf(
                    record.novelId, record.sourceId, record.novelUrl, record.inLibrary.flag(), record.membershipRevision,
                    record.snapshot?.title, record.snapshot?.author, record.snapshot?.coverUrl, record.snapshot?.sourceName,
                    (record.overrides != null).flag(), record.overrides?.title, record.overrides?.author,
                    record.categoryId, record.rating?.toLong(), record.seq, encodeHlc(record.hlc), generation,
                    record.file?.sha256, record.file?.size, record.file?.format, record.file?.mediaType, record.file?.fileName,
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
                    "seq, hlc, generation, chapterTitle, chapterNumber) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                listOf(
                    record.chapterId, record.novelId, record.chapterUrl, record.read.flag(), record.firstReadAt,
                    record.progress?.fraction, record.progress?.anchor, record.seq, encodeHlc(record.hlc), generation,
                    record.chapterTitle, record.chapterNumber,
                ),
            )
            is SyncRecord.Resume -> sql.execute(
                "INSERT OR REPLACE INTO sync_resumes (id, chapterId, anchor, seq, hlc, generation, chapterTitle, chapterNumber) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                listOf(
                    record.novelId, record.chapterId, record.anchor, record.seq, encodeHlc(record.hlc), generation,
                    record.chapterTitle, record.chapterNumber,
                ),
            )
            is SyncRecord.Deleted, is SyncRecord.Other -> throw IllegalArgumentException("Not a record to store: ${record.ref}")
        }

        override suspend fun stored(ref: RecordRef): StoredRecord? {
            val record = SyncRecords(sql).record(ref) ?: return null
            val table = SyncRecords.table(ref.kind) ?: return null
            return StoredRecord(record, sql.query("SELECT generation FROM $table WHERE id = ?", listOf(ref.id)) { it.long(0)!! }.single())
        }

        override suspend fun remove(ref: RecordRef) {
            val table = SyncRecords.table(ref.kind) ?: return
            val gone = if (mirror == null) null else SyncRecords(sql).record(ref)
            sql.execute("DELETE FROM $table WHERE id = ?", listOf(ref.id))
            if (gone != null) mirror?.removed(sql, this, gone)
        }

        override suspend fun hiddenLock(): HiddenLockRecord? =
            sql.query("SELECT enabled, pin, seq, hlc FROM sync_hidden_lock WHERE id = 1") {
                HiddenLockRecord(it.long(0) != 0L, it.text(1)?.let(::decodePin), it.long(2)!!, decodeHlc(it.text(3)!!))
            }.firstOrNull()

        override suspend fun accountReset() {
            mirror?.accountReset(sql, this)
        }

        override suspend fun pulled() {
            mirror?.pulled(sql, this)
        }

        override suspend fun saveHiddenLock(record: HiddenLockRecord) {
            sql.execute(
                "INSERT OR REPLACE INTO sync_hidden_lock (id, enabled, pin, seq, hlc) VALUES (1, ?, ?, ?, ?)",
                listOf(record.enabled.flag(), record.pin?.let(::encodePin), record.seq, encodeHlc(record.hlc)),
            )
            mirror?.hiddenLockStored(sql, this, record)
        }

        override suspend fun pendingHiddenLock(): PendingHiddenLock? = sql.query(
            "SELECT enabled, pin, hlc, notBefore, batch, rejection FROM sync_hidden_lock_outbox WHERE id = 1",
        ) {
            PendingHiddenLock(
                lock = HiddenLock(it.long(0) != 0L, it.text(1)?.let(::decodePin)), hlc = decodeHlc(it.text(2)!!),
                notBefore = it.hlc(3), batch = it.text(4), rejection = it.text(5)?.let(::rejection),
            )
        }.firstOrNull()

        override suspend fun savePendingHiddenLock(pending: PendingHiddenLock?) {
            if (pending == null) {
                sql.execute("DELETE FROM sync_hidden_lock_outbox")
                return
            }
            sql.execute(
                "INSERT OR REPLACE INTO sync_hidden_lock_outbox (id, enabled, pin, hlc, notBefore, batch, rejection) " +
                    "VALUES (1, ?, ?, ?, ?, ?, ?)",
                listOf(
                    pending.lock.enabled.flag(), pending.lock.pin?.let(::encodePin), encodeHlc(pending.hlc),
                    pending.notBefore?.let(::encodeHlc), pending.batch, pending.rejection?.name,
                ),
            )
        }

        override suspend fun removeOlderThan(generation: Long) {
            val gone = if (mirror == null) emptyList() else SyncRecords(sql).olderThan(generation)
            for (table in SyncRecords.TABLES) sql.execute("DELETE FROM $table WHERE generation < ?", listOf(generation))
            for (record in gone) mirror?.removed(sql, this, record)
        }
    }

    private companion object {
        /** SQLite takes at most 999 arguments in one statement before version 3.32. */
        const val MAX_ARGUMENTS = 500

        fun Boolean.flag(): Long = if (this) 1 else 0

        fun SyncSqlRow.hlc(column: Int): Hlc? = text(column)?.let(::decodeHlc)

        /** A reason written by a newer version reads as [Rejection.OTHER]. */
        fun rejection(name: String): Rejection = Rejection.entries.firstOrNull { it.name == name } ?: Rejection.OTHER
    }
}
