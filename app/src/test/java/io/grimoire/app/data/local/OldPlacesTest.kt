package io.grimoire.app.data.local

import io.grimoire.api.model.novel.NovelPage
import io.grimoire.api.model.novel.PageContent
import io.grimoire.app.data.backup.BackupFile
import io.grimoire.app.data.backup.BackupProgress
import io.grimoire.app.data.backup.RestoreOrigin
import io.grimoire.app.data.backup.progressKind
import io.grimoire.app.data.backup.restoreChapters
import io.grimoire.app.data.local.dao.ChapterDao
import io.grimoire.app.data.local.dao.oldPlaceIds
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.sync.LibraryInstall
import io.grimoire.app.data.sync.MIGRATION_36_37
import io.grimoire.app.data.sync.MIGRATION_37_38
import io.grimoire.app.data.sync.MIGRATION_38_39
import io.grimoire.app.data.sync.MIGRATION_39_40
import io.grimoire.app.data.sync.MIGRATION_42_43
import io.grimoire.app.data.sync.MIGRATION_43_44
import io.grimoire.app.data.sync.StandInRemote
import io.grimoire.app.data.sync.TestClock
import io.grimoire.app.data.tts.SpokenPlaces
import io.grimoire.app.data.tts.TtsChapterInput
import io.grimoire.app.data.tts.TtsTextChunker
import io.grimoire.app.ui.screen.reader.PageTarget
import io.grimoire.app.ui.screen.reader.androidReaderContent
import io.grimoire.app.ui.screen.reader.prepareReaderCheckpoint
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.ChapterOrigin
import io.grimoire.reading.LoadedChapter
import io.grimoire.reading.NovelKey
import io.grimoire.reading.anchor.CanonicalDocument
import io.grimoire.reading.anchor.LegacyReaderViewport
import io.grimoire.reading.anchor.ReaderCheckpoints
import io.grimoire.reading.anchor.ReadingAnchor
import io.grimoire.reading.storage.ChapterStorageObservation
import io.grimoire.reading.storage.CheckpointCommand
import io.grimoire.reading.storage.ReadingCheckpointDao
import io.grimoire.reading.sync.ChapterProgress
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.SyncEdit
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.SyncState
import io.grimoire.reading.sync.encodeHlc
import java.util.Locale
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.lang.reflect.Proxy
import java.util.Random
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

class OldPlacesTest {
    private val clock = TestClock()
    private val novel = NovelEntity(id = 1, sourceId = 17, url = "/book", title = "Book", favorite = true)
    private val key = NovelKey(novel.sourceId, novel.url)

    private fun phone(version: Int? = null, block: LibraryInstall.() -> Unit) {
        val phone = LibraryInstall(StandInRemote(), Random(1), Random(2), version = version, clock = clock)
        try {
            phone.save(novel)
            phone.block()
        } finally {
            phone.database.close()
        }
    }

    private fun LibraryInstall.rows() = database.sql.query(
        "SELECT id,url,name,read,readProgress,readAnchorItemIndex,readAnchorItemOffset,firstReadAt FROM chapters ORDER BY id",
    ) {
        ChapterEntity(
            id = it.long(0)!!, novelId = novel.id, url = it.text(1)!!, name = it.text(2)!!, read = it.long(3) == 1L,
            readProgress = it.double(4)!!.toFloat(), readAnchorItemIndex = it.long(5)!!.toInt(),
            readAnchorItemOffset = it.long(6)!!.toInt(), firstReadAt = it.long(7),
        )
    }

    private fun chapter(url: String, fraction: Float, index: Int = 0, pixels: Int = 0) =
        ChapterEntity(novelId = novel.id, url = url, name = url, readProgress = fraction,
            readAnchorItemIndex = index, readAnchorItemOffset = pixels)

