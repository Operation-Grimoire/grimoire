package io.grimoire.reading.sync

/**
 * [AccountRemote] over HTTP, sharing endpoint validation, headers, 1-shot forced
 * token refresh, and error mapping with [HttpSyncRemote].
 */
class HttpAccountRemote private constructor(
    private val http: SyncHttpClient,
) : AccountRemote {
    constructor(
        endpoint: String,
        token: suspend (forceRefresh: Boolean) -> String?,
        transport: SyncTransport,
    ) : this(SyncHttpClient(endpoint, token, transport, canRefresh = true))

    constructor(
        session: SyncSession,
        transport: SyncTransport,
    ) : this(SyncHttpClient(session.endpoint, session::idToken, transport, canRefresh = true))

    override suspend fun getAccount(): AccountSummary =
        http.read(http.call("GET", "/v1/account"), ::readAccountSummary)

    override suspend fun listDevices(nextToken: String?, maxResults: Int): DeviceListPage {
        val query = buildString {
            append("maxResults=").append(maxResults.coerceIn(1, MAX_DEVICES_PAGE))
            if (nextToken != null) append("&nextToken=").append(SyncHttpClient.percent(nextToken))
        }
        return http.read(http.call("GET", "/v1/devices?$query"), ::readDeviceListPage)
    }

    override suspend fun listExtensions(nextToken: String?): AccountExtensions {
        val path = if (nextToken == null) "/v1/extensions"
        else "/v1/extensions?nextToken=${SyncHttpClient.percent(nextToken)}"
        return http.read(http.call("GET", path), ::readAccountExtensions)
    }

    /** Requests a page bounded by the total number of repositories and sources combined. */
    suspend fun listExtensions(nextToken: String? = null, maxResults: Int): AccountExtensions {
        require(maxResults > 0) { "The page size must be positive" }
        val query = buildString {
            append("maxResults=").append(maxResults)
            if (nextToken != null) append("&nextToken=").append(SyncHttpClient.percent(nextToken))
        }
        return http.read(http.call("GET", "/v1/extensions?$query"), ::readAccountExtensions)
    }

    override suspend fun deleteDevice(deviceId: String) {
        http.call("DELETE", "/v1/devices/${SyncHttpClient.percent(deviceId)}")
    }

    override suspend fun deleteAccount() {
        http.call("DELETE", "/v1/account")
    }

    companion object {
        /** The most devices the service returns in one page. */
        private const val MAX_DEVICES_PAGE = 100
    }
}
