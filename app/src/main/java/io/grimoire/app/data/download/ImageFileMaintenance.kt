package io.grimoire.app.data.download

import java.io.File
import kotlinx.coroutines.CancellationException

/** Retain previous images on failed refetches; prune old indices after a complete pass. */
internal fun updateImageFiles(
    directory: File,
    indices: Set<Int>,
    required: Boolean = false,
    save: (Int, File) -> Unit,
) {
    directory.mkdirs()
    var complete = true
    for (index in indices) {
        try {
            save(index, File(directory, index.toString()))
        } catch (e: CancellationException) {
            throw e
        } catch (failure: Exception) {
            // A local book needs every illustration. A remote chapter can stream a missing one.
            if (required || failure.storageFull()) throw failure
            complete = false
        }
    }
    if (complete) {
        directory.listFiles().orEmpty().forEach { file ->
            if (file.isFile && file.name.toIntOrNull()?.let { it !in indices } == true) file.delete()
        }
    }
}

/**
 * Gives the images in [from] to [to], which keeps those of its own. What cannot be moved stays where
 * it is, and the answer is false.
 */
internal fun moveImageFiles(from: File, to: File): Boolean {
    if (!from.exists()) return true
    if (!to.exists()) return from.renameTo(to)
    if (!from.isDirectory || !to.isDirectory) return from.deleteRecursively()
    var moved = true
    for (file in from.listFiles().orEmpty()) moved = moveImageFiles(file, File(to, file.name)) && moved
    return moved && from.delete()
}

/** One instance per store/process; all writers prepare before creating temporary files. */
internal class ImageFileMaintenance(private val root: File) {
    private var prepared = false

    @Synchronized
    fun prepare() {
        if (prepared) return
        // No writer can have started staging in this process before prepare returns.
        root.listFiles().orEmpty().filter { it.isDirectory && it.name.startsWith("staging-") }
            .forEach { it.deleteRecursively() }
        root.walkTopDown().forEach { file ->
            if (file.isFile && file.isTemporaryImage()) file.delete()
        }
        prepared = true
    }

    fun usage(): ImageStoreUsage {
        prepare()
        var bytes = 0L
        var count = 0
        root.walkTopDown().onEnter { !it.name.startsWith("staging-") }.forEach { file ->
            if (file.isFile && !file.isTemporaryImage()) {
                bytes += file.length()
                count++
            }
        }
        return ImageStoreUsage(bytes, count)
    }
}

private fun File.isTemporaryImage(): Boolean = name.startsWith("image-") && name.endsWith(".part")

private val WEB_REVISION = Regex("revision-[0-9a-f]{64}")

/** Caller holds the list/content transaction and has excluded open and ambiguous chapters. */
internal fun pruneWebImages(chapter: File, current: String?, expected: String? = current): Boolean {
    if (current == null || current != expected || !chapter.isDirectory) return true
    val keep = "revision-" + current.sha256()
    val files = chapter.listFiles() ?: return false
    var complete = true
    for (file in files) {
        if (file.name == keep) continue
        val obsolete = if (file.isDirectory) WEB_REVISION.matches(file.name) else file.name.toIntOrNull() != null
        if (obsolete && !file.deleteRecursively()) complete = false
    }
    return complete
}
