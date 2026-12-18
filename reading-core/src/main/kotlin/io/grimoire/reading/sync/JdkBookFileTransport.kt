package io.grimoire.reading.sync

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * A [BookFileTransport] on the JDK's own HTTP client, for a platform with no other. It
 * sends a body of exactly the length it is given, follows no redirect and keeps no cookie.
 */
class JdkBookFileTransport(
    private val connectTimeoutMillis: Int = 15_000,
    private val readTimeoutMillis: Int = 60_000,
) : BookFileTransport {
    override suspend fun put(url: String, headers: Map<String, String>, length: Long, body: () -> InputStream): Int =
        withContext(Dispatchers.IO) {
            val connection = open(url, "PUT")
            try {
                for ((name, value) in headers) {
                    // The JDK writes the length itself, from the streaming mode below.
                    if (name.equals("Content-Length", ignoreCase = true)) {
                        if (value.trim() != length.toString()) throw IOException("Content-Length $value for a body of $length bytes")
                    } else {
                        connection.setRequestProperty(name, value)
                    }
                }
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(length)
                body().use { input -> connection.outputStream.use { input.copyTo(it, 64 * 1024) } }
                val status = connection.responseCode
                (if (status >= 400) connection.errorStream else connection.inputStream)?.use { it.readBytes() }
                status
            } finally {
                connection.disconnect()
            }
        }

    override suspend fun <T> get(url: String, read: suspend (status: Int, length: Long?, body: InputStream) -> T): T {
        val connection = withContext(Dispatchers.IO) { open(url, "GET").also { it.connect() } }
        try {
            val status = withContext(Dispatchers.IO) { connection.responseCode }
            val stream = withContext(Dispatchers.IO) {
                (if (status >= 400) connection.errorStream else connection.inputStream) ?: java.io.ByteArrayInputStream(ByteArray(0))
            }
            return stream.use { read(status, connection.contentLengthLong.takeIf { it >= 0 }, it) }
        } finally {
            connection.disconnect()
        }
    }

    private fun open(url: String, method: String): HttpURLConnection {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = connectTimeoutMillis
        connection.readTimeout = readTimeoutMillis
        connection.requestMethod = method
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        return connection
    }
}
