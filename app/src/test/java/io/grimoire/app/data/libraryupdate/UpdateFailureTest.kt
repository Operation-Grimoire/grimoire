package io.grimoire.app.data.libraryupdate

import io.grimoire.api.network.CloudflareException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class UpdateFailureTest {

    @Test
    fun `errors map to what the user can act on`() {
        assertEquals(UpdateFailure.NO_CONNECTION, updateFailureFor(UnknownHostException("Unable to resolve host")))
        assertEquals(UpdateFailure.NO_CONNECTION, updateFailureFor(RuntimeException(ConnectException("refused"))))
        assertEquals(UpdateFailure.BLOCKED, updateFailureFor(CloudflareException("https://x.test")))
        assertEquals(UpdateFailure.NOT_RESPONDING, updateFailureFor(SocketTimeoutException("timeout")))
        assertEquals(UpdateFailure.NOT_RESPONDING, updateFailureFor(IllegalStateException("HTTP 503")))
        assertEquals(UpdateFailure.NOT_RESPONDING, updateFailureFor(IOException("HTTP 429 Too Many Requests")))
        assertEquals(UpdateFailure.UNREADABLE, updateFailureFor(IOException("HTTP 404")))
        assertEquals(UpdateFailure.UNREADABLE, updateFailureFor(NullPointerException()))
    }

    @Test
    fun `a stored code reads back as itself`() {
        UpdateFailure.entries.forEach { assertEquals(it, updateFailureFromStored(it.code)) }
    }

    @Test
    fun `rows stored by older versions are still understood`() {
        assertEquals(UpdateFailure.NO_CONNECTION, updateFailureFromStored("UnknownHostException: x.test"))
        assertEquals(UpdateFailure.BLOCKED, updateFailureFromStored("CloudflareBypassException: Failed to bypass"))
        assertEquals(UpdateFailure.NOT_RESPONDING, updateFailureFromStored("SocketTimeoutException: timeout"))
        assertEquals(UpdateFailure.NOT_RESPONDING, updateFailureFromStored("IOException: HTTP 502"))
        assertEquals(UpdateFailure.UNREADABLE, updateFailureFromStored("IOException: HTTP 404"))
        assertEquals(UpdateFailure.UNREADABLE, updateFailureFromStored("IllegalStateException: (no message)"))
    }

    @Test
    fun `codes hold no raw error text`() {
        val raw = "secret path /data/user/0"
        assertFalse(updateFailureFor(IOException(raw)).code.contains(raw))
    }
}
