package io.grimoire.app.ui.screen.browse

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Novel
import io.grimoire.app.data.preferences.IncognitoFile
import io.grimoire.app.data.preferences.IncognitoManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class NovelRefreshMetadataTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun aPrivateOrDelayedRefreshKeepsTheLastPublicAccessTime() {
        val privacy = IncognitoManager(IncognitoFile(File(folder.root, "incognito")))
        val public = privacy.period.value
        assertTrue(public.accessTime(public, null) > 0)
        privacy.set(true)
        val private = privacy.period.value
        assertEquals(0L, private.accessTime(private, null))
        val novel = Novel(url = "book", title = "New source title", language = Language.UNKNOWN)
        val row = novel.toEntity(7, 42, false, lastAccessedAt = private.accessTime(private, 120L))
        assertEquals(120L, row.lastAccessedAt)
        runBlocking { privacy.set(false).join() }
        assertEquals(120L, private.accessTime(privacy.period.value, 120L))
        assertEquals(120L, public.accessTime(privacy.period.value, 120L))
    }

    @Test fun refreshedNovelRetainsPersonalRatingAndReaderAlignment() {
        val novel = Novel(url = "book", title = "New source title", language = Language.UNKNOWN, rating = 7.5f)
        val entity = novel.toEntity(sourceId = 7, existingId = 42, favorite = false,
            userRating = 9, readerTextAlign = 3)
        assertEquals(9, entity.userRating)
        assertEquals(3, entity.readerTextAlign)
        assertEquals(7.5f, entity.rating)
        assertEquals("New source title", entity.title)
        assertEquals(42L, entity.id)
        assertFalse(entity.favorite)
    }
}
