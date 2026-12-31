package io.grimoire.app.data.backup

import io.grimoire.app.data.book.SourceShelf
import io.grimoire.app.data.book.SourceShelf.Companion.BOOK
import io.grimoire.app.data.book.SourceShelf.Companion.PERSUASION
import io.grimoire.app.data.book.SourceShelf.Companion.epub
import io.grimoire.app.data.book.syncedChapterUrl
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.sync.LibraryMirror
import io.grimoire.app.testing.AndroidJvmTest
import io.grimoire.reading.epub.NumberingApp
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Backups with the chapter numbers of earlier versions, of this app and of Desktop. */
class BackupNumbersTest : AndroidJvmTest() {
    private val shelf by lazy { SourceShelf(context) }
    @Before fun setUp() = runBlocking { LibraryMirror().install(shelf.sql) }
    @After fun close() = shelf.close()

    /** The way of the computer: no pages with only a heading. */
    private val computers = PERSUASION.filter { it.second.isNotEmpty() }

    private fun backup(list: List<Pair<String, String>>, vararg read: String, place: String? = null) = list.mapIndexed { n, (title) ->
        BackupChapter("$BOOK/$n", title, chapterNumber = n + 1f, read = title in read, readProgress = if (title == place) .4f else 0f,
            firstReadAt = if (title in read) 1_700_000_000_000L + n else null)
    }
    private suspend fun restore(novel: NovelEntity, backup: List<BackupChapter>, app: NumberingApp?) =
        shelf.database.restoreChapters(novel.id, backup, RestoreOrigin(app = app))
    /** Without the marks of a download, which every restore makes anew. */
    private fun library() = shelf.dump().lines().filterNot { it.startsWith("chapter_download_state") }
    private suspend fun check(novel: NovelEntity, read: Set<String>, place: String?, what: String) {
        val rows = shelf.listed(novel)
        assertEquals(what, PERSUASION.map { it.first }, rows.map { it.name })
        assertEquals(what, read, rows.filter { it.read }.map { it.name }.toSet())
        assertEquals(what, listOfNotNull(place), rows.filter { it.readProgress > 0 }.map { it.name })
        assertEquals("$what: nothing beside the list", rows.size, shelf.rows(novel).size)
    }

    /** With the reader's own backup of this phone, and with one of the computer. */
    @Test fun itsMarksGoToTheirChaptersWheneverTheFileIsThere() = runBlocking {
        for ((app, list) in listOf(NumberingApp.PHONE to PERSUASION, NumberingApp.COMPUTER to computers)) {
            val saved = backup(list, "Uppercross", "Bath", place = "Lyme")
            var at = 0
            suspend fun run(what: String, steps: suspend (NovelEntity, String) -> Unit) {
                val url = "/${app.name}/${at++}"
                val novel = shelf.novel(url)
                steps(novel, url)
                check(novel, setOf("Uppercross", "Bath"), "Lyme", "$app: $what")
                val before = library()
                restore(novel, saved.map { it.copy(url = it.url.replace(BOOK, url)) }, app)
                assertEquals("$app: $what, and once more", before, library())
            }
            suspend fun restored(novel: NovelEntity, url: String) = restore(novel, saved.map { it.copy(url = it.url.replace(BOOK, url)) }, app)
            run("the file is downloaded after it") { novel, url -> restored(novel, url); shelf.fetch(epub(PERSUASION), url) }
            run("the book has moved") { novel, url -> shelf.numbered(epub(PERSUASION), url); shelf.mover().moveAll(); restored(novel, url) }
            run("the book was downloaded by this version") { novel, url -> shelf.fetch(epub(PERSUASION), url); restored(novel, url) }
        }
    }

    @Test fun theReadersOwnBackupBeforeTheMove() = runBlocking {
        val novel = shelf.numbered(epub(PERSUASION))
        restore(novel, backup(PERSUASION, "Uppercross", "Bath", place = "Lyme"), NumberingApp.PHONE)
        shelf.mover().moveAll()
        check(novel, setOf("Uppercross", "Bath"), "Lyme", "The numbers are the same")
    }

    /** Older backups do not say which app they are from. The names do, where the two apps would mean two chapters. */
    @Test fun aBackupThatDoesNotSayWhoseItIs() = runBlocking {
        for (list in listOf(PERSUASION, computers)) {
            val url = "/of ${list.size}"
            shelf.fetch(epub(PERSUASION), url)
            val novel = shelf.novel(url)
            restore(novel, backup(list, "Uppercross", "Bath", place = "Lyme").map { it.copy(url = it.url.replace(BOOK, url)) }, null)
            check(novel, setOf("Uppercross", "Bath"), "Lyme", "Of ${list.size}")
        }
    }

