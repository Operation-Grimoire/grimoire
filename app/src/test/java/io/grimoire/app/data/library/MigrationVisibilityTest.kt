package io.grimoire.app.data.library

import androidx.room.InvalidationTracker
import androidx.room.RoomDatabase
import io.grimoire.app.data.local.AppDatabase
import io.grimoire.app.data.local.dao.CategoryDao
import io.grimoire.app.data.local.dao.NovelDao
import io.grimoire.app.data.local.entity.CategoryEntity
import io.grimoire.app.data.local.entity.NovelEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Both pages of a migration close themselves when [LibraryAccess.watch] turns false. */
class MigrationVisibilityTest {
    private var book = NovelEntity(id = 1, title = "Book", url = "/book", sourceId = 7, favorite = true)
    private var shelves = emptyList<CategoryEntity>()
    private val unlocked = MutableStateFlow(false)
    private val access = LibraryAccess(Tables(), unlocked)

    private fun visible() = runBlocking { access.watch(setOf(book.id)).first() }

    @Test fun `a public book stays visible after its migration took it out of the library`() {
        assertTrue(visible())
        // The last write of NovelMigrator.migrate.
        book = book.copy(favorite = false)
        assertTrue("The migration page closes itself on success", visible())
        assertFalse(runBlocking { access.watch(setOf(book.id), requireFavorite = true).first() })
    }

    @Test fun `a book on a hidden shelf is not visible while locked`() {
        shelves = listOf(CategoryEntity(id = 2, name = "Private", isHidden = true))
        book = book.copy(categoryId = 2)
        assertFalse(visible())
        unlocked.value = true
        assertTrue(visible())
    }

    /** Only what [LibraryAccess.watch] reads, without Android. */
    private inner class Tables : AppDatabase() {
        private val threads = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
        private val tracker = InvalidationTracker(this, "novels", "categories")

        init {
            RoomDatabase::class.java.getDeclaredField("coroutineScope").apply { isAccessible = true }
                .set(this, CoroutineScope(Dispatchers.Default))
            val connections = RoomDatabase::class.java.getDeclaredField("connectionManager").apply { isAccessible = true }
            val unsafe = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
            connections.set(this, unsafe.javaClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, connections.type))
            // Nothing is written through Room here, so its triggers are not needed.
            val barrier = RoomDatabase::class.java.getDeclaredField("closeBarrier").apply { isAccessible = true }.get(this)
            (barrier.javaClass.getDeclaredField("closeInitiated").apply { isAccessible = true }.get(barrier) as AtomicBoolean).set(true)
        }

        override val invalidationTracker get() = tracker
        override fun createInvalidationTracker() = tracker
        override val transactionExecutor: Executor get() = threads
        override fun inTransaction() = false
        @Deprecated("Room") override fun beginTransaction() = Unit
        @Deprecated("Room") override fun setTransactionSuccessful() = Unit
        @Deprecated("Room") override fun endTransaction() = Unit
        override fun clearAllTables() = Unit

        override fun novelDao(): NovelDao = only("getByIds") { listOf(book) }
        override fun categoryDao(): CategoryDao = only("getAllOnce") { shelves }

        private inline fun <reified T> only(name: String, crossinline rows: () -> Any): T =
            Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
                if (method.name == name) rows() else error("Not used here: ${method.name}")
            } as T

        override fun chapterProtectionDao() = error("Not used here")
        override fun readingStateStorageDao() = error("Not used here")
        override fun readingCheckpointStateDao() = error("Not used here")
        override fun chapterDownloadStateDao() = error("Not used here")
        override fun chapterDao() = error("Not used here")
        override fun repoDao() = error("Not used here")
        override fun libraryUpdateDao() = error("Not used here")
        override fun updateIssueDao() = error("Not used here")
        override fun nuBookmarkDao() = error("Not used here")
        override fun readingHistoryDao() = error("Not used here")
        override fun browsingHistoryDao() = error("Not used here")
        override fun readingPlaceDao() = error("Not used here")
        override fun sourceChapterDao() = error("Not used here")
    }
}
