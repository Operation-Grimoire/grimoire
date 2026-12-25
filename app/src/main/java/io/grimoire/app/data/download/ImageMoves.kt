package io.grimoire.app.data.download

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest

/**
 * Illustrations are named by the address of their chapter, so they have to follow when a refresh
 * changes it. The database and the files cannot change in one step: [note] writes down what has to
 * follow before the database changes, and [finish] does it afterwards. When the app is closed in
 * between, the note is still there, and [finish] can do it later.
 */
internal class ImageMoves(private val images: File, private val notes: File) {
    /** Novels with a note. */
    fun novels(): List<Long> = notes.list().orEmpty().mapNotNull(String::toLongOrNull)

    /** [moves] is from old to new address. Only chapters that have illustrations are noted. */
    fun note(novelId: Long, moves: Map<String, String>) {
        val saved = File(images, novelId.toString()).list().orEmpty().toSet()
        if (saved.isEmpty()) return
        val pending = moves.filterKeys { it.sha256() in saved }
        if (pending.isEmpty()) return
        notes.mkdirs()
        writeImageAtomically(File(notes, novelId.toString())) { it.write(Json.encodeToString(pending).toByteArray()) }
    }

    /**
     * Does what was noted for a novel whose chapters have the addresses [current] now, and says how
     * many could not move. An address that is not there belongs to a refresh that was never saved.
     */
    fun finish(novelId: Long, current: Set<String>): Int {
        val note = File(notes, novelId.toString())
        if (!note.isFile) return 0
        val pending = runCatching { Json.decodeFromString<Map<String, String>>(note.readText()) }.getOrDefault(emptyMap())
        val failed = pending.count { (from, to) ->
            to in current && !moveImageFiles(chapterImages(images, novelId, from), chapterImages(images, novelId, to))
        }
        note.delete()
        return failed
    }
}

internal fun chapterImages(images: File, novelId: Long, chapterUrl: String) =
    File(File(images, novelId.toString()), chapterUrl.sha256())

internal fun String.sha256(): String =
    MessageDigest.getInstance("SHA-256")
        .digest(toByteArray())
        .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
