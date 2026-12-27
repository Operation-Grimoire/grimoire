package io.grimoire.app.ui.screen.extensions

import io.grimoire.app.auth.account.AccountSync
import io.grimoire.app.data.local.dao.CategoryDao
import io.grimoire.app.data.sync.AndroidExtensionLane
import io.grimoire.app.domain.auth.HiddenCategoriesAuthManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.*
import javax.inject.Inject
import javax.inject.Singleton

/** Keep guarding a running install even when its screen is gone. No observers
 * of categories, PIN or account state are needed outside an enabled session. */
@Singleton
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ExtensionOfferPrivacy internal constructor(
    scope: CoroutineScope,
    changes: Flow<OfferPrivacy>,
    enabled: Flow<Boolean> = flowOf(true),
) {
    @Inject constructor(
        account: AccountSync, hidden: HiddenCategoriesAuthManager, categories: CategoryDao, lane: AndroidExtensionLane,
    ) : this(
        CoroutineScope(SupervisorJob() + Dispatchers.IO),
        flow {
            emitAll(combine(hidden.isUnlocked, hidden.hasPin, categories.getAll(), account.state) { open, pin, rows, session ->
                OfferPrivacy(session.extensionSubject(), offersLocked(open, pin, rows.any { it.isHidden }))
            })
        },
        lane.state.map { it?.choices?.enabled == true },
    )

    internal val state = enabled.distinctUntilChanged().flatMapLatest { on ->
        if (on) changes else flowOf(OfferPrivacy(null, locked = true))
    }.distinctUntilChanged().runningFold(null as OfferPrivacy?) { old, access ->
        access.copy(revision = (old?.revision ?: -1L) + 1)
    }.catch { emit(null) }.stateIn(scope, SharingStarted.Lazily, null)
}
