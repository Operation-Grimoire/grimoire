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
 * The Updates log is append-only apart from user deletions. While a worker owns the
 * library run, keep just its last claimed log id. A first run starts after old news.
 * On interruption the next worker resumes here, even for books now complete.
 */
internal class PendingNews(private val file: File) {
    suspend fun begin(latest: Long): Long = withContext(Dispatchers.IO) {
        if (file.exists()) file.readText().toLong() else latest.also { save(it) }
    }

    suspend fun deliver(rows: List<ChapterNotice>, notify: suspend (Long, Int, Int) -> Unit) {
        var i = 0
        while (i < rows.size) {
            // Each novel's feed insert was one transaction, so its ids are consecutive.
            val start = i
            val novel = rows[i].novelId
            var locked = 0
            while (i < rows.size && rows[i].novelId == novel) {
                if (rows[i++].locked) locked++
            }
            // Android cannot post in a database transaction. Claim first, so that
            // a process killed just after posting can never alert a second time.
            withContext(Dispatchers.IO) { save(rows[i - 1].id) }
            notify(novel, i - start - locked, locked)
        }
        withContext(Dispatchers.IO) { file.delete() }
    }

    private fun save(id: Long) {
        val next = File(file.parentFile, file.name + ".tmp")
        next.outputStream().use {
            it.write(id.toString().toByteArray())
            it.fd.sync()
        }
        Files.move(next.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }
}
