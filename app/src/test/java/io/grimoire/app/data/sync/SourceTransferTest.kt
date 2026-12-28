package io.grimoire.app.data.sync

import io.grimoire.app.data.book.BookFileStore
import io.grimoire.app.data.local.entity.CategoryEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.reading.sync.*
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** What a store can make an HTTP client do by itself: each request for a file is one the app asked about. */
class SourceTransferTest {
    private val body = "book".toByteArray()
    private val sha = LocalBooks.sha256(body.inputStream())
    private val file = NovelFile(sha, 4, "epub", "application/epub+zip", "Local.epub")
    private val id = SyncIds.novelId(71, "/local")

    /** A store can ask for an immediate retry, or give no answer at all (0). The shelf locks after the first request reaches it. */
    private fun store(vararg codes: Int, onFirst: () -> Unit = {}, work: suspend (String, AtomicBoolean, OkHttpClient) -> Unit): List<String> {
        val locked = AtomicBoolean(false)
        val client = OkHttpClient()
        val seen = java.util.Collections.synchronizedList(mutableListOf<String>())
        ServerSocket(0, 5, InetAddress.getByName("127.0.0.1")).use { server ->
            val answers = thread(isDaemon = true) {
                for (code in codes) {
                    val socket = runCatching { server.accept() }.getOrNull() ?: break
                    socket.use {
                        it.soTimeout = 5000
                        val input = it.getInputStream().bufferedReader()
                        val headers = generateSequence { input.readLine() }.takeWhile(String::isNotEmpty).toList()
                        val method = headers.first().substringBefore(" ")
                        if (method == "PUT") assertEquals("book", (1..4).map { input.read().toChar() }.joinToString(""))
                        seen.add("$method afterChange=${locked.get()}")
                        if (seen.size == 1) onFirst()
                        locked.set(true)
                        if (code == 0) return@use
                        val content = if (code == 200) "book" else ""
                        val answer = "HTTP/1.1 $code Test\r\nConnection: close\r\nRetry-After: 0\r\nContent-Length: ${content.length}\r\n\r\n$content"
                        it.getOutputStream().write(answer.toByteArray())
                        it.getOutputStream().flush()
                    }
                }
            }
            try {
                runBlocking { work("http://127.0.0.1:${server.localPort}", locked, client) }
            } finally {
                server.close()
                answers.join(5000)
                client.connectionPool.evictAll()
                client.dispatcher.executorService.shutdown()
            }
        }
        return seen.toList()
    }

    @Test fun noReplayOfTheSignedPutAfterTheShelfLocks() {
        val requests = store(503, 200) { url, locked, client ->
            val remote = HttpBookLocker(url, { "token" }, SyncTransport {
                SyncHttpResponse(200, """{"exists":false,"uploadUrl":"$url/object","requiredHeaders":{}}""")
            }, OkHttpBookFileTransport(client))
            try {
                remote.uploadIfAllowed(71, "/local", file, SyncFeatures(sourceBookFiles = true),
                    { SourceFileConsent(if (locked.get()) emptySet() else setOf(id)) { !locked.get() } }) { body.inputStream() }
            } catch (_: BookTransferException) { }
        }
        assertEquals(listOf("PUT afterChange=false"), requests)
    }

    @Test fun noDownloadRetryAfterLock() = noRetryAfter("lock")
    @Test fun noDownloadRetryAfterRemoval() = noRetryAfter("remove")
    @Test fun noDownloadRetryAfterSignOut() = noRetryAfter("sign out")

    private fun noRetryAfter(action: String) {
        for (code in listOf(408, 503, 0)) assertEquals("GETs across $action, $code", listOf("GET afterChange=false"), gets(action, code, 200))
    }

    @Test fun aDownloadIsAskedForOnceMoreAfterABrokenConnectionOnly() {
        assertEquals(2, gets("nothing", 0, 200).size)
        assertEquals(2, gets("nothing", 0, 0, 200).size)
        assertEquals(1, gets("nothing", 503, 200).size)
    }

    private fun gets(action: String, vararg codes: Int): List<String> {
        val onRequest = java.util.concurrent.atomic.AtomicReference<() -> Unit>()
        return store(*codes, onFirst = { onRequest.get().invoke() }) { url, locked, client ->
            val app = LibraryInstall(StandInRemote(), java.util.Random(1), java.util.Random(2))
            val shelf = app.save(CategoryEntity(name = "Shelf", isHidden = true))
            app.save(NovelEntity(sourceId = 71, url = "/local", title = "Local", categoryId = shelf, favorite = true))
            app.sync {
                saveState(SyncState("owner", "phone", fullResync = false, features = SyncFeatures(sourceBookFiles = true)))
                put(SyncRecord.Novel(id, 71, "/local", true, 1, seq = 1, hlc = Hlc(1, 0, "other"), file = file), 1)
            }
            app.exec("UPDATE novels SET categoryId=?", shelf)
            val folder = java.nio.file.Files.createTempDirectory("locked").toFile()
            try {
                val files = BookFileStore(folder)
                val session = SyncSession("owner", url) { "token" }
                val remote = HttpBookLocker(session, SyncTransport {
                    SyncHttpResponse(200, """{"downloadUrl":"$url/object","expiresAt":"2026-12-01T12:15:00Z","file":{"sha256":"$sha","size":4,"format":"epub","mediaType":"application/epub+zip","fileName":"Local.epub"}}""")
                }, OkHttpBookFileTransport(client))
                val signedIn = AtomicBoolean(true)
                val sync = BookLockerSync(app.database, { remote }, files::original, files::place,
                    { _, _ -> error("import") }, { session.takeIf { signedIn.get() } }, unlocked = { action != "lock" || !locked.get() })
                onRequest.set {
                    when (action) {
                        "remove" -> app.exec("UPDATE novels SET favorite=0")
                        "sign out" -> { signedIn.set(false); sync.reset() }
                    }
                }
                try { assertFalse(sync.download(id)) } catch (e: CancellationException) { if (action != "sign out") throw e }
                assertEquals(0L, files.usage())
            } finally { folder.deleteRecursively() }
        }
    }

    @Test fun oneCallIsOneRequestAndSaysWhatTheStoreAnswered() {
        for (code in listOf(408, 503)) {
            val requests = store(code, 200) { url, _, client ->
                val files = OkHttpBookFileTransport(client)
                assertEquals(code, files.get("$url/object") { status, _, _ -> status })
            }
            assertEquals(listOf("GET afterChange=false"), requests)
        }
    }
}
