package io.grimoire.app.auth.account

import io.grimoire.reading.sync.SyncSession
import io.grimoire.reading.sync.SyncSessionProvider

/**
 * The signed-in account as the sync runner takes it: a [SyncSession] at the account's
 * cell ([AccountCells]), or at the default API while that is not known yet, whose
 * `idToken` is the account's current Cognito ID token. Null when nobody is signed in
 * (also after the session expired). Reads no token and makes no request to name the
 * account: the runner asks before every token.
 */
class AccountSessions(private val identity: AccountIdentity, private val cells: AccountCells) : SyncSessionProvider {
    constructor(identity: AccountIdentity, endpoint: String) : this(identity, AccountCells.fixed(endpoint))

    /** The session last handed out. The same account at the same cell gets the same one, which remembers its last token. */
    @Volatile private var latest: AccountSession? = null

    override suspend fun current(): SyncSession? {
        val account = (identity.current() as? AccountState.SignedIn)?.account ?: return null
        val cell = cells.stored(account.subject)
        val endpoint = cell?.apiUrl ?: cells.defaultApiUrl
        latest?.takeIf { it.account == account && it.endpoint == endpoint && it.wsUrl == cell?.wsUrl }?.let { return it }
        return AccountSession(account, endpoint, identity, cell?.wsUrl).also { latest = it }
    }

    /** A session of the signed-in [account] at the default API, where `GET /v1/bootstrap` is asked. */
    internal fun atDefault(account: AccountInfo): SyncSession = AccountSession(account, cells.defaultApiUrl, identity)
}

/**
 * One account's session. The identity refreshes near expiry, and after a refusal
 * when asked to. A forced refresh hands out a token only when it
 * differs from the one this session gave last, which the service just refused. When
 * it is the same, null tells the service client that no fresh token exists, and the
 * sync halts as signed out instead of sending the refused token again.
 */
internal class AccountSession(
    val account: AccountInfo,
    override val endpoint: String,
    private val identity: AccountIdentity,
    override val wsUrl: String? = null,
) : SyncSession {
    override val accountId: String get() = account.subject
    override val email: String? get() = account.email
    override val displayName: String? get() = account.displayName

    @Volatile private var last: String? = null

    override suspend fun idToken(forceRefresh: Boolean): String? {
        // A forced refresh replaces the token this session gave last, which the service refused.
        val token = identity.idToken(account.subject, refused = if (forceRefresh) last else null) ?: return null
        // A token of whoever is signed in now; the runner checks the account before it asks.
        if (forceRefresh && token == last) return null
        last = token
        return token
    }

    override fun toString() = "AccountSession(account=${account.subject}, endpoint=$endpoint, wsUrl=$wsUrl)"
}
