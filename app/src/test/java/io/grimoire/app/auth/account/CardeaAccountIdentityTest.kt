package io.grimoire.app.auth.account

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.KeyUse
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import com.operationleyline.cardea.android.BrowserResult
import com.operationleyline.cardea.session.InMemorySessionStore
import com.operationleyline.cardea.signin.InMemoryAttemptStore
import java.io.IOException
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import java.util.Date
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CardeaAccountIdentityTest {
    private val config = AccountConfig.fromBuildConfig()
    private val sessions = InMemorySessionStore()
    private val attempts = InMemoryAttemptStore()
    private val now = 1_800_000_000_000L
    private val requests = mutableListOf<Request>()
    private var status = 200
    private var offline = false
    private var reply = ""
    private val http = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        requests += request
        assertNull(request.header("Authorization"))
        if (offline) throw IOException()
        val jwks = request.url.toString() == "https://cognito-idp.us-east-1.amazonaws.com/us-east-1_QQIsYi1qe/.well-known/jwks.json"
        val body = if (jwks) JWKSet(key.toPublicJWK()).toString() else reply
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(if (jwks) 200 else status)
            .message("").body(body.toResponseBody()).build()
    }.build()

    private fun TestScope.identity(at: Long = now): CardeaAccountIdentity {
        val clock = Clock.fixed(Instant.ofEpochMilli(at), ZoneOffset.UTC)
        return CardeaAccountIdentity(sessions, attempts, backgroundScope, clock, PortalApi(config, clock, http))
    }

    private fun token(
        issuer: String = config.issuer,
        audience: String = config.clientId,
        subject: String = "reader",
        use: String = "id",
        expires: Long = now + 3_600_000,
        signer: RSAKey = key,
    ): String {
        val claims = JWTClaimsSet.Builder().issuer(issuer).audience(audience).subject(subject)
            .claim("token_use", use).expirationTime(Date(expires)).build()
        val jwt = SignedJWT(JWSHeader.Builder(JWSAlgorithm.RS256).keyID("test").build(), claims)
        jwt.sign(RSASSASigner(signer))
        return jwt.serialize()
    }

    private fun response(id: String = token(), name: String = "null") =
        """{"idToken":"$id","accessToken":"access","refreshToken":"refresh","expiresIn":3600,"sub":"reader","email":"reader@example.org","name":$name}"""

    private suspend fun AccountIdentity.callback(): BrowserResult.Redirect {
        val state = startSignIn().toHttpUrl().queryParameter("state")
        return BrowserResult.Redirect("${AccountConfig.REDIRECT_URI}?code=abc%2B123&state=$state")
    }

    private fun Request.json() = Json.parseToJsonElement(Buffer().also { body!!.writeTo(it) }.readUtf8()).jsonObject

    @Test fun connectAndExchangeAcrossProcessRestart() = runTest {
        val first = identity()
        assertEquals(AccountState.SignedOut, first.restore())
        val url = first.startSignIn()
        val pending = Json.parseToJsonElement(attempts.load()!!).jsonObject
        val verifier = pending.getValue("verifier").jsonPrimitive.content
        val state = pending.getValue("state").jsonPrimitive.content
        assertNotEquals(state, verifier)
        for (value in listOf(state, verifier)) {
            assertTrue(value.matches(Regex("[A-Za-z0-9_-]{43}")))
            assertEquals(32, Base64.getUrlDecoder().decode(value).size)
        }
        assertFalse(verifier in url)
        val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
        val challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
        assertEquals(
            "https://cloud.grimoireapp.org/connect?platform=android&redirect_uri=org.grimoireapp.app%3A%2F%2Fauth%2Fcallback" +
                "&state=$state&code_challenge=$challenge&code_challenge_method=S256",
            url,
        )
        val restarted = identity()
        restarted.restore()
        val id = token()
        reply = response(id, "\"Reader\"")
        val callback = BrowserResult.Redirect("org.grimoireapp.app://auth/callback?state=$state&code=abc%2B123")
        restarted.completeSignIn(callback)
        assertNull(attempts.load())
        restarted.completeSignIn(callback)
        assertEquals(2, requests.size)
        val request = requests.first()
        assertEquals("POST", request.method)
        assertEquals("https://api.grimoireapp.org/auth/exchange", request.url.toString())
        assertEquals("application/json", request.body!!.contentType().toString().substringBefore(';'))
        assertEquals(
            mapOf("code" to "abc+123", "codeVerifier" to verifier, "redirectUri" to AccountConfig.REDIRECT_URI),
            request.json().mapValues { it.value.jsonPrimitive.content },
        )
        val restored = identity()
        assertEquals(AccountState.SignedIn(AccountInfo("reader", "reader@example.org", "Reader")), restored.restore())
        assertEquals(id, restored.idToken("reader"))
        assertNull(restored.idToken("other"))
    }

    @Test fun timeoutClearsTheStoredVerifierWithoutACallback() = runTest {
        val account = identity()
        val redirect = account.callback()
        delay(SIGN_IN_TIMEOUT_MS + 1)
        assertNull(attempts.load())
        account.completeSignIn(redirect)
        assertTrue(requests.isEmpty())
    }

    @Test fun onlyOneExactFreshCallbackCanFinish() = runTest {
        val account = identity()
        val old = account.callback()
        val current = account.callback()
        val state = current.redirect.substringAfter("state=")
        account.completeSignIn(old)
        for (bad in listOf(
            current.redirect.replace("auth/", "auth:123/"), current.redirect.replace("auth/", "user@auth/"),
            current.redirect.replace("callback", "callback/"), current.redirect.replace("callback", "%63allback"),
            current.redirect.replace("org.", "other."), current.redirect + "#fragment",
            current.redirect + "&state=$state", current.redirect + "&%73tate=$state",
            current.redirect.substringBefore("&state"), current.redirect.replace(state, "different"),
        )) account.completeSignIn(BrowserResult.Redirect(bad))
        assertTrue(attempts.load() != null)
        assertEquals(AccountProblem.SIGN_IN_FAILED, failure(account, BrowserResult.Redirect(current.redirect + "&code=other")))
        assertNull(attempts.load())
        for (cancel in listOf(BrowserResult.Cancelled, BrowserResult.NoBrowser)) {
            val callback = account.callback()
            failure(account, cancel)
            assertNull(attempts.load())
            account.completeSignIn(callback)
        }
        val stale = account.callback()
        identity(now + 600_000).completeSignIn(stale)
        assertNull(attempts.load())
        account.completeSignIn(stale)
        assertTrue(requests.isEmpty())
        assertNull(sessions.load())
    }

    private suspend fun failure(account: AccountIdentity, result: BrowserResult): AccountProblem =
        (runCatching { account.completeSignIn(result) }.exceptionOrNull() as AccountException).problem

    @Test fun exchangeErrorsConsumeAttemptAndNeverSave() = runTest {
        val account = identity()
        for ((code, problem) in listOf(
            400 to AccountProblem.INVALID_REQUEST, 400 to AccountProblem.INVALID_GRANT,
            403 to AccountProblem.ACCESS_DENIED, 429 to AccountProblem.RATE_LIMITED, 503 to AccountProblem.UNAVAILABLE,
            502 to AccountProblem.SIGN_IN_FAILED, 200 to AccountProblem.SIGN_IN_FAILED, 200 to AccountProblem.NETWORK,
        )) {
            status = code
            offline = problem == AccountProblem.NETWORK
            reply = if (code == 200) "broken" else """{"error":"${problem.name.lowercase()}"}"""
            assertEquals(problem, failure(account, account.callback()))
            assertNull(attempts.load())
            assertNull(sessions.load())
        }
    }

    @Test fun rejectsInvalidTokensBeforeSaving() = runTest {
        val account = identity()
        for (invalid in listOf(
            token(issuer = config.issuer + "other"), token(audience = "other"), token(subject = "other"),
            token(use = "access"), token(expires = now), token(signer = RSAKeyGenerator(2048).generate()), "malformed",
        )) {
            reply = response(invalid)
            assertEquals(AccountProblem.SIGN_IN_FAILED, failure(account, account.callback()))
            assertNull(sessions.load())
        }
    }

    @Test fun nativeRefreshChecksSubjectAndSignatureAndExpiresOnRefusal() = runTest {
        val account = identity()
        reply = response(token(expires = now + 30_000))
        account.completeSignIn(account.callback())
        assertEquals(AccountState.SignedIn(AccountInfo("reader", "reader@example.org", null)), account.current())
        val before = sessions.load()
        for (invalid in listOf(token(subject = "other"), token(signer = RSAKeyGenerator(2048).generate()))) {
            reply = """{"AuthenticationResult":{"IdToken":"$invalid"}}"""
            assertTrue(runCatching { account.idToken("reader") }.exceptionOrNull() is AccountRefreshException)
            assertEquals(before, sessions.load())
        }
        val refreshed = token()
        reply = """{"AuthenticationResult":{"IdToken":"$refreshed"}}"""
        assertEquals(refreshed, account.idToken("reader"))
        val request = requests.last()
        assertEquals("https://cognito-idp.us-east-1.amazonaws.com/", request.url.toString())
        assertEquals("AWSCognitoIdentityProviderService.InitiateAuth", request.header("X-Amz-Target"))
        assertEquals(
            Json.parseToJsonElement("""{"ClientId":"4c2vs4u56v4rim00egbce68j5d","AuthFlow":"REFRESH_TOKEN_AUTH","AuthParameters":{"REFRESH_TOKEN":"refresh"}}"""),
            request.json(),
        )
        val later = identity(now + 3_600_000)
        later.restore()
        status = 400
        reply = """{"__type":"NotAuthorizedException"}"""
        assertNull(later.idToken("reader"))
        assertEquals(AccountState.Expired, later.current())
        assertNull(sessions.load())
    }

    @Test fun revokeOnlyThisSessionAndAlwaysClearEvenOffline() = runTest {
        for (unreachable in listOf(false, true)) {
            val account = identity()
            reply = response()
            account.completeSignIn(account.callback())
            val pending = account.callback()
            requests.clear()
            reply = "{}"
            offline = unreachable
            account.signOut()
            account.completeSignIn(pending)
            assertNull(attempts.load())
            assertNull(sessions.load())
            assertEquals(AccountState.SignedOut, account.current())
            val request = requests.single()
            assertEquals("AWSCognitoIdentityProviderService.RevokeToken", request.header("X-Amz-Target"))
            assertEquals(Json.parseToJsonElement("""{"ClientId":"4c2vs4u56v4rim00egbce68j5d","Token":"refresh"}"""), request.json())
        }
    }

    companion object {
        private val key = RSAKeyGenerator(2048).keyID("test").algorithm(JWSAlgorithm.RS256).keyUse(KeyUse.SIGNATURE).generate()
    }
}
