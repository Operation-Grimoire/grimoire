package io.grimoire.reading.sync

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
     * Called first in every transaction. Queues an edit, with [SyncTransaction.queue],
     * for each change made in the app's tables since the last call, oldest first.
     * This is the only place a mirror queues edits.
     */
    suspend fun collect(sql: SyncSql, sync: SyncTransaction)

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
     * tables since [collect] is not a change to queue. A mirror may still leave
     * itself word that a row is to be compared with sync in the next [collect].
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
