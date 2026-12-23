package io.grimoire.app.ui.screen.tasks

import io.grimoire.app.data.libraryupdate.UpdateFailure

/** The result of a finished task, read from the compact English line the background workers store. */
internal sealed interface TaskSummary {
    data class Downloads(val downloaded: Int, val failed: Int) : TaskSummary
    data class LibraryUpdate(val newChapters: Int, val warnings: Int, val errors: Int) : TaskSummary

    /** Anything else. The stored text may be an exception, so only its [cause] is kept. */
    data class Other(val cause: TaskFailure) : TaskSummary
}

internal enum class TaskFailure { OFFLINE, TIMED_OUT, UNKNOWN }

/** Reads lines from this version, [UpdateFailure] codes, and lines from older versions. */
internal fun parseTaskSummary(summary: String): TaskSummary {
    DOWNLOADS.matchEntire(summary)?.let { match ->
        return TaskSummary.Downloads(
            downloaded = match.groupValues[1].toIntOrNull() ?: 0,
            failed = match.groupValues[2].toIntOrNull() ?: 0,
        )
    }
    if (LIBRARY_UPDATE.containsMatchIn(summary)) {
        fun count(noun: String) = Regex("""(\d+) $noun""").find(summary)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        return TaskSummary.LibraryUpdate(
            newChapters = count("new chapter"),
            warnings = count("warning"),
            errors = count("error"),
        )
    }
    return TaskSummary.Other(
        when {
            OFFLINE_MARKERS.any { it in summary } -> TaskFailure.OFFLINE
            TIMEOUT_MARKERS.any { summary.contains(it, ignoreCase = true) } -> TaskFailure.TIMED_OUT
            else -> TaskFailure.UNKNOWN
        },
    )
}

private val DOWNLOADS = Regex("""(\d+) chapters? downloaded(?:(?: · |, )(\d+) failed)?""")
private val LIBRARY_UPDATE = Regex("""^Checked \d+ novels?\b""")
private val OFFLINE_MARKERS =
    listOf(UpdateFailure.NO_CONNECTION.code, "UnknownHostException", "ConnectException", "NoRouteToHostException")
private val TIMEOUT_MARKERS = listOf(UpdateFailure.NOT_RESPONDING.code, "Timeout", "timed out")
