package io.grimoire.app.data.libraryupdate

import io.grimoire.app.data.local.dao.CatalogBook
import io.grimoire.app.data.local.entity.NovelEntity
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class ChapterNotice(val id: Long, val novelId: Long, val locked: Boolean)

/** Hidden books can contribute counts, never a title or a book deep link. */
internal data class UpdateAlert(val readable: Int, val locked: Int, val publicBook: NovelEntity?)

internal fun CatalogBook.updateAlert(newReadable: Int, newLocked: Int): UpdateAlert? {
    val readable = if (novel.notifyOnNewChapters) newReadable else 0
    val locked = if (novel.notifyOnNewLockedChapters) newLocked else 0
    if (!novel.favorite || (readable == 0 && locked == 0)) return null
    return UpdateAlert(readable, locked, novel.takeUnless { hidden })
}

/**
 * The first line is the last consecutively claimed Updates id. Extra lines hold
 * ids already claimed beyond a gap when a manual retry interleaved two books.
 * On interruption the next worker resumes here, even for books now complete.
 */
internal class PendingNews(private val file: File) {
    suspend fun begin(latest: Long): Long = withContext(Dispatchers.IO) {
        if (file.exists()) file.useLines { it.first().toLong() } else latest.also { save(it) }
    }

    suspend fun deliver(rows: List<ChapterNotice>, notify: suspend (Long, Int, Int) -> Unit) {
        val claimed = withContext(Dispatchers.IO) { file.readLines().drop(1).mapTo(mutableSetOf(), String::toLong) }
        var next = 0
        for ((novel, news) in rows.filterNot { it.id in claimed }.groupBy { it.novelId }) {
            // Claim before posting, but never advance the cursor past another book's unsent rows.
            news.mapTo(claimed) { it.id }
            while (next < rows.size && claimed.remove(rows[next].id)) next++
            withContext(Dispatchers.IO) { save(rows[next - 1].id, claimed) }
            val locked = news.count { it.locked }
            notify(novel, news.size - locked, locked)
        }
        withContext(Dispatchers.IO) { file.delete() }
    }

    private fun save(id: Long, claimed: Set<Long> = emptySet()) {
        val next = File(file.parentFile, file.name + ".tmp")
        next.outputStream().use {
            it.write((listOf(id) + claimed).joinToString("\n").toByteArray())
            it.fd.sync()
        }
        Files.move(next.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }
}
