package io.grimoire.app.auth.account

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.crypto.RSASSAVerifier
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.KeyUse
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jwt.SignedJWT
import java.io.IOException
import java.time.Clock
import java.util.concurrent.TimeUnit
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

@Serializable
internal class Exchange(
    val idToken: String,
    val accessToken: String,
    val refreshToken: String,
    val expiresIn: Long,
    val sub: String,
    val email: String,
    val name: String?,
)

/** Called on the account IO scope under the identity lock. Never forward secrets across redirects. */
internal class PortalApi(
    private val config: AccountConfig,
    private val clock: Clock,
    client: OkHttpClient = OkHttpClient(),
) {
    private val http = client.newBuilder().followRedirects(false).retryOnConnectionFailure(false)
        .callTimeout(15, TimeUnit.SECONDS).build()
    private val json = Json { ignoreUnknownKeys = true }
    private var keys: JWKSet? = null
    private var fetchedAt = 0L

    fun exchange(code: String, verifier: String): Exchange {
        val body = buildJsonObject {
            put("code", code)
            put("codeVerifier", verifier)
            put("redirectUri", AccountConfig.REDIRECT_URI)
        }
        val request = Request.Builder().url(config.apiUrl.trimEnd('/') + "/auth/exchange")
            .post(body.toString().toByteArray().toRequestBody("application/json".toMediaType())).build()
        require(request.isHttps)
        http.newCall(request).execute().use { response ->
            val text = response.body!!.string()
            if (response.code == 200) {
                return json.decodeFromString<Exchange>(text).also {
                    require(it.expiresIn > 0 && it.email.isNotBlank() && it.refreshToken.isNotBlank() && it.accessToken.isNotBlank())
                }
            }
            val reason = json.parseToJsonElement(text).jsonObject["error"]?.jsonPrimitive?.content
            throw AccountException(
                when (response.code to reason) {
                    400 to "invalid_request" -> AccountProblem.INVALID_REQUEST
                    400 to "invalid_grant" -> AccountProblem.INVALID_GRANT
                    403 to "access_denied" -> AccountProblem.ACCESS_DENIED
                    429 to "rate_limited" -> AccountProblem.RATE_LIMITED
                    503 to "unavailable" -> AccountProblem.UNAVAILABLE
                    else -> AccountProblem.SIGN_IN_FAILED
                },
            )
        }
    }

    /** Null means the pool has permanently refused the refresh token. */
    fun refresh(refreshToken: String): String? {
        val result = pool("InitiateAuth", buildJsonObject {
            put("ClientId", config.clientId)
            put("AuthFlow", "REFRESH_TOKEN_AUTH")
            putJsonObject("AuthParameters") { put("REFRESH_TOKEN", refreshToken) }
        }) ?: return null
        return result.getValue("AuthenticationResult").jsonObject.getValue("IdToken").jsonPrimitive.content
    }

    fun revoke(refreshToken: String) {
        pool("RevokeToken", buildJsonObject {
            put("ClientId", config.clientId)
            put("Token", refreshToken)
        })
    }

    private fun pool(operation: String, input: JsonObject): JsonObject? {
        val request = Request.Builder().url(config.cognito)
            .header("X-Amz-Target", "AWSCognitoIdentityProviderService.$operation")
            .post(input.toString().toByteArray().toRequestBody("application/x-amz-json-1.1".toMediaType())).build()
        http.newCall(request).execute().use { response ->
            val body = json.parseToJsonElement(response.body!!.string()).jsonObject
            if (response.code == 200) return body
            val error = body["__type"]?.jsonPrimitive?.content?.substringAfterLast('#')
            if (response.code == 400 && error in setOf("NotAuthorizedException", "UserNotFoundException")) return null
            throw IOException()
        }
    }

    /** Trust only keys from the configured pool. Refresh on rotation or after one hour. */
    private fun signingKey(kid: String): RSAKey {
        if (keys?.getKeyByKeyId(kid) == null || clock.millis() - fetchedAt !in 0 until 3_600_000L) {
            val request = Request.Builder().url("${config.issuer}/.well-known/jwks.json").build()
            http.newCall(request).execute().use {
                if (it.code != 200) throw IOException()
                keys = JWKSet.parse(it.body!!.string())
                fetchedAt = clock.millis()
            }
        }
        val key = keys!!.getKeyByKeyId(kid) as RSAKey
        require(key.keyUse == KeyUse.SIGNATURE && key.algorithm == JWSAlgorithm.RS256)
        return key
    }

    fun verify(token: String, subject: String): Long {
        val jwt = SignedJWT.parse(token)
        require(jwt.header.algorithm == JWSAlgorithm.RS256 && !jwt.header.keyID.isNullOrBlank())
        require(jwt.verify(RSASSAVerifier(signingKey(jwt.header.keyID))))
        val claims = jwt.jwtClaimsSet
        require(claims.issuer == config.issuer && claims.audience == listOf(config.clientId))
        require(claims.getStringClaim("token_use") == "id" && subject.isNotBlank() && claims.subject == subject)
        require(claims.notBeforeTime?.after(java.util.Date(clock.millis())) != true)
        return claims.expirationTime.time.also { require(it > clock.millis()) }
    }
}
