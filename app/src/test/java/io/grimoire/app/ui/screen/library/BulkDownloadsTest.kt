package io.grimoire.app.ui.screen.library

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class BulkDownloadsTest {
    @Test fun skippedBooksAreNotCounted() = runBlocking {
        val books = setOf(2L, 3L)
        suspend fun taken(vararg ids: Long) = bulkDownloads(ids.toSet(), inCloud = setOf(3L, 4L)) { it in books }
        assertEquals(setOf(1L, 3L, 4L), taken(1, 2, 3, 4))
        assertEquals(emptySet<Long>(), taken(2))
    }
}
