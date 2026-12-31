package io.grimoire.app.data.backup

import android.Manifest
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import io.grimoire.app.GrimoireApp
import io.grimoire.app.MainActivity
import io.grimoire.app.R
import io.grimoire.app.ui.ROUTE_SETTINGS_BACKUP
import io.grimoire.app.util.AppLocale
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import io.grimoire.app.data.preferences.BackupPreferences
import kotlinx.coroutines.flow.first

internal fun incompleteNotice(keptComplete: Boolean) =
    if (keptComplete) R.string.backup_incomplete_with_complete else R.string.backup_incomplete_notice

@HiltWorker
class BackupWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted params: WorkerParameters,
    private val backupManager: BackupManager,
    private val backupPreferences: BackupPreferences,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val folderUriString = backupPreferences.backupFolderUri.changes().first()
        val uri = folderUriString.takeIf { it.isNotBlank() }?.let { Uri.parse(it) }
        val result = if (uri == null) BackupResult.Failure(BackupError.FOLDER_UNAVAILABLE, false)
            else backupManager.backupTo(uri, automatic = true)
        val failure = result as? BackupResult.Failure
        val notify = failure != null &&
            failure.needsNotice(runAttemptCount, backupPreferences.notifiedFailure.changes().first()) &&
            notifyResult(failure.error)
        try {
            if (result is BackupResult.Success) {
                val message = if (result.omitted == 0) "" else
                    INCOMPLETE + result.omitted + if (result.hasReview) ":review" else ""
                val notice = if (result.keptComplete) "$message:complete" else message
                if (message.isEmpty()) {
                    applicationContext.getSystemService(NotificationManager::class.java).cancel(NOTICE_ID)
                    backupPreferences.notifiedFailure.set("")
                } else if (backupPreferences.notifiedFailure.changes().first() != notice &&
                    notifyResult(incomplete = message, keptComplete = result.keptComplete)) {
                    backupPreferences.notifiedFailure.set(notice)
                }
                backupPreferences.lastAutoBackupAt.set(System.currentTimeMillis().toString())
                backupPreferences.lastAutoBackupFile.set(result.fileName)
                backupPreferences.lastAutoBackupSuccess.set(true)
                // The reader can change folders or delete a file before opening Settings.
                backupPreferences.lastAutoBackupMessage.set(message)
            } else if (failure != null) {
                if (notify) backupPreferences.notifiedFailure.set(failure.error.name)
                backupPreferences.lastAutoBackupAt.set(System.currentTimeMillis().toString())
                backupPreferences.lastAutoBackupSuccess.set(false)
                backupPreferences.lastAutoBackupMessage.set(failure.error.name)
            }
        } catch (io: java.io.IOException) {
            // A full device can also reject the history write. Keep the actual backup's retry policy.
            android.util.Log.w("BackupWorker", "Could not record the backup result", io)
        }
        return when {
            failure == null -> Result.success()
            shouldRetryBackup(failure.retryable, runAttemptCount) -> Result.retry()
            else -> Result.failure()
        }
    }

    private fun notifyResult(error: BackupError? = null, incomplete: String = "", keptComplete: Boolean = false): Boolean {
        val context = AppLocale.wrap(applicationContext)
        val manager = context.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return false
        if (!manager.areNotificationsEnabled() ||
            manager.getNotificationChannel(GrimoireApp.BACKUP_CHANNEL_ID)?.importance == NotificationManager.IMPORTANCE_NONE
        ) return false
        val intent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(MainActivity.EXTRA_NAV_TARGET, ROUTE_SETTINGS_BACKUP)
        val open = PendingIntent.getActivity(context, NOTICE_ID, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val message = if (error != null) context.getString(error.messageRes)
            else context.resources.incompleteSummary(incomplete, keptComplete) ?: return false
        val notification = NotificationCompat.Builder(context, GrimoireApp.BACKUP_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle(context.getString(R.string.onboarding_notifications_benefit_backups_title))
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setContentIntent(open)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .build()
        return try {
            manager.notify(NOTICE_ID, notification)
            true
        } catch (_: SecurityException) {
            false
        }
    }

    companion object {
        private const val NOTICE_ID = 1201
        const val UNIQUE_PERIODIC_NAME = "grimoire-auto-backup"
    }
}
