package io.grimoire.app.data.sync

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import io.grimoire.app.BuildConfig
import io.grimoire.app.data.local.AppDatabase
import io.grimoire.app.data.local.entity.RepoEntity
import io.grimoire.app.extension.ExtensionManager
import io.grimoire.app.extension.ExtensionOrigin
import io.grimoire.app.extension.ExtensionPackageParser
import io.grimoire.app.extension.privateext.PrivateExtensionStore
import io.grimoire.app.extension.repo.ExtensionIndexFetcher
import io.grimoire.app.extension.repo.ExtensionRepository
import io.grimoire.app.extension.repo.localAddresses
import io.grimoire.reading.sync.LocalInstalledExtension
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject

internal interface ExtensionInventory {
    suspend fun repositories(): List<RepoEntity>
    suspend fun installed(): List<LocalInstalledExtension>
    fun absent(pkg: String): Boolean
    fun matches(pkg: String, version: Long, signer: String): Boolean
}

/** Only use local receipts and already-loaded catalogs. Never infer an origin from a package name alone. */
internal class DeviceExtensionInventory @Inject constructor(
    @ApplicationContext private val context: Context,
    private val database: AppDatabase,
    private val manager: ExtensionManager,
    private val store: PrivateExtensionStore,
    private val parser: ExtensionPackageParser,
    private val indexes: ExtensionIndexFetcher,
) : ExtensionInventory {
    override suspend fun repositories() = database.repoDao().getAllOnce()

    override suspend fun installed() = withContext(Dispatchers.IO) {
        manager.awaitReady()
        val records = RoomSyncDatabase(database).read { sql ->
            sql.query("SELECT pkg,address,signer FROM extension_origins") {
                it.text(0)!! to (it.text(1)!! to it.text(2)!!)
            }.toMap()
        }
        val repos = repositories()
        val catalogs by lazy { repos.associateWith { indexes.loadCached(it.indexUrl).orEmpty().associateBy { item -> item.pkg } } }
        manager.installedExtensions.value.map { loaded ->
            val info = loaded.info
            val pkg = info.packageName
            val receipt = if (info.origin == ExtensionOrigin.PRIVATE) store.readReceipt(pkg) else null
            val recorded = records[pkg]?.takeIf { it.second in info.signerSha256 }?.first
            val address = receipt?.repoIndexUrl ?: recorded ?: if (info.origin == ExtensionOrigin.SHARED) {
                val signer = parser.getInstalledPackageSummary(context.packageManager, pkg)?.currentSigner
                val matches = catalogs.filter { (repo, list) ->
                    val entry = list[pkg] ?: return@filter false
                    val pin = if (localAddresses.official(repo.indexUrl, ExtensionRepository.DEFAULT_REPO_INDEX_URL)) {
                        BuildConfig.OFFICIAL_EXTENSION_SIGNER_SHA256
                    } else entry.signerSha256
                    signer != null && signer.equals(pin, ignoreCase = true)
                }.keys
                (matches.firstOrNull { localAddresses.official(it.indexUrl, ExtensionRepository.DEFAULT_REPO_INDEX_URL) }
                    ?: matches.singleOrNull())?.indexUrl
            } else null
            LocalInstalledExtension(pkg, address, info.label)
        }
    }

    override fun absent(pkg: String) =
        !store.hasPackage(pkg) && !parser.isInstalledOnSystem(context.packageManager, pkg)

    override fun matches(pkg: String, version: Long, signer: String): Boolean {
        // Only the winning copy can confirm an attempt. Android may still report an
        // older shared version after the reader installed a newer private one.
        val info = manager.findInstalledInfo(pkg) ?: return false
        if (info.versionCode != version) return false
        if (info.origin == ExtensionOrigin.SHARED) {
            val copy = parser.getInstalledPackageSummary(context.packageManager, pkg)
            return copy?.versionCode == version && copy.currentSigner == signer
        }
        val copy = parser.parseArchive(context.packageManager, store.extFile(pkg)) ?: return false
        return copy.packageName == pkg && copy.versionCode == version && copy.currentSigner == signer
    }
}
