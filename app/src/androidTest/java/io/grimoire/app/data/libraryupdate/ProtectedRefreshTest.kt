package io.grimoire.app.data.libraryupdate

import android.util.Log
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dagger.hilt.android.EntryPointAccessors
import io.grimoire.api.model.novel.Chapter
import io.grimoire.app.data.download.ChapterImageStore
import io.grimoire.app.data.local.AppDatabase
import io.grimoire.app.data.local.classifyChapters
import io.grimoire.app.data.local.entity.ChapterContentEntity
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.local.review
import io.grimoire.app.data.reading.ActiveReaderTracker
import io.grimoire.app.data.source.FetchedChapterList
import io.grimoire.app.testing.IntegrationTestEntryPoint
import io.grimoire.reading.NovelKey
import io.grimoire.reading.Reason
import kotlin.random.Random
import kotlin.system.measureNanoTime
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ProtectedRefreshTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private fun open() = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
    private val db = open()
    private val original = open()
    private val active = ActiveReaderTracker()
    private val refresher = ChapterListRefresher(db, ChapterImageStore(context), active) {
        EntryPointAccessors.fromApplication(context, IntegrationTestEntryPoint::class.java).playback()
    }
    private val book = NovelEntity(id = 700, sourceId = 91, url = "/sample", title = "Weather", favorite = true)
    private val key = NovelKey(book.sourceId, book.url)

    @After fun close() {
        db.close()
        original.close()
    }

    private suspend fun refresh(list: List<Chapter>, novel: NovelEntity = book): ChapterRefresh =
        refresher.requests.fetch(novel.sourceId, novel.url) {
            refresher.refresh(it, novel.id, "source", list)
        }

    private suspend fun baseline(list: List<Chapter>, novel: NovelEntity): ChapterRefresh = original.withTransaction {
        val chapters = original.chapterDao()
        val result = planChapterRefresh(novel.id, chapters.getChapterMetadataOnce(novel.id), list)
        result.refusal?.let { return@withTransaction ChapterRefresh.Refused(it) }
        val plan = result.reconcile
        val ids = chapters.reconcileChapters(plan.deleteIds, plan.updates, plan.inserts)
        ChapterRefresh.Applied(result.newRows(ids))
    }

    private fun ChapterRefresh.news() = (this as ChapterRefresh.Applied).new.map { it.row to it.unlocked }

    @Test fun ordinaryListsKeepRowsAndNoticesAcrossRefreshes() = runBlocking<Unit> {
        val random = Random(423)
        var serial = 0
        for (locks in listOf(false, true)) repeat(40) { sample ->
            val novel = book.copy(id = 1000L + sample + if (locks) 40 else 0, url = "/book/$locks/$sample")
            val size = random.nextInt(8, 55)
            val prefix = listOf("Volume One Chapter", "My Novel Chapter", "Side Story", "Chapter", "第", "Episode").random(random)
            fun new(n: Int) = Chapter("/u${++serial}", "$prefix $n", chapterNumber = n.toFloat(), locked = locks && n > size - 6)
            val listed = (1..size).map { new(it) }.toMutableList()
            val rows = listed.map { ChapterEntity(novelId = novel.id, url = it.url, name = it.name,
                chapterNumber = it.chapterNumber, locked = it.locked, read = random.nextInt(3) == 0) }
            for (library in listOf(db, original)) {
                library.novelDao().upsert(novel)
                library.chapterDao().insertAll(rows)
            }
            repeat(10) { turn ->
                val at = random.nextInt(listed.size)
                when (random.nextInt(8)) {
                    0 -> listed.add(new(listed.size + 1))
                    1 -> listed[at] = listed[at].copy(name = "Title correction ${at + 1}")
                    2 -> for (i in at..listed.lastIndex) listed[i] = listed[i].copy(locked = false)
                    3 -> for (i in listed.indices) listed[i] = listed[i].copy(name = "Volume Two Chapter ${i + 1}")
                    4 -> for (i in listed.indices) listed[i] = listed[i].copy(name = "Новая глава ${i + 1}")
                    5 -> {
                        for (i in at..listed.lastIndex) {
                            val n = i + 2
                            listed[i] = listed[i].copy(name = listed[i].name.replace((n - 1).toString(), n.toString()), chapterNumber = n.toFloat())
                        }
                        listed.add(at, new(at + 1))
                    }
                    6 -> for (i in listed.indices) listed[i] = listed[i].copy(uploadDate = turn + 1L)
                    7 -> listed[at] = listed[at].copy(url = "/moved/${++serial}")
                }
                val fetched = FetchedChapterList(listed.toList())
                val where = "locks=$locks sample=$sample step=$turn"
                assertEquals(where, baseline(fetched, novel).news(), refresh(fetched, novel).news())
                assertEquals(where, original.chapterDao().getChaptersOnce(novel.id), db.chapterDao().getChaptersOnce(novel.id))
            }
        }
    }

    @Test fun onlyProtectedDisplacementsLeaveCopiesAndTheyCanBeRemovedSeparately() = runBlocking<Unit> {
        db.novelDao().upsert(book)
        val chapters = db.chapterDao()
        val copies = db.chapterProtectionDao()
        val free = Chapter("/1", "Rain", chapterNumber = 1f)
        val next = Chapter("/2", "Sun", chapterNumber = 2f)
        refresh(listOf(free, next))
        val old = chapters.getChaptersOnce(book.id).first()
        chapters.upsertContent(ChapterContentEntity(old.id, "Storm", 1))
        refresh(listOf(next))
        assertNull(chapters.getContent(old.id))
        assertTrue(copies.reviewCopies(book.id).first().isEmpty())

        val gate = Chapter("/gate", "Fog", chapterNumber = 3f, locked = true)
        val gates = listOf(gate, gate.copy(name = "Dawn", chapterNumber = 4f))
        val last = chapters.getChaptersOnce(book.id).single()
        chapters.upsertContent(ChapterContentEntity(last.id, "Light", 1))
        chapters.setReadRaw(last.id, true)
        assertTrue(refresh(gates) is ChapterRefresh.Refused)
        assertEquals("Light", chapters.getContent(last.id)?.content)
        assertTrue(copies.ledger(key).retry)
        assertEquals(emptyList<Any>(), refresh(gates).news())
        val rows = chapters.getChaptersOnce(book.id)
        assertEquals(2, rows.size)
        assertEquals(Reason.SHARED, copies.ledger(key).urls["/gate"]?.permanent)
        val copy = copies.reviewCopies(book.id).first().single()
        assertEquals("Sun", copy.review().copy.name)
        assertEquals("Light", copies.readBody(book.id, copy.bodyId!!)?.content)
        assertEquals(5L, copies.bodyBytes(book.id))
        assertEquals(1, chapters.getStorageChapterStats().downloadedTextCount)
        assertEquals(emptyList<Any>(), refresh(gates.reversed()).news())
        assertEquals(rows, chapters.getChaptersOnce(book.id))
        chapters.deleteAllDownloads(book.id)
        assertEquals(5L, copies.bodyBytes(book.id))
        val mark = copies.reviewCopies(book.id).first().single().review()
        assertTrue(mark.copy.mark)
        assertTrue(mark.hasText)
        assertEquals(copy.review().copy.metadata, mark.copy.metadata)
        copies.deleteCopies(book.id, mark.id)
        assertTrue(copies.reviewCopies(book.id).first().isEmpty())
    }

    @Test fun observationsSurviveThePagingFilterAndClassificationDoesNotClearThem() = runBlocking<Unit> {
        db.novelDao().upsert(book)
        val gate = Chapter("/gate", "Fog", chapterNumber = 3f, locked = true)
        val next = gate.copy(name = "Snow", chapterNumber = 4f)
        val list = FetchedChapterList(listOf(gate), listOf(listOf(gate), listOf(next)))
        assertTrue(refresh(list).news().isEmpty())
        val ledger = db.classifyChapters(book, db.chapterDao().getChaptersOnce(book.id))
        assertEquals(Reason.SHARED, ledger.urls["/gate"]?.permanent)
        assertTrue(db.chapterDao().restricted(book.id, gate.url))
    }

    @Test fun placeholderReplacedByReadableChapterStillReportsAnUnlock() = runBlocking<Unit> {
        db.novelDao().upsert(book)
        val locked = Chapter("#locked-2", "Chapter 2 Dawn", chapterNumber = 2f, locked = true)
        val first = Chapter("/1", "Chapter 1 Night", chapterNumber = 1f)
        refresh(listOf(first, locked))
        val old = db.chapterDao().getChapterMetadataOnce(book.id).last()
        val news = (refresh(listOf(first, locked.copy(url = "/2", locked = false))) as ChapterRefresh.Applied).new.single()
        assertTrue(news.unlocked)
        assertNotEquals(old.id, news.row.id)
        assertEquals("/2", news.row.url)
    }

    @Test fun longListsKeepTheirRows() = runBlocking<Unit> {
        for (locks in listOf(false, true)) {
            val novel = if (locks) book.copy(id = 701, url = "/second") else book
            for (library in listOf(original, db)) library.novelDao().upsert(novel)
            val list = FetchedChapterList((1..5000).map { Chapter("/$it", "Chapter $it",
                chapterNumber = it.toFloat(), locked = locks && it > 4500) })
            assertEquals(baseline(list, novel).news(), refresh(list, novel).news())
            val old = mutableListOf<Long>()
            val current = mutableListOf<Long>()
            repeat(5) {
                old.add(measureNanoTime { baseline(list, novel) })
                current.add(measureNanoTime { refresh(list, novel) })
            }
            Log.i("ChapterListTest", "5000 rows, locks=$locks, median microseconds ${old.sorted()[2]/1000} to ${current.sorted()[2]/1000}")
            assertEquals(original.chapterDao().getChaptersOnce(novel.id), db.chapterDao().getChaptersOnce(novel.id))
        }
    }
}
