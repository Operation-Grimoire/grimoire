package io.grimoire.app.data.backup

import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

// Only while the opener is stopped and all connections are closed. A committed transaction
// can still be in the WAL. SQLite rebuilds its shared-memory index on the next open.
private fun databaseFiles(database: File): List<File> {
    check(database.isFile && database.length() > 0)
    return listOf(database, File(database.path + "-wal"), File(database.path + "-journal")).filter { it.isFile }
}

internal fun writeDatabaseZip(database: File, destination: OutputStream) {
    ZipOutputStream(destination.buffered()).use { archive ->
        for (source in databaseFiles(database)) {
            archive.putNextEntry(ZipEntry(source.name))
            source.inputStream().use { check(it.copyTo(archive) == source.length()) }
            archive.closeEntry()
        }
        archive.finish()
        archive.flush()
        if (destination is FileOutputStream) destination.fd.sync()
    }
}

internal fun keepDatabase(database: File, file: File) {
    val temp = File(file.path + ".tmp")
    try {
        temp.outputStream().use { writeDatabaseZip(database, it) }
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        fun java.io.InputStream.hash() = use {
            while (true) {
                val bytes = read(buffer)
                if (bytes < 0) break
                digest.update(buffer, 0, bytes)
            }
            digest.digest()
        }
        ZipFile(temp).use { archive ->
            val files = databaseFiles(database)
            check(files.size == archive.size())
            for (source in files) {
                val entry = checkNotNull(archive.getEntry(source.name))
                check(source.length() == entry.size)
                check(source.inputStream().hash().contentEquals(archive.getInputStream(entry).hash()))
            }
        }
        Files.move(temp.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
    } finally {
        temp.delete()
    }
}
