package io.grimoire.app.extension

import io.grimoire.app.BuildConfig
import io.grimoire.app.data.preferences.PreferenceStore
import io.grimoire.app.extension.privateext.PrivateExtensionReceipt
import io.grimoire.app.extension.repo.ExtensionRepository
import io.grimoire.app.extension.repo.RemoteExtension
import io.grimoire.reading.supportsExtensionApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

enum class ExtensionInstallFailureReason {
    MISSING_SHA256,
    HASH_MISMATCH,
    CORRUPT_APK,
    PACKAGE_MISMATCH,
    NOT_AN_EXTENSION,
    INDEX_MISMATCH,
    NATIVE_LIBS_NOT_ALLOWED,
    NO_CODE,
    API_INCOMPATIBLE,
    UNSIGNED,
    SIGNER_MISMATCH,
    TOFU_REQUIRED,
    DOWNGRADE,
    ALREADY_INSTALLED,
    FILE_TOO_LARGE,
    COMMIT_FAILED,
}

class ExtensionInstallException(
    val reason: ExtensionInstallFailureReason,
    message: String,
    val requiredApi: String? = null,
    val signerFingerprint: String? = null,
    cause: Throwable? = null,
) : Exception(message, cause)

interface TofuTrustStore {
    suspend fun trustedSigners(repoIndexUrl: String, pkg: String): Set<String>?
    suspend fun trust(repoIndexUrl: String, pkg: String, signers: Set<String>)
    suspend fun isAnyTrusted(pkg: String, signers: Set<String>): Boolean
    suspend fun revoke(pkg: String)
}

@Singleton
class DataStoreTofuTrustStore @Inject constructor(
    store: PreferenceStore,
) : TofuTrustStore {
    private val mutex = Mutex()
    private val json = Json { ignoreUnknownKeys = true }
    private val pref = store.getObject<Map<String, List<String>>>(
        key = "extension_tofu_trusted_signers",
        defaultValue = emptyMap(),
        serialize = { json.encodeToString(it) },
        deserialize = { raw -> runCatching { json.decodeFromString<Map<String, List<String>>>(raw) }.getOrNull() },
    )

    override suspend fun trustedSigners(repoIndexUrl: String, pkg: String): Set<String>? =
        mutex.withLock {
            pref.changes().first()[keyFor(repoIndexUrl, pkg)]?.toSet()?.normalizeSigners()
        }

    override suspend fun trust(repoIndexUrl: String, pkg: String, signers: Set<String>) {
        val normalized = signers.normalizeSigners()
        if (normalized.isEmpty()) return
        mutex.withLock {
            val current = pref.changes().first().toMutableMap()
            current[keyFor(repoIndexUrl, pkg)] = normalized.sorted()
            pref.set(current)
        }
    }

    override suspend fun isAnyTrusted(pkg: String, signers: Set<String>): Boolean {
        val normalized = signers.normalizeSigners()
        if (normalized.isEmpty()) return false
        val suffix = "|$pkg"
        return mutex.withLock {
            pref.changes().first().entries.any { (k, v) ->
                k.endsWith(suffix) && signersMatchForUpdate(v.toSet().normalizeSigners(), normalized)
            }
        }
    }

    override suspend fun revoke(pkg: String) {
        val suffix = "|$pkg"
        mutex.withLock {
            val current = pref.changes().first()
            val filtered = current.filterKeys { !it.endsWith(suffix) }
            if (filtered.size != current.size) {
                pref.set(filtered)
            }
        }
    }

    private fun keyFor(repoIndexUrl: String, pkg: String): String = "$repoIndexUrl|$pkg"
}

