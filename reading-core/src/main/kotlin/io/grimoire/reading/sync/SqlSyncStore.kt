package io.grimoire.reading.sync

/**
 * A [SyncStore] in the tables of [SyncSchema]. It keeps the device's sync state, the
 * queue of edits, and each record as the service returned it. It does not touch the
 * app's own tables; a [mirror] does that, in the same transactions.
 */
class SqlSyncStore(private val database: SyncSqlDatabase, private val mirror: SyncMirror? = null) : SyncStore {
    override suspend fun <T> transaction(block: suspend SyncTransaction.() -> T): T =
        transactionWithSql { _, transaction -> transaction.block() }

    /** Write app rows and queue the corresponding sync action on one connection, with one commit. */
    suspend fun <T> transactionWithSql(block: suspend (SyncSql, SyncTransaction) -> T): T {
        val collection = mirror?.collection()
        var owner: Pair<String, String>? = null
        while (true) {
            val result = database.transaction { sql ->
                val transaction = Transaction(sql, mirror)
                if (owner != null && owner != transaction.state()?.let { it.account to it.deviceId }) {
                    throw SyncAccountException("The sync session changed during collection")
                }
                val more = collection?.step(sql, transaction, DEFAULT_SEED_CHUNK_SIZE) == true
                if (more && owner == null) owner = transaction.state()?.let { it.account to it.deviceId }
                // Never call the consumer on a partial queue. The last step sees
                // every local change through the start of this very transaction.
                val value = if (more) null else Committed(block(sql, transaction), transaction.pendingActionDevice)
                mirror?.settle(sql)
                value
            } ?: continue
            result.device?.committed()
            return result.value
        }
    }

    private class Committed<T>(val value: T, val device: PendingActionDevice?)

    override suspend fun matchesSession(account: String, deviceId: String): Boolean = database.read { sql ->
        sql.query("SELECT 1 FROM sync_state WHERE id = 1 AND account = ? AND deviceId = ?", listOf(account, deviceId)) {
            true
        }.isNotEmpty()
    }

    override suspend fun clear() = database.transaction { sql ->
        for (table in SyncSchema.TABLES) sql.execute("DELETE FROM $table")
    }

    /**
     * Runs bounded seeding transactions with direct access to [SyncSql] and
     * [SyncTransaction], repeating while [step] returns true. Does not run [mirror]
     * hooks per chunk. The step owns collection and settlement.
     *
     * Returns the number of chunk transactions executed.
     */
    suspend fun seedInChunks(
        chunkSize: Int = DEFAULT_SEED_CHUNK_SIZE,
        step: suspend (sql: SyncSql, sync: SyncTransaction, limit: Int) -> Boolean,
    ): Int {
        require(chunkSize > 0) { "Chunk size must be positive" }
        var chunks = 0
        var owner: Pair<String, String>? = null
        while (true) {
            val more = database.transaction { sql ->
                val transaction = Transaction(sql, mirror = null)
                val current = transaction.state()?.let { it.account to it.deviceId } ?: return@transaction null
                if (owner != null && owner != current) return@transaction null
                owner = current
                step(sql, transaction, chunkSize)
            }
            if (more == null) return chunks
            chunks++
            if (!more) return chunks
        }
    }

