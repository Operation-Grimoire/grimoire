package io.grimoire.app.data.sync

import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.MonotonicAnchor
import io.grimoire.reading.sync.QueuedEdit
import io.grimoire.reading.sync.SqlSyncStore
import io.grimoire.reading.sync.SyncDevice
import io.grimoire.reading.sync.SyncEdit
import io.grimoire.reading.sync.SyncEngine
import io.grimoire.reading.sync.SyncState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/** The device's clocks, and the stamps the app's changes get from them. */
class AndroidSyncClockTest {
    private var wall = WALL
    private var elapsed = ELAPSED
    private var boots: Int? = 7

    /** The clock as one process of the app sees it. */
    private fun process() = AndroidSyncClock({ wall }, { elapsed }, { boots })

    private fun pass(millis: Long) {
        wall += millis
        elapsed += millis
    }

    private val install = LibraryInstall(StandInRemote(), Random(1), Random(2))
    private val anchor = MonotonicAnchor(SERVER, WALL, ELAPSED, 7)

    init {
        install.sync { saveState(SyncState("owner", "dev_a", serverTime = SERVER, wallAtServerTime = WALL)) }
        install.install()
    }

    /** What a process of the app that starts now with the saved [anchor] queues for what changed. */
    private fun collect(anchor: MonotonicAnchor? = this.anchor): List<QueuedEdit> = runBlocking {
        val clock = process()
        lateinit var engine: SyncEngine
        val store = SqlSyncStore(install.database, LibraryMirror(Random(3), clock) { engine.monotonicAnchor })
        engine = SyncEngine("owner", SyncDevice(SyncDevice.Platform.ANDROID, "1"), store, StandInRemote(), clock, Random(4), anchor)
        store.transaction { queued(0, 100) }
    }

    /** A change the triggers noted at the device's wall clock. They read the real one, so the note is set to this test's. */
    private fun change(sql: String) {
        install.exec(sql)
        install.exec("UPDATE sync_changes SET at = ? WHERE id = (SELECT MAX(id) FROM sync_changes)", wall)
    }

    private fun addNovel() = change(
        "INSERT INTO novels (sourceId, url, title, genres, status, favorite, lastUpdated, chapterSortOrder, lastReadAt, lastAccessedAt, " +
            "readerTextAlign, notifyOnNewChapters, notifyOnNewLockedChapters, autoDownloadNewChapters) " +
            "VALUES (17, '/n/1', 'One', '', 0, 1, 0, 0, 0, 0, 0, 0, 0, 0)",
    )

    @Test fun theGenerationIsTheBootAndTheSameInEveryProcessOfIt() {
        assertEquals(7L, process().generation())
        assertEquals(process().generation(), process().generation())
        assertEquals(wall, process().wallMillis())
        assertEquals(elapsed, process().monotonicMillis())
        boots = 8
        assertEquals(8L, process().generation())
    }

    @Test fun withoutABootCountNoTwoProcessesShareAGeneration() {
        for (unknown in listOf(null, 0, -1)) {
            boots = unknown
            val process = process()
            assertTrue(process.generation() < 0)
            assertEquals(process.generation(), process.generation())
            assertNotEquals(process.generation(), process().generation())
        }
    }

    @Test fun anAnchorIsKeptAsTextAndOneWithNoGenerationIsNot() {
        assertEquals(anchor, decodeAnchor(encodeAnchor(anchor)!!))
        assertEquals(null, encodeAnchor(anchor.copy(generation = null)))
        for (broken in listOf("", "1 2 3", "1 2 3 four", "1 2 3 4 5")) assertEquals(broken, null, decodeAnchor(broken))
    }

    @Test fun aClockSetBackDoesNotDateAChangeTooEarly() {
        pass(60_000)
        wall -= HOUR
        pass(30_000)
        addNovel()
        pass(5_000)
        // The process is a new one; the boot is the same, so the anchor still counts.
        assertEquals(listOf(Hlc(SERVER + 90_000, 0, "dev_a")), collect().map { it.hlc })
    }

    @Test fun aClockSetBackAfterAChangeDoesNotDateItPastNow() {
        pass(60_000)
        addNovel()
        wall -= HOUR
        pass(5_000)
        assertEquals(listOf(Hlc(SERVER + 65_000, 0, "dev_a")), collect().map { it.hlc })
    }

    @Test fun aRebootEndsTheAnchor() {
        // After the boot the monotonic clock has passed the old reading again: only the boot count tells.
        boots = 8
        pass(60_000)
        elapsed += 5 * HOUR
        addNovel()
        val edit = collect().single()
        assertEquals(Hlc(SERVER + 60_000, 0, "dev_a"), edit.hlc)
        assertEquals(Hlc(SERVER, 0, ""), edit.notBefore)
    }

    @Test fun anAnchorOfAnotherAnswerIsNotUsed() {
        wall -= HOUR
        pass(60_000)
        addNovel()
        assertEquals(listOf(SERVER - HOUR + 60_000), collect(anchor.copy(serverTime = SERVER - 1)).map { it.hlc.wallMillis })
    }

    /** "Device clock years behind marks a chapter read for the first time." */
    @Test fun aFirstReadIsDatedByTheServicesTime() {
        val behind = 4 * 365 * 24 * HOUR
        wall -= behind
        install.sync { saveState(state()!!.copy(wallAtServerTime = wall)) }
        val anchor = anchor.copy(wallAtServerTime = wall)
        val novel = install.save(NovelEntity(sourceId = 17, url = "/n/1", title = "One", favorite = true))
        val chapter = install.save(ChapterEntity(novelId = novel, url = "/c/1", name = "One"))
        val older = install.save(ChapterEntity(novelId = novel, url = "/c/2", name = "Two"))
        collect(anchor)
        install.exec("DELETE FROM sync_outbox")

        pass(60_000)
        change("UPDATE chapters SET read = 1, firstReadAt = ${wall - 20} WHERE id = $chapter")
        // A date from another time than its change is left as it is.
        change("UPDATE chapters SET read = 1, firstReadAt = ${wall - 24 * HOUR} WHERE id = $older")
        val edits = collect(anchor).map { it.edit as SyncEdit.PutChapterState }
        assertEquals(listOf(SERVER + 59_980, wall - 24 * HOUR), edits.map { it.firstReadAt })
        // The row says the same, and is not a change to send again.
        assertEquals(SERVER + 59_980, install.long("SELECT firstReadAt FROM chapters WHERE id = ?", chapter))
        assertEquals(emptyList<String>(), install.notes())
        assertEquals(2, collect(anchor).size)
    }

    private companion object {
        const val HOUR = 3_600_000L
        const val SERVER = 1_800_000_000_000L
        const val WALL = SERVER + 700
        const val ELAPSED = 90_000L
    }
}
