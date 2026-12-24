package io.grimoire.app.data.local

import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.sync.LibraryInstall
import io.grimoire.app.data.sync.StandInRemote
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/** The migration to 42 on a filled database, as Room and the app's own statements make it. */
class ReadingPlaceMigrationTest {
    private val install = LibraryInstall(StandInRemote(), Random(1), Random(2))
    private val database = install.database
    private val added = listOf("kept_places", "read_requests")

    private fun tables() = database.schema().keys.filter { it.startsWith("table ") && "sqlite_" !in it }.map { it.removePrefix("table ") }

    @Test fun aFilledDatabaseIsUpgradedAndLosesNothing() {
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
        install.install()
        install.sync { saveState(io.grimoire.reading.sync.SyncState("owner", "dev_here")) }
        install.exec("UPDATE chapters SET readProgress = 0.9 WHERE id = 6")
        install.sync { }
        install.exec("UPDATE chapters SET readProgress = 0.95 WHERE id = 7")
        install.exec("INSERT INTO reading_checkpoints (chapterId, state) VALUES (6, 'place')")
        // As version 41 has it: without the two tables, and without the triggers that name them.
        val triggers = database.schema().filter { (name, sql) -> name.startsWith("trigger ") && added.any { it in sql.orEmpty() } }
        triggers.keys.forEach { install.exec("DROP TRIGGER ${it.removePrefix("trigger ")}") }
        added.forEach { install.exec("DROP TABLE $it") }
        val before = tables().associateWith(database::rows)
        assertTrue(before.getValue("sync_outbox").isNotEmpty() && before.getValue("sync_changes").isNotEmpty())
        assertEquals(60, before.getValue("chapters").size)
        val schema = database.schema()

        MIGRATION_41_42.migrate(database.support)

        assertNull(database.roomAccepts())
        assertEquals(before + added.associateWith { emptyList() }, tables().associateWith(database::rows))
        assertEquals("Triggers and indexes stay", schema, database.schema().filterKeys { it.removePrefix("table ") !in added })
    }

    @Test fun whatIsKeptGoesWithItsChapter() {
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
