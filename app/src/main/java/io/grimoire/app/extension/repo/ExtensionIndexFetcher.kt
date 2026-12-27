package io.grimoire.app.extension.repo

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import io.grimoire.app.di.GitHubAuthorized
import io.grimoire.app.data.local.entity.RepoEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

class IndexAuthRequiredException(message: String, val statusCode: Int) : RuntimeException(message)

/**
 * Thrown when GitHub answers a 403 because the request budget is exhausted.
 * Unauthenticated REST API callers get 60 requests/hour shared across API
 * index fetches, icon loads and APK downloads. Public direct downloads avoid
 * that REST API budget.
 * Connecting a GitHub account lifts the ceiling to 5,000/hour.
 */
class GitHubRateLimitException(message: String) : RuntimeException(message)

@Singleton
class ExtensionIndexFetcher internal constructor(
    directory: () -> File,
    private val client: OkHttpClient,
) {
    internal constructor(cacheDir: File, client: OkHttpClient) : this({ cacheDir }, client)

    @Inject constructor(
        @ApplicationContext context: Context,
        @GitHubAuthorized client: OkHttpClient,
    ) : this({ File(context.cacheDir, "ext_index") }, client)

    private val revisions = kotlinx.coroutines.flow.MutableStateFlow(emptyMap<String, Long>())
    internal val changes: kotlinx.coroutines.flow.StateFlow<Map<String, Long>> = revisions
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private val cacheDir by lazy(directory)

    // A custom address with the same String.hashCode must never populate the official package list.
    private fun cacheFile(indexUrl: String) =
        if (localAddresses.official(indexUrl, ExtensionRepository.DEFAULT_REPO_INDEX_URL)) {
            File(cacheDir, "official.json")
        } else {
            val key = java.security.MessageDigest.getInstance("SHA-256").digest(indexUrl.toByteArray()).toHexString()
            File(cacheDir, "$key.json")
        }

    fun loadCached(indexUrl: String): List<RemoteExtension>? = runCatching {
        val file = cacheFile(indexUrl)
        if (!file.exists()) return null
        json.decodeFromString<List<RemoteExtension>>(file.readText())
    }.getOrNull()

    /** Empty if disabled or absent, null when enabled but the official listing is not yet known. */
    internal fun cachedOfficialPackages(repos: List<RepoEntity>): Set<String>? {
        val address = ExtensionRepository.DEFAULT_REPO_INDEX_URL
        if (repos.none { it.enabled && localAddresses.official(it.indexUrl, address) }) return emptySet()
        return loadCached(address)?.mapTo(mutableSetOf()) { it.pkg }
    }

    suspend fun fetch(indexUrl: String): Result<List<RemoteExtension>> = fetch(indexUrl, cache = true) {}

    /** Review does not enroll a repository or replace the listing used by other screens. */
    internal suspend fun fetch(indexUrl: String, cache: Boolean, checkCurrent: () -> Unit): Result<List<RemoteExtension>> =
        withContext(Dispatchers.IO) {
            val builtIn = ExtensionRepository.DEFAULT_REPO_INDEX_URL
            val address = if (localAddresses.official(indexUrl, builtIn)) builtIn else indexUrl
            repositoryRequest(address) {
                // Public releases work directly without spending REST API quota.
                // Private release downloads may ignore Bearer auth and return
                // 401/404, so only those responses trigger the API fallback.
                val list = try {
                    checkCurrent()
                    fetchDirect(address)
                } catch (e: IndexAuthRequiredException) {
                    val asset = GitHubReleaseAsset.parse(address) ?: throw e
                    fetchViaGitHubApi(asset, checkCurrent)
                }
                checkCurrent()
                if (cache) remember(indexUrl, list)
                list
            }
        }

    @Synchronized
    internal fun rememberReviewed(url: String, expected: Long, list: List<RemoteExtension>): Long? {
        if ((revisions.value[url] ?: 0L) != expected) return null
        remember(url, list)
        return revisions.value[url] ?: 0L
    }

    @Synchronized
    internal fun remember(indexUrl: String, list: List<RemoteExtension>) {
        if (loadCached(indexUrl) == list) return
        cacheDir.mkdirs()
        cacheFile(indexUrl).writeText(json.encodeToString(ListSerializer(RemoteExtension.serializer()), list))
        val key = localAddresses.target(indexUrl) ?: indexUrl
        revisions.value = revisions.value + (key to ((revisions.value[key] ?: 0L) + 1))
    }

    private suspend fun fetchDirect(indexUrl: String): List<RemoteExtension> {
        val request = Request.Builder().url(indexUrl).build()
        return client.newCall(request).executeCancellable { response ->
            checkSuccess(response)
            json.decodeFromString(response.body!!.string())
        }
    }

    /**
     * GitHub serves private-repo release assets reliably through its REST
     * API. Walks two API hops:
     *  1. `/repos/{owner}/{repo}/releases/tags/{tag}` to enumerate the
     *     release's assets (id + name for each).
     *  2. `/repos/{owner}/{repo}/releases/assets/{id}` with
     *     `Accept: application/octet-stream` to download the index.
     *
     * While we have the assets list in hand we also rewrite every browser-
     * style download URL inside the index (APK url + iconUrl) to its
     * api.github.com asset URL. Downstream consumers — Coil for icons, the
     * APK installer, the cache — then transparently hit endpoints that
     * actually accept Bearer auth on private repos.
     */
    private suspend fun fetchViaGitHubApi(asset: GitHubReleaseAsset, checkCurrent: () -> Unit): List<RemoteExtension> {
        checkCurrent()
        val release = fetchRelease(asset)
        val indexAsset = release.assets.firstOrNull { it.name == asset.name }
            ?: throw IndexAuthRequiredException(
                "Missing release asset.",
                statusCode = 404,
            )
        checkCurrent()
        val indexBody = downloadAsset(asset, indexAsset.id)
        val raw: List<RemoteExtension> = json.decodeFromString(indexBody)
        val byName = release.assets.associateBy { it.name }
        return raw.map { it.rewriteGitHubUrls(asset, byName) }
    }

    private suspend fun fetchRelease(asset: GitHubReleaseAsset): GitHubRelease {
        val req = Request.Builder()
            .url(asset.releaseByTagUrl())
            .header("Accept", "application/vnd.github+json")
            .build()
        return client.newCall(req).executeCancellable { resp ->
            checkSuccess(resp)
            json.decodeFromString(resp.body!!.string())
        }
    }

    private suspend fun downloadAsset(asset: GitHubReleaseAsset, assetId: Long): String {
        val req = Request.Builder()
            .url(asset.assetDownloadUrl(assetId))
            .header("Accept", "application/octet-stream")
            .build()
        return client.newCall(req).executeCancellable { resp ->
            checkSuccess(resp)
            resp.body!!.string()
        }
    }

    private fun RemoteExtension.rewriteGitHubUrls(
        source: GitHubReleaseAsset,
        assetsByName: Map<String, GitHubAsset>,
    ): RemoteExtension = copy(
        url = rewriteAssetUrl(url, source, assetsByName) ?: url,
        iconUrl = iconUrl?.let { rewriteAssetUrl(it, source, assetsByName) ?: it },
    )

    private fun rewriteAssetUrl(
        url: String,
        source: GitHubReleaseAsset,
        assetsByName: Map<String, GitHubAsset>,
    ): String? {
        val parsed = GitHubReleaseAsset.parse(url) ?: return null
        // Only rewrite within the same release we just fetched; an
        // index.json that points at a different repo's release stays
        // untouched.
        if (parsed.owner != source.owner || parsed.repo != source.repo || parsed.tag != source.tag) {
            return null
        }
        val match = assetsByName[parsed.name] ?: return null
        return source.assetDownloadUrl(match.id)
    }

    private fun checkSuccess(response: Response) {
        if (response.isSuccessful) return
        val host = response.request.url.host
        val isGitHub = host == "github.com" || host == "api.github.com"
        if (isGitHub && response.code == 403 && response.isRateLimited()) {
            throw GitHubRateLimitException("GitHub rate limit reached.")
        }
        if (isGitHub && (response.code == 401 || response.code == 404)) {
            throw IndexAuthRequiredException(
                "HTTP ${response.code} from $host",
                statusCode = response.code,
            )
        }
        throw RepositoryHttpFailure(response.code)
    }

    /**
     * A 403 from GitHub means rate limiting when the remaining-requests header
     * is exhausted (primary limit) or a secondary-limit Retry-After is present.
     */
    private fun Response.isRateLimited(): Boolean =
        header("X-RateLimit-Remaining") == "0" || header("Retry-After") != null

    @Serializable
    private data class GitHubRelease(val assets: List<GitHubAsset> = emptyList())

    @Serializable
    private data class GitHubAsset(val id: Long, val name: String)
}
