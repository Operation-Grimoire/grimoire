package io.grimoire.app.data.backup

import java.io.File
import java.util.UUID

/** A crash after a bad read must bring the next launch back to recovery. */
internal class DamagedLibrary(private val directory: File, private val sync: (File) -> Unit) {
    private val pending = directory.resolve("library-damaged")
    private val restore = pending.resolve("restore")
    private val fresh = pending.resolve("fresh")
    private val restoreNext = directory.resolve("restore-library")
    val marked get() = pending.isDirectory
    val resetting get() = restore.exists() || fresh.exists()
    val restoring get() = restoreNext.exists()

    fun mark() {
        if (!marked) check(pending.mkdir() || marked)
        sync(pending)
    }

    fun repaired() {
        check(!resetting && (!marked || pending.delete()))
    }

    fun requestReset(useBackup: Boolean) {
        check(marked && !resetting)
        val action = if (useBackup) restore else fresh
        check(action.createNewFile())
        sync(action)
    }

    // A stopped opener owns these files. Each move can resume if the phone restarts.
    fun finishReset(database: File) {
        check(resetting)
        for (suffix in listOf("-wal", "-shm", "-journal", "")) {
            val source = File(database.path + suffix)
            val target = pending.resolve(source.name)
            if (source.exists()) {
                check(!target.exists() && source.renameTo(target))
                sync(target)
                sync(source)
            }
        }
        check(pending.resolve(database.name).length() > 0)
        if (restore.exists()) {
            check(restoring || restoreNext.createNewFile())
            sync(restoreNext)
        }
        val kept = directory.resolve("damaged-" + UUID.randomUUID())
        check(pending.renameTo(kept))
        sync(kept)
    }

    fun restored() {
        check(!restoring || restoreNext.delete())
    }
}

internal fun damagedCopies(directory: File): List<File> =
    directory.listFiles().orEmpty().filter { it.isDirectory && it.name.startsWith("damaged-") }.sortedBy { it.name }

internal fun spaceForUpgrade(database: File, raw: Boolean, available: Long): Long {
    val bytes = database.length() + File(database.path + "-wal").length()
    val mib = 1024L * 1024
    // A compressed backup excludes downloaded text. Leave room for the migration journal too.
    val estimate = if (raw) bytes else maxOf(mib, bytes / 50)
    return (estimate + 8 * mib - available).coerceAtLeast(mib)
}
