package io.grimoire.app.ui.screen.settings

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.room.Room
import io.grimoire.app.R
import io.grimoire.app.data.crash.AptabaseCrashReporter
import io.grimoire.app.data.local.AppDatabase
import io.grimoire.app.data.local.entity.CategoryEntity
import io.grimoire.app.data.preferences.AnalyticsPreferences
import io.grimoire.app.data.preferences.HiddenCategoriesPreferences
import io.grimoire.app.data.preferences.DataStorePreferenceStore
import io.grimoire.app.domain.auth.HiddenCategoriesAuthManager
import io.grimoire.app.testing.ScreenTest
import io.grimoire.app.ui.screen.settings.privacy.PrivacySettingsScreen
import io.grimoire.app.ui.screen.settings.privacy.PrivacySettingsViewModel
import java.security.SecureRandom
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Test

/** A PIN removed on another device leaves categories hidden: Privacy still leads to them. */
class PrivacyHiddenRowTest : ScreenTest() {
    private val db by lazy {
        Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
    }

    @After fun close() = db.close()

    @Test fun theRowStaysWhileSomethingIsHiddenWithoutAPin() {
        val memory = object : DataStore<Preferences> {
            override val data = MutableStateFlow(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                transform(data.value).also { data.value = it }
        }
        val store = DataStorePreferenceStore(memory)
        val auth = HiddenCategoriesAuthManager(
            HiddenCategoriesPreferences(store), { error("no sync") }, Dispatchers.Unconfined, SecureRandom(), {},
        )
        val viewModel = PrivacySettingsViewModel(
            AnalyticsPreferences(store), AptabaseCrashReporter(context), auth, db.categoryDao(),
        )
        compose.setContent { MaterialTheme { PrivacySettingsScreen({}, {}, viewModel = viewModel) } }
        val row = context.getString(R.string.library_settings_hidden)
        compose.onNodeWithText(row).assertDoesNotExist()

        runBlocking { db.categoryDao().upsert(CategoryEntity(id = 5, name = "Vault", isHidden = true)) }
        compose.waitUntil(5_000) { compose.onAllNodesWithText(row).fetchSemanticsNodes().size == 1 }
        compose.onNodeWithText(row).assertIsDisplayed()

        runBlocking { db.categoryDao().upsert(CategoryEntity(id = 5, name = "Vault", isHidden = false)) }
        compose.waitUntil(5_000) { compose.onAllNodesWithText(row).fetchSemanticsNodes().size == 0 }
    }
}
