package io.grimoire.reading.sync

/**
 * The sync service over HTTP, as version [API_VERSION] of its API defines it.
 *
 * [endpoint] is the service's address: HTTPS, or plain HTTP to this device itself,
 * so that the token never crosses a network in the clear. [token] gives the bearer
 * token for each request, or null when nobody is signed in. [transport] is the
 * platform's HTTP client.
 *
 * When constructed from a [SyncSession] or via [withRefresh], a request that fails
 * with [RemoteFailure.SIGNED_OUT] requests one forced token refresh and retries once.
 */
class HttpSyncRemote private constructor(
    private val http: SyncHttpClient,
) : SyncRemote {
    constructor(
        endpoint: String,
        token: suspend () -> String?,
        transport: SyncTransport,
    ) : this(SyncHttpClient(endpoint, { _ -> token() }, transport, canRefresh = false))

    constructor(
        session: SyncSession,
        transport: SyncTransport,
    ) : this(SyncHttpClient(session.endpoint, session::idToken, transport, canRefresh = true))

    override suspend fun register(deviceId: String, device: SyncDevice) {
        http.call("PUT", "/v1/devices/${SyncHttpClient.percent(deviceId)}", registrationJson(device))
    }

    override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>): PushResponse =
        push(deviceId, clientToken, edits, null)

    override suspend fun push(
        deviceId: String,
        clientToken: String,
        edits: List<StampedEdit>,
        hiddenLock: StampedHiddenLock?,
    ): PushResponse = push(deviceId, clientToken, edits, hiddenLock, cursor = null, chapterMarks = null)

    override suspend fun push(
        deviceId: String,
        clientToken: String,
        edits: List<StampedEdit>,
        hiddenLock: StampedHiddenLock?,
        cursor: String?,
        chapterMarks: ChapterMarks?,
    ): PushResponse = http.read(
        http.call("POST", "/v1/sync/push", pushJson(deviceId, clientToken, edits, hiddenLock, cursor, chapterMarks)),
        ::readPush,
    )

    override suspend fun pull(deviceId: String, cursor: String?, limit: Int): PullResponse =
        pull(deviceId, cursor, limit, blocks = false)

    override suspend fun pull(deviceId: String, cursor: String?, limit: Int, blocks: Boolean): PullResponse {
        val query = buildString {
            append("deviceId=").append(SyncHttpClient.percent(deviceId))
            if (cursor != null) append("&cursor=").append(SyncHttpClient.percent(cursor))
            append("&maxResults=").append(limit.coerceIn(1, MAX_PAGE))
            if (blocks) append("&blocks=true")
        }
        return http.read(http.call("GET", "/v1/sync/changes?$query"), ::readPull)
    }

    companion object {
        /** The version of the service's API this class speaks, sent with every request. */
        const val API_VERSION = SyncHttpClient.API_VERSION

        /** The most records the service returns in one pull. */
        private const val MAX_PAGE = 500

        /**
         * Creates an [HttpSyncRemote] whose [token] callback supports 1-shot forced
         * refresh on [RemoteFailure.SIGNED_OUT].
         */
        fun withRefresh(
            endpoint: String,
            token: suspend (forceRefresh: Boolean) -> String?,
            transport: SyncTransport,
        ): HttpSyncRemote = HttpSyncRemote(SyncHttpClient(endpoint, token, transport, canRefresh = true))
    }
}
