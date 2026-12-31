package io.grimoire.app.ui.screen.browse

import android.content.Context
import androidx.annotation.StringRes
import io.grimoire.app.R
import java.io.EOFException
import java.io.InterruptedIOException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.UnknownHostException
import java.util.concurrent.TimeoutException
import javax.net.ssl.SSLException

/**
 * Maps a failed catalog load (source, NovelUpdates, search) to a message a
 * reader can act on. Callers log the exception; its class name and message are
 * never shown.
 */
@StringRes
internal fun loadErrorMessageRes(error: Throwable): Int {
    val causes = generateSequence(error) { it.cause }.take(MAX_CAUSES).toList()
    return when {
        causes.any { it is UnknownHostException || it is NoRouteToHostException } -> R.string.load_error_offline
        causes.any { it is InterruptedIOException || it is TimeoutException } -> R.string.load_error_timeout
        causes.any { it is SocketException || it is SSLException || it is EOFException } ->
            R.string.load_error_connection
        else -> R.string.load_error_generic
    }
}

/** [loadErrorMessageRes] resolved against an already localized [Context]. */
internal fun Context.loadErrorMessage(error: Throwable): String = getString(loadErrorMessageRes(error))

/** As [loadErrorMessage], beside a chapter list that is here: offline needs no more than that word. */
internal fun Context.listLoadErrorMessage(error: Throwable): String {
    val res = loadErrorMessageRes(error)
    return getString(if (res == R.string.load_error_offline) R.string.load_error_offline_short else res)
}

/** As [loadErrorMessage], under a book's chapter list: offline, what needs the connection is the list. */
internal fun Context.chaptersErrorMessage(error: Throwable): String {
    val res = loadErrorMessageRes(error)
    return getString(if (res == R.string.load_error_offline) R.string.novel_chapters_offline else res)
}

/**
 * Whether a failed load of a book is said at the top of its page. A page that already shows the
 * book says it quietly where the chapter list is. The website check a list is waiting behind stays
 * at the top, where its button is seen.
 */
internal fun failsAboveBook(showsBook: Boolean, needsWebsiteCheck: Boolean, hasList: Boolean): Boolean =
    !showsBook || needsWebsiteCheck && hasList

private const val MAX_CAUSES = 32
