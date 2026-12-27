package io.grimoire.app.extension.privateext

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Sidecar receipt written atomically next to `<pkg>.ext`. Used for fast-path
 * change detection, UI provenance ("Installed from <repo>"), and anti-downgrade
 * baselines. Never trusted on its own for security — load-time scanning always
 * re-verifies the archive's signing certificates.
 */
@Serializable
data class PrivateExtensionReceipt(
    val pkg: String,
    val versionCode: Long,
    val versionName: String,
    val sha256: String,
    val signerSha256: Set<String>,
    val repoIndexUrl: String,
    val installedAt: Long,
    val minApi: String? = null,
    val fileLength: Long = 0L,
    val fileLastModified: Long = 0L,
)

/**
 * Owns `filesDir/exts/` on-disk layout for privately installed extensions:
 *
 * ```
 * filesDir/exts/
 *   <pkg>.ext                  committed APK, mode r--r--r-- (Android 14+ DCL safe)
 *   <pkg>.json                 sidecar receipt, rewritten atomically
 *   .staging/<pkg>-<uuid>.apk in-flight download; swept on startup and on failure
 * ```
 */
@Singleton
class PrivateExtensionStore internal constructor(
    val rootDir: File,
) {
    @Inject constructor(
        @ApplicationContext context: Context,
    ) : this(File(context.filesDir, EXTS_DIR_NAME))

    private val stagingDir: File = File(rootDir, STAGING_DIR_NAME)
    private val mutexes = ConcurrentHashMap<String, Mutex>()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    /** Serializes install, update, and delete operations for [pkg]. */
    suspend fun <T> withPackageLock(pkg: String, block: suspend () -> T): T {
        validatePackageName(pkg)
        return mutexes.computeIfAbsent(pkg) { Mutex() }.withLock { block() }
    }

    fun extFile(pkg: String): File {
        validatePackageName(pkg)
        val file = File(rootDir, "$pkg$EXT_SUFFIX")
        ensureChildOf(rootDir, file)
        return file
    }

    fun receiptFile(pkg: String): File {
        validatePackageName(pkg)
        val file = File(rootDir, "$pkg$RECEIPT_SUFFIX")
        ensureChildOf(rootDir, file)
        return file
    }

    /**
     * Guards against path traversal tricks through `ExtensionInfo.apkPath`
     * before any `PathClassLoader` opens a private archive.
     */
    fun isInsideStore(file: File): Boolean = runCatching {
        val canonicalRoot = rootDir.canonicalFile
        val canonicalFile = file.canonicalFile
        canonicalFile.parentFile == canonicalRoot && canonicalFile.name.endsWith(EXT_SUFFIX)
    }.getOrDefault(false)

    fun newStagingFile(pkg: String): File {
        validatePackageName(pkg)
        if (!stagingDir.isDirectory && !stagingDir.mkdirs() && !stagingDir.isDirectory) {
            throw IOException("Unable to create staging directory: $stagingDir")
        }
        val file = File(stagingDir, "$pkg-${UUID.randomUUID()}$STAGING_SUFFIX")
        ensureChildOf(stagingDir, file)
        return file
    }

    fun listExtFiles(): List<File> =
        rootDir.listFiles { f -> f.isFile && f.name.endsWith(EXT_SUFFIX) }
            ?.sortedBy { it.name }
            .orEmpty()

    fun hasPackage(pkg: String): Boolean = runCatching { extFile(pkg).isFile }.getOrDefault(false)

    fun readReceipt(pkg: String): PrivateExtensionReceipt? = runCatching {
        val file = receiptFile(pkg)
        if (!file.isFile) return null
        json.decodeFromString<PrivateExtensionReceipt>(file.readText())
    }.getOrNull()

    fun receiptLastModified(pkg: String): Long = runCatching {
        receiptFile(pkg).takeIf { it.isFile }?.lastModified() ?: 0L
    }.getOrDefault(0L)

    /**
     * Acquires the per-package lock and atomically commits [stagingFile] as
     * `<pkg>.ext` (read-only) together with its [receipt].
     */
    suspend fun commit(
        pkg: String,
        stagingFile: File,
        receipt: PrivateExtensionReceipt,
    ): File = withPackageLock(pkg) {
        commitLocked(pkg, stagingFile, receipt)
    }

    /**
     * Commits [stagingFile] as `<pkg>.ext` while the caller already holds
     * [withPackageLock] for [pkg].
     *
     * Sequence:
     * 1. Make [stagingFile] read-only (`setReadOnly`) and assert `!canWrite()`.
     * 2. Write receipt JSON to a temp file in `.staging/` and rename into `<pkg>.json`.
     * 3. Atomically `renameTo` `<pkg>.ext`.
     * 4. On any failure, delete [stagingFile] and restore the previous receipt so
     *    the existing `<pkg>.ext` stays intact.
     */
    internal fun commitLocked(
        pkg: String,
        stagingFile: File,
        receipt: PrivateExtensionReceipt,
    ): File {
        validatePackageName(pkg)
        if (!rootDir.isDirectory && !rootDir.mkdirs() && !rootDir.isDirectory) {
            throw IOException("Unable to create extensions directory: $rootDir")
        }
        if (java.nio.file.Files.isSymbolicLink(stagingFile.toPath()) || !stagingFile.isFile) {
            throw IOException("Staging file does not exist: $stagingFile")
        }
        ensureChildOf(stagingDir, stagingFile)

        val targetExt = extFile(pkg)
        val targetReceipt = receiptFile(pkg)
        val previousReceiptBytes = targetReceipt.takeIf { it.isFile }?.let { runCatching { it.readBytes() }.getOrNull() }
        var receiptTmp: File? = null
        var receiptReplaced = false

        try {
            if (!stagingFile.setReadOnly() || stagingFile.canWrite()) {
                throw IOException("Failed to mark private extension read-only: $stagingFile")
            }

            val enrichedReceipt = receipt.copy(
                pkg = pkg,
                fileLength = stagingFile.length(),
                fileLastModified = stagingFile.lastModified(),
            )
            receiptTmp = File(stagingDir, "$pkg-${UUID.randomUUID()}.json.tmp")
            ensureChildOf(stagingDir, receiptTmp)
            receiptTmp.writeText(json.encodeToString(enrichedReceipt))

            if (!receiptTmp.renameTo(targetReceipt)) {
                throw IOException("Failed to commit receipt for $pkg")
            }
            receiptTmp = null
            receiptReplaced = true

            if (!stagingFile.renameTo(targetExt)) {
                throw IOException("Failed to atomically commit extension $pkg")
            }

            return targetExt
        } catch (t: Throwable) {
            stagingFile.delete()
            receiptTmp?.delete()
            if (receiptReplaced) {
                if (previousReceiptBytes != null) {
                    runCatching { targetReceipt.writeBytes(previousReceiptBytes) }
                } else {
                    targetReceipt.delete()
                }
            }
            throw t
        }
    }

    /** Deletes `<pkg>.ext` and `<pkg>.json` under the package lock. */
    suspend fun delete(pkg: String): Boolean = withPackageLock(pkg) {
        deleteLocked(pkg)
    }

    /**
     * Conditionally deletes `<pkg>.ext` and `<pkg>.json` under [withPackageLock]
     * only if the on-disk receipt version is at most [maxVersionCode] (or, when
     * no receipt exists, the `.ext` file still matches [expectedLength] and
     * [expectedLastModified]). Prevents a stale scan from deleting a newer
     * version committed concurrently by [PrivateExtensionInstaller].
     */
    suspend fun deleteIfVersionAtMost(
        pkg: String,
        maxVersionCode: Long,
        expectedLength: Long = -1L,
        expectedLastModified: Long = -1L,
    ): Boolean = withPackageLock(pkg) {
        val currentReceipt = readReceipt(pkg)
        if (currentReceipt != null) {
            if (currentReceipt.versionCode > maxVersionCode) {
                return@withPackageLock false
            }
        } else {
            val ext = extFile(pkg)
            if (ext.isFile &&
                expectedLength >= 0L &&
                expectedLastModified >= 0L &&
                (ext.length() != expectedLength || ext.lastModified() != expectedLastModified)
            ) {
                return@withPackageLock false
            }
        }
        deleteLocked(pkg)
    }

    internal fun deleteLocked(pkg: String): Boolean {
        validatePackageName(pkg)
        val extDeleted = extFile(pkg).let { !it.exists() || it.delete() }
        val receiptDeleted = receiptFile(pkg).let { !it.exists() || it.delete() }
        return extDeleted && receiptDeleted
    }

    /**
     * Runs once before the first scan per process:
     * - removes every leftover file in `.staging/`
     * - removes orphan `<pkg>.json` receipts without a `<pkg>.ext`
     * - removes `<pkg>.ext` files without a parseable receipt ONLY if
     *   [canParseExt] also fails (preserving valid archives whose receipt was lost).
     */
    fun sweepOnStartup(canParseExt: (File) -> Boolean) {
        if (stagingDir.isDirectory) {
            stagingDir.listFiles()?.forEach { it.deleteRecursively() }
        }
        if (!rootDir.isDirectory) return

        val files = rootDir.listFiles().orEmpty()
        val extPackages = files
            .filter { it.isFile && it.name.endsWith(EXT_SUFFIX) }
            .mapTo(HashSet()) { it.name.removeSuffix(EXT_SUFFIX) }

        // Orphan receipts
        files
            .filter { it.isFile && it.name.endsWith(RECEIPT_SUFFIX) }
            .forEach { receiptFile ->
                val pkg = receiptFile.name.removeSuffix(RECEIPT_SUFFIX)
                if (pkg !in extPackages) {
                    receiptFile.delete()
                }
            }

        // Unparseable .ext files without a parseable receipt
        files
            .filter { it.isFile && it.name.endsWith(EXT_SUFFIX) }
            .forEach { ext ->
                val pkg = ext.name.removeSuffix(EXT_SUFFIX)
                val validName = runCatching { validatePackageName(pkg); true }.getOrDefault(false)
                if (!validName) {
                    ext.delete()
                } else if (readReceipt(pkg) == null && !canParseExt(ext)) {
                    ext.delete()
                }
            }
    }

    /** Total bytes occupied by committed `.ext` binaries and receipts. */
    fun usageBytes(): Long {
        if (!rootDir.isDirectory) return 0L
        return rootDir.listFiles()
            ?.filter { it.isFile && (it.name.endsWith(EXT_SUFFIX) || it.name.endsWith(RECEIPT_SUFFIX)) }
            ?.sumOf { it.length() }
            ?: 0L
    }

    companion object {
        const val EXTS_DIR_NAME = "exts"
        const val STAGING_DIR_NAME = ".staging"
        const val EXT_SUFFIX = ".ext"
        const val RECEIPT_SUFFIX = ".json"
        const val STAGING_SUFFIX = ".apk"

        private val SAFE_PACKAGE_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9._-]*$")

        fun validatePackageName(pkg: String) {
            if (pkg.isBlank() ||
                pkg.contains("..") ||
                pkg.contains('/') ||
                pkg.contains('\\') ||
                !SAFE_PACKAGE_REGEX.matches(pkg)
            ) {
                throw IllegalArgumentException("Invalid extension package name: $pkg")
            }
        }

        private fun ensureChildOf(parent: File, child: File) {
            val canonicalParent = parent.canonicalFile
            val canonicalChild = child.canonicalFile
            if (canonicalChild.parentFile != canonicalParent) {
                throw SecurityException("Path escapes store directory: $child")
            }
        }
    }
}
