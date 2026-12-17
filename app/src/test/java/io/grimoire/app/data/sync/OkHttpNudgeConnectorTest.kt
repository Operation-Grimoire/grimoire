package io.grimoire.app.data.sync

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertFalse
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket

/** [OkHttpNudgeConnector]'s failures never carry the ticket in its URL. */
class OkHttpNudgeConnectorTest {
    @Test fun aFailedConnectKeepsTheTicketOutOfItsMessage() = runBlocking {
        // A port nobody listens on.
        val port = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
        for (url in listOf("ws://127.0.0.1:$port/?ticket=s3cr3t", "not a url ?ticket=s3cr3t")) {
            try {
                OkHttpNudgeConnector(OkHttpClient()).connect(url)
                fail("No failure")
            } catch (failure: IOException) {
                assertFalse(generateSequence<Throwable>(failure) { it.cause }.any { "s3cr3t" in it.toString() })
            }
        }
    }
}
