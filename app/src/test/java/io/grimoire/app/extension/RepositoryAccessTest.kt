package io.grimoire.app.extension

import io.grimoire.app.data.local.dao.RepoDao
import io.grimoire.app.data.local.entity.RepoEntity
import io.grimoire.app.extension.repo.RepositoryAccess
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class RepositoryAccessTest {
    private val repo = RepoEntity(1, "Books", "https://example.org/index.json")
    private val rows = mutableListOf(repo, repo.copy(id = 2, indexUrl = "https://example.org/other.json"))
    private val dao = object : RepoDao {
        var writes = 0
        var rejectUpdate = false
        override fun getAllFlow() = flowOf(rows.toList())
        override suspend fun getAllOnce() = rows.toList()
        override suspend fun getEnabled() = rows.filter { it.enabled }
        override suspend fun insert(repo: RepoEntity): Long {
            writes++
            rows.add(repo)
            return 3
        }
        override suspend fun update(repo: RepoEntity): Int {
            writes++
            if (rejectUpdate) return 0
            rows[rows.indexOfFirst { it.id == repo.id }] = repo
            return 1
        }
        override suspend fun delete(repo: RepoEntity) { rows.remove(repo) }
    }
    private val trust = ExtensionTrust(MemoryTrust(), "official", "e".repeat(64), "1.5.0")
    private val access = RepositoryAccess(dao, trust)
    private val signer = "a".repeat(64)

    // No UNIQUE constraint in this fake. The guard itself must reject the attempted write.
    @Test fun duplicateNeverReachesInsertOrUpdate() = runBlocking {
        assertFalse(dao.saveDistinct(repo.copy(id = 0)))
        assertFalse(dao.saveDistinct(repo.copy(id = 2)))
        assertEquals(0, dao.writes)
        assertTrue(dao.saveDistinct(repo.copy(name = "Renamed")))
        assertEquals(1, dao.writes)
    }

    @Test fun rejectedEditLeavesTheExistingGrantAndInstallGuardIntact() = runBlocking {
        trust.approveKey(repo.indexUrl, signer)
        val before = access.guard(repo) { true }
        dao.rejectUpdate = true // The write lost a conflict after the initial duplicate check.
        assertFalse(access.update(repo.copy(indexUrl = "https://new.example/index.json")))
        assertEquals(repo, rows.first())
        assertTrue(before())
        assertTrue(trust.trustsKey(repo.indexUrl, signer))
    }

    @Test fun disablingInvalidatesExistingWorkButRetainsTheKey() = runBlocking {
        trust.approveKey(repo.indexUrl, signer)
        val before = access.guard(repo) { true }
        assertTrue(access.update(repo.copy(enabled = false)))
        assertFalse(before())
        assertTrue(runCatching { access.guard(repo) { true } }.exceptionOrNull() is StaleInstall)
        assertTrue(access.update(repo))
        assertFalse(before())
        assertTrue(access.guard(repo) { true }())
        assertTrue(trust.trustsKey(repo.indexUrl, signer))
    }

    @Test fun changingAddressAndDeletionRevokePriorTrustAndStopWork() = runBlocking {
        val moved = repo.copy(indexUrl = "https://new.example/index.json")
        trust.approveKey(repo.indexUrl, signer)
        val before = access.guard(repo) { true }
        assertTrue(access.update(moved))
        assertFalse(before())
        assertFalse(trust.trustsKey(repo.indexUrl, signer))
        assertTrue(runCatching { access.guard(repo) { true } }.exceptionOrNull() is StaleInstall)
        trust.approveKey(moved.indexUrl, signer)
        val current = access.guard(moved) { true }
        access.delete(repo) // Caller held an old snapshot. Revoke the actual current address.
        assertFalse(current())
        assertFalse(trust.trustsKey(moved.indexUrl, signer))
        assertTrue(runCatching { access.guard(moved) { true } }.exceptionOrNull() is StaleInstall)
    }
}
