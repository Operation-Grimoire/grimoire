package io.grimoire.app.data.local

import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.sync.LibraryInstall
import io.grimoire.app.data.sync.MIGRATION_42_43
import io.grimoire.app.data.sync.MIGRATION_43_44
import io.grimoire.app.data.sync.StandInRemote
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/** The migration to 42 on a filled database, as Room and the app's own statements make it. */
class ReadingPlaceMigrationTest {
    /** The tables as version 41 made them. */
    private val install = LibraryInstall(StandInRemote(), Random(1), Random(2), version = 41)
    private val database = install.database
    private val added = listOf("kept_places", "read_requests")

    private fun tables() = database.schema().keys.filter { it.startsWith("table ") && "sqlite_" !in it }.map { it.removePrefix("table ") }

    @Test fun aFilledDatabaseIsUpgradedAndLosesNothing() {
        // With the triggers of the app that made it, as it left them.
        val left = javaClass.getResource("/library-mirror-41.sql")!!.readText().lines().filter { it.isNotBlank() }
        left.forEach { install.exec(it) }
        assertEquals(emptyList<String>(), tables().filter { it in added })
        for (n in 1..3) {
            val novel = install.save(NovelEntity(sourceId = 17, url = "/n/$n", title = "Novel $n", favorite = n != 3, userRating = n))
            for (c in 1..20) install.save(
                ChapterEntity(
                    novelId = novel, url = "/c/$c", name = "Chapter $c", chapterNumber = c.toFloat(), read = c < 5,
                    firstReadAt = if (c < 5) 1_700_000_000_000 + c else null, readProgress = c / 20f, readAnchorItemIndex = c, readAnchorItemOffset = 7,
                ),
            )
            install.open(novel, "/c/6", 1_700_000_000_000 + n)
        }
        // The same address in another source.
        install.save(NovelEntity(sourceId = 18, url = "/n/1", title = "Elsewhere", favorite = true))
        install.exec("INSERT INTO sync_state (id, account, deviceId, fullResync, generation) VALUES (1, 'owner', 'dev_here', 0, 1)")
        install.exec("INSERT INTO sync_incognito (id) VALUES (1)")
        install.exec("UPDATE chapters SET readProgress = 0.9 WHERE id = 6")
        install.exec("DELETE FROM sync_incognito")
        install.exec("UPDATE chapters SET readProgress = 0.95 WHERE id = 7")
        install.exec("INSERT INTO reading_checkpoints (chapterId, state) VALUES (6, 'place')")
        val before = tables().associateWith(database::rows)
        assertTrue(before.getValue("sync_incognito_progress").isNotEmpty() && before.getValue("sync_changes").isNotEmpty())
        assertEquals(60, before.getValue("chapters").size)
        val schema = database.schema()

        MIGRATION_41_42.migrate(database.support)

        assertEquals(before + added.associateWith { emptyList() }, tables().associateWith(database::rows))
        assertEquals("Triggers and indexes stay", schema, database.schema().filterKeys { it.removePrefix("table ") !in added })

        MIGRATION_42_43.migrate(database.support)
        MIGRATION_43_44.migrate(database.support)
        MIGRATION_44_45.migrate(database.support)
        MIGRATION_45_46.migrate(database.support)
        assertNull(database.roomAccepts())

        // The first start after it puts the new triggers in place, and notes only what was read and what changed.
        val notes = database.rows("sync_changes")
        install.install()
        assertEquals(notes, database.rows("sync_changes"))
        assertEquals(emptyList<String>(), database.schema().keys.filter { "chapter_progress_incognito" in it })
        install.exec("INSERT INTO kept_places (chapterId, fraction, keptAt) VALUES (8, 0.8, 1)")
        install.exec("UPDATE chapters SET readProgress = 0.9 WHERE id = 8")
        assertEquals(emptyList<String>(), database.rows("kept_places"))
    }

    @Test fun whatIsKeptGoesWithItsChapter() {
        MIGRATION_41_42.migrate(database.support)
        val novel = install.save(NovelEntity(sourceId = 17, url = "/n/1", title = "Novel"))
        val chapter = install.save(ChapterEntity(novelId = novel, url = "/c/1", name = "Chapter 1"))
        install.exec("INSERT INTO kept_places (chapterId, fraction, keptAt) VALUES (?, 0.8, 1)", chapter)
        install.exec("INSERT INTO read_requests (chapterId, read, at) VALUES (?, 0, 1)", chapter)
        // Another address is still the same chapter.
        install.exec("UPDATE chapters SET url = '/moved/1' WHERE id = ?", chapter)
        assertEquals(1, database.rows("kept_places").size)
        install.exec("DELETE FROM novels WHERE id = ?", novel)
        added.forEach { assertEquals(emptyList<String>(), database.rows(it)) }
    }
}
