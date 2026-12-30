package io.grimoire.app.domain.auth

import kotlinx.coroutines.flow.SharingCommand.START
import kotlinx.coroutines.flow.SharingCommand.STOP_AND_RESET_REPLAY_CACHE
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNot
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.transformLatest

/**
 * Stop expensive queries while another page covers this one. Keep the rows for Back unless
 * the shelves lock. Only the lock watcher needs to stay alive while the page is covered.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal fun whileShelvesVisible(
    unlocked: StateFlow<Boolean>,
    sharing: SharingStarted = SharingStarted.WhileSubscribed(5_000),
) = SharingStarted { subscribers ->
    merge(
        sharing.command(subscribers),
        unlocked.drop(1).filterNot { it }.transformLatest {
            emit(STOP_AND_RESET_REPLAY_CACHE)
            // WhileSubscribed can still be in its grace period. It will suppress
            // another START until its own STOP, even though we just reset the rows.
            subscribers.first { it > 0 }
            emit(START)
        },
    )
}
