package io.grimoire.reading.sync

/**
 * A signed-in sync session. Holds immutable session metadata populated from the
 * account's identity claims (Cognito ID token on Android and Desktop) and supplies
 * the bearer **ID token** sent to the sync service.
 */
interface SyncSession {
    /** Stable account subject (`sub`). */
    val accountId: String

    /**
     * Base URL of the sync service for this session: the `apiUrl` of the account's
     * [home-region cell][SyncBootstrap] once the client has it.
     */
    val endpoint: String

    /**
     * Base URL of the account's Sync Nudge WebSocket ([SyncBootstrap.wsUrl]), or null when
     * the client does not know it yet. Without one the client holds no socket and relies
     * on its pull cadence.
     */
    val wsUrl: String? get() = null

    val email: String? get() = null
    val displayName: String? get() = null

    /**
     * Returns the current Cognito **ID token** (not access token), or null when
     * nobody is signed in. When [forceRefresh] is true, asks the identity provider
     * for a fresh token before returning.
     */
    suspend fun idToken(forceRefresh: Boolean = false): String?
}

/** Creates an immutable [SyncSession] backed by [idToken]. */
fun SyncSession(
    accountId: String,
    endpoint: String,
    email: String? = null,
    displayName: String? = null,
    idToken: suspend (forceRefresh: Boolean) -> String?,
): SyncSession = object : SyncSession {
    override val accountId: String = accountId
    override val endpoint: String = endpoint
    override val email: String? = email
    override val displayName: String? = displayName
    override suspend fun idToken(forceRefresh: Boolean): String? = idToken(forceRefresh)
}

/** Provides the current signed-in [SyncSession], or null when signed out. */
fun interface SyncSessionProvider {
    suspend fun current(): SyncSession?
}
