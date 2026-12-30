package io.grimoire.app.data.libraryupdate

import io.grimoire.api.network.CloudflareException
import io.grimoire.app.data.download.storageFull
import io.grimoire.app.data.source.TruncatedChapterListException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.IOException

internal sealed interface SourceSyncOutcome {
    data object Success : SourceSyncOutcome
    data class Failure(val reason: UpdateFailure) : SourceSyncOutcome
    data object Skipped : SourceSyncOutcome
}

/** Older versions stored this for every novel skipped with its source. Reads as "The source isn't responding". */
internal const val ISSUE_SOURCE_PAUSED = "Source not available"

/**
 * What is stored for a novel skipped because its source kept failing: what the source last failed
 * with, so all its novels name the same reason and one that warns at once does so for each.
 */
internal fun skippedNovelIssue(lastFailure: UpdateFailure?): String = lastFailure?.code ?: ISSUE_SOURCE_PAUSED

/** One novel at a time per source; a failing source is paused for the rest of this run. */
internal class SourceSyncGate(private val failureLimit: Int = 3) {
    private val semaphore = Semaphore(1)
    private var consecutiveFailures = 0

    /** Final once [run] has returned null. */
    @Volatile
    var lastFailure: UpdateFailure? = null
        private set

    suspend fun <T> run(outcome: (T) -> SourceSyncOutcome, block: suspend () -> T): T? =
        semaphore.withPermit {
            if (consecutiveFailures >= failureLimit) return@withPermit null
            val result = block()
            when (val end = outcome(result)) {
                SourceSyncOutcome.Success -> consecutiveFailures = 0
                is SourceSyncOutcome.Failure -> {
                    consecutiveFailures++
                    lastFailure = end.reason
                }
                SourceSyncOutcome.Skipped -> Unit
            }
            result
        }
}

// Extensions report HTTP failures as messages; the API has no typed HTTP exception.
private val httpStatus = Regex("""\bHTTP\s+([1-5]\d{2})\b""", RegexOption.IGNORE_CASE)

internal fun httpStatusIn(message: String): Int? =
    httpStatus.find(message)?.groupValues?.get(1)?.toIntOrNull()

internal fun isRetryableSourceFailure(error: Throwable): Boolean {
    val causes = generateSequence(error) { it.cause }.take(8).toList()
    if (error.storageFull() || causes.any { it is CancellationException || it is CloudflareException }) return false
    val status = causes.firstNotNullOfOrNull { httpStatusIn(it.message.orEmpty()) }
    return if (status != null) {
        status == 408 || status == 429 || status >= 500
    } else {
        causes.any { it is IOException || it is TruncatedChapterListException }
    }
}

internal suspend fun <T> retrySourceCall(
    retryDelayMillis: Long = 2_000L,
    block: suspend () -> T,
): T {
    var attempt = 1
    while (true) {
        try {
            return block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (attempt >= 3 || !isRetryableSourceFailure(e)) throw e
            delay(retryDelayMillis * attempt)
            attempt++
        }
    }
}
