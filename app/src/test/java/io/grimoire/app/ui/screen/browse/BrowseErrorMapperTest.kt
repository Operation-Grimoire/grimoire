package io.grimoire.app.ui.screen.browse

import io.grimoire.app.R
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException

class BrowseErrorMapperTest {

    @Test
    fun `each kind of failure has its own message`() {
        assertEquals(R.string.load_error_offline, loadErrorMessageRes(UnknownHostException("example.test")))
        assertEquals(R.string.load_error_timeout, loadErrorMessageRes(SocketTimeoutException()))
        assertEquals(R.string.load_error_connection, loadErrorMessageRes(ConnectException()))
        assertEquals(R.string.load_error_connection, loadErrorMessageRes(SSLHandshakeException("bad")))
        assertEquals(R.string.load_error_connection, loadErrorMessageRes(EOFException()))
        assertEquals(R.string.load_error_generic, loadErrorMessageRes(IllegalStateException("selector")))
    }

    @Test
    fun `a wrapped cause decides the message`() {
        val wrapped = RuntimeException("source", IOException("read", UnknownHostException()))
        assertEquals(R.string.load_error_offline, loadErrorMessageRes(wrapped))
    }

    @Test
    fun `a cause cycle ends`() {
        val outer = RuntimeException()
        outer.initCause(RuntimeException(outer))
        assertEquals(R.string.load_error_generic, loadErrorMessageRes(outer))
    }
}
