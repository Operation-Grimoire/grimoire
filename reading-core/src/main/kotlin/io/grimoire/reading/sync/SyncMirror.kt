package io.grimoire.reading.sync

/**
 * One invocation of a mirror, possibly spanning several commits. A step returns true
 * to commit the work so far and resume with a fresh transaction. Keep only a paging
 * cursor between steps. Pending edits must be read again inside each transaction.
 */
fun interface SyncCollection {
    suspend fun step(sql: SyncSql, sync: SyncTransaction, limit: Int): Boolean
}

/**
 * Keeps an app's own tables and the stored records in step. [SqlSyncStore] calls it
 * inside its transactions, with the statements of the transaction.
 *
 * The app's tables stay the ones the app reads and writes. A mirror turns what
 * changed in them into queued edits, and writes each record the service returns
 * into them. [SyncRecords] reads the stored records, and `sync` the queue.
 */
interface SyncMirror {
    /**
     * Called before each store operation. The final step and the operation share a
     * transaction. A mirror with a bounded change log can continue to override [collect].
     */
    fun collection(): SyncCollection = SyncCollection { sql, sync, _ ->
        collect(sql, sync)
        false
    }

    /** Single-step hook for mirrors that can always queue their changes in one transaction. */
    suspend fun collect(sql: SyncSql, sync: SyncTransaction) {}

    /**
     * [record] was stored. Writes it to the app's tables, except where an edit still
     * queued for the record says otherwise: the device's own choice stays until the
     * service has answered it. An edit the service has just answered is no longer
     * queued. One it refused has its answer too, though it stays in the queue.
     */
    suspend fun stored(sql: SyncSql, sync: SyncTransaction, record: SyncRecord)

    /**
     * As the other [stored], which it calls by default. A chapter's [record] took the place
     * of [previous], or of none: what a mirror needs to tell which place is lost, see
     * [PlaceRule][io.grimoire.reading.place.PlaceRule]. Null for every other kind.
     */
    suspend fun stored(sql: SyncSql, sync: SyncTransaction, record: SyncRecord, previous: SyncRecord.ChapterState?) =
        stored(sql, sync, record)

    /**
     * [record] was stored, was deleted on the service, and is stored no longer. The
     * app's tables go back to what they hold for a record that never was, with the
     * same exception as in [stored].
     */
    suspend fun removed(sql: SyncSql, sync: SyncTransaction, record: SyncRecord)

    /**
     * A whole-list chapter mark answer reported ([novelId], [chapterId], [chapterUrl]) as
     * `absent` on the service (for instance removed by a restore after the list's stamp),
     * and no stored row existed in `sync_chapter_states` to trigger [removed]. Re-projects
     * the chapter back to unread/empty while respecting any newer waiting edits and private
     * (Incognito) marks.
     */
    suspend fun chapterAbsent(
        sql: SyncSql,
        sync: SyncTransaction,
        novelId: String,
        chapterId: String,
        chapterUrl: String,
    ) {}

    /**
     * Re-projects a previously held [SyncRecord.ChapterState] after a `pullNeeded` whole-list
     * settlement's required follow-up pull completed with no newer delta for this chapter.
     *
     * Unlike [stored], [record] was already held before the pull and must never release a
     * private (Incognito) mark or act as newly arriving evidence against an existing offer.
     * By default delegates to [stored] with `previous = record`.
     */
    suspend fun reconcileChapter(sql: SyncSql, sync: SyncTransaction, record: SyncRecord.ChapterState) =
        stored(sql, sync, record, previous = record)

    /** Before freezing a request, hold unsafe edits. Return true to select again. */
    suspend fun recheckChapters(sql: SyncSql, sync: SyncTransaction, entries: List<QueuedEdit>): Boolean = false

    /**
     * Whether the device pulls before [edit] is sent, as it always does for a place. For a chapter whose address
     * can belong to another one on another device: what the edit has to say depends on what is there.
     */
    suspend fun looksFirst(sql: SyncSql, sync: SyncTransaction, edit: SyncEdit): Boolean = false

    /**
     * The service refused the Book Locker file of a novel, and the file left the queue in this transaction. What
     * the device has to remember of that is written here: the app can stop before it reads the report of the sync.
     */
    suspend fun fileRefused(sql: SyncSql, sync: SyncTransaction, refusal: BookFileRefusal, features: SyncFeatures) {}

    /**
     * The service put the account's data back to an earlier state, and every record of it
     * follows in [stored]. What the user asked for before that must not win over those
     * records, though it can be later than they are. By default nothing: for a mirror
     * that keeps no such requests.
     */
    suspend fun accountReset(sql: SyncSql, sync: SyncTransaction) {}

    /**
     * Called at the end of the final transaction of a pull once all pages are caught up, after
     * every pulled record has been passed to [stored] / [removed]. Used to reconcile waiting
     * resumes against pulled read marks and resumes before pushing ([io.grimoire.reading.place.ResumeRule]).
     */
    suspend fun pulled(sql: SyncSql, sync: SyncTransaction) {}

    /**
     * Called last in every transaction. What the mirror itself wrote to the app's
     * tables since this collection step began is not a change to queue. A mirror may still leave
     * itself word that a row is to be compared with sync in the next [collection].
     */
    suspend fun settle(sql: SyncSql)

    /**
     * The account's hidden-categories lock was stored: a newer one pulled, or the
     * service's answer to this device's own. Unless [SyncTransaction.pendingHiddenLock]
     * still holds a lock of this device, the app takes [record] as its own. By default
     * nothing: an app may instead read [hiddenLockView] after each sync.
     */
    suspend fun hiddenLockStored(sql: SyncSql, sync: SyncTransaction, record: HiddenLockRecord) {}
}
