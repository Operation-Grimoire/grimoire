package io.grimoire.app.data.download

import io.grimoire.app.data.book.LOCAL_SOURCE_ID
import io.grimoire.app.data.local.dao.CatalogBook
import io.grimoire.app.data.local.dao.ChapterDao
import io.grimoire.app.data.local.dao.NovelDao
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Proxy

class DownloadRequestWriterTest {
    @Test fun aPartialBookRetryLeavesCancelledErrorsAndSavedTextAlone() = runBlocking {
        val fixture = Fixture()
        fixture.rows[3] = chapter(3, ChapterDownloadStatus.ERROR)
        fixture.rows[4] = chapter(4, ChapterDownloadStatus.REDOWNLOAD_ERROR).copy(novelId = 3)
        fixture.rows[5] = chapter(5, ChapterDownloadStatus.DOWNLOADED).copy(novelId = 3)
        fixture.writer.retryAll(3, excluded = setOf(3L))
        assertEquals(ChapterDownloadStatus.ERROR.ordinal, fixture.rows.getValue(3).downloadStatus)
        assertEquals(ChapterDownloadStatus.REDOWNLOAD_QUEUED.ordinal, fixture.rows.getValue(4).downloadStatus)
        assertEquals(ChapterDownloadStatus.DOWNLOADED.ordinal, fixture.rows.getValue(5).downloadStatus)
    }

    @Test
    fun relockingAShelfBlocksStaleActionsButAllowsAutomaticDownloads() = runBlocking {
        val fixture = Fixture(hidden = true)
        val chapter = fixture.rows.getValue(3)
        val failed = chapter.copy(downloadStatus = ChapterDownloadStatus.ERROR.ordinal)
        fixture.rows[3] = failed
        fixture.writer.retryChapter(failed)
        fixture.writer.retryAll(3)
        assertEquals(failed, fixture.rows[3])
        assertTrue(fixture.writer.editableChapters(listOf(failed)).isEmpty())
        assertTrue(fixture.writer.enqueue(listOf(failed), force = false, startService = false))
        assertFalse(fixture.writer.enqueue(listOf(failed), force = false, startService = true))
        assertTrue(fixture.paused)
        assertNull(fixture.serviceDrain())
    }

    @Test
    fun automaticRequestsWakeOnlyAnUnpausedForegroundQueue() = runBlocking {
        val fixture = Fixture()
        val chapter = fixture.rows.getValue(3)
        val queued = fixture.writer.enqueue(listOf(chapter), force = false, startService = false)
        assertTrue(queued)
        assertTrue(fixture.paused)
        assertFalse(fixture.requests.allowAutomatic(queued, paused = true))
        assertNull(fixture.serviceDrain())
        assertFalse(fixture.requests.allowAutomatic(queued = false, paused = false))
        assertTrue(fixture.requests.allowAutomatic(queued, paused = false))
        assertEquals(listOf(1L, 3L), fixture.serviceDrain())
        assertNull(fixture.serviceDrain())
    }

    @Test
    fun relockedRefreshCannotBeRetriedFromAStaleSelectionOrByBook() = runBlocking {
        val fixture = Fixture()
        val saved = fixture.rows.getValue(3).copy(downloadStatus = ChapterDownloadStatus.REDOWNLOAD_ERROR.ordinal)
        fixture.rows[3] = saved.copy(locked = true)
        fixture.writer.retryChapter(saved)
        fixture.writer.retryAll(saved.novelId)
        assertTrue(fixture.paused)
        assertNull(fixture.serviceDrain())
        assertEquals(saved.downloadStatus, fixture.rows.getValue(3).downloadStatus)
    }

    @Test
    fun retryAfterAChapterRelocksCannotResumeAnUnrelatedPausedQueue() = runBlocking {
        val fixture = Fixture()
        val failed = fixture.rows.getValue(3).copy(locked = true, downloadStatus = ChapterDownloadStatus.ERROR.ordinal)
        fixture.rows[3] = failed
        fixture.writer.retryChapter(failed)
        assertTrue(fixture.paused)
        assertNull(fixture.serviceDrain())
    }