    private class Transaction(
        private val sql: SyncSql,
        private val mirror: SyncMirror?,
        private val extensions: SqlExtensionOutbox = SqlExtensionOutbox(sql),
    ) : SyncTransaction, ExtensionOutbox by extensions {
        private var settlingPosition: Long? = null

        override suspend fun <T> withSettlingOutboxPosition(position: Long, block: suspend SyncTransaction.() -> T): T {
            val prev = settlingPosition
            settlingPosition = position
            return try {
                block()
            } finally {
                settlingPosition = prev
            }
        }

        override fun settlingOutboxPosition(): Long? = settlingPosition

        override suspend fun state(): SyncState? = sql.syncState()

        override suspend fun saveState(state: SyncState) = sql.execute(
            "INSERT OR REPLACE INTO sync_state (id, account, deviceId, cursor, fullResync, generation, floor, lastQueued, " +
                "accepted, serverTime, wallAtServerTime, features, extensionsSeeded, extensionsSeedInFlight, extensionsAccepted, extensionsSeedSuppressed, " +
                "previousCursor, pullFirst, scanDirty, extensionsActive) " +
                "VALUES (1, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            listOf(
                state.account, state.deviceId, state.cursor, state.fullResync.flag(), state.generation,
                state.floor?.let(::encodeHlc), state.lastQueued?.let(::encodeHlc), state.accepted?.let(::encodeHlc),
                state.serverTime, state.wallAtServerTime, encodeFeatures(state.features), state.extensionsSeeded.flag(),
                state.extensionsSeedInFlight.flag(), state.extensionsAccepted?.let(::encodeHlc), state.extensionsSeedSuppressed.flag(),
                state.previousCursor, state.pullFirst.flag(), state.scanDirty.flag(), state.extensionsActive.flag(),
            ),
        )

        override suspend fun enqueue(edit: SyncEdit, hlc: Hlc, notBefore: Hlc?): QueuedEdit =
            enqueue(edit, hlc, notBefore, queuedWallMillis = null, requestEpoch = null, unchangedIndices = null)

        override suspend fun enqueue(edit: SyncEdit, hlc: Hlc, notBefore: Hlc?, queuedWallMillis: Long?): QueuedEdit =
            enqueue(edit, hlc, notBefore, queuedWallMillis, requestEpoch = null, unchangedIndices = null)

