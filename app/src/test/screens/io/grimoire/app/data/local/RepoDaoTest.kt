package io.grimoire.app.data.local

import androidx.room.Room
import io.grimoire.app.data.local.entity.RepoEntity
import io.grimoire.app.testing.AndroidJvmTest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RepoDaoTest : AndroidJvmTest() {
    @Test fun competingAddsAndConflictingEditsPreserveOriginalAddresses() = runBlocking(Dispatchers.IO) {
        val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val dao = database.repoDao()
            val url = "https://Example.org:443/a/index.json"
            val results = List(2) {
                async { dao.saveDistinct(RepoEntity(name = "One", indexUrl = url)) }
            }.awaitAll()
            assertEquals(1, results.count { it })
            assertEquals(url, dao.getAllOnce().single().indexUrl)
            assertTrue(dao.saveDistinct(RepoEntity(name = "Two", indexUrl = "https://example.org/other.json")))
            val before = dao.getAllOnce()
            val edited = before.single { it.name == "Two" }
            assertFalse(dao.saveDistinct(edited.copy(indexUrl = url)))
            assertEquals(0, dao.update(edited.copy(indexUrl = url)))
            assertEquals(before, dao.getAllOnce())
            val moved = edited.copy(indexUrl = "https://new.example/index.json")
            val result = runCatching { dao.saveDistinct(moved) { error("revocation failed") } }
            assertTrue(result.isFailure)
            assertEquals(before, dao.getAllOnce())
        } finally {
            database.close()
        }
    }
}
