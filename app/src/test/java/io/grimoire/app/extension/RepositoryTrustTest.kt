package io.grimoire.app.extension

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import io.grimoire.app.data.preferences.DataStorePreferenceStore
import io.grimoire.app.extension.repo.ExtensionRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RepositoryTrustTest {
    @Test fun approvalsAreExplicitCumulativeAndScopedToOneAddress() = runBlocking {
        val store = object : DataStore<Preferences> {
            override val data = MutableStateFlow(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                transform(data.value).also { data.value = it }
        }
        fun reopen() = ExtensionTrust(
            DataStoreTofuTrustStore(DataStorePreferenceStore(store)),
            ExtensionRepository.DEFAULT_REPO_INDEX_URL, "a".repeat(64), "1.6",
        )
        val url = "https://example.org/index.json"
        val first = "b".repeat(64)
        val second = "c".repeat(64)
        val trust = reopen()
        trust.recordTrust(url, "com.example.legacy", setOf(first))
        assertFalse(trust.trustsKey(url, first))
        trust.approveKey(url, first)
        assertFalse(trust.trustsKey(url, second))
        trust.approveKey(url, second)
        val restored = reopen()
        assertTrue(restored.trustsKey(url, first))
        assertTrue(restored.trustsKey(url, second))
        assertFalse(restored.trustsKey("https://example.org/moved/index.json", first))
        restored.approveKey("$url.more", first)
        restored.revokeRepository(url)
        assertFalse(reopen().trustsKey(url, first))
        assertFalse(reopen().trustsKey(url, second))
        assertTrue(reopen().trustedSigners(url, "com.example.legacy").isNullOrEmpty())
        assertTrue(reopen().trustsKey("$url.more", first))
    }
}
