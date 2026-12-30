package io.grimoire.app.data.download

import io.grimoire.app.data.libraryupdate.UpdateFailure
import io.grimoire.app.data.libraryupdate.updateFailureFor
import io.grimoire.app.data.local.dao.ChapterDao
import io.grimoire.app.data.preferences.DownloadPreferences
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/** Why a chapter could not be downloaded, in terms the user can act on. Names are stored. */
enum class DownloadProblem { SOURCE_MISSING, NO_CONNECTION, BLOCKED, NOT_RESPONDING, UNREADABLE, SHARED_LINK }

/** The extension of the chapter's source is not installed. */
internal class SourceNotInstalledException : Exception("Source not available")

internal fun downloadProblemFor(error: Throwable): DownloadProblem = when {
    error is SourceNotInstalledException -> DownloadProblem.SOURCE_MISSING
    else -> when (updateFailureFor(error)) {
        UpdateFailure.NO_CONNECTION -> DownloadProblem.NO_CONNECTION
        UpdateFailure.BLOCKED -> DownloadProblem.BLOCKED
        UpdateFailure.NOT_RESPONDING -> DownloadProblem.NOT_RESPONDING
        UpdateFailure.UNREADABLE -> DownloadProblem.UNREADABLE
    }
}

internal const val MAX_DOWNLOAD_PROBLEMS = 200

/** "12:BLOCKED,15:UNREADABLE", keeping at most the newest [MAX_DOWNLOAD_PROBLEMS] entries. */
internal fun encodeDownloadProblems(problems: Map<Long, DownloadProblem>): String {
    val kept = if (problems.size > MAX_DOWNLOAD_PROBLEMS) {
        problems.entries.toList().takeLast(MAX_DOWNLOAD_PROBLEMS)
    } else {
        problems.entries
    }
    return kept.joinToString(",") { (chapter, problem) -> "$chapter:${problem.name}" }
}

internal fun decodeDownloadProblems(stored: String): Map<Long, DownloadProblem> = buildMap {
    for (entry in stored.split(',')) {
        val chapter = entry.substringBefore(':').toLongOrNull() ?: continue
        val name = entry.substringAfter(':')
        put(chapter, DownloadProblem.entries.firstOrNull { it.name == name } ?: continue)
    }
}

/**
 * Remembers why chapters failed. The database only says that they did, so a chapter that failed
 * in an older version has no entry.
 */
@Singleton
class DownloadProblems @Inject constructor(
    private val preferences: DownloadPreferences,
    private val chapterDao: ChapterDao,
) {
    private val writes = Mutex()

    /** By chapter id. May name chapters that did not stay failed. */
    val byChapter: Flow<Map<Long, DownloadProblem>> = combine(
        preferences.problems.changes(), chapterDao.failedWithSharedLinks(),
    ) { saved, shared -> saved + shared.associateWith { DownloadProblem.SHARED_LINK } }

    suspend fun record(chapterId: Long, error: Throwable) = writes.withLock {
        val failed = chapterDao.getFailedDownloadIds().toSet()
        val known = preferences.problems.changes().first().filterKeys { it in failed }
        preferences.problems.set((known - chapterId) + (chapterId to downloadProblemFor(error)))
    }
}
