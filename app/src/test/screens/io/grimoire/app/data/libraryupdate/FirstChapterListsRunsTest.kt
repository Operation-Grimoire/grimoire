package io.grimoire.app.data.libraryupdate

import android.content.Intent
import android.os.Looper
import android.os.PowerManager
import androidx.room.Room
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.source.Source
import io.grimoire.api.source.web.ChapterListSource
import io.grimoire.app.data.download.ChapterImageStore
import io.grimoire.app.data.local.AppDatabase
import io.grimoire.app.data.local.entity.CategoryEntity
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.preferences.HiddenCategoriesPreferences
import io.grimoire.app.data.preferences.LibraryUpdatePreferences
import io.grimoire.app.data.preferences.Preference
import io.grimoire.app.data.preferences.PreferenceStore
import io.grimoire.app.data.reading.ActiveReaderTracker
import io.grimoire.app.domain.auth.HiddenCategoriesAuthManager
import io.grimoire.app.extension.ExtensionInfo
import io.grimoire.app.extension.ExtensionManager
import io.grimoire.app.extension.LoadedExtension
import io.grimoire.app.testing.AndroidJvmTest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import java.lang.reflect.Proxy

/** When runs of the first chapter lists are asked for, and what a source that fails is spared. */
class FirstChapterListsRunsTest : AndroidJvmTest() {
    private class Value<T>(val name: String, val default: T, val value: MutableStateFlow<Any?>) : Preference<T> {
        override fun key() = name
        override fun defaultValue() = default
        @Suppress("UNCHECKED_CAST") override fun changes(): Flow<T> = value as Flow<T>
        override suspend fun set(value: T) { this.value.value = value }
    }

    private class Memory : PreferenceStore {
        private val all = HashMap<String, MutableStateFlow<Any?>>()
        private fun <T> value(key: String, default: T) = Value(key, default, all.getOrPut(key) { MutableStateFlow(default) })
        override fun getBoolean(key: String, defaultValue: Boolean, readErrorValue: Boolean) = value(key, defaultValue)
        override fun getInt(key: String, defaultValue: Int) = value(key, defaultValue)
        override fun getLong(key: String, defaultValue: Long) = value(key, defaultValue)
        override fun getString(key: String, defaultValue: String) = value(key, defaultValue)
        override fun <T> getObject(key: String, defaultValue: T, serialize: (T) -> String, deserialize: (String) -> T?) =
            value(key, defaultValue)
    }

