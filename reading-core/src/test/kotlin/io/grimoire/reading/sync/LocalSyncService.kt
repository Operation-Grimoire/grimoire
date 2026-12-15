package io.grimoire.reading.sync

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * The sync service's local build as a process of its own, with an empty store and
 * one account. It accepts only the token it prints.
 *
 * The service is not in this repository. `GRIMOIRE_SYNC_SERVICE` names its binary;
 * a test that needs it is skipped where the variable is not set.
 */
class LocalSyncService private constructor(
    private val process: Process,
    val endpoint: String,
    val token: String,
) : AutoCloseable {
    override fun close() {
        process.destroy()
        if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly()
    }

    companion object {
        private const val VARIABLE = "GRIMOIRE_SYNC_SERVICE"
        private const val TOKEN_HEADING = "Bearer token for"
        private const val START_SECONDS = 30L
        private const val ATTEMPTS = 3

        /** The binary to run, or null where there is none. */
        val binary: File? get() = System.getenv(VARIABLE)?.takeIf { it.isNotBlank() }?.let(::File)

        /**
         * The port is chosen here and bound by the service, so something else can
         * take it in between. The service then does not start, and another port is
         * tried.
         */
        fun start(): LocalSyncService {
            val binary = checkNotNull(binary) { "$VARIABLE names no service binary" }
            check(binary.canExecute()) { "$VARIABLE names $binary, which cannot be run" }
            var last: IllegalStateException? = null
            repeat(ATTEMPTS) {
                try {
                    return start(binary)
                } catch (failure: IllegalStateException) {
                    last = failure
                }
            }
            throw IllegalStateException("The service did not start in $ATTEMPTS tries", last)
        }

        private fun start(binary: File): LocalSyncService {
            val port = ServerSocket(0).use { it.localPort }
            val builder = ProcessBuilder(binary.path).redirectErrorStream(true)
            builder.environment()["CRUCIBLE_ADDR"] = "127.0.0.1:$port"
            builder.environment()["GRIMOIRE_DEV_SUBJECT"] = "reading-core"
            builder.environment().remove("GRIMOIRE_DEV_DB")
            val process = builder.start()

            // Read the output for as long as the service runs, so it never waits on a
            // full pipe. Only what it says while it starts is kept.
            val output = LinkedBlockingQueue<String>()
            val starting = AtomicBoolean(true)
            thread(isDaemon = true, name = "sync-service-output") {
                process.inputStream.bufferedReader().forEachLine { if (starting.get()) output.put(it) }
                output.put(END)
            }
            try {
                val token = token(output)
                awaitPort(process, port)
                starting.set(false)
                output.clear()
                return LocalSyncService(process, "http://127.0.0.1:$port", token)
            } catch (failure: Throwable) {
                process.destroyForcibly()
                throw failure
            }
        }

        private const val END = "\u0000end"

        /** The line after the heading is the token. */
        private fun token(output: LinkedBlockingQueue<String>): String {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(START_SECONDS)
            val seen = ArrayList<String>()
            var heading = false
            while (true) {
                val line = output.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
                    ?: error("The service printed no token in $START_SECONDS s: $seen")
                check(line != END) { "The service stopped before it printed a token: $seen" }
                seen += line
                if (heading) return line.trim()
                heading = TOKEN_HEADING in line
            }
        }

        private fun awaitPort(process: Process, port: Int) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(START_SECONDS)
            while (System.nanoTime() < deadline) {
                check(process.isAlive) { "The service stopped with ${process.exitValue()}; is port $port taken?" }
                try {
                    Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 200) }
                    return
                } catch (_: IOException) {
                    Thread.sleep(50)
                }
            }
            error("The service did not listen on port $port")
        }
    }
}

/** A [SyncTransport] on the JDK's own HTTP client, which keeps what went over it. */
class UrlTransport : SyncTransport {
    val requests = ArrayList<SyncHttpRequest>()

    /** Every answer the service gave, lost ones too. */
    val answers = ArrayList<SyncHttpResponse>()

    /** The service answers the next request this accepts, and the answer is lost on the way back. */
    var lose: ((SyncHttpRequest) -> Boolean)? = null

    override suspend fun send(request: SyncHttpRequest): SyncHttpResponse = withContext(Dispatchers.IO) {
        val connection = URL(request.url).openConnection() as HttpURLConnection
        connection.connectTimeout = 10_000
        connection.readTimeout = 30_000
        connection.requestMethod = request.method
        request.headers.forEach(connection::setRequestProperty)
        request.body?.let { body ->
            connection.doOutput = true
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        }
        val status = connection.responseCode
        val stream = if (status >= 400) connection.errorStream else connection.inputStream
        val answer = SyncHttpResponse(status, stream?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty())
        requests += request
        answers += answer
        if (lose?.invoke(request) == true) {
            lose = null
            throw IOException("The answer was lost")
        }
        answer
    }
}
