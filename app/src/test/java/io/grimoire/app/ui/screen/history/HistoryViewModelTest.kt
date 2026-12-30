package io.grimoire.app.ui.screen.history

import androidx.lifecycle.viewModelScope
import io.grimoire.app.data.local.dao.BROWSING_HISTORY_QUERY
import io.grimoire.app.data.local.dao.BrowsingHistoryDao
import io.grimoire.app.data.local.dao.NovelDao
import io.grimoire.app.data.local.dao.READING_HISTORY_QUERY
import io.grimoire.app.data.local.dao.ReadingHistoryDao
import io.grimoire.app.data.local.entity.BrowsingHistoryEntity
import io.grimoire.app.data.local.entity.ReadingHistoryEntity
import io.grimoire.app.data.preferences.HiddenCategoriesPreferences
import io.grimoire.app.data.preferences.Preference
import io.grimoire.app.data.preferences.PreferenceStore
import io.grimoire.app.data.reading.AndroidOpenedHistory
import io.grimoire.app.data.sync.LibraryDatabase
import io.grimoire.app.domain.auth.HiddenCategoriesAuthManager
import io.grimoire.app.ui.component.LogList
import io.grimoire.reading.sync.SyncSqlRow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Test
import java.lang.reflect.Proxy
import java.util.Random
import kotlin.coroutines.EmptyCoroutineContext

/** The History page on the app's own tables and queries, while hidden categories lock and unlock. */
@OptIn(ExperimentalCoroutinesApi::class)
class HistoryViewModelTest {
    private val db = LibraryDatabase()
    private val changes = MutableStateFlow(0)
    private val auth = HiddenCategoriesAuthManager(
        HiddenCategoriesPreferences(NoPreferences), { error("No sync here") }, EmptyCoroutineContext, Random(1),
    ) { throw it }

    private var holdQueries = false

    private fun <T> rows(query: String, excludeHidden: Boolean, read: (SyncSqlRow) -> T): Flow<List<T>> {
        if (holdQueries) return emptyFlow()
        val columns = query.replace("h.*", "h.id, h.novelUrl, h.novelTitle, h.openedAt, h.sourcePackage")
        return changes.map { db.sql.query(columns, listOf(if (excludeHidden) 1L else 0L), read) }
    }

    private fun erase(table: String) {
        db.sql.execute("DELETE FROM $table")
        changes.update { it + 1 }
    }

    private val reading = object : ReadingHistoryDao by unused() {
        override fun getAll(excludeHidden: Boolean) = rows(READING_HISTORY_QUERY, excludeHidden) {
            ReadingHistoryEntity(it.long(0)!!, it.text(4)!!, null, it.text(1)!!, it.text(2)!!, null, "/1", "Chapter", 1f, it.long(3)!!)
        }
        override suspend fun clearAll() = erase("reading_history")
    }
    private val browsing = object : BrowsingHistoryDao by unused() {
        override fun getAll(excludeHidden: Boolean) = rows(BROWSING_HISTORY_QUERY, excludeHidden) {
            BrowsingHistoryEntity(it.long(0)!!, it.text(4)!!, null, it.text(1)!!, it.text(2)!!, null, it.long(3)!!)
        }
        override suspend fun clearAll() = erase("browsing_history")
    }

    /** What each tab shows; null while it loads. */
    private class Page(val viewModel: HistoryViewModel) {
        val reading get() = viewModel.reading.value?.titles()
        val browsing get() = viewModel.browsing.value?.log?.titles()
    }

    private fun TestScope.show(page: Page): Job {
        val open = backgroundScope.launch {
            launch { page.viewModel.reading.collect {} }
            launch { page.viewModel.browsing.collect {} }
        }
        runCurrent()
        return open
    }

    private var clearedCount = 0

