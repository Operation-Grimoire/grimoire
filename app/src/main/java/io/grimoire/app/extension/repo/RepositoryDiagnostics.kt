package io.grimoire.app.extension.repo

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.Response
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.IOException

/** Exceptions from networking, redirects and JSON parsing can include addresses and response bodies.
 * Reconstruct known failures without their cause or suppressed exceptions before leaving the client.
 */
internal inline fun <T> repositoryRequest(address: String, request: () -> T): Result<T> = try {
    Result.success(request())
} catch (cancel: CancellationException) {
    throw cancel
} catch (error: Exception) {
    val host = address.toHttpUrlOrNull()?.host ?: "repository"
    val safe = when (error) {
        is IndexAuthRequiredException -> IndexAuthRequiredException("HTTP ${error.statusCode} from $host", error.statusCode)
        is GitHubRateLimitException -> GitHubRateLimitException("GitHub rate limit reached.")
        is HashMismatchException -> HashMismatchException(error.expected, error.actual)
        is ApkTooLargeException -> ApkTooLargeException(error.maxBytes)
        is RepositoryHttpFailure -> RepositoryHttpFailure(error.code)
        else -> IOException("Repository request failed for $host")
    }
    Result.failure(safe)
}

internal class RepositoryHttpFailure(val code: Int) : IOException("HTTP $code")

/** Keep the socket cancellable until the consumer has read and closed the entire response. */
internal suspend fun <T> Call.executeCancellable(consume: suspend (Response) -> T): T = coroutineScope {
    val watcher = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
        try {
            awaitCancellation()
        } finally {
            this@executeCancellable.cancel()
        }
    }
    try {
        ensureActive()
        execute().use { consume(it) }
    } finally {
        watcher.cancel()
    }
}
