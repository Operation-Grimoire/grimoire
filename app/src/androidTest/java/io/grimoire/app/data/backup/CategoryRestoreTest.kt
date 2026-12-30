package io.grimoire.app.data.backup

import android.content.res.Configuration
import android.net.Uri
import java.util.Locale
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.grimoire.app.GrimoireApp
import io.grimoire.app.data.book.LOCAL_SOURCE_ID
import io.grimoire.app.data.local.AppDatabase
import io.grimoire.app.data.local.entity.CategoryEntity
import io.grimoire.app.data.local.entity.NovelEntity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import androidx.datastore.preferences.core.intPreferencesKey

@RunWith(AndroidJUnit4::class)
class CategoryRestoreTest {
    @Test fun restoredNovelsAndChaptersChooseTheirOwnPluralForms() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        fun display(tag: String, novels: Int, chapters: Int): String {
            val config = Configuration(context.resources.configuration).apply { setLocale(Locale.forLanguageTag(tag)) }
            return context.createConfigurationContext(config).resources.restoredCounts(novels, chapters)
        }
        assertEquals("Restored 1 novel, 2 chapters", display("en", 1, 2))
        assertEquals("Restored 2 novels, 1 chapter", display("en", 2, 1))
        assertTrue(display("fr", 1, 1).endsWith("1 chapitre"))
        assertTrue(display("ru", 5, 2).endsWith("5 новелл, 2 главы"))
    }

    @Test fun aRestoreThatAlreadyChangedShelvesDoesNotReportTotalFailure() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as GrimoireApp
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build()
        val file = File.createTempFile("shelf", ".json", app.cacheDir)
        try {
            var full = true
            val prefs = object : DataStore<Preferences> {
                override val data = MutableStateFlow(emptyPreferences())
                override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                    if (full) throw IOException("No space left for settings")
                    else transform(data.value).also { data.value = it }
            }
            val manager = BackupManager(app, db.novelDao(), db.categoryDao(), db.repoDao(), db.nuBookmarkDao(),
                prefs, db, app.sourceIdMigrator)
            db.categoryDao().upsert(CategoryEntity(name = "Default", isDefault = true))
            file.writeText(Json.encodeToString(BackupFile(
                createdAt = 1,
                categories = listOf(BackupCategory("Restored", 0, true, false)),
                preferences = listOf(BackupPreference("library_grid_columns", "i", "3")),
            )))

            val partial = manager.restoreFrom(Uri.fromFile(file)) as RestoreResult.Success
            val retry = checkNotNull(partial.pendingSettings)
            val shelf = db.categoryDao().getAllOnce().single()
            assertEquals("Restored", shelf.name)
            db.categoryDao().upsert(shelf.copy(name = "Edited"))
            assertEquals(retry, manager.retrySettings(retry))
            full = false
            assertEquals(null, manager.retrySettings(retry))
            assertEquals("Edited", db.categoryDao().getAllOnce().single().name)
            assertEquals(3, prefs.data.value[intPreferencesKey("library_grid_columns")])
        } finally {
            file.delete()
            db.close()
        }
    }

    @Test fun aVisibleShelfWithTheSameNameDoesNotExposeARestoredHiddenBook() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as GrimoireApp
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build()
        val file = File.createTempFile("shelf", ".json", app.cacheDir)
        try {
            val prefs = object : DataStore<Preferences> {
                override val data = MutableStateFlow(emptyPreferences())
                override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                    transform(data.value).also { data.value = it }
            }
            val manager = BackupManager(app, db.novelDao(), db.categoryDao(), db.repoDao(), db.nuBookmarkDao(),
                prefs, db, app.sourceIdMigrator)
            db.categoryDao().upsert(CategoryEntity(name = "Default", isDefault = true))
            val visible = db.categoryDao().upsert(CategoryEntity(name = "Reading", order = 1))
            val url = "txt:sha256:" + "a".repeat(64)
            val id = db.novelDao().upsert(NovelEntity(sourceId = LOCAL_SOURCE_ID, url = url, title = "Book"))
            file.writeText(Json.encodeToString(BackupFile(
                createdAt = 1,
                categories = listOf(BackupCategory("Default", 0, true, false), BackupCategory("Reading", 1, false, true)),
                novels = listOf(BackupNovel(LOCAL_SOURCE_ID, url, "Book", categoryName = "Reading", favorite = true)),
            )))

            assertEquals(RestoreResult.Success(1, 0), manager.restoreFrom(Uri.fromFile(file)))
            val shelves = db.categoryDao().getAllOnce()
            val restored = db.novelDao().getById(id)!!
            assertTrue(shelves.any { it.id == visible && !it.isHidden })
            assertTrue(shelves.any { it.id == restored.categoryId && it.isHidden })
            val hidden = restored.categoryId
            val sameName = listOf(BackupCategory("Reading", 1, false, true, 8),
                BackupCategory("Reading", 2, false, false, 9))
            val targets = db.categoryDao().restoreCategories(sameName)
            val data = BackupNovel(LOCAL_SOURCE_ID, url, "Book", categoryName = "Reading")
            assertEquals(hidden, targets.target(data, null))
            assertEquals(visible, targets.target(data.copy(categoryRef = 9), null))
            assertEquals(hidden, targets.target(data.copy(categoryRef = 8), null))
            assertEquals(hidden, targets.target(data.copy(categoryRef = 9), hidden))
            assertEquals(shelves.size, db.categoryDao().getAllOnce().size)
        } finally {
            file.delete()
            db.close()
        }
    }
}
