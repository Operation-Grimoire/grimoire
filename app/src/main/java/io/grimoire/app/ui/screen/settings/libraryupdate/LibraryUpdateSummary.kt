package io.grimoire.app.ui.screen.settings.libraryupdate

import io.grimoire.app.data.libraryupdate.UpdateFailure

/** The result of a finished library update, read from the compact English line the worker stores. */
internal sealed interface LibraryUpdateSummary {
    data class Counts(val newChapters: Int, val warnings: Int, val errors: Int) : LibraryUpdateSummary

    /** Anything else. The stored text may be an exception, so only its [cause] is kept. */
    data class Other(val cause: LibraryUpdateFailure) : LibraryUpdateSummary
}

internal enum class LibraryUpdateFailure { OFFLINE, TIMED_OUT, UNKNOWN }

/** Reads lines from this version, [UpdateFailure] codes, and lines from older versions. */
internal fun parseLibraryUpdateSummary(summary: String): LibraryUpdateSummary {
    if (LIBRARY_UPDATE.containsMatchIn(summary)) {
        fun count(noun: String) = Regex("""(\d+) $noun""").find(summary)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        return LibraryUpdateSummary.Counts(
            newChapters = count("new chapter"),
            warnings = count("warning"),
            errors = count("error"),
        )
    }
    return LibraryUpdateSummary.Other(
        when {
            OFFLINE_MARKERS.any { it in summary } -> LibraryUpdateFailure.OFFLINE
            TIMEOUT_MARKERS.any { summary.contains(it, ignoreCase = true) } -> LibraryUpdateFailure.TIMED_OUT
            else -> LibraryUpdateFailure.UNKNOWN
        },
    )
}

private val LIBRARY_UPDATE = Regex("""^Checked \d+ novels?\b""")
private val OFFLINE_MARKERS =
    listOf(UpdateFailure.NO_CONNECTION.code, "UnknownHostException", "ConnectException", "NoRouteToHostException")
private val TIMEOUT_MARKERS = listOf(UpdateFailure.NOT_RESPONDING.code, "Timeout", "timed out")
