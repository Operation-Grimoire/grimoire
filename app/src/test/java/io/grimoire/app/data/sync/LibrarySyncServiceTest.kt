package io.grimoire.app.data.sync

import io.grimoire.app.data.local.entity.CategoryEntity
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.reading.sync.HttpSyncRemote
import io.grimoire.reading.sync.LocalSyncService
import io.grimoire.reading.sync.SyncReport
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.util.Random

/**
 * Two installs of the app and the sync service itself. Nothing stands in for a
 * part: each install has the app's tables, the mirror, the SQL store, the engine,
 * the HTTP remote and the app's HTTP client.
 *
 * Runs only where `GRIMOIRE_SYNC_SERVICE` names the service's local build.
 */
class LibrarySyncServiceTest {
    private var service: LocalSyncService? = null
    private val client = OkHttpClient()
    private var seed = 0L

    @Before fun start() {
        assumeTrue("GRIMOIRE_SYNC_SERVICE names no service binary", LocalSyncService.binary != null)
        service = LocalSyncService.start()
    }

    @After fun stop() {
        service?.close()
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    /** An install signed in to the one account the service has. */
    private fun install(sourceNameFor: (Long) -> String? = { null }): LibraryInstall {
        val running = checkNotNull(service)
        val remote = HttpSyncRemote(running.endpoint, { running.token }, OkHttpSyncTransport(client))
        return LibraryInstall(remote, Random(++seed), Random(++seed), sourceNameFor = sourceNameFor)
    }

    private fun novel(n: Int, favorite: Boolean = true) = NovelEntity(
        sourceId = SOURCE, url = "/n/$n", title = "Novel $n", author = "Author $n", thumbnailUrl = "https://covers.test/$n",
        favorite = favorite,
    )

    private fun chapter(novel: Long, c: Int, read: Boolean = false, firstReadAt: Long? = null) =
        ChapterEntity(novelId = novel, url = "/c/$c", name = "Chapter $c", read = read, firstReadAt = firstReadAt)

    private fun LibraryInstall.novelRow(n: Int): Long = checkNotNull(long("SELECT id FROM novels WHERE url = ?", "/n/$n"))
    private fun LibraryInstall.categoryRow(name: String): Long = checkNotNull(long("SELECT id FROM categories WHERE name = ?", name))

    /** A sync in which the service took every edit. */
    private fun LibraryInstall.synced(): SyncReport = runBlocking { engine.sync() }.also { assertEquals(0, it.rejected) }

    @Test fun twoInstallsConvergeAfterOfflineEditsOnBoth() {
        val a = install()
        val b = install()
        val hourAgo = System.currentTimeMillis() - 3_600_000
        // Two `Char`s each, and more of them than the service takes in a title.
        val long = "\uD835\uDD0A".repeat(600)
        val cut = "\uD835\uDD0A".repeat(500)

        // Each has a library before it has sync. The first holds text the service would refuse as it is.
        val fantasy = a.save(CategoryEntity(name = "Fantasy", order = 1))
        val one = a.save(
            novel(1).copy(title = long, author = "", thumbnailUrl = "", categoryId = fantasy, userRating = 8, overrideTitle = "Mine"),
        )
        a.save(chapter(one, 1, read = true, firstReadAt = hourAgo))
        a.save(chapter(one, 2))
        a.save(novel(2))
        a.save(novel(3, favorite = false))
        val later = b.save(CategoryEntity(name = "Later", isHidden = true))
        val two = b.save(novel(2).copy(categoryId = later, userRating = 3))
        b.save(chapter(two, 1, read = true, firstReadAt = hourAgo + 60_000))
        b.save(novel(4))
        a.install()
        b.install()

        // The first sync of each merges its library into the account.
        assertEquals(SyncReport(pushed = 4, pulled = 4, fullResync = true), a.synced())
        assertEquals(SyncReport(pushed = 4, pulled = 7, fullResync = true), b.synced())
        assertEquals(SyncReport(pulled = 4), a.synced())
        val merged = listOf(
            "novel /n/1|Fantasy|8|Mine|null|$cut", "novel /n/2|Later|3|null|null|Novel 2", "novel /n/4|null|null|null|null|Novel 4",
            "category Fantasy|1|0", "category Later|0|1",
        )
        assertEquals(merged + listOf("chapter /n/1/c/1|1|$hourAgo", "chapter /n/1/c/2|0|null"), a.library().map { it.replace(long, cut) })
        assertEquals(merged + "chapter /n/2/c/1|1|${hourAgo + 60_000}", b.library())
        // The row keeps the title the service took the start of.
        assertEquals(long, a.text("SELECT title FROM novels WHERE id = ?", one))

        // Each fetches the chapters of what came from the other, and the user goes on with both offline.
        a.save(chapter(a.novelRow(2), 1))
        a.save(chapter(one, 3))
        a.exec("UPDATE chapters SET read = 1, firstReadAt = ? WHERE novelId = ? AND url = '/c/3'", hourAgo + 120_000, one)
        a.exec("UPDATE novels SET userRating = 9, overrideAuthor = 'Me' WHERE id = ?", one)
        a.exec("UPDATE novels SET categoryId = ? WHERE url = '/n/2'", fantasy)
        a.exec("DELETE FROM categories WHERE id = ?", a.categoryRow("Later"))
        a.save(novel(5))
        // What the second does to the same rating is the later of the two.
        Thread.sleep(20)
        for (c in 1..3) b.save(chapter(b.novelRow(1), c))
        b.exec("UPDATE chapters SET read = 1, firstReadAt = ? WHERE novelId = ? AND url = '/c/2'", hourAgo + 180_000, b.novelRow(1))
        b.exec("UPDATE novels SET userRating = 6 WHERE url = '/n/1'")
        b.exec("UPDATE categories SET name = 'Fiction', `order` = 5 WHERE id = ?", b.categoryRow("Fantasy"))
        b.exec("UPDATE novels SET favorite = 0 WHERE url = '/n/4'")

        a.synced()
        b.synced()
        a.synced()
        val converged = listOf(
            "novel /n/1|Fiction|6|Mine|Me|$cut", "novel /n/2|Fiction|3|null|null|Novel 2", "novel /n/5|null|null|null|null|Novel 5",
            "category Fiction|5|0",
            "chapter /n/1/c/1|1|$hourAgo", "chapter /n/1/c/2|1|${hourAgo + 180_000}", "chapter /n/1/c/3|1|${hourAgo + 120_000}",
            "chapter /n/2/c/1|1|${hourAgo + 60_000}",
        )
        assertEquals(converged, a.library().map { it.replace(long, cut) })
        assertEquals(converged, b.library())

        // Nothing either wrote for sync comes back as a change of its own.
        for (install in listOf(a, b)) {
            assertEquals(SyncReport(), install.synced())
            install.assertQuiet()
        }
    }

    @Test fun sourceNameSyncsThroughServiceWithoutOverwriteOrPingPong() {
        val phone = install(sourceNameFor = { if (it == SOURCE) "Royal Road" else null })
        val other = install(sourceNameFor = { null })
        val renamed = install(sourceNameFor = { if (it == SOURCE) "RoyalRoad" else null })
        phone.install()
        other.install()
        renamed.install()

        // Added on phone with source installed -> other device receives sourceName.
        phone.save(novel(1))
        phone.synced()
        other.synced()
        assertEquals("Royal Road", other.text("SELECT sourceName FROM sync_novels WHERE url = '/n/1'"))

        // Other device (without source installed) removes and re-adds -> sourceName preserved.
        other.exec("UPDATE novels SET favorite = 0 WHERE url = '/n/1'")
        other.synced()
        other.exec("UPDATE novels SET favorite = 1 WHERE url = '/n/1'")
        other.synced()
        phone.synced()
        assertEquals("Royal Road", phone.text("SELECT sourceName FROM sync_novels WHERE url = '/n/1'"))

        // Novel synced without sourceName before -> filled on next edit by a device with the source installed.
        other.save(novel(2))
        other.synced()
        phone.synced()
        assertEquals(null, phone.text("SELECT sourceName FROM sync_novels WHERE url = '/n/2'"))
        // Untouched novel is not re-uploaded just for the name.
        assertEquals(SyncReport(), phone.synced())
        phone.exec("UPDATE novels SET userRating = 7 WHERE url = '/n/2'")
        phone.synced()
        other.synced()
        assertEquals("Royal Road", other.text("SELECT sourceName FROM sync_novels WHERE url = '/n/2'"))

        // Device with another label for the same source does not ping-pong.
        renamed.synced()
        assertEquals("Royal Road", renamed.text("SELECT sourceName FROM sync_novels WHERE url = '/n/1'"))
        assertEquals(SyncReport(), renamed.synced())
        assertEquals(SyncReport(), phone.synced())
    }

    private companion object {
        const val SOURCE = 17L
    }
}