    /** What the computer had finished is finished here too, but nobody else hears of the pages it never listed. */
    @Test fun aFinishedBookOfTheComputer() = runBlocking {
        for (before in listOf(true, false)) {
            val url = "/finished/$before"
            val novel = shelf.novel(url)
            val saved = backup(computers, *computers.map { it.first }.toTypedArray()).map { it.copy(url = it.url.replace(BOOK, url)) }
            if (before) restore(novel, saved, NumberingApp.COMPUTER)
            shelf.fetch(epub(PERSUASION), url)
            if (!before) restore(novel, saved, NumberingApp.COMPUTER)
            assertTrue("$before", shelf.listed(novel).all { it.read })
            val again = shelf.database.backupChapters(novel.id)
            assertEquals("$before", computers.map { it.first }, again.filter { it.read }.map { it.name })
            assertTrue(again.all { it.privateMark == 0 })
        }
    }

    private val alike = List(6) { "Northanger Abbey" to if (it == 1) "" else "What page $it tells." }

    /** The computer's number 2 is page 3 here, where every page has the same title. */
    @Test fun theComputersBackupWithEqualTitlesInABookAtItsOldNumbers() = runBlocking {
        for (deleted in listOf(false, true)) for (own in listOf(false, true)) {
            val url = "/alike/$deleted$own"
            val novel = shelf.numbered(epub(alike), url)
            if (own) shelf.database.chapterDao().setRead(shelf.rows(novel)[5].id, true)
            if (deleted) shelf.importer.deleteSourceDownload(SourceShelf.SOURCE, url, shelf.database.novelDao().original(novel.id)!!.sha256, confirmed = true)
            val saved = List(5) { BackupChapter("$url/$it", "Northanger Abbey", chapterNumber = it + 1f, read = it == 2, firstReadAt = 1_700_000_000_000L.takeIf { _ -> it == 2 }) }
            restore(novel, saved, NumberingApp.COMPUTER)
            assertEquals("The list stays as it was", alike.size, shelf.listed(novel).size)
            val once = library()
            restore(novel, saved, NumberingApp.COMPUTER)
            assertEquals(once, library())
            if (deleted) shelf.fetch(epub(alike), url) else shelf.mover().moveAll()
            val now = shelf.listed(novel)
            assertEquals(url, listOfNotNull(3, 5.takeIf { own }), now.indices.filter { now[it].read })
            assertEquals(url, alike.size, shelf.rows(novel).size)
        }
    }

    /** Without the file nobody knows yet what the computer's numbers mean: nothing of them goes to the account. */
    @Test fun theComputersBackupIsSentOnlyOnceTheFileIsHere() = runBlocking {
        val novel = shelf.novel()
        restore(novel, List(5) { BackupChapter("$BOOK/$it", "Northanger Abbey", chapterNumber = it + 1f, read = it == 2) }, NumberingApp.COMPUTER)
        val listed = shelf.listed(novel)
        assertEquals("It is all there is of the book", 5, listed.size)
        assertEquals(listOf(2), listed.indices.filter { listed[it].read })
        assertTrue(listed.all { syncedChapterUrl(it.url) == null })
        // This app's own backup comes after it, and is the list then.
        val phone = List(6) { BackupChapter("$BOOK/$it", "Northanger Abbey", chapterNumber = it + 1f, read = it == 5) }
        restore(novel, phone, NumberingApp.PHONE)
        assertEquals(phone.map { it.url }, shelf.listed(novel).map { it.url })
        shelf.fetch(epub(alike))
        val now = shelf.listed(novel)
        assertEquals(listOf(3, 5), now.indices.filter { now[it].read })
        assertEquals(alike.size, shelf.rows(novel).size)
    }

