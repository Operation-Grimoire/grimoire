package io.grimoire.reading.sync

/** Only this lane backs off after an uncertain extension response. A split survives a process restart. */
data class ExtensionAttempt(
    val failure: RemoteFailure? = null,
    val retryAtMillis: Long = 0,
    val splitThrough: Long = 0,
    val batchLimit: Int = SyncEngine.MAX_BATCH,
    val frozenCursor: String? = null,
    val failures: Int = 0,
    /** Explicit server hold, distinct from the local exponential delay. */
    val retryAfterSeconds: Long = 0,
) {
    internal val delayMillis get() = maxOf(5L shl (failures - 1).coerceIn(0, 9), retryAfterSeconds) * 1_000
}

/** A wall-clock correction cannot turn a short delay into days of silence. On a setback
 * restart only an explicit server hold, measured from the corrected wall clock.
 */
internal suspend fun ExtensionOutbox.currentAttempt(now: Long): ExtensionAttempt {
    val attempt = extensionAttempt()
    if (attempt.retryAtMillis <= now || attempt.retryAtMillis - now <= attempt.delayMillis) return attempt
    val corrected = attempt.copy(retryAtMillis = if (attempt.retryAfterSeconds > 0) now + attempt.retryAfterSeconds * 1_000 else 0)
    saveExtensionAttempt(corrected)
    return corrected
}

/** A terminal first-upload answer, or a limit to show in Repositories until the next reader action. */
data class ExtensionAnswer(val target: RecordRef, val slot: String, val limited: Boolean)

/** An action-created device shared by all tickets in one local transaction. Never persist this handle. */
class PendingActionDevice internal constructor(internal val session: SyncRunSession, internal val deviceId: String) {
    /** Call only after the store has committed successfully. Rollback must simply discard the handle. */
    fun committed() = session.commitActionDevice(deviceId)
}

/** Positions in this queue are independent of the library queue. All operations share its transaction. */
interface ExtensionOutbox {
    /** Start each transaction with null. After commit call [PendingActionDevice.committed] on its final value. */
    var pendingActionDevice: PendingActionDevice?

    suspend fun queuedExtensions(after: Long, limit: Int): List<QueuedEdit>
    suspend fun dequeueExtensions(positions: Collection<Long>)
    suspend fun extensionAttempt(): ExtensionAttempt
    suspend fun saveExtensionAttempt(attempt: ExtensionAttempt)
    suspend fun extensionAnswers(): List<ExtensionAnswer>
    suspend fun hasExtensionLimit(target: RecordRef): Boolean = extensionAnswers().any { it.target == target && it.limited }
    /** Keep the terminal first-upload answer, but retire the notice and allow missing-slot fills. */
    suspend fun clearExtensionLimit(target: RecordRef) {
        for (answer in extensionAnswers()) {
            if (answer.target == target && answer.limited) saveExtensionAnswer(answer.copy(limited = false))
        }
    }
    suspend fun saveExtensionAnswer(answer: ExtensionAnswer)
    suspend fun clearExtensionAnswers(target: RecordRef? = null)

    suspend fun sendableExtensions(limit: Int): List<QueuedEdit> =
        queuedExtensions(0, Int.MAX_VALUE).filter { it.rejection == null }.take(limit)

    suspend fun unansweredExtensions(): List<QueuedEdit> =
        sendableExtensions(Int.MAX_VALUE).filter { it.batch != null }

    /** A forced scan discards only never-sent automatic writes. OFF ends the entire attempt. */
    suspend fun dropExtensionEdits(automaticOnly: Boolean = false): Int {
        val drop = queuedExtensions(0, Int.MAX_VALUE).filter {
            !automaticOnly || (it.batch == null && it.edit.isAutomaticExtensionWrite)
        }
        dequeueExtensions(drop.map { it.position })
        if (!automaticOnly) {
            clearExtensionAnswers()
            saveExtensionAttempt(ExtensionAttempt())
        }
        return drop.size
    }
}

