package io.grimoire.app.domain.auth

import io.grimoire.app.data.sync.SyncRunner
import io.grimoire.app.data.sync.SyncStatus
import io.grimoire.reading.sync.HiddenLock
import io.grimoire.reading.sync.HiddenLockView
import kotlinx.coroutines.flow.Flow

/** What [HiddenCategoriesAuthManager] needs of sync. */
interface HiddenLockSync {
    /** What sync knows of the account's lock, or null when this device does not sync. */
    suspend fun view(): HiddenLockView?

    /** Makes [lock] the device's pending lock. False when this device does not sync. */
    suspend fun queue(lock: HiddenLock): Boolean

    /** Removes the device's pending lock if the service refused it and it was set aside. */
    suspend fun discardSetAside()

    /** Asks for a sync soon, when sync runs. */
    fun requestSync()

    /** Emits after each sync that went through. */
    val synced: Flow<Unit>
}

/** [HiddenLockSync] through the app's [SyncRunner]. */
class RunnerHiddenLockSync(private val runner: SyncRunner) : HiddenLockSync {
    override suspend fun view(): HiddenLockView? = runner.hiddenLockView()

    override suspend fun queue(lock: HiddenLock): Boolean = runner.queueHiddenLock(lock)

    override suspend fun discardSetAside() = runner.discardSetAsideHiddenLock()

    override fun requestSync() {
        if ((runner.status.value as? SyncStatus.Failed)?.pause == null) runner.syncNow()
    }

    override val synced: Flow<Unit> get() = runner.synced
}