    @Test
    fun rejectedLocalEnqueueAndRetriesKeepPausedBacklogUntouched() = runBlocking {
        val fixture = Fixture()
        val local = fixture.rows.getValue(2)
        fixture.writer.enqueue(listOf(local), force = true, startService = true)
        fixture.writer.retryChapter(local.copy(downloadStatus = ChapterDownloadStatus.REDOWNLOAD_ERROR.ordinal))
        fixture.writer.retryAll(local.novelId)
        assertTrue(fixture.paused)
        assertNull(fixture.serviceDrain())
        assertEquals(ChapterDownloadStatus.QUEUED.ordinal, fixture.rows.getValue(1).downloadStatus)
        assertEquals(ChapterDownloadStatus.DOWNLOADED.ordinal, fixture.rows.getValue(2).downloadStatus)
    }

    @Test
    fun cancelledQueuedSnapshotCannotAuthorizeUnrelatedBacklog() = runBlocking {
        val fixture = Fixture()
        val stale = fixture.rows.getValue(3).copy(downloadStatus = ChapterDownloadStatus.QUEUED.ordinal)
        fixture.writer.enqueue(listOf(stale), force = false, startService = true)
        assertTrue(fixture.paused)
        assertNull(fixture.serviceDrain())
        assertEquals(ChapterDownloadStatus.NONE.ordinal, fixture.rows.getValue(3).downloadStatus)
        assertEquals(ChapterDownloadStatus.QUEUED.ordinal, fixture.rows.getValue(1).downloadStatus)
    }

    @Test
    fun cancelledErrorSnapshotCannotAuthorizeRetry() = runBlocking {
        val fixture = Fixture()
        fixture.writer.retryChapter(fixture.rows.getValue(3).copy(downloadStatus = ChapterDownloadStatus.ERROR.ordinal))
        assertTrue(fixture.paused)
        assertNull(fixture.serviceDrain())
    }

    @Test
    fun completedRowCannotBeDowngradedByStaleFreshRequest() = runBlocking {
        val fixture = Fixture()
        val stale = fixture.rows.getValue(3)
        fixture.rows[3] = stale.copy(downloadStatus = ChapterDownloadStatus.DOWNLOADED.ordinal)
        fixture.writer.enqueue(listOf(stale), force = false, startService = true)
        assertEquals(ChapterDownloadStatus.DOWNLOADED.ordinal, fixture.rows.getValue(3).downloadStatus)
        assertTrue(fixture.paused)
        assertNull(fixture.serviceDrain())
    }

    @Test
    fun acceptedWebRequestPersistsThenResumesQueue() = runBlocking {
        val fixture = Fixture()
        fixture.writer.enqueue(listOf(fixture.rows.getValue(3)), force = false, startService = true)
        assertFalse(fixture.paused)
        assertEquals(listOf(1L, 3L), fixture.serviceDrain())
        assertNull(fixture.serviceDrain())
    }

    @Test
    fun largeBatchLeavesRoomForSqlStatusParameters() = runBlocking {
        val fixture = Fixture()
        val chapters = (1_000L until 6_000L).map { chapter(it, ChapterDownloadStatus.NONE).copy(novelId = 1L) }
        chapters.forEach { fixture.rows[it.id] = it }
        fixture.writer.enqueue(chapters, force = false, startService = true)
        assertTrue(fixture.writeBindCounts.all { it <= 999 })
        assertTrue(chapters.all { fixture.rows.getValue(it.id).downloadStatus == ChapterDownloadStatus.QUEUED.ordinal })
        assertEquals(5_001, fixture.serviceDrain()?.size)
        assertEquals(1, fixture.bookScans)
    }

    @Test
    fun inlineWorkerEnqueueKeepsPauseAndDoesNotAuthorizeService() = runBlocking {
        val fixture = Fixture()
        fixture.writer.enqueue(listOf(fixture.rows.getValue(3)), force = false, startService = false)
        assertTrue(fixture.paused)
        assertEquals(ChapterDownloadStatus.QUEUED.ordinal, fixture.rows.getValue(3).downloadStatus)
        assertNull(fixture.serviceDrain())
    }