    private fun target(row: ChapterEntity, count: Int = 18, origin: ChapterOrigin = ChapterOrigin.SOURCE) = runBlocking {
        // With the old 6/20 fraction the new reader would choose a line in item 5 instead of its pixel offset.
        val pages = List(count) { NovelPage(it, PageContent.Text("a".repeat(if (it == 4) 10_000 else 100))) }
        val content = androidReaderContent(row.id, ChapterKey(key, row.url), LoadedChapter(pages, origin))
        val checkpoints = ReaderCheckpoints(object : ReadingCheckpointDao {
            override suspend fun register(observation: ChapterStorageObservation, document: CanonicalDocument) = null
            override suspend fun commit(command: CheckpointCommand) = error("Opening must not write")
            override suspend fun read(key: ChapterKey): ReadingAnchor? = null
        })
        val own = LegacyReaderViewport(row.readAnchorItemIndex, row.readAnchorItemOffset).takeIf { it.index != 0 || it.offset != 0 }
        prepareReaderCheckpoint(content, checkpoints, own, row.readProgress, row.read).target()
    }

    private fun LibraryInstall.upgrade() {
        assertEquals(34L, long("PRAGMA user_version"))
        listOf(
            MIGRATION_34_35, MIGRATION_35_36, MIGRATION_36_37, MIGRATION_37_38, MIGRATION_38_39, MIGRATION_39_40,
            MIGRATION_40_41, MIGRATION_41_42, MIGRATION_42_43, MIGRATION_43_44, MIGRATION_44_45, MIGRATION_45_46,
        ).forEach { it.migrate(database.support) }
        assertNull(database.roomAccepts())
    }

    @Test fun database34KeepsPixelsUntilTextIsLoadedAndNeverSendsTheBottomOfThePage() = phone(34) {
        val top = save(chapter("/top", 5 / 200f))
        exec("INSERT INTO chapter_content(chapterId,content,contentVersion) VALUES(?, 'Text', 1)", top)
        save(chapter("/long", 6 / 20f, 5, 147))
        save(chapter("/end", 1f, 16, 31))
        save(chapter("/voice", .625f))
        save(chapter("/finished", 1f, 16, 23).copy(read = true, firstReadAt = clock.now - 5000))
        save(chapter("/reread", .5f, 8, 9).copy(read = true, firstReadAt = clock.now - 3000))
        open(novel.id, "/long", clock.now)
        val old = rows()
        upgrade()
        assertEquals(old.map { if (it.url == "/finished") it else it.copy(readProgress = 0f) }, rows())
        assertEquals("Text", text("SELECT content FROM chapter_content WHERE chapterId=?", top))
        val byUrl = rows().associateBy { it.url }
        assertEquals(PageTarget(0), target(byUrl.getValue("/top"), origin = ChapterOrigin.SAVED))
        assertEquals(PageTarget(5, 147), target(byUrl.getValue("/long")))
        assertEquals(PageTarget(16, 31), target(byUrl.getValue("/end")))
        assertEquals(PageTarget(0), target(byUrl.getValue("/voice")))
        assertEquals(PageTarget(0), target(byUrl.getValue("/finished")))
        assertEquals(PageTarget(8, 9), target(byUrl.getValue("/reread")))
        // A shorter replacement text clamps to the footer and drops the obsolete offset.
        assertEquals(PageTarget(3), target(byUrl.getValue("/long"), count = 2))

        clock.now += 60_000
        install()
        sync { saveState(SyncState("owner", "dev_phone")) }
        // An opening waits for the first pull. There is no account place for this chapter.
        sync { saveState(state()!!.copy(cursor = "c", fullResync = false)) }
        val first = edits()
        val opening = first.filterIsInstance<SyncEdit.PutResume>().single()
        assertEquals(SyncIds.chapterId(SyncIds.novelId(17, "/book"), "/long"), opening.chapterId)
        assertNull(opening.anchor)
        assertTrue(first.filterIsInstance<SyncEdit.PutChapterState>().none { it.chapterUrl != "/finished" && it.progress != null })
        assertEquals(PageTarget(5, 147), target(rows().single { it.url == "/long" }))
    }

