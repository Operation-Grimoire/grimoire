package io.grimoire.app.data.sync

import io.grimoire.app.data.local.AppDatabase
import io.grimoire.app.data.local.entity.RepoEntity
import io.grimoire.app.data.preferences.ExtensionChoices
import io.grimoire.app.data.preferences.ExtensionSyncPreferences
import io.grimoire.app.extension.ExtensionInstallCoordinator
import io.grimoire.app.extension.ExtensionInstallSession
import io.grimoire.app.extension.ExtensionTrust
import io.grimoire.app.extension.StagedExtension
import io.grimoire.app.extension.repo.localAddresses
import io.grimoire.reading.sync.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton

internal data class ExtensionCloud(
    val repos: List<SyncRecord.Repo> = emptyList(),
    val sources: List<SyncRecord.Source> = emptyList(),
    val limits: List<ExtensionLimitRefusal> = emptyList(),
)

internal class ExtensionOwner(
    val account: String,
    val installs: ExtensionInstallSession = ExtensionInstallSession(),
)

internal data class ExtensionSessionState(
    val owner: ExtensionOwner,
    val choices: ExtensionChoices,
    val cloud: ExtensionCloud = ExtensionCloud(),
    val engine: SyncEngine,
    val wake: () -> Unit,
)

internal data class ExtensionMutation(
    val owner: ExtensionOwner?,
    val engine: SyncEngine?,
    val action: ExtensionAction?,
    val second: ExtensionAction?,
    val attempt: String = java.util.UUID.randomUUID().toString(),
) {
    // Accessed under the lane mutex. Only a failed optional prepare can complete
    // without its row. A consumed or replaced attempt is never valid a second time.
    var journaled = false
}

/** The same owner and switch fence local actions, first upload, reviews and install callbacks.
 * No session owns a network client other than the runner's engine. */