    private class Fixture(private val hidden: Boolean = false) {
        var paused = true
        var bookScans = 0
        val requests = DownloadServiceRequests()
        val writeBindCounts = mutableListOf<Int>()
        val rows = linkedMapOf(
            1L to chapter(1, ChapterDownloadStatus.QUEUED),
            2L to chapter(2, ChapterDownloadStatus.DOWNLOADED),
            3L to chapter(3, ChapterDownloadStatus.NONE),
        )
        private val chapterDao = dao<ChapterDao> { method, args ->
            when (method) {
                "downloadBooks" -> (args[0] as List<*>).mapNotNull { rows[it as Long]?.novelId }.distinct()
                "singleDownloadLinks" -> {
                    bookScans++
                    rows.values.filter { it.novelId in (args[0] as List<*>) }
                        .groupBy { it.novelId to it.url }.values.mapNotNull { it.singleOrNull()?.id }
                }
                "queueUniqueDownloads" -> {
                    @Suppress("UNCHECKED_CAST")
                    val ids = args[0] as List<Long>
                    @Suppress("UNCHECKED_CAST")
                    val previous = args[2] as List<Int>
                    writeBindCounts += ids.size + previous.size + 2
                    ids.count { id ->
                        val chapter = rows[id]
                        if (chapter == null || chapter.locked || chapter.downloadStatus !in previous) false else {
                            rows[id] = chapter.copy(downloadStatus = args[1] as Int)
                            true
                        }
                    }
                }
                "countQueuedDownloads" -> {
                    @Suppress("UNCHECKED_CAST")
                    val ids = args[0] as List<Long>
                    ids.count { id -> rows[id]?.let { !it.locked && it.downloadStatus in ChapterDownloadStatus.QUEUED_ORDINALS } == true }
                }
                "getChapterMetadataOnce" -> rows.values.filter { it.novelId == args[0] }
                "retryDownload" -> retry(args[0] as Long)
                "retryAllFailed" -> rows.values.filter { it.novelId == args[0] }.sumOf { retry(it.id) }
                else -> error("Unexpected DAO call: $method")
            }
        }
        private val novelDao = dao<NovelDao> { method, args ->
            if (method == "original") return@dao null
            check(method == "getById" || method == "catalogBook") { "Unexpected novel DAO call: $method" }
            val id = args[0] as Long
            val novel = NovelEntity(id = id, sourceId = if (id == 2L) LOCAL_SOURCE_ID else 100L, url = "novel-$id", title = "Novel $id")
            if (method == "catalogBook") CatalogBook(novel, hidden) else novel
        }
        val writer = DownloadRequestWriter(chapterDao, novelDao) {
            paused = false
            requests.allow()
        }

        suspend fun serviceDrain(): List<Long>? = requests.run({}) {
            rows.values.filter { it.downloadStatus in ChapterDownloadStatus.QUEUED_ORDINALS }.map { it.id }
        }

        private fun retry(id: Long): Int {
            val chapter = rows[id] ?: return 0
            if (chapter.locked) return 0
            val status = when (chapter.downloadStatus) {
                ChapterDownloadStatus.ERROR.ordinal -> ChapterDownloadStatus.QUEUED.ordinal
                ChapterDownloadStatus.REDOWNLOAD_ERROR.ordinal -> ChapterDownloadStatus.REDOWNLOAD_QUEUED.ordinal
                else -> return 0
            }
            rows[id] = chapter.copy(downloadStatus = status)
            return 1
        }
    }

    companion object {
        private fun chapter(id: Long, status: ChapterDownloadStatus) = ChapterEntity(
            id = id, novelId = id, url = "chapter-$id", name = "Chapter $id", downloadStatus = status.ordinal,
        )

        @Suppress("UNCHECKED_CAST")
        private inline fun <reified T> dao(crossinline invoke: (String, Array<out Any?>) -> Any?): T =
            Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { proxy, method, args ->
                if (method.name == "queueRequestedDownloads") {
                    // Run the DAO's transaction body. Android's compile SDK lacks the JVM helper.
                    java.lang.reflect.InvocationHandler::class.java.methods.single { it.name == "invokeDefault" }
                        .invoke(null, proxy, method, args)
                } else invoke(method.name, args.orEmpty())
            } as T
    }
}