    @Test fun aHundredThousandChaptersOnlyRewriteTheTwoHundredUnfinishedPlaces() = phone(34) {
        for (n in 2L..200L) save(novel.copy(id = n, url = "/book/$n"))
        exec("""
            WITH RECURSIVE numbers(j) AS (VALUES(1) UNION ALL SELECT j+1 FROM numbers WHERE j<500)
            INSERT INTO chapters(novelId,url,name,uploadDate,chapterNumber,read,readProgress,readAnchorItemIndex,
                                 readAnchorItemOffset,downloadStatus,queueOrder,wordCount,locked)
            SELECT n.id,n.url||'/'||j,'Chapter '||j,0,j,j<=100,
                   CASE WHEN j<=100 THEN 1.0 WHEN j=101 THEN .375 ELSE 0 END,
                   CASE WHEN j=101 THEN 9 ELSE 0 END,CASE WHEN j=101 THEN 27 ELSE 0 END,0,0,0,0
            FROM novels n CROSS JOIN numbers
        """)
        MIGRATION_34_35.migrate(database.support)
        assertEquals(200L, long("SELECT changes()"))
        assertEquals(100_000L, long("SELECT COUNT(*) FROM chapters"))
        assertEquals(20_000L, long("SELECT COUNT(*) FROM chapters WHERE read=1 AND readProgress=1"))
        assertEquals(200L, long("SELECT COUNT(*) FROM chapters WHERE readProgress=0 AND readAnchorItemIndex=9 AND readAnchorItemOffset=27"))
    }

    @Test fun listenAfterUpgradeStartsAtTheKeptItemWithOrWithoutAnOpenReader() = phone(34) {
        save(chapter("/listen", .7f, 3, 147))
        upgrade()
        val saved = rows().single()
        val pages = listOf("One.", " ", "Two.", "Three.", "Four.").mapIndexed { i, text ->
            NovelPage(i, PageContent.Text(text))
        }
        val loaded = LoadedChapter(pages, ChapterOrigin.SAVED)
        val screen = androidReaderContent(saved.id, ChapterKey(key, saved.url), loaded)
        for (input in listOf(TtsChapterInput(loaded, screen.pages, null), TtsChapterInput.fromLoaded(loaded))) {
            val spoken = TtsTextChunker.chunk(input.spokenPages, Locale.US)
            val places = SpokenPlaces(input.spokenPages, spoken)
            val item = saved.readAnchorItemIndex.takeIf { saved.id in database.sql.oldPlaceIds(novel.id) }
            val first = places.start(false, 0.0, null, input.pages, item)
            assertEquals("Three.", spoken[first].text)
            assertEquals(0, places.start(false, 0.0, 0, input.pages, item))
            assertEquals(0, places.start(false, 0.0, null, input.pages, null))
            assertEquals(saved, rows().single())
        }
    }

    @Test fun onlyZeroWithCoordinatesAndNoAnchorUsesTheOldItem() = phone {
        val absent = save(chapter("/absent", 0f, 1))
        val registered = save(chapter("/registered", 0f, 0, 15))
        checkpoint(registered, anchored = false)
        checkpoint(save(chapter("/first", 0f, 1)))
        checkpoint(save(chapter("/changed", 0f, 1)), changedText = true)
        save(chapter("/title", 0f))
        save(chapter("/partial", .4f, 1, 20))
        assertEquals(setOf(absent, registered), database.sql.oldPlaceIds(novel.id))
    }

    @Test fun betaBackupHasNoTextAnchorUntilANewOneIsSaved() = phone {
        val file = file106()
        val book = file.novels.single()
        val first = book.chapters.first().copy(readProgress = 0f, readAnchorItemIndex = 1)
        restore(file.copy(appVersionCode = 10_006_430, appVersionName = "1.0.6-beta.430",
            novels = listOf(book.copy(chapters = listOf(first)))))
        val id = rows().single().id
        assertEquals(setOf(id), database.sql.oldPlaceIds(novel.id))
        checkpoint(id, anchored = false)
        assertEquals(setOf(id), database.sql.oldPlaceIds(novel.id))
        checkpoint(id)
        assertTrue(database.sql.oldPlaceIds(novel.id).isEmpty())
    }