/** Also available after a restart between committing the response and delivering SyncReport. */
suspend fun ExtensionOutbox.extensionLimitRefusals(): List<ExtensionLimitRefusal> =
    extensionAnswers().filter { it.limited }.distinctBy { it.target }.map {
        val kind = if (it.target.kind == RecordKind.REPO) ExtensionLimitRefusal.Kind.REPOS else ExtensionLimitRefusal.Kind.SOURCES
        ExtensionLimitRefusal(it.target, kind)
    }

internal suspend fun ExtensionOutbox.scanExtensions(each: suspend (QueuedEdit) -> Unit) {
    var after = 0L
    while (true) {
        val page = queuedExtensions(after, 200)
        for (entry in page) each(entry)
        if (page.size < 200) break
        after = page.last().position
    }
}

internal class SqlExtensionOutbox(private val sql: SyncSql) : ExtensionOutbox {
    override var pendingActionDevice: PendingActionDevice? = null

    fun enqueue(edit: SyncEdit, hlc: Hlc, notBefore: Hlc?, wall: Long?): QueuedEdit {
        sql.execute(
            "INSERT INTO sync_extension_outbox (kind, record, edit, hlc, notBefore, queuedWallMillis, automatic) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?)",
            listOf(edit.target.kind.name, edit.target.id, encodeEdit(edit), encodeHlc(hlc), notBefore?.let(::encodeHlc),
                wall, if (edit.isAutomaticExtensionWrite) 1L else 0L),
        )
        return QueuedEdit(sql.query("SELECT last_insert_rowid()") { it.long(0)!! }.single(), edit, hlc, notBefore, queuedWallMillis = wall)
    }

    fun replace(entry: QueuedEdit) {
        sql.execute(
            "UPDATE sync_extension_outbox SET edit = ?, hlc = ?, batch = ?, rejection = ?, rejectionDetail = ?, " +
                "rejectionQuotaCode = ? WHERE position = ? AND kind = ? AND record = ?",
            listOf(encodeEdit(entry.edit), encodeHlc(entry.hlc), entry.batch, entry.rejection?.name,
                entry.rejectionDetail, entry.rejectionQuotaCode, entry.position, entry.edit.target.kind.name, entry.edit.target.id),
        )
        check(sql.query("SELECT changes()") { it.long(0) }.single() == 1L) { "Missing extension edit" }
    }

    override suspend fun queuedExtensions(after: Long, limit: Int) =
        read("position > ? ORDER BY position LIMIT ?", listOf(after, limit.toLong()))

    fun queuedFor(target: RecordRef, after: Long) =
        read("kind = ? AND record = ? AND position > ? ORDER BY position", listOf(target.kind.name, target.id, after))

    override suspend fun sendableExtensions(limit: Int) =
        read("rejection IS NULL ORDER BY position LIMIT ?", listOf(limit.toLong()))

    override suspend fun unansweredExtensions() =
        read("batch IS NOT NULL AND rejection IS NULL ORDER BY position", emptyList())

    // Quarantine corrupt payloads without exposing their text. Never replay a subset under a frozen token.
    private fun read(where: String, args: List<Any?>): List<QueuedEdit> {
        while (true) {
            val damaged = mutableListOf<Pair<Long, String?>>()
            val entries = sql.query(
                "SELECT position, edit, hlc, notBefore, batch, rejection, rejectionDetail, rejectionQuotaCode, " +
                    "queuedWallMillis, kind, record, automatic FROM sync_extension_outbox WHERE damaged = 0 AND $where", args,
            ) { row ->
                val position = row.long(0)!!
                val batch = row.text(4)
                try {
                    val edit = decodeEdit(row.text(1)!!)
                    require(edit.isExtensionEdit && edit.target.kind.name == row.text(9) && edit.target.id == row.text(10))
                    require(edit.isAutomaticExtensionWrite == (row.long(11) == 1L))
                    QueuedEdit(
                        position, edit, decodeHlc(row.text(2)!!), row.text(3)?.let(::decodeHlc), batch,
                        row.text(5)?.let { reason -> Rejection.entries.find { it.name == reason } ?: Rejection.OTHER },
                        rejectionDetail = row.text(6), rejectionQuotaCode = row.text(7), queuedWallMillis = row.long(8),
                    )
                } catch (_: IllegalArgumentException) {
                    damaged += position to batch
                    null
                }
            }
            if (damaged.isEmpty()) return entries.filterNotNull()
            for ((position, batch) in damaged) {
                sql.execute(
                    "UPDATE sync_extension_outbox SET damaged = 1, rejection = 'INVALID' WHERE position = ? OR batch = ?",
                    listOf(position, batch),
                )
            }
        }
    }

