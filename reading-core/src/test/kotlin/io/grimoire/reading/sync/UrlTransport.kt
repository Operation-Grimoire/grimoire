package io.grimoire.reading.sync

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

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
        // As the app's transport: a redirect is an answer, and is not followed.
        connection.instanceFollowRedirects = false
        request.headers.forEach(connection::setRequestProperty)
        request.body?.let { body ->
            connection.doOutput = true
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        }
        val status = connection.responseCode
        val stream = if (status >= 400) connection.errorStream else connection.inputStream
        val headers = buildMap {
            connection.headerFields.forEach { (name, values) ->
                if (name != null && values.isNotEmpty()) put(name.lowercase(), values.joinToString(", "))
            }
        }
        val answer = SyncHttpResponse(status, stream?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty(), headers)
        requests += request
        answers += answer
        if (lose?.invoke(request) == true) {
            lose = null
            throw IOException("The answer was lost")
        }
        answer
    }
}