    /** Chapters of a website can have such addresses too. They are what they are, whichever app read them. */
    @Test fun aNovelOfAWebsiteWithNumbersForAddresses() = runBlocking {
        class Site(val from: Int, val date: Long, val epub: Boolean?)
        val sites = listOf(Site(1, 0, null), Site(0, 1_600_000_000_000, null), Site(0, 0, false))
        for (app in listOf(NumberingApp.COMPUTER, NumberingApp.PHONE)) for ((n, site) in sites.withIndex()) for (there in listOf(true, false)) {
            val url = "https://example.com/novel/$app$n$there"
            val novel = shelf.novel(url)
            val saved = List(4) { BackupChapter("$url/${it + site.from}", "Chapter ${it + 1}", uploadDate = site.date, chapterNumber = it + 1f, read = it == 2) }
            if (there) shelf.database.chapterDao().upsertAll(saved.map { ChapterEntity(novelId = novel.id, url = it.url, name = it.name, uploadDate = it.uploadDate, chapterNumber = it.chapterNumber) })
            repeat(2) { shelf.database.restoreChapters(novel.id, saved, RestoreOrigin(app = app, epub = site.epub)) }
            assertEquals(url, saved.map { it.url }, shelf.rows(novel).map { it.url })
            assertEquals(url, listOf("Chapter 3"), shelf.read(novel))
            assertEquals(url, 0L, shelf.sql.query("SELECT (SELECT count(*) FROM numbered_marks) + (SELECT count(*) FROM source_chapter_identities)") { it.long(0)!! }.single())
        }
    }

    /** An import of an early version had such addresses too, and no other device knows that book. */
    @Test fun anImportOfAnEarlyVersion() = runBlocking {
        val url = "epub:old"
        shelf.database.novelDao().upsert(NovelEntity(sourceId = 0, url = url, title = "Old", favorite = true))
        val novel = shelf.database.novelDao().getBySourceUrl(0, url)!!
        val saved = List(3) { BackupChapter("$url/$it", "Chapter ${it + 1}", chapterNumber = it + 1f, read = it == 1) }
        restore(novel, saved, NumberingApp.COMPUTER)
        assertEquals(saved.map { it.url }, shelf.rows(novel).map { it.url })
    }

    /** Titles that only count say nothing, but a new backup has the address the chapter will have. */
    @Test fun aNewBackupInABookAtItsOldNumbers() = runBlocking {
        val counted = List(4) { "Chapter ${it + 1}" to "What page $it tells." }
        shelf.fetch(epub(counted), "/from")
        val from = shelf.novel("/from")
        shelf.listed(from).let { shelf.database.chapterDao().setRead(it[1].id, true); shelf.database.chapterDao().setReadAnchor(it[2].id, .4f, 1, 5) }
        val saved = shelf.database.backupChapters(from.id)
        for (deleted in listOf(true, false)) {
            val url = "/to/$deleted"
            val novel = shelf.numbered(epub(counted), url)
            if (deleted) shelf.importer.deleteSourceDownload(SourceShelf.SOURCE, url, shelf.database.novelDao().original(novel.id)!!.sha256, confirmed = true)
            restore(novel, saved, NumberingApp.PHONE)
            assertEquals(counted.map { it.first }, shelf.listed(novel).map { it.name })
            if (deleted) shelf.fetch(epub(counted), url) else shelf.mover().moveAll()
            assertEquals(url, listOf("Chapter 2"), shelf.read(novel))
            assertEquals(url, listOf("Chapter 3"), shelf.listed(novel).filter { it.readProgress > 0 }.map { it.name })
            assertEquals(url, counted.size, shelf.rows(novel).size)
        }
    }

    private fun doubt(vararg rows: ChapterEntity) =
        rows.forEach { shelf.sql.execute("INSERT OR REPLACE INTO numbered_marks (chapterId, app) VALUES (?, NULL)", listOf(it.id)) }
    private fun doubted() = shelf.sql.query("SELECT chapterId FROM numbered_marks") { it.long(0)!! }.toSet()
    private suspend fun inNewBackup(novel: NovelEntity) =
        shelf.database.backupChapters(novel.id).filter { it.read || it.readProgress > 0 }.map { it.name }

