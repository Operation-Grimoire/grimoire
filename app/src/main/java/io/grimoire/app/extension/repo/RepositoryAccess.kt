package io.grimoire.app.extension.repo

import io.grimoire.app.data.local.dao.RepoDao
import io.grimoire.app.data.local.entity.RepoEntity
import io.grimoire.app.data.sync.AndroidExtensionLane
import io.grimoire.app.data.sync.ExtensionMutation
import io.grimoire.app.extension.ExtensionTrust
import io.grimoire.app.extension.InstallGuard
import io.grimoire.app.extension.StaleInstall
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/** Serializes repository edits with the final install and trust decision, never with downloads or prompts. */
@Singleton
class RepositoryAccess @Inject constructor(
    private val dao: RepoDao,
    private val trust: ExtensionTrust,
    private val lane: AndroidExtensionLane? = null,
) {
    internal val lock = Mutex()
    private val changes = MutableStateFlow(emptyMap<Long, Long>())

    internal suspend fun guard(repo: RepoEntity, parent: InstallGuard): InstallGuard = lock.withLock {
        if (!repo.enabled || dao.getEnabled().none { it.id == repo.id && it.indexUrl == repo.indexUrl }) {
            throw StaleInstall()
        }
        val version = changes.value[repo.id]
        object : InstallGuard {
            override fun invoke() = parent() && changes.value[repo.id] == version
            override fun updates() = merge(parent.updates(), changes.map { Unit })
        }
    }

    private suspend fun change(
        ticket: ExtensionMutation?, old: RepoEntity?, next: RepoEntity?, write: suspend () -> Boolean,
    ): Boolean = if (ticket == null || lane == null) write() else lane.repository(ticket, old, next, write)

    suspend fun add(repo: RepoEntity): Boolean = addIf(repo) { true }

    internal suspend fun addIf(repo: RepoEntity, allowed: () -> Boolean): Boolean {
        require(repo.id == 0L)
        val ticket = lane?.capture()
        return lock.withLock {
            change(ticket, null, repo) {
                if (!allowed()) throw StaleInstall()
                dao.saveDistinct(repo) { if (!allowed()) throw StaleInstall() }
            }
        }
    }

    suspend fun update(repo: RepoEntity): Boolean {
        val ticket = lane?.capture()
        return lock.withLock {
            val old = dao.getAllOnce().singleOrNull { it.id == repo.id } ?: return false
            val moved = old.indexUrl != repo.indexUrl
            withContext(NonCancellable) {
                change(ticket, old, repo) {
                    dao.saveDistinct(repo) {
                        if (moved || !repo.enabled) invalidate(old, moved)
                    }
                }
            }
        }
    }

    suspend fun delete(repo: RepoEntity) {
        val ticket = lane?.capture()
        lock.withLock {
            val old = dao.getAllOnce().singleOrNull { it.id == repo.id } ?: return
            withContext(NonCancellable) {
                change(ticket, old, null) {
                    invalidate(old, revoke = true)
                    dao.delete(old)
                    true
                }
            }
        }
    }

    private suspend fun invalidate(repo: RepoEntity, revoke: Boolean) {
        changes.value += repo.id to ((changes.value[repo.id] ?: 0L) + 1)
        // Never commit a change of address while its old grant remains in storage.
        if (revoke) trust.revokeRepository(repo.indexUrl)
    }
}
