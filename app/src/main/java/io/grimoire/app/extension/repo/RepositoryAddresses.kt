package io.grimoire.app.extension.repo

import io.grimoire.app.data.local.entity.RepoEntity
import io.grimoire.reading.sync.SyncRepoUrl
import io.grimoire.reading.sync.SyncRepoUrls

/** Compare in memory. Stored spellings and custom grants always keep their original address. */
internal object localAddresses {
    fun same(first: String, second: String): Boolean =
        first == second || identity(first)?.let { it == identity(second) } == true

    fun identity(url: String): String? = when (val parsed = SyncRepoUrls.classify(url)) {
        SyncRepoUrl.Official -> SyncRepoUrls.OFFICIAL_REPO_ID
        is SyncRepoUrl.Eligible -> parsed.repoId
        SyncRepoUrl.LocalOnly -> null
    }

    fun target(url: String): String? = when (val parsed = SyncRepoUrls.classify(url)) {
        SyncRepoUrl.Official -> ExtensionRepository.DEFAULT_REPO_INDEX_URL
        is SyncRepoUrl.Eligible -> parsed.normalizedUrl
        SyncRepoUrl.LocalOnly -> null
    }

    fun duplicate(rows: List<RepoEntity>, url: String, editing: Long? = null): Boolean =
        rows.any { it.id != editing && same(it.indexUrl, url) }

    fun official(url: String, builtIn: String) = url.trim() == builtIn || SyncRepoUrls.classify(url) == SyncRepoUrl.Official
}
