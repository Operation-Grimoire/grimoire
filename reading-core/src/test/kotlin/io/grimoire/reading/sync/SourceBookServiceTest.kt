package io.grimoire.reading.sync

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SourceBookServiceTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun twoEditionsStayOnOneRecordAndReleaseChecksTheDisplayedEditionEvenAfterPause() = runBlocking {
        assumeTrue(LocalSyncService.binary != null)
        val db = folder.root.resolve("account.sqlite")
        val id = SyncIds.novelId(42, "/book/7")
        val target = RecordRef(RecordKind.NOVEL, id)
        val a = SqliteSyncStore()
        val b = SqliteSyncStore()
        val device = SyncDevice(SyncDevice.Platform.ANDROID, "test")
        fun LocalSyncService.engine(store: SqliteSyncStore) =
            SyncEngine("reader", device, store, HttpSyncRemote(endpoint, { token }, UrlTransport()))
        fun LocalSyncService.locker() = HttpBookLocker(endpoint, { token }, UrlTransport(), JdkBookFileTransport())
        val first = "first edition".toByteArray()
        val second = "second edition".toByteArray()
        fun file(bytes: ByteArray) = NovelFile(
            LocalBooks.sha256(bytes.inputStream()), bytes.size.toLong(), "epub", "application/epub+zip", "Seven.epub",
        )
        val one = file(first)
        val two = file(second)
        val third = "third edition".toByteArray()
        val three = file(third)
        lateinit var winner: NovelFile
        val edit = SyncEdit.PutNovel(id, 42, "/book/7", Membership(true, 0), NovelSnapshot("Seven"), file = one)
        LoopbackBookStore().use { books ->
            LocalSyncService.start("sourceBookFiles,pushCursor", db, books).use { service ->
                val onA = service.engine(a)
                val onB = service.engine(b)
                onA.sync()
                val features = a.state!!.features
                assumeTrue("The service predates source files", features.sourceBookFiles)
                val locker = service.locker()
                assertTrue(locker.upload(42, edit.novelUrl, one, features) { first.inputStream() })
                onA.queue(edit)
                assertTrue(onA.sync().fileRefusals.isEmpty())
                onB.sync()
                assertEquals(one, (b.records.getValue(target) as SyncRecord.Novel).file)
                assertFalse(locker.upload(42, edit.novelUrl, one, features) { error("already attached") })
                assertTrue(locker.upload(42, edit.novelUrl, two, b.state!!.features) { second.inputStream() })
                assertTrue(locker.upload(42, edit.novelUrl, three, a.state!!.features) { third.inputStream() })
                // Both devices have only seen the first edition when they choose different replacements.
                onA.queue(edit.copy(file = three, membership = null))
                onB.queue(edit.copy(file = two, membership = null))
                val outcomes = listOf(onA, onB).map { async(Dispatchers.IO) { it.sync() } }.awaitAll()
                assertTrue(outcomes.all { it.fileRefusals.isEmpty() })
                onA.sync()
                onB.sync()
                winner = checkNotNull((b.records.getValue(target) as SyncRecord.Novel).file)
                assertTrue(winner == two || winner == three)
                assertEquals(winner, (a.records.getValue(target) as SyncRecord.Novel).file)
            }
            LocalSyncService.start("", db, books).use { service ->
                val locker = service.locker()
                try {
                    locker.deleteFile(id, one.sha256)
                    fail("Removed a newer edition")
                } catch (_: BookFileChangedException) {
                }
                val onA = service.engine(a)
                onA.sync()
                assertFalse(a.state!!.features.sourceBookFiles)
                assertEquals(winner, (a.records.getValue(target) as SyncRecord.Novel).file)
                val copy = folder.newFile()
                assertEquals(winner, locker.download(id, copy, winner))
                assertArrayEquals(if (winner == two) second else third, copy.readBytes())
                assertNull(locker.deleteFile(id, winner.sha256).novel.file)
                onA.sync()
                assertNull((a.records.getValue(target) as SyncRecord.Novel).file)
            }
        }
    }
}