@Singleton
class ExtensionTrust internal constructor(
    private val tofuStore: TofuTrustStore,
    val officialRepoIndexUrl: String,
    val officialSignerSha256: String,
    val hostApiVersion: String,
) {
    @Inject constructor(
        tofuStore: DataStoreTofuTrustStore,
    ) : this(
        tofuStore = tofuStore,
        officialRepoIndexUrl = ExtensionRepository.DEFAULT_REPO_INDEX_URL,
        officialSignerSha256 = BuildConfig.OFFICIAL_EXTENSION_SIGNER_SHA256,
        hostApiVersion = BuildConfig.EXTENSIONS_API_VERSION,
    )

    fun isOfficialRepo(repoIndexUrl: String): Boolean =
        repoIndexUrl.trim() == officialRepoIndexUrl

    suspend fun trustedSigners(repoIndexUrl: String, pkg: String): Set<String>? =
        tofuStore.trustedSigners(repoIndexUrl, pkg)

    suspend fun recordTrust(repoIndexUrl: String, pkg: String, signers: Set<String>) {
        if (!isOfficialRepo(repoIndexUrl)) {
            tofuStore.trust(repoIndexUrl, pkg, signers)
        }
    }

    suspend fun revoke(pkg: String) = tofuStore.revoke(pkg)

    suspend fun verifyArchive(
        entry: RemoteExtension,
        repoIndexUrl: String,
        actualSha256: String,
        archive: ParsedExtensionArchive?,
        existingShared: ExistingExtensionCopy?,
        existingPrivate: ExistingExtensionCopy?,
        allowReinstall: Boolean = false,
        tofuApproved: Boolean = false,
    ): Set<String> {
        val trustedTofu = if (isOfficialRepo(repoIndexUrl)) null else tofuStore.trustedSigners(repoIndexUrl, entry.pkg)
        return verifyPrivateExtensionArchive(
            entry = entry,
            repoIndexUrl = repoIndexUrl,
            actualSha256 = actualSha256,
            archive = archive,
            hostApiVersion = hostApiVersion,
            officialRepoIndexUrl = officialRepoIndexUrl,
            officialSignerSha256 = officialSignerSha256,
            existingShared = existingShared,
            existingPrivate = existingPrivate,
            trustedTofuSigners = trustedTofu,
            allowReinstall = allowReinstall,
            tofuApproved = tofuApproved,
        )
    }

    /**
     * Load-time re-check for a committed private `.ext` archive. Compares the
     * re-extracted signing certificate(s) against the receipt and official pin
     * (or persisted TOFU trust if the receipt is missing).
     */
    suspend fun verifyLoadedPrivateArchive(
        archive: ParsedExtensionArchive,
        receipt: PrivateExtensionReceipt?,
    ): Boolean {
        val signers = archive.signerSha256.normalizeSigners()
        if (signers.isEmpty()) return false
        if (!archive.isGrimoireExtension || archive.sourceClassName.isNullOrBlank()) return false
        if (archive.hasNativeLibs || !archive.hasCode) return false

        val officialPin = officialSignerSha256.trim().lowercase()
        if (receipt != null) {
            if (archive.packageName != receipt.pkg) return false
            val expected = receipt.signerSha256.normalizeSigners()
            if (expected.isEmpty() || !signersMatchForUpdate(expected, signers)) return false
            if (isOfficialRepo(receipt.repoIndexUrl) && officialPin.isNotEmpty() && officialPin !in signers) {
                return false
            }
            return true
        }
        // Receipt missing: still accept if signed by the pinned official key or
        // explicitly trusted via TOFU for this package.
        if (officialPin.isNotEmpty() && officialPin in signers) return true
        return tofuStore.isAnyTrusted(archive.packageName, signers)
    }
}

/**
 * Pure verification pipeline for private extension installation (§2.2).
 * Returns the normalized signer SHA-256 set on success, or throws
 * [ExtensionInstallException] with a typed [ExtensionInstallFailureReason].
 */
