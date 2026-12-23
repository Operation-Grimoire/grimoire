package io.grimoire.app.data.backup

import androidx.annotation.StringRes
import io.grimoire.app.R
import java.io.IOException

/** Why a backup or restore failed, in terms a reader can act on. The exception itself goes to the log only. */
enum class BackupError(@StringRes val messageRes: Int) {
    FOLDER_UNAVAILABLE(R.string.backup_folder_inaccessible),
    WRITE_FAILED(R.string.backup_create_file_failed),
    BACKUP_FAILED(R.string.backup_failed),
    READ_FAILED(R.string.backup_read_file_failed),
    NEWER_VERSION(R.string.backup_newer_version),
    RESTORE_FAILED(R.string.restore_failed),
    ;

    companion object {
        fun ofBackup(cause: Throwable): BackupError = when (cause) {
            // The folder's permission was revoked, or it was moved or deleted.
            is SecurityException, is IllegalArgumentException -> FOLDER_UNAVAILABLE
            is IOException -> WRITE_FAILED
            else -> BACKUP_FAILED
        }

        /**
         * Reads the error [BackupWorker] stored. Older versions stored a sentence or an
         * exception's message, which must not reach the screen.
         */
        fun ofStored(stored: String): BackupError = entries.firstOrNull { it.name == stored }
            ?: if (stored == LEGACY_NO_FOLDER) FOLDER_UNAVAILABLE else BACKUP_FAILED

        private const val LEGACY_NO_FOLDER = "No backup folder selected"
    }
}
