package io.grimoire.app.data.backup

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.net.Uri
import dagger.Lazy
import android.system.Os
import android.system.OsConstants
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import dagger.hilt.android.qualifiers.ApplicationContext
import io.grimoire.app.data.download.storageFull
import io.grimoire.app.data.local.MIGRATION_44_45
import io.grimoire.app.data.sync.SupportSyncSql
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking

internal fun recoveryFile(context: Context) = File(context.noBackupFilesDir, "grimoire-before-upgrade.json.gz")
internal fun rawRecovery(context: Context) = File(context.noBackupFilesDir, "grimoire-before-upgrade.zip")

private fun File.syncParent() {
    val directory = Os.open(parent, OsConstants.O_RDONLY, 0)
    try {
        Os.fsync(directory)
    } finally {
        Os.close(directory)
    }
}

internal class RecoveryMigration(
    private val target: () -> File,
    private val snapshot: (SupportSQLiteDatabase) -> RecoverySnapshot,
    private val step: (RecoveryStep) -> Unit = {},
    private val rawReady: () -> Boolean = { false },
    private val copyFailed: (Throwable) -> Unit = {},
) : Migration(44, 45) {
    override fun migrate(db: SupportSQLiteDatabase) {
        // SQLiteOpenHelper already owns the upgrade transaction. Do not open another connection.
        check(db.inTransaction())
        if (!rawReady()) {
            try {
                val file = target()
                writeRecovery(snapshot(db), file, step)
                file.syncParent()
            } catch (failure: Throwable) {
                if (failure is Exception || failure is OutOfMemoryError) copyFailed(failure)
                throw failure
            }
        }
        MIGRATION_44_45.migrate(db)
        step(RecoveryStep.MIGRATED)
    }
}

private fun Throwable.damaged() = generateSequence(this) { it.cause }.take(32).any { it is SQLiteDatabaseCorruptException }

/** An unavailable database is not evidence of damage. Let the caller retry the check. */
internal fun integrityOk(check: () -> String): Boolean = try {
    check() == "ok"
} catch (failure: Exception) {
    if (!failure.damaged()) throw failure
    false
}

private fun reportFailure(phase: String, failure: Throwable) {
    // Exceptions can contain a book title, a whole query or private settings.
    Log.w("LibraryUpgrade", "$phase: " + generateSequence(failure) { it.cause }.take(8)
        .joinToString(" / ") { it.javaClass.simpleName })
}

// This empty marker commits with the restored rows. A reset always starts with a new
// database. Until the external restore marker is cleared, a restart must retry settings only.
internal fun SupportSQLiteDatabase.markLibraryRestored() {
    execSQL("CREATE TABLE recovered_library (done INTEGER)")
}

internal fun SupportSQLiteDatabase.libraryRestored(): Boolean =
    query("SELECT 1 FROM sqlite_master WHERE type='table' AND name='recovered_library'").use { it.moveToFirst() }

