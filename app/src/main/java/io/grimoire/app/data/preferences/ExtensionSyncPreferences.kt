package io.grimoire.app.data.preferences

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

data class ExtensionChoices(
    val enabled: Boolean = false,
    val answered: Boolean = false,
    val dismissed: Set<String> = emptySet(),
)

/** No keys means an upgrade, never consent. Call clear before changing accounts. */
@Singleton
class ExtensionSyncPreferences @Inject constructor(private val store: DataStore<Preferences>) {
    private val owner = stringPreferencesKey("extension_sync_owner")
    private val enabled = booleanPreferencesKey("sync_extensions_enabled")
    private val answered = booleanPreferencesKey("sync_extensions_answered")
    private val dismissed = stringSetPreferencesKey("local_extension_dismissals")

    private fun read(saved: Preferences) = ExtensionChoices(
        saved[enabled] == true && saved[answered] == true, saved[answered] == true, saved[dismissed].orEmpty(),
    )

    val choices = store.data.map(::read).distinctUntilChanged()

    /** A restored session predating this preference gets the upgrade question exactly once. */
    internal suspend fun bind(account: String, restored: Boolean): ExtensionChoices {
        val current = store.data.first()
        if (current[owner] == account) return read(current)
        return read(store.edit {
            if (it[owner] != account) {
                val upgrade = restored && it[owner] == null
                it[owner] = account
                it.remove(dismissed)
                it[enabled] = !upgrade
                it[answered] = !upgrade
            }
        })
    }

    suspend fun answer(value: Boolean) {
        store.edit {
            it[enabled] = value
            it[answered] = true
        }
    }

    suspend fun newSignIn() {
        store.edit {
            it.remove(dismissed)
            it[enabled] = true
            it[answered] = true
        }
    }

    suspend fun dismiss(localTokens: Set<String>) {
        store.edit { it[dismissed] = it[dismissed].orEmpty() + localTokens }
    }

    /** A reader added this repository again. Leave other local refusals intact. */
    suspend fun enrolled(repositoryToken: String) {
        store.edit { it[dismissed] = it[dismissed].orEmpty() - repositoryToken }
    }

    suspend fun clear() {
        store.edit {
            it.remove(owner)
            it.remove(enabled)
            it.remove(answered)
            it.remove(dismissed)
        }
    }
}
