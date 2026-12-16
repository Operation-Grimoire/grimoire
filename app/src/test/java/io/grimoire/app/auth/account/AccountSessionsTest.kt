package io.grimoire.app.auth.account

import io.grimoire.reading.sync.HttpSyncRemote
import io.grimoire.reading.sync.RemoteFailure
import io.grimoire.reading.sync.SyncDevice
import io.grimoire.reading.sync.SyncHttpRequest
import io.grimoire.reading.sync.SyncHttpResponse
import io.grimoire.reading.sync.SyncRemoteException
import io.grimoire.reading.sync.SyncTransport
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

class AccountSessionsTest {
    private val reader = AccountInfo("sub-1", "reader@example.com", "A Reader")
    private val identity = FakeIdentity(AccountState.SignedIn(reader))
    private val sessions = AccountSessions(identity, ENDPOINT)

    @Test fun nobodySignedInHasNoSession() = runBlocking {
        // Not read yet.
        assertNull(sessions.current())
        identity.restore()
        identity.expire()
        assertNull(sessions.current())
        identity.signIn(reader)
        identity.signOut()
        assertNull(sessions.current())
    }

    @Test fun theSessionFollowsTheSignInNotItsLaggingCopy() = runBlocking {
        identity.lagging = true
        identity.restore()
        assertEquals(AccountState.Loading, identity.state.value)
        assertEquals("sub-1", sessions.current()!!.accountId)
        identity.signIn(AccountInfo("sub-2", null, null))
        assertEquals("sub-2", sessions.current()!!.accountId)
    }

    @Test fun theSessionIsTheAccountAtTheService() = runBlocking {
        identity.restore()
        val session = sessions.current()!!
        assertEquals("sub-1", session.accountId)
        assertEquals(ENDPOINT, session.endpoint)
        assertEquals("reader@example.com", session.email)
        assertEquals("A Reader", session.displayName)
        assertEquals("token-1", session.idToken(forceRefresh = false))
        // The same account gets the same session; another gets its own.
        assertSame(session, sessions.current())
        identity.signIn(AccountInfo("sub-2", null, null))
        assertEquals("sub-2", sessions.current()!!.accountId)
        identity.token = "token-for-sub-2"
        assertNull(session.idToken(false))
        // Nothing in it names a token.
        assertTrue("token" !in session.toString().substringAfter("("))
    }

    @Test fun aForcedRefreshGivesNoTokenTheServiceJustRefused() = runBlocking {
        identity.restore()
        val session = sessions.current()!!
        assertEquals("token-1", session.idToken(false))
        // Cardea is asked to replace the refused token; with nothing newer it is not sent again.
        assertNull(session.idToken(forceRefresh = true))
        assertEquals("idToken(refused=token-1)", identity.calls.last())
        // Cardea refreshed meanwhile: the new token goes.
        identity.token = "token-2"
        assertEquals("token-2", session.idToken(forceRefresh = true))
    }

    @Test fun aSessionThatEndedGivesNoToken() = runBlocking {
        identity.restore()
        val session = sessions.current()!!
        identity.expire()
        assertNull(session.idToken(false))
    }

    @Test fun aRefreshThatFailedForNowIsAnOutage() = runBlocking {
        identity.restore()
        identity.tokenFailure = AccountRefreshException()
        val remote = HttpSyncRemote.withRefresh(ENDPOINT, sessions.current()!!::idToken, Recording(401))
        val failure = refusal { remote.register("dev", DEVICE) }
        assertEquals(RemoteFailure.UNAVAILABLE, failure.failure)
        assertTrue(AccountRefreshException() is IOException)
    }

    @Test fun aRefusedTokenIsRefreshedOnceAndThenSignsOut() = runBlocking {
        identity.restore()
        val transport = Recording(401)
        val remote = HttpSyncRemote.withRefresh(ENDPOINT, sessions.current()!!::idToken, transport)
        val failure = refusal { remote.register("dev", DEVICE) }
        assertEquals(RemoteFailure.SIGNED_OUT, failure.failure)
        // Sent once: Cardea had no other token, so the refused one did not go again.
        assertEquals(listOf("Bearer token-1"), transport.bearers)
    }

    @Test fun aTokenRefreshedMeanwhileIsTriedOnce() = runBlocking {
        identity.restore()
        val transport = Recording(401, 204)
        val session = sessions.current()!!
        val remote = HttpSyncRemote.withRefresh(ENDPOINT, { force -> session.idToken(force).also { identity.token = "token-2" } }, transport)
        remote.register("dev", DEVICE)
        assertEquals(listOf("Bearer token-1", "Bearer token-2"), transport.bearers)
    }

    private suspend fun refusal(block: suspend () -> Unit): SyncRemoteException {
        try {
            block()
        } catch (failure: SyncRemoteException) {
            return failure
        }
        fail("Expected a refusal")
        throw AssertionError()
    }

    /** Answers each request with the next status, and remembers the bearer it carried. */
    private class Recording(vararg statuses: Int) : SyncTransport {
        private val statuses = ArrayDeque(statuses.toList())
        val bearers = ArrayList<String>()

        override suspend fun send(request: SyncHttpRequest): SyncHttpResponse {
            bearers += request.headers.getValue("authorization")
            val status = statuses.removeFirstOrNull() ?: 401
            val body = if (status == 401) "{}" else ""
            return SyncHttpResponse(status, body)
        }
    }

    companion object {
        const val ENDPOINT = "https://api.grimoireapp.org"
        val DEVICE = SyncDevice(SyncDevice.Platform.ANDROID, "1.0")
    }
}
