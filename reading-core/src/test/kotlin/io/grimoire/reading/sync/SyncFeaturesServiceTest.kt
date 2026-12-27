package io.grimoire.reading.sync

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * End-to-end verification of `SyncFeatures`, whole-list `chapterMarks`, push `cursor`,
 * and pull `blocks` against the local sync service when it supports feature switches
 * (`GRIMOIRE_SYNC_FEATURES`). Skipped where `GRIMOIRE_SYNC_SERVICE` is unset or points
 * to a build without feature switches.
 */
class SyncFeaturesServiceTest {
    private val novelId = SyncIds.novelId(SOURCE, "/n/1")
    private fun chapterRef(c: Int) = RecordRef(RecordKind.CHAPTER_STATE, SyncIds.chapterId(novelId, "/c/$c"))
    private fun marks(count: Int, start: Int = 1) = List(count) {
        ChapterMark("/c/${start + it}", "Chapter ${start + it}", (start + it).toDouble())
    }

    private fun startWithFeaturesOrSkip(features: String, dbFile: File? = null): LocalSyncService {
        assumeTrue("GRIMOIRE_SYNC_SERVICE names no sync service", LocalSyncService.binary != null)
        val service = LocalSyncService.start(features = features, dbFile = dbFile)
        // Probe whether this build actually advertises the requested features (an older build ignores the env var).
        val probe = HttpSyncRemote(service.endpoint, { service.token }, UrlTransport())
        val devId = SyncIds.newDeviceId()
        val supported = runBlocking {
            probe.register(devId, SyncDevice(SyncDevice.Platform.ANDROID, "0.9.0", "Probe"))
            val page = probe.pull(devId, null, 10)
            page.features.chapterMarks || page.features.pushCursor || page.features.blocks || page.features.actions
        }
        if (!supported) {
            service.close()
            assumeTrue("This build of the service does not support feature switches", false)
        }
        return service
    }

    @Test fun wholeListsPushCursorAndPullBlocksWorkAndSurviveMidSessionSwitchOff() = runBlocking {
        val dbFile = File.createTempFile("grimoire-sync-features-", ".sqlite")
        dbFile.delete()
        try {
            val storeA = SqliteSyncStore()
            val storeB = SqliteSyncStore()
            var endpoint = ""
            var token = ""
            val wireA = UrlTransport()
            val wireB = UrlTransport()

            fun engine(store: SqliteSyncStore, wire: UrlTransport) = SyncEngine(
                "owner",
                SyncDevice(SyncDevice.Platform.ANDROID, "0.9.0", "Test"),
                store,
                HttpSyncRemote(endpoint, { token }, wire),
            )

            // Phase 1: all Part A features ON.
            startWithFeaturesOrSkip("packing,chapterMarks,pushCursor,blocks", dbFile).use { svc ->
                endpoint = svc.endpoint
                token = svc.token
                val a = engine(storeA, wireA)
                val b = engine(storeB, wireB)

                a.sync()
                assertEquals(SyncFeatures(chapterMarks = true, pushCursor = true, blocks = true), storeA.state?.features)

                // Mark 2,000 chapters read -> 1 push, and pushCursor skips the post-push pull!
                val queued = a.markChapters(novelId, read = true, ReadCause.BULK, marks(2_000), firstReadAt = System.currentTimeMillis() - 60_000)
                assertEquals(1, queued.size)
                val pushesBefore = wireA.requests.count { it.url.endsWith("/v1/sync/push") }
                val pullsBefore = wireA.requests.count { "/v1/sync/changes" in it.url }
                a.sync()
                assertEquals(pushesBefore + 1, wireA.requests.count { it.url.endsWith("/v1/sync/push") })
                assertEquals(pullsBefore, wireA.requests.count { "/v1/sync/changes" in it.url })
                assertEquals(2_000, storeA.records.size)
                assertTrue((storeA.records.getValue(chapterRef(2_000)) as SyncRecord.ChapterState).read)

                // Mark all 2,000 chapters unread (including adding chapter 2001 never read before -> 1 list + 1 single or 2000 list).
                val unreadQueued = a.markChapters(novelId, read = false, ReadCause.BULK, marks(2_000))
                assertEquals(1, unreadQueued.size)
                a.sync()
                assertEquals(pushesBefore + 2, wireA.requests.count { it.url.endsWith("/v1/sync/push") })
                assertEquals(pullsBefore, wireA.requests.count { "/v1/sync/changes" in it.url })
                assertFalse((storeA.records.getValue(chapterRef(1)) as SyncRecord.ChapterState).read)
                assertFalse((storeA.records.getValue(chapterRef(2_000)) as SyncRecord.ChapterState).read)

                // Device B pulls with blocks=true (learns features first or in 2nd sync; let's verify all 2,000 arrive).
                b.sync()
                assertEquals(2_000, storeB.records.size)
                assertEquals(storeA.records.keys, storeB.records.keys)
                assertTrue(storeB.state!!.features.blocks)

                // Now A marks 1..50 read again, and B pulls using blocks=true!
                a.markChapters(novelId, read = true, ReadCause.BULK, marks(50), firstReadAt = System.currentTimeMillis() - 10_000)
                a.sync()
                val bPullsBefore = wireB.requests.count { "/v1/sync/changes" in it.url }
                b.sync()
                val bNewPulls = wireB.requests.filter { "/v1/sync/changes" in it.url }.drop(bPullsBefore)
                assertEquals(1, bNewPulls.size)
                assertTrue("Expected blocks=true on pull: ${bNewPulls.single().url}", "blocks=true" in bNewPulls.single().url)
                for (i in 1..50) assertTrue((storeB.records.getValue(chapterRef(i)) as SyncRecord.ChapterState).read)

                // Queue a PutChapterMarks on A while chapterMarks is still believed ON, before service restarts with all features OFF!
                val waitingList = a.markChapters(novelId, read = false, ReadCause.BULK, marks(15, start = 1))
                assertEquals(1, waitingList.size)
                assertTrue(waitingList.single().edit is SyncEdit.PutChapterMarks)
            }

            // Phase 2: restart the SAME database with ALL features switched OFF!
            LocalSyncService.start(features = "", dbFile = dbFile).use { svcOff ->
                endpoint = svcOff.endpoint
                token = svcOff.token
                val a = engine(storeA, wireA)
                val b = engine(storeB, wireB)

                // A's queued PutChapterMarks gets ValidationException (chapterMarks is not supported) and falls back cleanly to single edits!
                a.sync()
                assertTrue(storeA.outbox.isEmpty())
                assertEquals(SyncFeatures(), storeA.state?.features)
                for (i in 1..15) assertFalse((storeA.records.getValue(chapterRef(i)) as SyncRecord.ChapterState).read)

                // B pulls without blocks and converges cleanly!
                b.sync()
                assertEquals(SyncFeatures(), storeB.state?.features)
                for (i in 1..15) assertFalse((storeB.records.getValue(chapterRef(i)) as SyncRecord.ChapterState).read)
            }
        } finally {
            dbFile.delete()
            File(dbFile.path + "-wal").delete()
            File(dbFile.path + "-shm").delete()
        }
    }

    private companion object {
        const val SOURCE = 4_812_735_000_123L
    }
}