    /** An instance with only the named fields set, for the large classes a run barely touches. */
    private inline fun <reified T> bare(vararg fields: Pair<String, Any?>): T {
        val unsafe = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val made = unsafe.javaClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, T::class.java) as T
        for ((name, value) in fields) T::class.java.getDeclaredField(name).apply { isAccessible = true }.set(made, value)
        return made
    }

    private class World(
        val db: AppDatabase,
        val preferences: LibraryUpdatePreferences,
        val scope: CoroutineScope,
        val asked: () -> Int,
        val lists: () -> FirstChapterLists,
    )

    /** [listed] is what the source answers with; a source that gives none shows a check page. */
    private fun world(books: Int, listed: List<Chapter>? = null, block: suspend World.() -> Unit) = runBlocking {
        runCatching { WorkManager.initialize(context, Configuration.Builder().build()) }
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        val preferences = LibraryUpdatePreferences(Memory())
        val auth = HiddenCategoriesAuthManager(
            HiddenCategoriesPreferences(Memory()), { error("no sync") }, Dispatchers.Default, java.util.Random(1),
        ) {}
        var asked = 0
        val kinds = arrayOf(Source::class.java, ChapterListSource::class.java)
        val source = Proxy.newProxyInstance(Source::class.java.classLoader, kinds) { _, method, args ->
            when (method.name) {
                "getNovelDetails" -> { asked++; if (listed == null) throw java.io.IOException("check page") else args[0] }
                "getChapterList" -> listed
                "getName", "toString" -> "Blocked"
                "hashCode" -> 1
                "equals" -> false
                else -> null
            }
        } as Source
        val extension = LoadedExtension(ExtensionInfo("test.blocked", "Blocked", "1", 1, "X", ""), source)
        val manager = bare<ExtensionManager>(
            "extensions" to MutableStateFlow(listOf(extension)), "initialScan" to CompletableDeferred(Unit),
        )
        val refresher = ChapterListRefresher(db, ChapterImageStore(context), ActiveReaderTracker(), { error("nothing is read aloud") })
        val updater = bare<LibraryUpdater>(
            "novelDao" to db.novelDao(), "extensionManager" to manager, "authManager" to auth, "chapterLists" to refresher,
        )
        val monitor = bare<LibraryUpdateMonitor>("progress" to MutableStateFlow<LibraryUpdateProgress?>(null))
        for (i in 1..books) {
            db.novelDao().upsert(NovelEntity(id = i.toLong(), sourceId = extension.id, url = "/n/$i", title = "N$i", favorite = true))
        }
        // Another book, with chapters: the one being read.
        db.novelDao().upsert(NovelEntity(id = 99, sourceId = extension.id, url = "/read", title = "Read", favorite = true))
        db.chapterDao().insertAll(listOf(ChapterEntity(id = 1, novelId = 99, url = "/c", name = "C")))
        val scope = CoroutineScope(Job() + Dispatchers.IO)
        try {
            World(db, preferences, scope, { asked }) {
                FirstChapterLists(context, db.novelDao(), manager, preferences, auth, updater, monitor)
            }.block()
        } finally {
            for (name in listOf(NOW, LATER)) WorkManager.getInstance(context).cancelUniqueWork(name).result.get()
            scope.cancel()
            db.close()
        }
    }

    private fun queued(name: String): List<WorkInfo> =
        WorkManager.getInstance(context).getWorkInfosForUniqueWork(name).get().filter { !it.state.isFinished }

    /** Waits for [name] to be queued, or gives it time not to be. */
    private suspend fun queued(name: String, expected: Boolean): List<WorkInfo> {
        repeat(20) {
            if (queued(name).isNotEmpty() == expected && (expected || it > 10)) return queued(name)
            delay(50)
        }
        return queued(name)
    }

    @Test fun aSourceThatFailedIsAskedOnceAlsoWhileReadingAndAfterARestart() = world(10) {
        val first = lists()
        first.start(scope)
        assertEquals(1, queued(NOW, true).size)
        first.run()
        assertEquals(1, asked())
        // The run is over; a later one waits for the rest to end.
        WorkManager.getInstance(context).cancelUniqueWork(NOW).result.get()
        assertEquals(1, queued(LATER, true).size)
        for (page in 1..20) db.chapterDao().setReadProgress(1, page / 100f)
        assertEquals(0, queued(NOW, false).size)

        val restarted = lists()
        restarted.start(scope)
        assertEquals(0, queued(NOW, false).size)
        restarted.run()
        assertEquals(1, asked())
    }

    @Test fun aFetchedListIsKeptAndNotAskedAgain() = world(1, listOf(Chapter(url = "/1/c", name = "C"))) {
        lists().run()
        assertEquals(1, db.chapterDao().getChaptersOnce(1).size)
        lists().run()
        assertEquals(1, asked())
    }

    @Test fun anEmptyListRestsTheSourceAndIsAskedAFewTimesOnly() = world(1, emptyList()) {
        lists().run()
        lists().run()
        assertEquals(1, asked())
        repeat(5) {
            preferences.firstListsResting.set("")
            lists().run()
        }
        assertEquals(3, asked())
    }

    @Test fun aHiddenBookIsNotFetchedWhileItsCategoryIsLocked() = world(1) {
        db.categoryDao().upsert(CategoryEntity(id = 7, name = "Hidden", isHidden = true))
        db.novelDao().upsert(db.novelDao().getById(1)!!.copy(categoryId = 7))
        lists().run()
        assertEquals(0, asked())
    }

    @Test fun aChoiceMadeWhileRunsAreHeldIsTheOneThatCounts() = world(3) {
        val power = context.getSystemService(PowerManager::class.java)
        fun saver(on: Boolean) {
            shadowOf(power).setIsPowerSaveMode(on)
            context.sendBroadcast(Intent(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED))
            shadowOf(Looper.getMainLooper()).idle()
        }
        lists().start(scope)
        assertEquals(1, queued(NOW, true).size)
        saver(true)
        delay(300)
        preferences.onlyOnWifi.set(true)
        preferences.requiresCharging.set(true)
        assertEquals(0, queued(NOW, false).size)
        saver(false)
        val constraints = queued(NOW, true).single().constraints
        assertEquals(androidx.work.NetworkType.UNMETERED, constraints.requiredNetworkType)
        assertEquals(true, constraints.requiresCharging())
    }

    private companion object {
        const val NOW = "grimoire-first-chapter-lists"
        const val LATER = "grimoire-first-chapter-lists-later"
    }
}