fun verifyPrivateExtensionArchive(
    entry: RemoteExtension,
    repoIndexUrl: String,
    actualSha256: String,
    archive: ParsedExtensionArchive?,
    hostApiVersion: String,
    officialRepoIndexUrl: String,
    officialSignerSha256: String,
    existingShared: ExistingExtensionCopy? = null,
    existingPrivate: ExistingExtensionCopy? = null,
    trustedTofuSigners: Set<String>? = null,
    allowReinstall: Boolean = false,
    tofuApproved: Boolean = false,
): Set<String> {
    // 1. Integrity
    val expectedSha = entry.sha256?.trim()
    if (expectedSha.isNullOrEmpty()) {
        throw ExtensionInstallException(
            ExtensionInstallFailureReason.MISSING_SHA256,
            "Extension index entry is missing a SHA-256 digest for ${entry.pkg}.",
        )
    }
    if (!actualSha256.trim().equals(expectedSha, ignoreCase = true)) {
        throw ExtensionInstallException(
            ExtensionInstallFailureReason.HASH_MISMATCH,
            "Downloaded APK hash did not match index SHA-256 for ${entry.pkg}.",
        )
    }

    // 2. Parse
    if (archive == null) {
        throw ExtensionInstallException(
            ExtensionInstallFailureReason.CORRUPT_APK,
            "Could not parse extension package archive for ${entry.pkg}.",
        )
    }

    // 3. Identity and contract
    if (archive.packageName != entry.pkg) {
        throw ExtensionInstallException(
            ExtensionInstallFailureReason.PACKAGE_MISMATCH,
            "Archive package ${archive.packageName} does not match expected ${entry.pkg}.",
        )
    }
    if (!archive.isGrimoireExtension || archive.sourceClassName.isNullOrBlank()) {
        throw ExtensionInstallException(
            ExtensionInstallFailureReason.NOT_AN_EXTENSION,
            "Archive ${entry.pkg} is missing required Grimoire extension metadata.",
        )
    }
    if (archive.versionCode != entry.versionCode.toLong()) {
        throw ExtensionInstallException(
            ExtensionInstallFailureReason.INDEX_MISMATCH,
            "Archive versionCode ${archive.versionCode} does not match index versionCode ${entry.versionCode}.",
        )
    }
    if (archive.hasNativeLibs) {
        throw ExtensionInstallException(
            ExtensionInstallFailureReason.NATIVE_LIBS_NOT_ALLOWED,
            "Extension archive ${entry.pkg} contains native libraries, which are not allowed.",
        )
    }
    if (!archive.hasCode) {
        throw ExtensionInstallException(
            ExtensionInstallFailureReason.NO_CODE,
            "Extension archive ${entry.pkg} declares hasCode=false.",
        )
    }

    // 4. API requirement, before commit
    if (!supportsExtensionApi(archive.minimumApiVersion, hostApiVersion)) {
        throw ExtensionInstallException(
            ExtensionInstallFailureReason.API_INCOMPATIBLE,
            "Extension ${entry.pkg} requires an incompatible Grimoire extension API (${archive.minimumApiVersion}).",
            requiredApi = declaredExtensionApi(archive.minimumApiVersion),
        )
    }

    // 5. Signer verification
    val signers = archive.signerSha256.normalizeSigners()
    if (signers.isEmpty()) {
        throw ExtensionInstallException(
            ExtensionInstallFailureReason.UNSIGNED,
            "Extension archive ${entry.pkg} has no valid signing certificate.",
        )
    }

    val isOfficial = repoIndexUrl.trim() == officialRepoIndexUrl
    val officialPin = officialSignerSha256.trim().lowercase()
    // 5a. Official repo pin
    if (isOfficial && officialPin.isNotEmpty() && officialPin !in signers) {
        throw ExtensionInstallException(
            ExtensionInstallFailureReason.SIGNER_MISMATCH,
            "Extension ${entry.pkg} from official repository was not signed by the pinned Grimoire key.",
            signerFingerprint = formatSignerFingerprint(signers.first()),
        )
    }

    // 5b. Optional index signer pin
    val indexPin = entry.signerSha256?.trim()?.lowercase()
    if (!indexPin.isNullOrEmpty() && indexPin !in signers) {
        throw ExtensionInstallException(
            ExtensionInstallFailureReason.SIGNER_MISMATCH,
            "Extension ${entry.pkg} signer does not match index signerSha256 pin.",
            signerFingerprint = formatSignerFingerprint(signers.first()),
        )
    }

    // 5c. Continuity with existing shared (system-installed) copy
    if (existingShared != null) {
        val sharedSigners = existingShared.signerSha256.normalizeSigners()
        if (sharedSigners.isEmpty() || !signersMatchForUpdate(sharedSigners, signers)) {
            throw ExtensionInstallException(
                ExtensionInstallFailureReason.SIGNER_MISMATCH,
                "Extension ${entry.pkg} signer does not match the installed Android app copy.",
                signerFingerprint = formatSignerFingerprint(signers.first()),
            )
        }
    }

    // 5d. Continuity with existing private copy
    if (existingPrivate != null) {
        val privateSigners = existingPrivate.signerSha256.normalizeSigners()
        if (privateSigners.isEmpty() || !signersMatchForUpdate(privateSigners, signers)) {
            throw ExtensionInstallException(
                ExtensionInstallFailureReason.SIGNER_MISMATCH,
                "Extension ${entry.pkg} signer does not match the previously installed private copy.",
                signerFingerprint = formatSignerFingerprint(signers.first()),
            )
        }
    }

    // 5e. First install from a custom repo without an explicit index pin (TOFU)
    if (!isOfficial && indexPin.isNullOrEmpty() && existingShared == null && existingPrivate == null) {
        val trusted = trustedTofuSigners?.normalizeSigners()
        if (!trusted.isNullOrEmpty()) {
            if (!signersMatchForUpdate(trusted, signers)) {
                throw ExtensionInstallException(
                    ExtensionInstallFailureReason.SIGNER_MISMATCH,
                    "Extension ${entry.pkg} signer changed from the trusted custom-repo key.",
                    signerFingerprint = formatSignerFingerprint(signers.first()),
                )
            }
        } else if (!tofuApproved) {
            throw ExtensionInstallException(
                ExtensionInstallFailureReason.TOFU_REQUIRED,
                "Confirmation required before trusting ${entry.pkg} from a custom repository.",
                signerFingerprint = formatSignerFingerprint(signers.first()),
            )
        }
    }

    // 6. Anti-downgrade
    val currentMax = listOfNotNull(existingShared?.versionCode, existingPrivate?.versionCode).maxOrNull()
    if (currentMax != null) {
        if (archive.versionCode < currentMax) {
            throw ExtensionInstallException(
                ExtensionInstallFailureReason.DOWNGRADE,
                "Refusing downgrade for ${entry.pkg}: versionCode ${archive.versionCode} < installed $currentMax.",
            )
        }
        if (archive.versionCode == currentMax && !allowReinstall) {
            throw ExtensionInstallException(
                ExtensionInstallFailureReason.ALREADY_INSTALLED,
                "Extension ${entry.pkg} versionCode $currentMax is already installed.",
            )
        }
    }

    return signers
}

/**
 * Checks signer continuity from [existingSigners] to [candidateSigners].
 * Requires exact set equality or APK Signature Scheme v3 key rotation where
 * [candidateSigners] retains all prior verified signing certificates.
 */
internal fun signersMatchForUpdate(
    existingSigners: Set<String>,
    candidateSigners: Set<String>,
): Boolean {
    if (existingSigners.isEmpty() || candidateSigners.isEmpty()) return false
    return candidateSigners == existingSigners || candidateSigners.containsAll(existingSigners)
}

/**
 * Formats the first 8 bytes (16 hex characters) of a SHA-256 hex digest as
 * uppercase colon-separated octets, e.g. `64:AF:06:09:59:73:E4:2F`.
 */
fun formatSignerFingerprint(sha256Hex: String): String {
    val clean = sha256Hex.trim().uppercase().filter { it in '0'..'9' || it in 'A'..'F' }
    return clean.take(16).chunked(2).joinToString(":")
}
