package io.grimoire.app.auth.account

import com.operationleyline.cardea.android.BrowserResult
import com.operationleyline.cardea.session.SessionStore
import com.operationleyline.cardea.signin.AttemptStore
import java.io.IOException
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl

@Serializable
private class Attempt(val state: String, val verifier: String, val redirectUri: String, val started: Long)

@Serializable
private class Credentials(
    val sub: String,
    val email: String,
    val name: String?,
    val refreshToken: String,
    val idToken: String,
    val expires: Long,
) {
    fun account() = AccountInfo(sub, email, name)
}

internal const val SIGN_IN_TIMEOUT_MS = 600_000L

/** One owner of Cardea's encrypted stores. Serialize consumption, refresh and account changes. */
internal class CardeaAccountIdentity(
    private val sessions: SessionStore,
    private val attempts: AttemptStore,
    private val scope: CoroutineScope,
    private val clock: Clock,
    private val api: PortalApi,
) : AccountIdentity {
    private val lock = Mutex()
    private val random = SecureRandom()
    private val encoder = Base64.getUrlEncoder().withoutPadding()
    private val listeners = CopyOnWriteArrayList<(AccountEvent) -> Unit>()
    private val mutable = MutableStateFlow<AccountState>(AccountState.Loading)
    override val state = mutable.asStateFlow()
    private var saved: Credentials? = null
    private var timeout: Job? = null

    override fun current() = state.value

    override fun addListener(listener: (AccountEvent) -> Unit): AutoCloseable {
        listeners += listener
        return AutoCloseable { listeners -= listener }
    }

    private suspend fun <T> storage(block: suspend () -> T): T = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        throw AccountException(AccountProblem.STORAGE)
    }

    override suspend fun restore(): AccountState = lock.withLock {
        if (current() == AccountState.Loading) {
            pending()?.let(::scheduleTimeout)
            saved = storage { sessions.load()?.let { Json.decodeFromString<Credentials>(it) } }
            mutable.value = saved?.let { AccountState.SignedIn(it.account()) } ?: AccountState.SignedOut
        }
        current()
    }

    private suspend fun pending(): Attempt? = storage {
        val attempt = try {
            attempts.load()?.let { Json.decodeFromString<Attempt>(it) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // An unreadable attempt can never finish: drop it, and never let it block the saved session.
            try {
                attempts.clear()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Read as no attempt until a later clear or save replaces it.
            }
            null
        } ?: return@storage null
        if (attempt.redirectUri == AccountConfig.REDIRECT_URI && clock.millis() - attempt.started in 0 until SIGN_IN_TIMEOUT_MS) {
            attempt
        } else {
            attempts.clear()
            null
        }
    }

    private fun scheduleTimeout(attempt: Attempt) {
        timeout?.cancel()
        timeout = scope.launch {
            delay(SIGN_IN_TIMEOUT_MS - (clock.millis() - attempt.started))
            lock.withLock {
                // The timestamp check still rejects a stale attempt if deletion fails.
                try {
                    storage { attempts.clear() }
                } catch (_: AccountException) {
                    // Retry cleanup on the next restore or callback.
                }
            }
        }
    }

    private fun randomValue() = encoder.encodeToString(ByteArray(32).also(random::nextBytes))

    override suspend fun startSignIn(): String = lock.withLock {
        val attempt = Attempt(randomValue(), randomValue(), AccountConfig.REDIRECT_URI, clock.millis())
        val digest = MessageDigest.getInstance("SHA-256").digest(attempt.verifier.toByteArray(Charsets.US_ASCII))
        storage { attempts.save(Json.encodeToString(attempt)) }
        scheduleTimeout(attempt)
        "${AccountConfig.PORTAL}/connect".toHttpUrl().newBuilder()
            .addQueryParameter("platform", "android")
            .addQueryParameter("redirect_uri", attempt.redirectUri)
            .addQueryParameter("state", attempt.state)
            .addQueryParameter("code_challenge", encoder.encodeToString(digest))
            .addQueryParameter("code_challenge_method", "S256").build().toString()
    }

    private suspend fun clearAttempt() {
        timeout?.cancel()
        storage { attempts.clear() }
    }

    override suspend fun completeSignIn(result: BrowserResult): Boolean = lock.withLock {
        if (result !is BrowserResult.Redirect) {
            clearAttempt()
            throw AccountException(if (result == BrowserResult.NoBrowser) AccountProblem.NO_BROWSER else AccountProblem.CANCELLED)
        }
        // No attempt is waiting, so nothing goes on after this one.
        val attempt = pending() ?: return@withLock true
        try {
            // A redirect of another trip leaves the pending attempt as it is.
            val redirect = result.redirect
            if (redirect.substringBefore('?') != attempt.redirectUri || '#' in redirect) return@withLock false
            fun decode(value: String) = URLDecoder.decode(value, "UTF-8")
            val params = URI(redirect).rawQuery?.split('&')?.groupBy(
                { decode(it.substringBefore('=')) }, { decode(it.substringAfter('=', "")) },
            ) ?: return@withLock false
            if (params["state"] != listOf(attempt.state)) return@withLock false
            clearAttempt()
            require("error" !in params)
            val code = params.getValue("code").single()
            require(code.isNotBlank())
            val answer = api.exchange(code, attempt.verifier)
            val expires = api.verify(answer.idToken, answer.sub)
            val previous = saved?.account()
            val next = Credentials(answer.sub, answer.email, answer.name, answer.refreshToken, answer.idToken, expires)
            save(next)
            val event = when {
                previous == null -> AccountEvent.SignedIn(next.account())
                previous.subject != next.sub -> AccountEvent.AccountChanged(next.account(), previous)
                else -> null
            }
            event?.let { listeners.forEach { listener -> listener(it) } }
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: AccountException) {
            throw failure
        } catch (_: IOException) {
            throw AccountException(AccountProblem.NETWORK)
        } catch (_: Exception) {
            throw AccountException(AccountProblem.SIGN_IN_FAILED)
        }
    }

    private suspend fun save(next: Credentials) {
        storage { sessions.save(Json.encodeToString(next)) }
        saved = next
        mutable.value = AccountState.SignedIn(next.account())
    }

    override suspend fun idToken(subject: String, refused: String?): String? = lock.withLock {
        val old = saved?.takeIf { it.sub == subject } ?: return@withLock null
        if (old.idToken != refused && old.expires - clock.millis() > 60_000) return@withLock old.idToken
        try {
            val token = api.refresh(old.refreshToken)
            if (token == null) {
                storage { sessions.clear() }
                saved = null
                mutable.value = AccountState.Expired
                listeners.forEach { it(AccountEvent.Expired(old.account())) }
            } else {
                save(Credentials(subject, old.email, old.name, old.refreshToken, token, api.verify(token, subject)))
            }
            token
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            throw AccountRefreshException()
        }
    }

    override suspend fun signOut() = lock.withLock {
        val previous = saved
        try {
            clearAttempt()
        } finally {
            storage { sessions.clear() }
            saved = null
            mutable.value = AccountState.SignedOut
            if (previous != null) {
                listeners.forEach { it(AccountEvent.SignedOut(previous.account())) }
                try {
                    api.revoke(previous.refreshToken)
                } catch (_: Exception) {
                    // Local sign-out is complete even when the pool is unreachable.
                }
            }
        }
    }
}