        override suspend fun enqueue(
            edit: SyncEdit,
            hlc: Hlc,
            notBefore: Hlc?,
            queuedWallMillis: Long?,
            requestEpoch: String?,
            unchangedIndices: String?,
        ): QueuedEdit {
            if (edit.isExtensionEdit) return extensions.enqueue(edit, hlc, notBefore, queuedWallMillis)
            sql.execute(
                "INSERT INTO sync_outbox (kind, record, edit, hlc, notBefore, queuedWallMillis, requestEpoch, unchangedIndices) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                listOf(
                    outboxKind(edit), edit.target.id, encodeEdit(edit), encodeHlc(hlc),
                    notBefore?.let(::encodeHlc), queuedWallMillis, requestEpoch, unchangedIndices,
                ),
            )
            val position = sql.query("SELECT last_insert_rowid()") { it.long(0)!! }.single()
            return QueuedEdit(
                position, edit, hlc, notBefore, queuedWallMillis = queuedWallMillis,
                requestEpoch = requestEpoch, unchangedIndices = unchangedIndices,
            )
        }

        override suspend fun maxOutboxPosition(): Long =
            sql.query("SELECT COALESCE(MAX(position), 0) FROM sync_outbox") { it.long(0)!! }.single()

        override suspend fun queued(after: Long, limit: Int): List<QueuedEdit> =
            outbox("WHERE position > ? ORDER BY position LIMIT ?", listOf(after, limit.toLong()))

        override suspend fun sendable(limit: Int): List<QueuedEdit> =
            outbox("WHERE rejection IS NULL ORDER BY position LIMIT ?", listOf(limit.toLong()))

        override suspend fun unanswered(): List<QueuedEdit> =
            outbox("WHERE batch IS NOT NULL AND rejection IS NULL ORDER BY position", emptyList())

        override suspend fun storedRepos(): List<SyncRecord.Repo> = SyncRecords(sql).repos()

        override suspend fun storedSources(): List<SyncRecord.Source> = SyncRecords(sql).sources()

        override suspend fun queuedFor(target: RecordRef, after: Long): List<QueuedEdit> =
            if (target.kind == RecordKind.REPO || target.kind == RecordKind.SOURCE) extensions.queuedFor(target, after)
            else outbox("WHERE kind = ? AND record = ? AND position > ? ORDER BY position", listOf(target.kind.name, target.id, after))

        override suspend fun queuedChapterMarks(novelId: String, after: Long): List<QueuedEdit> =
            outbox("WHERE kind = ? AND record = ? AND position > ? ORDER BY position", listOf(CHAPTER_MARKS_KIND, novelId, after))

        private fun outbox(where: String, args: List<Any?>): List<QueuedEdit> =
            sql.query(
                "SELECT position, edit, hlc, notBefore, batch, rejection, fallback, batchStart, batchSize, " +
                    "rejectionDetail, rejectionQuotaCode, queuedWallMillis, requestEpoch, unchangedIndices FROM sync_outbox $where",
                args,
            ) {
                QueuedEdit(
                    position = it.long(0)!!, edit = decodeEdit(it.text(1)!!), hlc = decodeHlc(it.text(2)!!),
                    notBefore = it.hlc(3), batch = it.text(4), rejection = it.text(5)?.let(::rejection),
                    fallback = (it.long(6) ?: 0L) != 0L, batchStart = (it.long(7) ?: 0L).toInt(),
                    batchSize = (it.long(8) ?: 0L).toInt(), rejectionDetail = it.text(9),
                    rejectionQuotaCode = it.text(10), queuedWallMillis = it.long(11),
                    requestEpoch = it.text(12), unchangedIndices = it.text(13),
                )
            }

        override suspend fun replace(edit: QueuedEdit) {
            if (edit.edit.isExtensionEdit) return extensions.replace(edit)
            sql.execute(
                "UPDATE sync_outbox SET kind = ?, record = ?, edit = ?, hlc = ?, notBefore = ?, batch = ?, rejection = ?, " +
                    "fallback = ?, batchStart = ?, batchSize = ?, rejectionDetail = ?, rejectionQuotaCode = ?, queuedWallMillis = ?, " +
                    "requestEpoch = ?, unchangedIndices = ? WHERE position = ?",
                listOf(
                    outboxKind(edit.edit), edit.edit.target.id, encodeEdit(edit.edit), encodeHlc(edit.hlc),
                    edit.notBefore?.let(::encodeHlc), edit.batch, edit.rejection?.name,
                    edit.fallback.flag(), edit.batchStart.toLong(), edit.batchSize.toLong(),
                    edit.rejectionDetail, edit.rejectionQuotaCode, edit.queuedWallMillis,
                    edit.requestEpoch, edit.unchangedIndices, edit.position,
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
            if (record is SyncRecord.Deleted && record.ref.isExtension) {
                remove(record.ref)
                sql.execute(
                    "INSERT INTO sync_extension_tombstones (kind, record, seq, hlc, generation) VALUES (?, ?, ?, ?, ?)",
                    listOf(record.ref.kind.name, record.ref.id, record.seq, encodeHlc(record.hlc), generation),
                )
                return
            }
            if (record is SyncRecord.Resume) {
                // Order other devices' openings before the mirror converts them to phone time.
                // A new snapshot generation can legitimately bring back an earlier opening.
                val previous = stored(record.ref)
                if (previous?.generation == generation && previous.record.hlc > record.hlc) {
                    val here = state()?.deviceId
                    if (record.hlc.deviceId != here && previous.record.hlc.deviceId != here) return
                }
            }
            clearTombstone(record.ref)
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
                    "seq, hlc, generation, chapterTitle, chapterNumber, readingAt, progressHlc) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, " +
                    // Keep the previous reading time across label changes and full pulls. IS distinguishes
                    // a missing place from an explicit zero. A changed mark or place uses the new HLC.
                    "(SELECT ${SyncRecords.READING_AT} FROM sync_chapter_states WHERE id=? AND read=? AND progress IS ?), " +
                    // A mark also advances readingAt. Keep the stamp of the fraction separately until it
                    // changes. NULL means the current record stamp, including on the first observation.
                    "(SELECT NULLIF(COALESCE(progressHlc, hlc), ?) FROM sync_chapter_states WHERE id=? AND progress=?))",
                listOf(
                    record.chapterId, record.novelId, record.chapterUrl, record.read.flag(), record.firstReadAt,
                    record.progress?.fraction, record.progress?.anchor, record.seq, encodeHlc(record.hlc), generation,
                    record.chapterTitle, record.chapterNumber,
                    record.chapterId, record.read.flag(), record.progress?.fraction,
                    encodeHlc(record.hlc), record.chapterId, record.progress?.fraction,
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
            is SyncRecord.Repo -> sql.execute(
                "INSERT OR REPLACE INTO sync_repos (id, added, name, androidUrl, desktopUrl, desktopPublicKey, seq, hlc, generation) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                listOf(
                    record.repoId, record.added.flag(), record.name, record.android?.indexUrl,
                    record.desktop?.indexUrl, record.desktop?.publicKey, record.seq, encodeHlc(record.hlc), generation,
                ),
            )
            is SyncRecord.Source -> sql.execute(
                "INSERT OR REPLACE INTO sync_sources (id, packageName, installed, repoId, name, lang, seq, hlc, generation) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                listOf(
                    record.sourceId, record.packageName, record.installed.flag(), record.repoId,
                    record.name, record.lang, record.seq, encodeHlc(record.hlc), generation,
                ),
            )
            is SyncRecord.Deleted, is SyncRecord.Other -> throw IllegalArgumentException("Not a record to store: ${record.ref}")
        }

        override suspend fun stored(ref: RecordRef): StoredRecord? {
            if (ref.kind == RecordKind.CHAPTER_STATE) return SyncRecords(sql).chapterStateWithGeneration(ref.id)
            val record = SyncRecords(sql).record(ref) ?: return if (ref.isExtension) {
                sql.query(
                    "SELECT seq, hlc, generation FROM sync_extension_tombstones WHERE kind = ? AND record = ?",
                    listOf(ref.kind.name, ref.id),
                ) { StoredRecord(SyncRecord.Deleted(ref, it.long(0)!!, it.extensionStamp(1) ?: Hlc(0, 0, "")), it.long(2)!!) }.singleOrNull()
            } else null
            val table = SyncRecords.table(ref.kind) ?: return null
            return StoredRecord(record, sql.query("SELECT generation FROM $table WHERE id = ?", listOf(ref.id)) { it.long(0)!! }.single())
        }

        private fun clearTombstone(ref: RecordRef) {
            if (ref.isExtension) sql.execute(
                "DELETE FROM sync_extension_tombstones WHERE kind = ? AND record = ?", listOf(ref.kind.name, ref.id),
            )
        }

        override suspend fun remove(ref: RecordRef) {
            clearTombstone(ref)
            val table = SyncRecords.table(ref.kind) ?: return
            val gone = if (mirror == null) null else SyncRecords(sql).record(ref)
            sql.execute("DELETE FROM $table WHERE id = ?", listOf(ref.id))
            if (gone != null) mirror?.removed(sql, this, gone)
        }

        override suspend fun chapterAbsent(novelId: String, chapterId: String, chapterUrl: String) {
            mirror?.chapterAbsent(sql, this, novelId, chapterId, chapterUrl)
        }

        override suspend fun recheckChapters(entries: List<QueuedEdit>): Boolean =
            mirror?.recheckChapters(sql, this, entries) == true

        override suspend fun looksFirst(edit: SyncEdit): Boolean = mirror?.looksFirst(sql, this, edit) == true

        override suspend fun fileRefused(refusal: BookFileRefusal, features: SyncFeatures) {
            mirror?.fileRefused(sql, this, refusal, features)
        }

        override suspend fun reconcileChapter(record: SyncRecord.ChapterState, generation: Long) {
            mirror?.reconcileChapter(sql, this, record)
        }

        override suspend fun addPendingReconcile(chapters: List<PendingReconcileChapter>) {
            if (chapters.isEmpty()) return
            for (chunk in chapters.chunked(MAX_ARGUMENTS / 3)) {
                val placeholders = chunk.joinToString(",") { "(?, ?, ?)" }
                val args = ArrayList<Any?>(chunk.size * 3)
                for (ch in chunk) {
                    args += ch.chapterId
                    args += ch.novelId
                    args += ch.chapterUrl
                }
                sql.execute("INSERT OR REPLACE INTO sync_pending_reconcile (record, novelId, chapterUrl) VALUES $placeholders", args)
            }
        }

        override suspend fun removePendingReconcile(chapterIds: Collection<String>) {
            if (chapterIds.isEmpty()) return
            for (chunk in chapterIds.chunked(MAX_ARGUMENTS)) {
                sql.execute("DELETE FROM sync_pending_reconcile WHERE record IN (${chunk.joinToString { "?" }})", chunk)
            }
        }

        override suspend fun pendingReconcile(limit: Int): List<PendingReconcileChapter> =
            sql.query(
                "SELECT record, novelId, chapterUrl FROM sync_pending_reconcile ORDER BY record LIMIT ?",
                listOf(limit.toLong()),
            ) { PendingReconcileChapter(it.text(0)!!, it.text(1)!!, it.text(2)!!) }

        override suspend fun hasPendingReconcile(): Boolean =
            sql.query("SELECT 1 FROM sync_pending_reconcile LIMIT 1") { it }.isNotEmpty()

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
        const val CHAPTER_MARKS_KIND = "CHAPTER_MARKS"

        fun outboxKind(edit: SyncEdit): String =
            if (edit is SyncEdit.PutChapterMarks) CHAPTER_MARKS_KIND else edit.target.kind.name

        fun Boolean.flag(): Long = if (this) 1 else 0

        /** A reason written by a newer version reads as [Rejection.OTHER]. */
        fun rejection(name: String): Rejection = Rejection.entries.firstOrNull { it.name == name } ?: Rejection.OTHER
    }
}

