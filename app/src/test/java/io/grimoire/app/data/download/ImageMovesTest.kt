package io.grimoire.app.data.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ImageMovesTest {
    @get:Rule val folder = TemporaryFolder()

    private val images get() = File(folder.root, "images")
    private val notes get() = File(folder.root, "notes")

    /** A new one each time, as after a restart of the app. */
    private val moves get() = ImageMoves(images, notes)

    private fun picture(url: String) = File(chapterImages(images, 1, url), "0")
    private fun save(url: String) = picture(url).run { parentFile!!.mkdirs(); writeText(url) }

    @Test
    fun illustrationsFollowAfterTheAppWasClosedRightAfterARefresh() {
        save("/old/2")
        moves.note(1, mapOf("/old/1" to "/new/1", "/old/2" to "/new/2"))
        assertEquals("/old/2", picture("/old/2").readText())
        assertEquals(listOf(1L), moves.novels())

        assertEquals(0, moves.finish(1, setOf("/new/1", "/new/2")))
        assertEquals("/old/2", picture("/new/2").readText())
        assertFalse(picture("/old/2").exists())
        assertTrue(moves.novels().isEmpty())
    }

    @Test
    fun illustrationsStayWhenTheRefreshWasNeverSaved() {
        save("/old/2")
        moves.note(1, mapOf("/old/2" to "/new/2"))
        assertEquals(0, moves.finish(1, setOf("/old/1", "/old/2")))
        assertEquals("/old/2", picture("/old/2").readText())
        assertFalse(picture("/new/2").exists())
        assertTrue(moves.novels().isEmpty())
    }

    @Test
    fun aNovelWithoutIllustrationsHasNoNote() {
        moves.note(1, mapOf("/old/2" to "/new/2"))
        save("/old/3")
        moves.note(1, mapOf("/old/2" to "/new/2"))
        assertTrue(moves.novels().isEmpty())
        assertEquals(0, moves.finish(1, setOf("/new/2")))
    }

    @Test
    fun aDamagedNoteMovesNothing() {
        save("/old/2")
        notes.mkdirs()
        File(notes, "1").writeText("{\"/old/2\":")
        assertEquals(0, moves.finish(1, setOf("/new/2")))
        assertEquals("/old/2", picture("/old/2").readText())
        assertTrue(moves.novels().isEmpty())
    }
}
