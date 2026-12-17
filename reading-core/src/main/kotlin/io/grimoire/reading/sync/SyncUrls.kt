package io.grimoire.reading.sync

import java.net.URI
import java.net.URISyntaxException

/**
 * Checks the addresses a client is given for the sync service. Each is a scheme and a
 * host, with a port and a path if it has them: no credentials, query or fragment.
 *
 * Requests go over TLS. Plain `http://` and `ws://` are only for this device's own
 * address (`localhost`, `127.x.x.x`, `[::1]`), for tests and a local service, so a token
 * or ticket never crosses a network in the clear.
 */
object SyncUrls {
    /** True when [url] is a valid address of the HTTP API: `https://`, or `http://` to loopback. */
    fun isApiUrl(url: String): Boolean = check(url, secure = "https", plain = "http")

    /** True when [url] is a valid address of the Sync Nudge WebSocket: `wss://`, or `ws://` to loopback. */
    fun isWsUrl(url: String): Boolean = check(url, secure = "wss", plain = "ws")

    /** [url] without a trailing slash, or [IllegalArgumentException] when [isApiUrl] is false. */
    fun requireApiUrl(url: String): String {
        val trimmed = url.trimEnd('/')
        require(shape(trimmed) != null) {
            "The sync service's address is a scheme and a host, with a port and a path if it has them"
        }
        require(isApiUrl(trimmed)) {
            "The sync service is reached over HTTPS. Plain HTTP is for this device's own address only"
        }
        return trimmed
    }

    /** [url] without a trailing slash, or [IllegalArgumentException] when [isWsUrl] is false. */
    fun requireWsUrl(url: String): String {
        val trimmed = url.trimEnd('/')
        require(isWsUrl(trimmed)) {
            "The sync nudge socket is reached over WSS. Plain WS is for this device's own address only"
        }
        return trimmed
    }

    private fun check(url: String, secure: String, plain: String): Boolean {
        val address = shape(url.trimEnd('/')) ?: return false
        val scheme = address.scheme?.lowercase()
        return scheme == secure || (scheme == plain && loopback(address.host))
    }

    private fun shape(url: String): URI? {
        val address = try {
            URI(url)
        } catch (_: URISyntaxException) {
            return null
        }
        return address.takeIf {
            it.host != null && it.rawUserInfo == null && it.rawQuery == null && it.rawFragment == null
        }
    }

    private val LOOPBACK_V4 = Regex("""127(\.\d{1,3}){3}""")

    internal fun loopback(host: String): Boolean =
        host.equals("localhost", ignoreCase = true) || host == "[::1]" || LOOPBACK_V4.matches(host)
}