private fun SyncSqlRow.hlc(column: Int): Hlc? = text(column)?.let(::decodeHlc)

/** Read the current clock and session in the transaction recording a local action, without collecting it. */
fun SyncSql.syncState(): SyncState? = query(
    "SELECT account, deviceId, cursor, fullResync, generation, floor, lastQueued, accepted, serverTime, " +
        "wallAtServerTime, features, extensionsSeeded, extensionsSeedInFlight, extensionsAccepted, extensionsSeedSuppressed, " +
        "previousCursor, pullFirst, scanDirty, extensionsActive FROM sync_state WHERE id = 1",
) {
    SyncState(
        account = it.text(0)!!, deviceId = it.text(1)!!, cursor = it.text(2), fullResync = it.long(3) != 0L,
        generation = it.long(4)!!, floor = it.hlc(5), lastQueued = it.hlc(6), accepted = it.hlc(7),
        serverTime = it.long(8), wallAtServerTime = it.long(9),
        features = decodeFeatures(it.text(10)), extensionsSeeded = (it.long(11) ?: 0L) != 0L,
        extensionsSeedInFlight = (it.long(12) ?: 0L) != 0L,
        // A damaged optional clock must never prevent reading or saving the library cursor.
        extensionsAccepted = try { it.hlc(13) } catch (_: IllegalArgumentException) { null },
        extensionsSeedSuppressed = (it.long(14) ?: 0L) != 0L,
        previousCursor = it.text(15), pullFirst = (it.long(16) ?: 0L) != 0L, scanDirty = (it.long(17) ?: 0L) != 0L,
        extensionsActive = it.long(18) == 1L,
    )
}.firstOrNull()
