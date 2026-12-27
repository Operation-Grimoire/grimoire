package io.grimoire.app.extension.repo

import io.grimoire.app.data.local.entity.RepoEntity
import org.junit.Assert.*
import org.junit.Test

class RepositoryAddressesTest {
    @Test fun addAndEditCompareWithoutRewriting() {
        val original = "https://Books.example.org:443/a/index.json"
        val rows = listOf(RepoEntity(1, "Books", original))
        val other = "https://books.example.org/a/jar-index.json"
        assertTrue(localAddresses.duplicate(rows, other))
        assertTrue(localAddresses.duplicate(rows, original, 2))
        assertFalse(localAddresses.duplicate(rows, original, 1))
        assertFalse(localAddresses.duplicate(rows, "https://books.example.org/A/index.json"))
        assertFalse(localAddresses.duplicate(rows, "https://books.example.org/a/INDEX.JSON"))
        assertEquals(original, rows.single().indexUrl)
        assertFalse(localAddresses.same("http://localhost/a", "http://localhost/b"))
        val builtIn = ExtensionRepository.DEFAULT_REPO_INDEX_URL
        assertEquals(builtIn, localAddresses.target(builtIn.lowercase()))
    }
}
