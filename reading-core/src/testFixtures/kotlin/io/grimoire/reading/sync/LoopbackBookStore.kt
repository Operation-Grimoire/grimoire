package io.grimoire.reading.sync

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/** Minimal object store for small test books. Lives across service restarts. */
class LoopbackBookStore : AutoCloseable {
    private val files = ConcurrentHashMap<String, ByteArray>()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { it.use { request -> request.serve() } }
        start()
    }

    internal fun configure(environment: MutableMap<String, String>) {
        environment["BOOK_LOCKER_R2_ENDPOINT"] = "http://127.0.0.1:${server.address.port}"
        environment["BOOK_LOCKER_R2_BUCKET"] = "books"
        environment["BOOK_LOCKER_R2_ACCESS_KEY_ID"] = "test"
        environment["BOOK_LOCKER_R2_SECRET_ACCESS_KEY"] = "test"
    }

    override fun close() = server.stop(0)

    private fun HttpExchange.serve() {
        val path = requestURI.rawPath
        fun send(status: Int, body: ByteArray? = null) {
            sendResponseHeaders(status, body?.size?.toLong() ?: -1L)
            if (body != null) responseBody.write(body)
        }
        when (requestMethod) {
            "PUT" -> {
                val source = requestHeaders.getFirst("x-amz-copy-source")
                if (source != null) {
                    files[path] = files[source] ?: return send(404)
                    return send(200, "<CopyObjectResult/>".toByteArray())
                }
                val bytes = requestBody.readNBytes(1024 * 1024)
                val checksum = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes))
                if (checksum != requestHeaders.getFirst("x-amz-checksum-sha256")) return send(400)
                files[path] = bytes
                send(200)
            }
            "HEAD" -> {
                val bytes = files[path] ?: return send(404)
                responseHeaders.set("Content-Length", bytes.size.toString())
                send(200)
            }
            "GET" -> send(200, files[path] ?: return send(404))
            "DELETE" -> {
                files.remove(path)
                send(204)
            }
            else -> send(405)
        }
    }
}
