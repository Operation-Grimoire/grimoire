package io.grimoire.app.ui.screen.extensions

import io.grimoire.app.auth.account.AccountSync
import io.grimoire.app.auth.account.AccountSyncState
import io.grimoire.app.data.sync.AndroidExtensionLane
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.*
import javax.inject.Inject
import javax.inject.Singleton

/** Keep checking account changes even when a running install outlives its screen. */
@Singleton
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ExtensionOfferAccess internal constructor(
    scope: CoroutineScope,
    changes: Flow<AccountSyncState>,
    enabled: Flow<Boolean> = flowOf(true),
) {
    @Inject constructor(
        account: AccountSync, lane: AndroidExtensionLane,
    ) : this(
        CoroutineScope(SupervisorJob() + Dispatchers.IO),
        account.state,
        lane.state.map { it?.choices?.enabled == true },
    )

    internal val state = enabled.distinctUntilChanged().flatMapLatest { on ->
        if (on) changes.map { OfferAccess(it.extensionSubject()) } else flowOf(OfferAccess(null))
    }.distinctUntilChanged().runningFold(null as OfferAccess?) { old, access ->
        access.copy(revision = (old?.revision ?: -1L) + 1)
    }.catch { emit(null) }.stateIn(scope, SharingStarted.Lazily, null)
}
