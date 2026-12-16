package io.grimoire.app.auth.account

import com.operationleyline.cardea.CardeaClient
import com.operationleyline.cardea.CardeaErrorCode
import com.operationleyline.cardea.android.BrowserResult
import com.operationleyline.cardea.session.InMemorySessionStore
import com.operationleyline.cardea.session.SessionEvent
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.net.URLDecoder
import java.util.Base64
import kotlin.concurrent.thread
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * [CardeaAccountIdentity] over a real [CardeaClient] with the production configuration.
 * A saved session is read back without a check of its signature (it was verified when it
 * was saved), so a session made here signs in without the network.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CardeaAccountIdentityTest {
    private val config = AccountConfig.fromBuildConfig()
    private val store = InMemorySessionStore()

    private fun client() = CardeaClient(config.cardea(), store)

    @Test fun theBuildUsesTheDeployedServiceAndTheAppsOwnRedirects() {
        assertEquals("https://api.grimoireapp.org", config.apiUrl)
        assertEquals("https://auth.grimoireapp.org", config.loginDomain)
        assertEquals("us-east-1_QQIsYi1qe", config.userPoolId)
        assertEquals("4c2vs4u56v4rim00egbce68j5d", config.clientId)
        assertEquals("org.grimoireapp.app://auth/callback", config.redirectUri)
        assertEquals("org.grimoireapp.app://auth/signed-out", config.logoutUri)
        val cardea = config.cardea()
        assertEquals("https://cognito-idp.us-east-1.amazonaws.com/us-east-1_QQIsYi1qe", cardea.issuer)
        assertEquals(listOf("openid", "email", "profile"), cardea.scopes)
    }

    @Test fun nothingSavedIsSignedOut() = runTest(UnconfinedTestDispatcher()) {
        val identity = CardeaAccountIdentity(client(), backgroundScope)
        assertEquals(AccountState.Loading, identity.state.value)
        assertEquals(AccountState.SignedOut, identity.restore())
        assertEquals(AccountState.SignedOut, identity.state.value)
        assertNull(identity.idToken("sub-1"))
    }

    @Test fun aSavedSessionIsTheAccountWithItsNameAndEmail() = runTest(UnconfinedTestDispatcher()) {
        val id = save("sub-1", email = "reader@example.com", name = "A Reader")
        val identity = CardeaAccountIdentity(client(), backgroundScope)
        val expected = AccountState.SignedIn(AccountInfo("sub-1", "reader@example.com", "A Reader"))
        assertEquals(expected, identity.restore())
        assertEquals(expected, identity.state.value)
        // A fresh token is handed out as it is, with no request.
        assertNull(identity.idToken("sub-2"))
        assertEquals(id, identity.idToken("sub-1"))
    }

    @Test fun aSessionWithoutANameShowsNone() = runTest(UnconfinedTestDispatcher()) {
        save("sub-1", email = "reader@example.com", name = " ")
        val identity = CardeaAccountIdentity(client(), backgroundScope)
        assertEquals(AccountState.SignedIn(AccountInfo("sub-1", "reader@example.com", null)), identity.restore())
    }

    @Test fun aSessionOfAnotherClientIsNobodys() = runTest(UnconfinedTestDispatcher()) {
        save("sub-1", clientId = "another-client")
        assertEquals(AccountState.SignedOut, CardeaAccountIdentity(client(), backgroundScope).restore())
    }

    @Test fun expiryPreservesThePreviouslySignedInSubject() = runTest {
        save("sub-1")
        val client = client()
        client.restore()
        val event = SessionEvent.Expired(checkNotNull(client.currentSession))
        assertEquals(AccountEvent.Expired(AccountInfo("sub-1", null, null)), CardeaAccountIdentity.eventOf(event))
    }

    @Test fun signOutForgetsTheSessionAndOpensTheHostedSignOut() = runTest(UnconfinedTestDispatcher()) {
        save("sub-1", email = "reader@example.com")
        val identity = CardeaAccountIdentity(client(), backgroundScope)
        val events = ArrayList<AccountEvent>()
        identity.addListener { events += it }
        identity.restore()

        val back = URI(identity.signOut()!!)
        assertEquals("auth.grimoireapp.org", back.host)
        assertEquals("/logout", back.path)
        val query = query(back)
        assertEquals(config.clientId, query["client_id"])
        assertEquals("org.grimoireapp.app://auth/signed-out", query["logout_uri"])
        assertEquals(AccountState.SignedOut, identity.state.value)
        assertEquals(listOf(AccountEvent.SignedOut(AccountInfo("sub-1", "reader@example.com", null))), events)
        assertNull(store.load())
        val restarted = CardeaAccountIdentity(client(), backgroundScope)
        assertEquals(AccountState.SignedOut, restarted.restore())
        assertEquals(back.toString(), restarted.signOut())
        assertNull(identity.idToken("sub-1"))
    }

    @Test fun signInOpensTheHostedPagesWithPkceAndTheAppsCallback() = runTest(UnconfinedTestDispatcher()) {
        val identity = CardeaAccountIdentity(client(), backgroundScope)
        val url = URI(identity.startSignIn())
        assertEquals("https", url.scheme)
        assertEquals("auth.grimoireapp.org", url.host)
        assertEquals("/oauth2/authorize", url.path)
        val query = query(url)
        assertEquals("code", query["response_type"])
        assertEquals(config.clientId, query["client_id"])
        assertEquals("org.grimoireapp.app://auth/callback", query["redirect_uri"])
        assertEquals("openid email profile", query["scope"])
        assertEquals("S256", query["code_challenge_method"])
        assertTrue(query["code_challenge"]!!.isNotEmpty())
        assertTrue(query["state"]!!.isNotEmpty())
        // Classic hosted UI: no provider is chosen for the person.
        assertNull(query["identity_provider"])
    }

    @Test fun aClosedBrowserIsACancelledSignIn() = runTest(UnconfinedTestDispatcher()) {
        val identity = CardeaAccountIdentity(client(), backgroundScope)
        identity.restore()
        identity.startSignIn()
        assertProblem(AccountProblem.CANCELLED) { identity.completeSignIn(BrowserResult.Cancelled) }
        assertProblem(AccountProblem.NO_BROWSER) { identity.completeSignIn(BrowserResult.NoBrowser) }
        assertEquals(AccountState.SignedOut, identity.state.value)
    }

    @Test fun anAnswerThatIsNotThePendingSignInsIsRefused() = runTest(UnconfinedTestDispatcher()) {
        val identity = CardeaAccountIdentity(client(), backgroundScope)
        identity.startSignIn()
        assertProblem(AccountProblem.SIGN_IN_FAILED) {
            identity.completeSignIn(BrowserResult.Redirect("org.grimoireapp.app://auth/callback?code=abc&state=forged"))
        }
        assertEquals(AccountState.SignedOut, identity.restore())
    }

    @Test fun aRefreshThatCannotBeDoneNowIsAnOutageAndKeepsTheSession() = runTest(UnconfinedTestDispatcher()) {
        save("sub-1", expiresIn = -60)
        // Cardea's public constructor uses its own transport. Close each connection
        // before the TLS handshake so refresh fails even if the client retries.
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val closer = thread(isDaemon = true) {
                try {
                    while (!server.isClosed) server.accept().close()
                } catch (failure: java.net.SocketException) {
                    if (!server.isClosed) throw failure
                }
            }
            try {
                val local = config.copy(loginDomain = "https://127.0.0.1:${server.localPort}")
                val identity = CardeaAccountIdentity(CardeaClient(local.cardea(), store), backgroundScope)
                identity.restore()
                try {
                    identity.idToken("sub-1")
                    fail("Expected an outage")
                } catch (_: AccountRefreshException) {
                }
                assertTrue(identity.current() is AccountState.SignedIn)
                assertTrue(store.load() != null)
            } finally {
                server.close()
                closer.join()
            }
        }
    }

    @Test fun theCurrentStateIsNeverBehindTheSignIn() = runTest {
        save("sub-1")
        // A dispatcher that has not run the copy's collector yet.
        val identity = CardeaAccountIdentity(client(), backgroundScope)
        identity.restore()
        assertEquals(AccountState.SignedIn(AccountInfo("sub-1", null, null)), identity.current())
        identity.signOut()
        assertEquals(AccountState.SignedOut, identity.current())
    }

    @Test fun cardeaFailuresReadAsTheScreensProblems() {
        assertEquals(AccountProblem.CANCELLED, CardeaAccountIdentity.problemOf(CardeaErrorCode.SignInCancelled))
        assertEquals(AccountProblem.NO_BROWSER, CardeaAccountIdentity.problemOf(CardeaErrorCode.BrowserUnavailable))
        assertEquals(AccountProblem.STORAGE, CardeaAccountIdentity.problemOf(CardeaErrorCode.StorageUnavailable))
        for (code in listOf(CardeaErrorCode.ProviderRefused, CardeaErrorCode.AttemptInvalid, CardeaErrorCode.TokenExchangeFailed)) {
            assertEquals(AccountProblem.SIGN_IN_FAILED, CardeaAccountIdentity.problemOf(code))
        }
    }

    private suspend fun assertProblem(problem: AccountProblem, block: suspend () -> Unit) {
        try {
            block()
            fail("Expected $problem")
        } catch (failure: AccountException) {
            assertEquals(problem, failure.problem)
        }
    }

    /** Saves a session as Cardea would have, and returns its ID token. */
    private suspend fun save(
        subject: String,
        email: String? = null,
        name: String? = null,
        clientId: String = config.clientId,
        expiresIn: Long = 3600,
    ): String {
        val issuer = config.cardea().issuer
        val exp = System.currentTimeMillis() / 1000 + expiresIn
        val idClaims = buildString {
            append("""{"sub":"$subject","iss":"$issuer","aud":"$clientId","token_use":"id","exp":$exp,"iat":${exp - 3600}""")
            if (email != null) append(""","email":"$email"""")
            if (name != null) append(""","name":"$name"""")
            append("}")
        }
        val id = jwt(idClaims)
        val access = jwt("""{"sub":"$subject","iss":"$issuer","client_id":"$clientId","token_use":"access","exp":$exp,"iat":${exp - 3600}}""")
        store.save(
            """{"version":1,"issuer":"$issuer","clientId":"$clientId","idToken":"$id","accessToken":"$access",""" +
                """"refreshToken":"refresh","clockDrift":0}""",
        )
        return id
    }

    private fun jwt(claims: String): String {
        val encoder = Base64.getUrlEncoder().withoutPadding()
        fun part(text: String) = encoder.encodeToString(text.toByteArray())
        return "${part("""{"alg":"RS256","kid":"test"}""")}.${part(claims)}.${part("signature")}"
    }

    private fun query(uri: URI): Map<String, String> = uri.rawQuery.split('&').associate {
        val (key, value) = it.split('=', limit = 2)
        URLDecoder.decode(key, "UTF-8") to URLDecoder.decode(value, "UTF-8")
    }
}