    override suspend fun dequeueExtensions(positions: Collection<Long>) {
        for (chunk in positions.chunked(500)) {
            sql.execute("DELETE FROM sync_extension_outbox WHERE position IN (${chunk.joinToString { "?" }})", chunk)
        }
    }

    override suspend fun dropExtensionEdits(automaticOnly: Boolean): Int {
        val where = if (automaticOnly) " WHERE batch IS NULL AND automatic = 1" else ""
        sql.execute("DELETE FROM sync_extension_outbox$where")
        val count = sql.query("SELECT changes()") { it.long(0)!! }.single().toInt()
        if (!automaticOnly) {
            clearExtensionAnswers()
            sql.execute("DELETE FROM sync_extension_attempt")
        }
        return count
    }

    override suspend fun extensionAttempt() = sql.query(
        "SELECT failure, retryAt, splitThrough, batchLimit, frozenCursor, failures, retryAfter FROM sync_extension_attempt WHERE id = 1",
    ) { row ->
        ExtensionAttempt(
            RemoteFailure.entries.find { it.name == row.text(0) }, row.long(1)!!, row.long(2)!!,
            row.long(3)!!.toInt().coerceIn(1, SyncEngine.MAX_BATCH), row.text(4), row.long(5)!!.toInt(), row.long(6)!!,
        )
    }.singleOrNull() ?: ExtensionAttempt()

    override suspend fun saveExtensionAttempt(attempt: ExtensionAttempt) {
        sql.execute(
            "INSERT OR REPLACE INTO sync_extension_attempt (id, failure, retryAt, splitThrough, batchLimit, frozenCursor, failures, retryAfter) " +
                "VALUES (1, ?, ?, ?, ?, ?, ?, ?)",
            listOf(attempt.failure?.name, attempt.retryAtMillis, attempt.splitThrough, attempt.batchLimit.toLong(),
                attempt.frozenCursor, attempt.failures.toLong(), attempt.retryAfterSeconds),
        )
    }

    override suspend fun hasExtensionLimit(target: RecordRef): Boolean = sql.query(
        "SELECT 1 FROM sync_extension_answers WHERE kind = ? AND record = ? AND limited = 1 LIMIT 1",
        listOf(target.kind.name, target.id),
    ) { true }.isNotEmpty()

    override suspend fun clearExtensionLimit(target: RecordRef) {
        sql.execute(
            "UPDATE sync_extension_answers SET limited = 0 WHERE kind = ? AND record = ? AND limited = 1",
            listOf(target.kind.name, target.id),
        )
    }

    override suspend fun extensionAnswers() = sql.query("SELECT kind, record, slot, limited FROM sync_extension_answers") {
        val kind = when (it.text(0)) {
            "REPO" -> RecordKind.REPO
            "SOURCE" -> RecordKind.SOURCE
            else -> return@query null
        }
        ExtensionAnswer(RecordRef(kind, it.text(1)!!), it.text(2)!!, it.long(3) == 1L)
    }.filterNotNull()

    override suspend fun saveExtensionAnswer(answer: ExtensionAnswer) {
        sql.execute(
            "INSERT OR REPLACE INTO sync_extension_answers (kind, record, slot, limited) VALUES (?, ?, ?, ?)",
            listOf(answer.target.kind.name, answer.target.id, answer.slot, if (answer.limited) 1L else 0L),
        )
    }

    override suspend fun clearExtensionAnswers(target: RecordRef?) {
        if (target == null) sql.execute("DELETE FROM sync_extension_answers")
        else sql.execute("DELETE FROM sync_extension_answers WHERE kind = ? AND record = ?", listOf(target.kind.name, target.id))
    }
}