    private fun onPage(shown: Boolean = true, test: TestScope.(Page) -> Unit) = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val page = Page(
            HistoryViewModel(
                AndroidOpenedHistory(reading, unused<NovelDao>(), backgroundScope) { clearedCount++ },
                browsing,
                auth,
                UnconfinedTestDispatcher(testScheduler),
            ),
        )
        try {
            if (shown) show(page)
            test(page)
        } finally {
            page.viewModel.viewModelScope.cancel()
            Dispatchers.resetMain()
        }
    }

    private fun add(id: Int, url: String, title: String, category: Int?, inLibrary: Boolean = true) {
        if (inLibrary) db.sql.execute(
            "INSERT INTO novels (id, sourceId, url, title, categoryId, genres, status, favorite, lastUpdated, chapterSortOrder, lastReadAt, " +
                "lastAccessedAt, readerTextAlign, notifyOnNewChapters, notifyOnNewLockedChapters, autoDownloadNewChapters) " +
                "VALUES (?, ?, ?, ?, ?, '', 0, 1, 0, 0, 0, 0, 0, 0, 0, 0)",
            listOf(id.toLong(), id.toLong(), url, title, category?.toLong()),
        )
        val novel = id.toLong().takeIf { inLibrary }
        db.sql.execute(
            "INSERT INTO reading_history (sourcePackage, novelId, novelUrl, novelTitle, chapterUrl, chapterName, chapterNumber, openedAt) " +
                "VALUES (?, ?, ?, ?, '/1', 'Chapter', 1, ?)",
            listOf("source$id", novel, url, title, 100L - id),
        )
        db.sql.execute(
            "INSERT INTO browsing_history (sourcePackage, novelId, novelUrl, novelTitle, openedAt) VALUES (?, ?, ?, ?, ?)",
            listOf("source$id", novel, url, title, 100L - id),
        )
    }

    init {
        db.sql.execute("INSERT INTO categories (id, name, `order`, isDefault, isHidden) VALUES (10, 'Private', 1, 0, 1), (20, 'Reading', 2, 0, 0)")
    }

    @Test fun hiddenNovelsComeAndGoWithTheLockWhileThePageIsOpen() {
        add(1, "/hidden", "Hidden", category = 10)
        add(2, "/open", "Open", category = 20)
        add(3, "/none", "No category", category = null)
        add(4, "/elsewhere", "Not in the library", category = null, inLibrary = false)
        val open = listOf("Open", "No category", "Not in the library")
        onPage { page ->
            assertEquals(open, page.reading)
            assertEquals(open, page.browsing)
            auth.unlock()
            runCurrent()
            assertEquals(listOf("Hidden") + open, page.reading)
            assertEquals(listOf("Hidden") + open, page.browsing)
            auth.lock()
            runCurrent()
            assertEquals(open, page.reading)
            assertEquals(open, page.browsing)
        }
    }

    @Test fun relockingClearsBothHistoryTabsBeforeThePublicQueriesAnswer() {
        add(1, "/hidden", "Hidden", category = 10)
        auth.unlock()
        onPage { page ->
            assertEquals(listOf("Hidden"), page.reading)
            assertEquals(listOf("Hidden"), page.browsing)
            holdQueries = true
            auth.lock()
            runCurrent()
            assertEquals(null, page.reading)
            assertEquals(null, page.browsing)
        }
    }

    @Test fun aLockWhileAnotherPageCoversHistoryLeavesNothingToShowOnTheWayBack() {
        add(1, "/hidden", "Hidden", category = 10)
        add(2, "/open", "Open", category = 20)
        auth.unlock()
        onPage(shown = false) { page ->
            val open = show(page)
            assertEquals(listOf("Hidden", "Open"), page.reading)
            open.cancel()
            advanceTimeBy(5_001)
            auth.lock()
            assertEquals(null, page.reading)
            assertEquals(null, page.browsing)
            show(page)
            assertEquals(listOf("Open"), page.reading)
            assertEquals(listOf("Open"), page.browsing)
        }
    }

    /** As for the History tile on More: an address in a hidden category is hidden wherever else it is. */
    @Test fun aNovelAlsoInAnOpenCategoryStaysHidden() {
        add(1, "/both", "Both, hidden", category = 10)
        add(2, "/both", "Both, open", category = 20)
        add(3, "/open", "Open", category = 20)
        onPage { page ->
            assertEquals(listOf("Open"), page.reading)
            assertEquals(listOf("Open"), page.browsing)
            auth.unlock()
            runCurrent()
            assertEquals(3, page.reading?.size)
            assertEquals(3, page.browsing?.size)
        }
    }

    @Test fun clearErasesHiddenEntriesWhileTheyAreLocked() {
        add(1, "/hidden", "Hidden", category = 10)
        onPage { page ->
            assertEquals(emptyList<String>(), page.reading)
            assertEquals(emptyList<String>(), page.browsing)
            page.viewModel.clearReading()
            page.viewModel.clearBrowsing()
            runCurrent()
            auth.unlock()
            runCurrent()
            assertEquals(emptyList<String>(), page.reading)
            assertEquals(emptyList<String>(), page.browsing)
            assertEquals(1, db.rows("novels").size)
            assertEquals(1, clearedCount)
        }
    }

    private companion object {
        fun LogList<*, *>.titles() = sections.flatMap { it.rows }.map { it.title }

        inline fun <reified T> unused(): T =
            Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ -> error("Not used here: ${method.name}") } as T
    }

    private object NoPreferences : PreferenceStore {
        private fun <T> pref(key: String, default: T) = object : Preference<T> {
            override fun key() = key
            override fun defaultValue() = default
            override fun changes(): Flow<T> = emptyFlow()
            override suspend fun set(value: T) = Unit
        }

        override fun getBoolean(key: String, defaultValue: Boolean, readErrorValue: Boolean) = pref(key, defaultValue)
        override fun getInt(key: String, defaultValue: Int) = pref(key, defaultValue)
        override fun getLong(key: String, defaultValue: Long) = pref(key, defaultValue)
        override fun getString(key: String, defaultValue: String) = pref(key, defaultValue)
        override fun <T> getObject(key: String, defaultValue: T, serialize: (T) -> String, deserialize: (String) -> T?) = pref(key, defaultValue)
    }
}
