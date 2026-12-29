package io.grimoire.app.data.preferences

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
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
    /** Never offered here: what the reader dismissed and what they removed on this device. */
    val dismissed: Set<String> = emptySet(),
    /** The part of [dismissed] that was an offer the reader turned down. They can have it offered again. */
    val turnedDown: Set<String> = emptySet(),
    /** The part of [dismissed] stored by a version that kept no reason. See [ExtensionSyncPreferences.sort]. */
    val unsorted: Set<String> = emptySet(),
)

/** No keys means an upgrade, never consent. Call clear before changing accounts. */
@Singleton
class ExtensionSyncPreferences @Inject constructor(private val store: DataStore<Preferences>) {
    private val owner = stringPreferencesKey("extension_sync_owner")
    private val enabled = booleanPreferencesKey("sync_extensions_enabled")
    private val answered = booleanPreferencesKey("sync_extensions_answered")
    private val dismissed = stringSetPreferencesKey("local_extension_dismissals")

    // Two sets beside the old one. Whatever is in neither was stored before they existed.
    private val turnedDown = stringSetPreferencesKey("local_extension_turned_down")
    private val removed = stringSetPreferencesKey("local_extension_removed")

    private fun read(saved: Preferences): ExtensionChoices {
        val all = saved[dismissed].orEmpty()
        val offers = saved[turnedDown].orEmpty() intersect all
        return ExtensionChoices(
            saved[enabled] == true && saved[answered] == true, saved[answered] == true,
            all, offers, all - offers - saved[removed].orEmpty(),
        )
    }

    private fun MutablePreferences.forget() {
        remove(dismissed)
        remove(turnedDown)
        remove(removed)
    }

    private fun MutablePreferences.forget(tokens: Set<String>) {
        for (key in listOf(dismissed, turnedDown, removed)) this[key] = this[key].orEmpty() - tokens
    }

    val choices = store.data.map(::read).distinctUntilChanged()

    /** A restored session predating this preference gets the upgrade question exactly once. */
    internal suspend fun bind(account: String, restored: Boolean): ExtensionChoices {
        val current = store.data.first()
        if (current[owner] == account) return read(current)
        return read(store.edit {
            if (it[owner] != account) {
                val upgrade = restored && it[owner] == null
                it[owner] = account
                it.forget()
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
            it.forget()
            it[enabled] = true
            it[answered] = true
        }
    }

    /** The reader turned these offers down. */
    suspend fun dismiss(localTokens: Set<String>) {
        store.edit {
            it[dismissed] = it[dismissed].orEmpty() + localTokens
            it[turnedDown] = it[turnedDown].orEmpty() + localTokens
            it[removed] = it[removed].orEmpty() - localTokens
        }
    }

    /** The reader removed this repository or extension here. That is not an offer to bring back. */
    suspend fun removed(localToken: String) {
        store.edit {
            it[dismissed] = it[dismissed].orEmpty() + localToken
            it[turnedDown] = it[turnedDown].orEmpty() - localToken
            it[removed] = it[removed].orEmpty() + localToken
        }
    }

    /** The reader wants these offers again. What they removed here in the meantime stays removed. */
    suspend fun restore(localTokens: Set<String>) {
        store.edit { it.forget(localTokens intersect it[turnedDown].orEmpty()) }
    }

    /**
     * Gives entries from before the reasons were kept their reason, once. Removing something here also
     * takes it out of the account, so an entry still [live] there was most likely an offer turned down.
     */
    suspend fun sort(live: Set<String>) {
        store.edit {
            val offers = it[turnedDown].orEmpty()
            val gone = it[removed].orEmpty()
            val rest = it[dismissed].orEmpty() - offers - gone
            it[turnedDown] = offers + (rest intersect live)
            it[removed] = gone + (rest - live)
        }
    }

    /** A reader added this repository again. Leave other local refusals intact. */
    suspend fun enrolled(repositoryToken: String) {
        store.edit { it.forget(setOf(repositoryToken)) }
    }

    suspend fun clear() {
        store.edit {
            it.remove(owner)
            it.remove(enabled)
            it.remove(answered)
            it.forget()
        }
    }
}
