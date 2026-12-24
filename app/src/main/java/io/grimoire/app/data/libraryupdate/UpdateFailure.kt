package io.grimoire.app.data.libraryupdate

import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * Why a novel could not be refreshed, in the terms the user can act on. [code] is what an
 * update issue stores, so no exception name or raw message ever reaches the screen; the raw
 * error goes to the log only.
 */
internal enum class UpdateFailure(val code: String) {
    NO_CONNECTION("NoConnection"),

    /** The website wants a browser check. The code keeps the prefix older rows used. */
    BLOCKED("Cloudflare"),
    NOT_RESPONDING("NotResponding"),
    UNREADABLE("Unreadable"),
}

internal const val ISSUE_SOURCE_MISSING = "Source not installed — skipped"

/** Older versions stored this when a source left out the title or cover. */
internal const val ISSUE_INCOMPLETE_DATA = "Source returned incomplete data — kept the previous title/cover"

/** Stored when a burst of chapters is kept out of Updates. */
internal const val ISSUE_MANY_CHAPTERS = "Many chapters appeared at once"

/** Older versions stored the same warning as "N chapters appeared at once — …". */
internal fun isManyChaptersIssue(message: String): Boolean =
    message.contains("chapters appeared at once")

internal fun updateFailureFor(error: Throwable): UpdateFailure {
    val causes = generateSequence(error) { it.cause }.take(8).toList()
    return when {
        causes.any { it::class.java.simpleName.startsWith("Cloudflare") } -> UpdateFailure.BLOCKED
        causes.any {
            it is UnknownHostException || it is NoRouteToHostException ||
                (it is ConnectException && it !is SocketTimeoutException)
        } -> UpdateFailure.NO_CONNECTION
        else -> {
            val status = causes.firstNotNullOfOrNull { httpStatusIn(it.message.orEmpty()) }
            when {
                status != null -> failureForStatus(status)
                causes.any { it is IOException } -> UpdateFailure.NOT_RESPONDING
                else -> UpdateFailure.UNREADABLE
            }
        }
    }
}

/**
 * Reads a stored error back: either a [UpdateFailure.code] or, in rows written by older
 * versions, "<ExceptionName>: <raw message>".
 */
internal fun updateFailureFromStored(message: String): UpdateFailure {
    UpdateFailure.entries.firstOrNull { it.code == message }?.let { return it }
    val name = message.substringBefore(':')
    return when {
        name.startsWith("Cloudflare") -> UpdateFailure.BLOCKED
        name in setOf("UnknownHostException", "ConnectException", "NoRouteToHostException") ->
            UpdateFailure.NO_CONNECTION
        httpStatusIn(message) != null -> failureForStatus(httpStatusIn(message)!!)
        name.startsWith("SocketTimeout") || name.startsWith("Timeout") || name.startsWith("SSL") ||
            name in setOf("IOException", "InterruptedIOException", "SocketException", "EOFException", "StreamResetException") ->
            UpdateFailure.NOT_RESPONDING
        else -> UpdateFailure.UNREADABLE
    }
}

private fun failureForStatus(status: Int): UpdateFailure =
    if (status == 408 || status == 429 || status >= 500) UpdateFailure.NOT_RESPONDING
    else UpdateFailure.UNREADABLE