@Singleton
class AndroidExtensionLane internal constructor(
    private val db: SyncSqlDatabase,
    private val prefs: ExtensionSyncPreferences,
    inventory: () -> ExtensionInventory,
    private val approve: suspend (String, String) -> Unit,
    private val cancel: suspend (ExtensionInstallSession) -> Unit,
) {
    @Inject internal constructor(
        database: AppDatabase, prefs: ExtensionSyncPreferences, inventory: Provider<DeviceExtensionInventory>,
        trust: Provider<ExtensionTrust>, installs: Provider<ExtensionInstallCoordinator>,
    ) : this(
        RoomSyncDatabase(database), prefs, inventory::get,
        { url, signer -> trust.get().approveKey(url, signer) },
        { installs.get().cancelSession(it) },
    )

    private val inventory by lazy(inventory)
    private val store = SqlSyncStore(db)
    private val mutex = Mutex()
    private val current = MutableStateFlow<ExtensionSessionState?>(null)
    internal val state = current.asStateFlow()
    internal val enabled get() = current.value?.choices?.enabled == true

    internal suspend fun open(account: String, engine: SyncEngine, restored: Boolean, wake: () -> Unit) {
        val pending = mutex.withLock {
            // A new endpoint or token changes the transport, not the reader's authorization.
            // Never reconcile Android's still-open dialogs as abandoned process work.
            current.value?.let { active ->
                check(active.owner.account == account)
                current.value = active.copy(engine = engine, wake = wake)
                if (active.engine !== engine) active.engine.invalidateExtensionSession(dropEdits = false)
                return
            }
            val choices = prefs.bind(account, restored)
            // Snapshot only attempts from before this process opened the account. A new
            // action can be captured as soon as we publish the owner.
            val interrupted = if (choices.enabled) pendingFor(account) else emptyList()
            current.value = ExtensionSessionState(ExtensionOwner(account), choices, engine = engine, wake = wake)
            if (choices.enabled) refresh()
            interrupted
        }
        if (pending.isNotEmpty()) recover(pending)
    }

    internal suspend fun close(engine: SyncEngine) {
        val previous = mutex.withLock {
            current.value?.takeIf { it.engine === engine }?.owner?.also { current.value = null }
        }
        previous?.let { cancel(it.installs) }
    }

    /** The runner removes pending attempts in the leave transaction before clearing DataStore. */
    internal suspend fun clearChoices() = mutex.withLock { prefs.clear() }

    private suspend fun clearPending() = db.transaction { it.execute("DELETE FROM extension_pending") }

    internal suspend fun answer(owner: ExtensionOwner, on: Boolean) {
        val previous = mutex.withLock {
            val old = current.value?.takeIf { it.owner === owner } ?: return
            if (old.choices.answered && old.choices.enabled == on) return
            // A process may have died between saving OFF and clearing its rows. Finish
            // that cleanup before persisting ON, never on an ordinary disabled launch.
            if (on) {
                old.engine.onExtensionsSwitchChanged(false)
                clearPending()
            }
            prefs.answer(on)
            current.value = null
            old.engine.onExtensionsSwitchChanged(on)
            if (!on) clearPending()
            current.value = ExtensionSessionState(
                ExtensionOwner(owner.account), prefs.choices.first(), engine = old.engine, wake = old.wake,
            )
            refresh()
            if (on) old.wake()
            owner.installs
        }
        cancel(previous)
    }

    internal suspend fun dismiss(owner: ExtensionOwner, tokens: Set<String>) = mutex.withLock {
        val session = current.value?.takeIf { it.owner === owner } ?: return@withLock
        prefs.dismiss(tokens)
        current.value = session.copy(choices = prefs.choices.first())
    }

    /** The reader wants offers they turned down again. */
    internal suspend fun restore(owner: ExtensionOwner, tokens: Set<String>) = mutex.withLock {
        val session = current.value?.takeIf { it.owner === owner } ?: return@withLock
        prefs.restore(tokens)
        current.value = session.copy(choices = prefs.choices.first())
    }

    /** Caller holds mutex, after a pull of the whole account ended. A removal still waiting to be sent counts as made. */
    private suspend fun sortDismissals() {
        val session = current.value?.takeIf { it.choices.enabled && it.choices.unsorted.isNotEmpty() } ?: return
        val live = store.transaction {
            val saved = state()
            if (saved?.account != session.owner.account || saved.fullResync || saved.cursor == null) return@transaction null
            val here = storedRepos().filter { it.added }.mapTo(hashSetOf()) { it.repoId }
            storedSources().filter { it.installed }.mapTo(here) { it.sourceId }
            for (waiting in queuedExtensions(0, Int.MAX_VALUE)) when (val edit = waiting.edit) {
                is SyncEdit.PutRepo -> if (edit.added == false) here -= edit.repoId
                is SyncEdit.PutSource -> if (edit.installed == false) SyncRepoUrls.sourceIdForPackage(edit.packageName)?.let { here -= it }
                else -> Unit
            }
            here
        } ?: return
        prefs.sort(live)
        current.value = session.copy(choices = prefs.choices.first())
    }

    /** Caller holds mutex. Read one completed account snapshot, never half of a full scan. */
    private suspend fun refresh() {
        val active = current.value ?: return
        val cloud = if (!enabled) ExtensionCloud() else store.transaction {
            val saved = state()
            val limits = extensionLimitRefusals()
            if (saved?.account != active.owner.account || saved.fullResync || saved.cursor == null ||
                !saved.features.extensions
            ) ExtensionCloud(limits = limits)
            else ExtensionCloud(storedRepos(), storedSources(), limits)
        }
        current.value = active.copy(cloud = cloud, choices = prefs.choices.first())
    }

    internal suspend fun fresh(owner: ExtensionOwner): ExtensionSessionState? = mutex.withLock {
        if (current.value?.owner !== owner) return null
        refresh()
        current.value
    }

    internal suspend fun afterSync(engine: SyncEngine, report: SyncReport) {
        val active = current.value?.takeIf { it.engine === engine && it.choices.enabled } ?: return
        try {
            val items = if (report.completedPull && store.transaction { state()?.features?.extensions == true }) {
                inventory.installed()
            } else null
            mutex.withLock {
                if (current.value?.engine !== engine || active.owner !== current.value?.owner) return
                refresh()
                if (items != null) {
                    val rows = inventory.repositories()
                    val repos = rows.map { LocalExtensionRepo(it.indexUrl, it.name, ExtensionPlatform.ANDROID) }
                    val limited = current.value?.cloud?.limits.orEmpty().map { it.target.id }.toSet()
                    val installed = items.filter { it.repoIndexUrl?.let(localAddresses::identity) !in limited }
                    engine.seedExtensionsAfterPull(repos, installed, pushNow = false)
                    engine.fillMissingPlatformSlots(repos)
                    if (report.extensionFailure == null) sortDismissals()
                }
                if (report.extensionFailure == null && report.extensionRetryAtMillis == null &&
                    store.transaction { hasActionableExtensionEdits() }
                ) active.wake()
            }
        } catch (failure: SyncAccountException) {
            throw failure
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // A damaged optional cache must not fail a completed library pull.
            mutex.withLock {
                current.value?.takeIf { it.engine === engine && it.owner === active.owner }?.let { current.value = it.copy(cloud = ExtensionCloud()) }
            }
        }
    }

    /** Capture before waiting for a repository lock or an Android installation result. */
    internal fun capture(): ExtensionMutation {
        val session = current.value
        val engine = session?.takeIf { it.choices.enabled }?.engine
        return ExtensionMutation(session?.owner, engine, engine?.captureExtensionAction(), engine?.captureExtensionAction())
    }

    private class OptionalWriteFailed : Exception()

    /** The DAO and the sync store share Room's transaction and connection. If the optional write
     * fails, roll back both, then retry only the local change. Never retry on another account. */
    private suspend fun mutate(
        ticket: ExtensionMutation,
        local: suspend (SyncSql) -> Boolean,
        writes: List<suspend SyncTransaction.() -> QueuedEdit?>,
        removed: String? = null,
        enrolled: String? = null,
    ): Boolean = mutex.withLock {
        val active = current.value?.takeIf { it.owner === ticket.owner }
        // An action belongs to the original account and switch lifetime. Only its engine
        // ticket expires on reconnect. Never refresh a ticket across OFF/ON or sign-out.
        val authorized = if (active != null && ticket.action != null && active.engine !== ticket.engine) capture() else ticket
        val queue = active != null && authorized.action != null
        val saved = try {
            store.transactionWithSql { sql, sync ->
                if (!local(sql)) return@transactionWithSql false
                if (queue) try {
                    writes.forEachIndexed { index, write ->
                        (if (index == 0) authorized.action else authorized.second)?.queue(sync, write)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    throw OptionalWriteFailed()
                }
                true
            }
        } catch (_: OptionalWriteFailed) {
            db.transaction { local(it) }
        }
        if (saved && active != null) {
            if (queue) active.wake()
            try {
                removed?.let { prefs.removed(it) }
                enrolled?.let { prefs.enrolled(it) }
                refresh()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The local action already committed.
            }
        }
        saved
    }

    internal suspend fun repository(
        ticket: ExtensionMutation, old: RepoEntity?, next: RepoEntity?, write: suspend () -> Boolean,
    ): Boolean {
        val was = old?.indexUrl?.let(localAddresses::identity)
        val now = next?.indexUrl?.let(localAddresses::identity)
        val remove = old != null && was != null && was != now
        val add = next != null && now != null && (old?.name != next.name || old.indexUrl != next.indexUrl)
        val edits = mutableListOf<suspend SyncTransaction.() -> QueuedEdit?>()
        if (remove) edits.add { queueRepoRemove(old!!.indexUrl) }
        if (add) edits.add { queueRepoAdd(next!!.indexUrl, ExtensionPlatform.ANDROID, next.name) }
        return mutate(ticket, { sql ->
            if (!write()) return@mutate false
            // An edit followed by a move back, re-enable or re-add must not resurrect a grant.
            if (old != null && (next?.enabled != true || old.indexUrl != next.indexUrl)) {
                sql.execute("DELETE FROM extension_pending WHERE removing=0 AND address=?", listOf(old.indexUrl))
            }
            true
        }, edits, was.takeIf { remove }, now.takeIf { add && was != now })
    }

    internal suspend fun prepare(ticket: ExtensionMutation, apk: StagedExtension) {
        // A copy already present before an explicit reinstall cannot prove that Android
        // later accepted it. Only the live confirmation can approve such a reinstall.
        if (!apk.selection.reinstall) {
            journal(ticket, apk.entry.pkg, apk.repo.indexUrl, apk.signer, apk.entry.versionCode.toLong(), false)
        }
    }

    // Neither Android's result nor a removal edit needs the original catalog. Even a
    // package with no receipt can be present in the account when Android returns.
    internal suspend fun prepareRemoval(ticket: ExtensionMutation, pkg: String) =
        journal(ticket, pkg, "", "", 0, true)

    private suspend fun journal(
        ticket: ExtensionMutation, pkg: String, address: String, signer: String, version: Long, removing: Boolean,
    ) = mutex.withLock {
        val owner = ticket.owner ?: return@withLock
        if (owner !== current.value?.owner || ticket.action == null) return@withLock
        db.transaction {
            it.execute("INSERT OR REPLACE INTO extension_pending VALUES (?,?,?,?,?,?,?)",
                listOf(pkg, owner.account, address, signer, version, if (removing) 1L else 0L, ticket.attempt))
        }
        ticket.journaled = true
    }

    internal suspend fun installed(ticket: ExtensionMutation, apk: StagedExtension) {
        val entry = apk.entry
        record(ticket, entry.pkg, apk.repo.indexUrl, apk.signer, entry.versionCode.toLong(), entry.name, entry.lang)
    }

    private suspend fun record(
        ticket: ExtensionMutation, pkg: String, address: String, signer: String, version: Long, name: String?, lang: String?,
        recovering: Boolean = false,
    ) {
        val id = localAddresses.identity(address)
        mutate(ticket, { sql ->
            if (ticket.superseded(sql, pkg)) return@mutate false
            if (recovering) {
                if (!enabled || current.value?.owner !== ticket.owner) return@mutate false
                // The local APK was verified. Serialize the grant with edits and revocation,
                // and persist it before consuming the journal so interruption is retryable.
                if (sql.query("SELECT 1 FROM repos WHERE indexUrl=? AND enabled=1", listOf(address)) { true }.isEmpty()) {
                    sql.execute("DELETE FROM extension_pending WHERE pkg=?", listOf(pkg))
                    return@mutate false
                }
                approve(address, signer)
            }
            sql.execute("INSERT OR REPLACE INTO extension_origins VALUES (?,?,?,?)", listOf(pkg, address, signer, version))
            sql.execute("DELETE FROM extension_pending WHERE pkg=?", listOf(pkg))
            true
        }, listOf({
            if (id == null || extensionLimitRefusals().any { it.target.id == id }) null
            else queueSourceInstall(pkg, address, name, lang)
        }), enrolled = SyncRepoUrls.sourceIdForPackage(pkg))
    }

    internal suspend fun removed(ticket: ExtensionMutation, pkg: String) {
        val id = SyncRepoUrls.sourceIdForPackage(pkg)
        mutate(ticket, { sql ->
            if (ticket.superseded(sql, pkg)) return@mutate false
            sql.execute("DELETE FROM extension_origins WHERE pkg=?", listOf(pkg))
            sql.execute("DELETE FROM extension_pending WHERE pkg=?", listOf(pkg))
            true
        }, listOf({
            if (id == null) null else removeKnownPackage(pkg, RecordRef(RecordKind.SOURCE, id))
        }), removed = id)
    }

    /** Check the account in the same transaction even if journaling the intent failed.
     * A frozen upload might already have arrived. An unsent install alone can be
     * withdrawn locally without revealing a previously unknown package. */
    private suspend fun SyncTransaction.removeKnownPackage(pkg: String, ref: RecordRef): QueuedEdit? {
        val source = stored(ref)?.record as? SyncRecord.Source
        val installs = queuedFor(ref, 0).filter {
            val edit = it.edit as? SyncEdit.PutSource
            edit?.packageName == pkg && edit.installed
        }
        if ((source?.packageName == pkg && source.installed) || installs.any { it.batch != null }) {
            return queueSourceUninstall(pkg)
        }
        dequeueExtensions(installs.map { it.position })
        return null
    }

    // Results can arrive after a retry or a session change. Never consume the newer attempt.
    private fun ExtensionMutation.superseded(sql: SyncSql, pkg: String): Boolean {
        val active = sql.query("SELECT attempt FROM extension_pending WHERE pkg=?", listOf(pkg)) { it.text(0) }.singleOrNull()
        return if (active == null) journaled else active != attempt
    }

    internal suspend fun discard(ticket: ExtensionMutation, pkg: String) = db.transaction {
        it.execute("DELETE FROM extension_pending WHERE pkg=? AND attempt=?", listOf(pkg, ticket.attempt))
    }

    private suspend fun pendingFor(account: String) = db.transaction { sql ->
        sql.query("SELECT pkg,address,signer,version,removing,attempt FROM extension_pending WHERE owner=?", listOf(account)) {
            Pending(it.text(0)!!, it.text(1)!!, it.text(2)!!, it.long(3)!!, it.long(4) == 1L, it.text(5)!!)
        }
    }

    private suspend fun recover(pending: List<Pending>) {
        val owner = current.value?.owner ?: return
        val items = if (pending.any { !it.removing }) inventory.installed().associateBy { it.packageName } else emptyMap()
        for (item in pending) {
            val action = capture().takeIf { it.owner === owner }?.copy(attempt = item.attempt) ?: return
            action.journaled = true
            try {
                when {
                    item.removing && inventory.absent(item.pkg) -> removed(action, item.pkg)
                    !item.removing && inventory.matches(item.pkg, item.version, item.signer) ->
                        record(action, item.pkg, item.address, item.signer, item.version,
                            items[item.pkg]?.name, items[item.pkg]?.lang, recovering = true)
                    else -> discard(action, item.pkg)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // A failed trust or database write leaves the attempt for a later launch.
            }
        }
    }

    private data class Pending(val pkg: String, val address: String, val signer: String, val version: Long, val removing: Boolean, val attempt: String)
}