    /** The restore writes whole rows. An old number can hold the same mistake as the mark here, so it is no answer to a doubt. */
    @Test fun aRestoreByOldNumbersThatChangesNothingEndsNoDoubt() = runBlocking {
        shelf.fetch(epub(PERSUASION))
        val novel = shelf.novel()
        val (read, begun, moved) = shelf.listed(novel).let { Triple(it[5], it[3], it[2]) }
        val chapters = shelf.database.chapterDao()
        chapters.setRead(read.id, true)
        chapters.setReadAnchor(begun.id, .4f, 1, 5)
        doubt(read, begun, moved)
        for ((app, list) in listOf(NumberingApp.PHONE to PERSUASION, NumberingApp.COMPUTER to computers, null to PERSUASION)) {
            for (saved in listOf(backup(list, "Lyme", place = "Uppercross"), backup(list))) for (private in listOf(false, true)) {
                restore(novel, saved.map { if (private && it.read) it.copy(privateMark = 1) else it }, app)
                assertEquals("$app, private $private", setOf(read.id, begun.id, moved.id), doubted())
                assertEquals("Nothing of them is in a new backup", emptyList<String>(), inNewBackup(novel))
            }
        }
        restore(novel, backup(PERSUASION, place = "Kellynch"), NumberingApp.PHONE)
        assertEquals("The backup says where the reader was", setOf(read.id, begun.id), doubted())
        // What the reader says themself, also when it is what the row said already.
        chapters.setRead(read.id, true)
        chapters.setReadAnchor(begun.id, .4f, 1, 5)
        assertEquals(emptySet<Long>(), doubted())
    }

    /** A new backup leaves out what is in doubt: what it says of a chapter under its lasting address is certain. */
    @Test fun aRestoreByLastingAddressesEndsTheDoubtOfWhatItNames() = runBlocking {
        for (app in listOf(NumberingApp.PHONE, NumberingApp.COMPUTER, null)) for (place in listOf(false, true)) {
            for (page in alike.indices) for (other in listOf(false, true)) {
                val what = "$app, place $place, page $page, other $other"
                val url = "/certain/$what"
                shelf.fetch(epub(alike), url)
                val novel = shelf.novel(url)
                val rows = shelf.listed(novel)
                val row = rows[if (other) (page + 3) % alike.size else page]
                if (place) shelf.database.chapterDao().setReadAnchor(row.id, .4f, 1, 5) else shelf.database.chapterDao().setRead(row.id, true)
                doubt(row)
                fun saved(at: Int, says: Boolean) = BackupChapter(rows[at].url, rows[at].name, chapterNumber = at + 1f, read = says && !place,
                    readProgress = if (says && place) .4f else 0f, firstReadAt = 1_700_000_000_000L.takeIf { says && !place })
                // That a chapter is unread and has no place is no answer.
                restore(novel, alike.indices.map { saved(it, says = it == page) }, app)
                assertEquals(what, setOfNotNull(row.id.takeIf { other }), doubted().intersect(rows.map { it.id }.toSet()))
                val named = shelf.database.backupChapters(novel.id).filter { it.read || it.readProgress > 0 }.map { it.url }
                assertEquals(what, listOf(rows[page].url), named)
            }
        }
    }

    /** What was read in Incognito stays there: the mark in doubt would be sent as one that everybody may see. */
    @Test fun aPrivateMarkUnderALastingAddressEndsNoDoubt() = runBlocking {
        shelf.fetch(epub(PERSUASION))
        val novel = shelf.novel()
        val row = shelf.listed(novel)[5]
        shelf.database.chapterDao().setRead(row.id, true)
        doubt(row)
        restore(novel, listOf(BackupChapter(row.url, row.name, chapterNumber = row.chapterNumber, read = true, privateMark = 1)), NumberingApp.PHONE)
        assertEquals(setOf(row.id), doubted())
    }

    /** A new backup names the chapters by their lasting addresses, and leaves out what is in doubt. */
    @Test fun aNewBackup() = runBlocking {
        shelf.fetch(epub(PERSUASION))
        val novel = shelf.novel()
        val rows = shelf.listed(novel)
        shelf.database.chapterDao().setRead(rows[3].id, true)
        shelf.database.chapterDao().setRead(rows[5].id, true)
        shelf.sql.execute("INSERT INTO numbered_marks (chapterId, app) VALUES (?, NULL)", listOf(rows[5].id))
        val saved = shelf.database.backupChapters(novel.id)
        assertEquals(listOf(rows[3].url), saved.map { it.url })
        val phone = SourceShelf(context)
        phone.use {
            LibraryMirror().install(it.sql)
            // Before the file and after it.
            for (first in listOf(true, false)) {
                val url = "/new/$first"
                val there = it.novel(url)
                if (first) it.database.restoreChapters(there.id, saved, RestoreOrigin(app = NumberingApp.PHONE))
                it.fetch(epub(PERSUASION), url)
                if (!first) it.database.restoreChapters(there.id, saved, RestoreOrigin(app = NumberingApp.PHONE))
                assertEquals(listOf("Uppercross"), it.read(there))
                assertEquals(PERSUASION.map { page -> page.first }, it.rows(there).map { row -> row.name })
            }
        }
    }
}
