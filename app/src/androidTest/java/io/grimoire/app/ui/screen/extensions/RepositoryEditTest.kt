package io.grimoire.app.ui.screen.extensions

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import io.grimoire.app.data.local.AppDatabase
import io.grimoire.app.data.local.entity.RepoEntity
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class RepositoryEditTest {
    @Test fun competingAddsAndConflictingEditsPreserveOriginalAddresses() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val dao = database.repoDao()
            val first = "https://Example.org:443/a/index.json"
            val second = first
            val results = listOf(first, second).map { url ->
                async { dao.saveDistinct(RepoEntity(name = "One", indexUrl = url)) }
            }.awaitAll()
            assertEquals(1, results.count { it })
            assertEquals(if (results.first()) first else second, dao.getAllOnce().single().indexUrl)
            assertTrue(dao.saveDistinct(RepoEntity(name = "Two", indexUrl = "https://example.org/other.json")))
            val before = dao.getAllOnce()
            val edited = before.single { it.name == "Two" }
            assertFalse(dao.saveDistinct(edited.copy(indexUrl = first)))
            assertEquals(0, dao.update(edited.copy(indexUrl = first)))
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