    @Test fun firstSignInWeighsAnItemByItsOpeningAndSendsNoFalseTitle() = phone(34) {
        for (url in listOf("/older", "/newer", "/title")) {
            save(chapter(url, .7f, 60, 37))
            open(novel.id, url, clock.now)
        }
        val opened = clock.now
        upgrade()
        checkpoint(rows().single { it.url == "/older" }.id, anchored = false)
        clock.now += 60_000
        install()
        sync { saveState(SyncState("owner", "dev_phone")) }
        val book = SyncIds.novelId(novel.sourceId, novel.url)
        sync {
            for ((i, url) in listOf("/older", "/newer", "/title").withIndex()) {
                put(SyncRecord.ChapterState(
                    SyncIds.chapterId(book, url), book, url, false, null,
                    progress = ChapterProgress(if (url == "/title") 0.0 else .1),
                    seq = i + 1L, hlc = Hlc(if (url == "/older") opened - 1000 else opened + 1000, 0, "dev_other"),
                    chapterTitle = url,
                ), 1)
            }
            saveState(state()!!.copy(cursor = "c", fullResync = false))
        }
        assertTrue(edits().filterIsInstance<SyncEdit.PutChapterState>().none { it.progress != null })
        val byUrl = rows().associateBy { it.url }
        fun place(url: String) = byUrl.getValue(url).let { Triple(it.readProgress, it.readAnchorItemIndex, it.readAnchorItemOffset) }
        assertEquals(Triple(0f, 60, 37), place("/older"))
        assertEquals(.1, database.sql.query("SELECT fraction FROM kept_places WHERE chapterId=?",
            listOf(byUrl.getValue("/older").id)) { it.double(0)!! }.single(), 1e-6)
        assertEquals(Triple(.1f, 0, 0), place("/newer"))
        assertEquals(Triple(0f, 0, 0), place("/title"))
    }

    // The stable writer emitted gzip JSON with both application fields and explicit zero coordinates.
    private fun file106(): BackupFile {
        val file = File.createTempFile("grimoire-106-", ".json.gz")
        try {
            GZIPOutputStream(file.outputStream()).bufferedWriter().use {
                it.write("""
                    {"version":2,"createdAt":1794900000000,"appVersionCode":10006000,"appVersionName":"1.0.6",
                     "novels":[{"sourceId":17,"url":"/book","title":"Book","favorite":true,"chapters":[
                       {"url":"/top","name":"/top","read":false,"readProgress":0.025,"readAnchorItemIndex":0,"readAnchorItemOffset":0},
                       {"url":"/long","name":"/long","read":false,"readProgress":0.3,"readAnchorItemIndex":5,"readAnchorItemOffset":147},
                       {"url":"/end","name":"/end","read":false,"readProgress":1.0,"readAnchorItemIndex":16,"readAnchorItemOffset":31},
                       {"url":"/done","name":"/done","read":true,"firstReadAt":1794800000000,"readProgress":1.0,"readAnchorItemIndex":8,"readAnchorItemOffset":17}
                     ]}]}
                """.trimIndent())
            }
            val json = GZIPInputStream(file.inputStream()).bufferedReader().use { it.readText() }
            return Json.decodeFromString<BackupFile>(json)
        } finally {
            file.delete()
        }
    }

    private fun LibraryInstall.restore(file: BackupFile) = runBlocking {
        // Stand in for the Room calls only, like OutsideLibraryTest.
        val dao = Proxy.newProxyInstance(ChapterDao::class.java.classLoader, arrayOf(ChapterDao::class.java)) { _, method, args ->
            when (method.name) {
                "getChaptersOnce" -> rows()
                "restoreChapters", "upsertAll" -> (args[0] as List<*>).forEach { save(it as ChapterEntity) }
                else -> error(method.name)
            }
        } as ChapterDao
        val chapters = file.novels.single().chapters
        val origin = RestoreOrigin(progressKind = file.progressKind)
        database.transaction { assertEquals(chapters.size, dao.restoreChapters(database.support, novel.id, chapters, origin)) }
    }

    @Test fun backup106GivesAnEmptyLibraryTheSameItemAndPixels() = phone {
        restore(file106())
        val byUrl = rows().associateBy { it.url }
        assertEquals(PageTarget(0), target(byUrl.getValue("/top")))
        assertEquals(PageTarget(5, 147), target(byUrl.getValue("/long")))
        assertEquals(PageTarget(16, 31), target(byUrl.getValue("/end")))
        assertEquals(1f, byUrl.getValue("/done").readProgress)
        assertTrue(rows().filterNot { it.read }.all { it.readProgress == 0f })
    }

