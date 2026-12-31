package io.grimoire.app.data.backup

internal const val AUTOMATIC_BACKUP_REGISTRY_PREFIX = "backup_owned_auto_uris:"
internal const val AUTOMATIC_BACKUP_RETENTION = 7
private const val MAX_BACKUP_ATTEMPTS = 3
private val automaticBackupName = Regex(
    "grimoire_(incomplete_[1-9][0-9]*_)?auto_backup_\\d{4}-\\d{2}-\\d{2}_\\d{6}_\\d{3}_" +
        "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.json\\.gz(?:\\.gz|\\.gzip)?"
)

internal fun shouldRetryBackup(retryable: Boolean, runAttemptCount: Int): Boolean =
    retryable && runAttemptCount < MAX_BACKUP_ATTEMPTS - 1

internal fun BackupResult.Failure.needsNotice(attempt: Int, notified: String): Boolean =
    !shouldRetryBackup(retryable, attempt) && notified != error.name

internal data class AutomaticBackupFile(val uri: String, val name: String) {
    // The optional count precedes the date and must not affect which backup is newest.
    val incomplete = automaticBackupName.matchEntire(name)?.let { it.groups[1] != null }
    val order get() = name.substringAfter("auto_backup_")
}

internal fun hasCompleteBackup(files: List<AutomaticBackupFile>, completeUris: Set<String>, currentUri: String) =
    files.any { it.uri != currentUri && it.uri in completeUris && it.incomplete == false }

internal fun automaticBackupsToDelete(
    files: List<AutomaticBackupFile>,
    createdUris: Set<String>,
    currentUri: String,
    incomplete: Boolean = false,
): List<String> {
    val owned = files.distinctBy { it.uri }.filter {
        it.uri in createdUris && it.incomplete == incomplete
    }
    // Never prune unless this listing includes the backup that just succeeded.
    if (owned.none { it.uri == currentUri }) return emptyList()
    return owned.filter { it.uri != currentUri }.sortedByDescending { it.order }
        .drop(AUTOMATIC_BACKUP_RETENTION - 1).map { it.uri }
}

internal fun confirmOmissions(automatic: Boolean, confirmed: Int, omitted: Int) =
    !automatic && omitted > 0 && omitted != confirmed

/** Incomplete snapshots never enter the complete backup rotation. */
internal fun backupName(full: String, omitted: Int) = if (omitted == 0) full
    else full.replaceFirst("grimoire_", "grimoire_incomplete_${omitted}_")

internal const val INCOMPLETE = "incomplete:"
