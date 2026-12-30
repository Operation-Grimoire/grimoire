package io.grimoire.app.ui.screen.updates

import io.grimoire.app.data.libraryupdate.UpdateProblem
import io.grimoire.app.data.libraryupdate.updateProblemFor
import io.grimoire.app.data.local.dao.SourceUpdateIssue
import io.grimoire.app.data.local.entity.UpdateIssueEntity

/** What can be known about a source, which may not be installed. */
internal data class SourceDetails(
    val packageName: String,
    val name: String,
    val baseUrl: String? = null,
    val installed: Boolean = false,
)

/** What helps against the problems of one source. */
internal sealed interface SourceFix {
    data object Install : SourceFix
    data class OpenWebsite(val url: String, val novelId: Long) : SourceFix
    data object Retry : SourceFix
}

internal data class NovelProblem(val issue: UpdateIssueEntity, val problem: UpdateProblem)

/** The novels of one source that have a problem. */
internal data class SourceProblems(
    val sourceId: Long,
    /** Null for a source that is not installed and that no repository lists. */
    val source: SourceDetails?,
    val novels: List<NovelProblem>,
) {
    val fix: SourceFix = when {
        // Once it is installed, its novels only have to be updated again.
        source?.installed != true && novels.any { it.problem == UpdateProblem.SOURCE_MISSING } -> SourceFix.Install
        else -> novels.firstNotNullOfOrNull { novel ->
            novel.takeIf { it.problem == UpdateProblem.BLOCKED }
                ?.let { issueWebUrl(it.issue.novelUrl, source?.baseUrl) }
                ?.let { SourceFix.OpenWebsite(it, novel.issue.novelId) }
        } ?: SourceFix.Retry
    }

    /** The problem all novels have, to be said once, or null if they differ. */
    val sharedProblem: UpdateProblem? = novels.map { it.problem }.distinct().singleOrNull()

    val novelIds: List<Long> get() = novels.map { it.issue.novelId }

    /** Which package to open [novel] with, or null when its source can't be named. */
    fun packageFor(novel: NovelProblem): String? =
        novel.issue.sourcePackage.ifEmpty { source?.packageName }
}

/**
 * Groups problems by source. Sources that only the user can fix come first, then by name, and
 * novels go by title, so nothing changes place while problems are retried.
 */
internal fun groupBySource(
    issues: List<SourceUpdateIssue>,
    sources: Map<Long, SourceDetails>,
): List<SourceProblems> = issues.groupBy { it.sourceId }
    .map { (id, rows) ->
        SourceProblems(
            sourceId = id,
            source = sources[id],
            novels = rows.map { NovelProblem(it.issue, updateProblemFor(it.issue.message)) }
                .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.issue.novelTitle }),
        )
    }
    .sortedWith(
        compareBy<SourceProblems> { it.fix == SourceFix.Retry }
            .thenBy(String.CASE_INSENSITIVE_ORDER) { it.source?.name.orEmpty() }
            .thenBy { it.sourceId },
    )

/** The stored URL is relative for most extensions, so without [sourceBaseUrl] there may be no address. */
internal fun issueWebUrl(novelUrl: String, sourceBaseUrl: String?): String? {
    fun String.isWeb() = startsWith("http://") || startsWith("https://")
    return if (novelUrl.isWeb()) novelUrl else sourceBaseUrl?.plus(novelUrl)?.takeIf { it.isWeb() }
}