@Singleton
class LibraryUpgrade @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settings: DataStore<Preferences>,
    private val backups: Lazy<BackupManager>,
) {
    enum class Status { READY, PREPARING, FAILED, SPACE, DAMAGED, RAW, RESTORE, RESTORE_FAILED, SETTINGS_FAILED, RETRY_SETTINGS }

    private val status = MutableStateFlow(Status.READY)
    val state = status.asStateFlow()
    private val retries = Channel<Unit>(Channel.CONFLATED)
    private var needsRaw = false
    private var rawReady = false
    @Volatile private var corrupt = false
    private val damage by lazy { DamagedLibrary(context.noBackupFilesDir) { it.syncParent() } }

    private fun rememberDamage() {
        corrupt = true
        runCatching { damage.mark() }.onFailure { reportFailure("Marker", it) }
    }

    private fun readable(database: File): Boolean = integrityOk {
        SQLiteDatabase.openDatabase(database.path, null, SQLiteDatabase.OPEN_READONLY,
            { throw SQLiteDatabaseCorruptException() }).use { db ->
            db.rawQuery("PRAGMA integrity_check(1)", null).use {
                check(it.moveToFirst())
                requireNotNull(it.getString(0))
            }
        }
    }

    internal fun reset(useBackup: Boolean) {
        if (!status.compareAndSet(Status.DAMAGED, Status.PREPARING)) return
        try {
            damage.requestReset(useBackup)
        } catch (failure: Exception) {
            reportFailure("Reset", failure)
            if (!damage.resetting) {
                status.value = Status.DAMAGED
                throw failure
            }
        }
        retries.trySend(Unit)
    }

    private val restoreLock = Mutex()
    private var pending: PendingBackupSettings? = null

    internal fun retryRestore() {
        if (!status.compareAndSet(Status.SETTINGS_FAILED, Status.RETRY_SETTINGS)) {
            status.compareAndSet(Status.RESTORE_FAILED, Status.RESTORE)
        }
    }

    // A recreated activity can enter here while its predecessor is still finishing.
    internal suspend fun restore(
        library: suspend () -> RestoreResult = { backups.get().restoreFrom(Uri.fromFile(recoveryFile(context)), recovery = true) },
        settingsOnly: suspend (PendingBackupSettings?) -> Boolean = { backups.get().retryRecoverySettings(it) },
    ) = withContext(Dispatchers.IO + NonCancellable) {
        restoreLock.withLock {
            val settings = status.value == Status.RETRY_SETTINGS
            if (!settings && status.value != Status.RESTORE) return@withLock
            var applied = settings
            try {
                if (settings) {
                    if (settingsOnly(pending)) finishRestore() else status.value = Status.SETTINGS_FAILED
                } else {
                    val result = library()
                    if (result is RestoreResult.Success) {
                        applied = true
                        pending = result.pendingSettings
                        if (pending == null) finishRestore() else status.value = Status.SETTINGS_FAILED
                    } else status.value = Status.RESTORE_FAILED
                }
            } catch (failure: Throwable) {
                if (failure !is Exception && failure !is OutOfMemoryError) throw failure
                reportFailure("Restore", failure)
                status.value = if (applied) Status.SETTINGS_FAILED else Status.RESTORE_FAILED
            }
        }
    }

    internal fun finishRestore() {
        damage.restored()
        pending = null
        status.value = Status.READY
    }

    private var spaceRetried = false
    var spaceNeeded = 0L
        private set

    fun retry() {
        if (status.compareAndSet(Status.RAW, Status.READY)) return
        if (status.compareAndSet(Status.FAILED, Status.PREPARING) ||
            status.compareAndSet(Status.SPACE, Status.PREPARING)) retries.trySend(Unit)
    }

    internal val migration = RecoveryMigration(
        target = {
            status.value = Status.PREPARING
            recoveryFile(context)
        },
        snapshot = { db ->
            val app = context.packageManager.getPackageInfo(context.packageName, 0)
            @Suppress("DEPRECATION")
            RecoverySnapshot(SupportSyncSql(db), runBlocking { settings.dumpPreferences() },
                app.versionCode, app.versionName.orEmpty()) { Log.w("LibraryUpgrade", it) }
        },
        rawReady = { rawReady },
        copyFailed = { failure ->
            reportFailure("Backup", failure)
            needsRaw = !failure.storageFull() && !failure.damaged() && !corrupt
        },
    )

    private fun protectedConfiguration(config: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper.Configuration {
        val delegate = config.callback
        val callback = object : SupportSQLiteOpenHelper.Callback(delegate.version) {
            override fun onCorruption(db: SupportSQLiteDatabase) {
                // The framework's default handler deletes the database before retrying.
                rememberDamage()
                throw SQLiteDatabaseCorruptException()
            }
            override fun onConfigure(db: SupportSQLiteDatabase) {
                if (corrupt) throw SQLiteDatabaseCorruptException()
                delegate.onConfigure(db)
            }
            override fun onCreate(db: SupportSQLiteDatabase) = delegate.onCreate(db)
            override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {
                if (needsRaw) error("Database copy required")
                delegate.onUpgrade(db, oldVersion, newVersion)
            }
            override fun onDowngrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) =
                delegate.onDowngrade(db, oldVersion, newVersion)
            override fun onOpen(db: SupportSQLiteDatabase) = delegate.onOpen(db)
        }
        return SupportSQLiteOpenHelper.Configuration.builder(config.context).name(config.name)
            .noBackupDirectory(config.useNoBackupDirectory).allowDataLossOnRecovery(false).callback(callback).build()
    }

    private fun waitOrRetry(failure: Throwable, database: File) {
        if (failure !is Exception && failure !is OutOfMemoryError) throw failure
        reportFailure("Library", failure)
        val full = failure.storageFull()
        if (full && !spaceRetried) {
            spaceRetried = true
            // Neither book files nor downloaded illustrations are disposable.
            for (dir in listOf(context.filesDir.resolve("image_cache"), context.cacheDir.resolve("ext_index"),
                context.cacheDir.resolve("updates"))) runCatching { dir.deleteRecursively() }
            return
        }
        if (full) {
            spaceNeeded = spaceForUpgrade(database, needsRaw, context.filesDir.usableSpace)
        }
        status.value = when {
            corrupt && !damage.resetting -> Status.DAMAGED
            full -> Status.SPACE
            else -> Status.FAILED
        }
        runBlocking { retries.receive() }
        spaceRetried = false
    }

    /** One opener. A failed copy has rolled back and closed before a raw copy can start. */
    internal fun beforeFirstUse(delegate: SupportSQLiteOpenHelper.Factory) =
        SupportSQLiteOpenHelper.Factory { configuration ->
            val database = context.getDatabasePath(requireNotNull(configuration.name))
            val helper = delegate.create(protectedConfiguration(configuration))
            object : SupportSQLiteOpenHelper by helper {
                @Volatile private var opened = false

                private fun open(): SupportSQLiteDatabase {
                    if (opened) return helper.writableDatabase
                    synchronized(this) {
                        if (opened) return helper.writableDatabase
                        var checkMarker = damage.marked && !damage.resetting
                        while (true) {
                            if (checkMarker) {
                                status.value = Status.PREPARING
                                corrupt = false
                                try {
                                    corrupt = !readable(database)
                                    checkMarker = false
                                } catch (failure: Throwable) {
                                    waitOrRetry(failure, database)
                                    continue
                                }
                            }
                            if (damage.resetting) {
                                try {
                                    damage.finishReset(database)
                                    corrupt = false
                                    rawReady = false
                                    needsRaw = false
                                } catch (failure: Throwable) {
                                    waitOrRetry(failure, database)
                                    continue
                                }
                            }
                            if (corrupt) {
                                reportFailure("Damaged library", SQLiteDatabaseCorruptException())
                                status.value = Status.DAMAGED
                                runBlocking { retries.receive() }
                                continue
                            }
                            if (needsRaw) {
                                try {
                                    status.value = Status.PREPARING
                                    val raw = rawRecovery(context)
                                    keepDatabase(database, raw)
                                    raw.syncParent()
                                    rawReady = true
                                    needsRaw = false
                                } catch (failure: Throwable) {
                                    waitOrRetry(failure, database)
                                    continue
                                }
                            }
                            try {
                                val db = helper.writableDatabase
                                if (damage.marked) damage.repaired()
                                opened = true
                                status.value = when {
                                    damage.restoring && db.libraryRestored() -> Status.SETTINGS_FAILED
                                    damage.restoring -> Status.RESTORE
                                    rawReady -> Status.RAW
                                    else -> Status.READY
                                }
                                return db
                            } catch (failure: Throwable) {
                                if (failure !is Exception && failure !is OutOfMemoryError) throw failure
                                helper.close()
                                if (failure.damaged()) rememberDamage()
                                if (corrupt || needsRaw) continue
                                waitOrRetry(failure, database)
                            }
                        }
                    }
                }

                override val writableDatabase get() = open()
                override val readableDatabase get() = if (opened) helper.readableDatabase else open()
            }
        }
}