    @Test fun backup106FillsUntouchedChaptersButNeverMovesANewerPlaceEvenAtTheTitle() = phone {
        save(chapter("/top", .01f))
        save(chapter("/long", 0f))
        open(novel.id, "/long", clock.now)
        save(chapter("/end", 0f))
        save(chapter("/done", .2f, 2, 8))
        restore(file106())
        val byUrl = rows().associateBy { it.url }
        assertEquals(.01f, byUrl.getValue("/top").readProgress)
        assertEquals(PageTarget(0), target(byUrl.getValue("/long")))
        assertEquals(PageTarget(16, 31), target(byUrl.getValue("/end")))
        val newer = byUrl.getValue("/done")
        assertTrue(newer.read)
        assertEquals(1_794_800_000_000L, newer.firstReadAt)
        assertEquals(.2f, newer.readProgress)
        assertEquals(PageTarget(2, 8), target(newer))
    }

    @Test fun aFinishHereAlsoTakesTheOlderFirstReadDateWithoutLosingItsPlace() = phone {
        save(chapter("/done", .2f, 2, 8).copy(read = true, firstReadAt = 1_795_000_000_000L))
        restore(file106())
        val row = rows().single { it.url == "/done" }
        assertTrue(row.read)
        assertEquals(1_794_800_000_000L, row.firstReadAt)
        assertEquals(.2f, row.readProgress)
        assertEquals(PageTarget(2, 8), target(row))
    }

    @Test fun backup106CannotReplaceASyncedReturnToTheTitleWithoutLocalHistory() = phone {
        save(chapter("/long", 0f))
        val book = SyncIds.novelId(novel.sourceId, novel.url)
        exec("INSERT INTO sync_chapter_states(id,novelId,chapterUrl,read,progress,seq,hlc,generation) VALUES(?,?,'/long',0,0,1,?,1)",
            SyncIds.chapterId(book, "/long"), book, encodeHlc(Hlc(clock.now, 0, "dev_other")))
        restore(file106())
        assertEquals(PageTarget(0), target(rows().single { it.url == "/long" }))
    }

    @Test fun backup105AlsoUsesTheItemAndNeverTheOldFraction() = phone {
        restore(file106().copy(appVersionCode = 10_005_000, appVersionName = "1.0.5"))
        val restored = rows().associateBy { it.url }
        assertEquals(0f, restored.getValue("/top").readProgress)
        assertEquals(0f, restored.getValue("/long").readProgress)
        assertEquals(PageTarget(5, 147), target(restored.getValue("/long")))
    }

    @Test fun aLocalBuildWithTheRegularCodeKeepsModernPlaces() = phone {
        val file = file106().copy(appVersionName = "1.0.6-beta.415+abc")
        assertEquals(BackupProgress.LAST_VISIBLE_OR_SYNCED, file.copy(appVersionName = "1.0.6-beta.414").progressKind)
        restore(file)
        assertEquals(.3f, rows().single { it.url == "/long" }.readProgress)
        assertEquals(BackupProgress.TEXT, file.copy(appVersionName = "local").progressKind)
        assertEquals(BackupProgress.TEXT, file.copy(appVersionCode = 0, appVersionName = "desktop-1").progressKind)
        assertEquals(BackupProgress.TEXT, file.copy(appVersionCode = 10_006_415).progressKind)
    }

    @Test fun earlySyncBetasKeepAPlaceWithNoItemButPreferAnItemWhenPresent() = phone {
        val file = file106().copy(appVersionCode = 10_006_414, appVersionName = "1.0.6-beta.414")
        assertEquals(BackupProgress.LAST_VISIBLE_OR_SYNCED, file.copy(appVersionCode = 10_006_369).progressKind)
        assertEquals(BackupProgress.LAST_VISIBLE, file.copy(appVersionCode = 10_006_368).progressKind)
        restore(file)
        val restored = rows().associateBy { it.url }
        assertEquals(.025f, restored.getValue("/top").readProgress)
        assertEquals(0f, restored.getValue("/long").readProgress)
        assertEquals(PageTarget(5, 147), target(restored.getValue("/long")))
    }

    @Test fun aBetaBackupStillRestoresItsTextFraction() = phone {
        val file = file106().copy(appVersionCode = 10_006_430, appVersionName = "1.0.6-beta.430+abcdef")
        assertEquals(BackupProgress.TEXT, file.progressKind)
        restore(file)
        val row = rows().single { it.url == "/top" }
        assertEquals(.025f, row.readProgress)
        assertTrue(target(row).index > 0)
    }
}
