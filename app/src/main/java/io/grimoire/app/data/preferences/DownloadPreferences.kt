package io.grimoire.app.data.preferences

import io.grimoire.app.data.download.DownloadProblem
import io.grimoire.app.data.download.decodeDownloadProblems
import io.grimoire.app.data.download.encodeDownloadProblems
import javax.inject.Inject
import javax.inject.Singleton

internal const val DOWNLOAD_PROBLEMS_KEY = "download_problems"

@Singleton
class DownloadPreferences @Inject constructor(store: PreferenceStore) {
    val paused = store.getBoolean("downloads_paused", false)
    val concurrency = store.getInt("download_concurrency", 1)

    /** Not a setting: why chapters failed, by chapter id. Stays out of backups, whose ids differ. */
    val problems = store.getObject<Map<Long, DownloadProblem>>(
        DOWNLOAD_PROBLEMS_KEY, emptyMap(), ::encodeDownloadProblems, ::decodeDownloadProblems,
    )
}
