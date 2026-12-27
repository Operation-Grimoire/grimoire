package io.grimoire.app.extension

import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipFile
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Metadata and verification attributes extracted from an extension APK archive
 * without loading any dex code from it. Pure data so verification logic runs
 * directly on the JVM.
 */
data class ParsedExtensionArchive(
    val packageName: String,
    val label: String,
    val versionName: String,
    val versionCode: Long,
    val isGrimoireExtension: Boolean,
    val sourceClassName: String?,
    val minimumApiVersion: String?,
    val hasCode: Boolean,
    val hasNativeLibs: Boolean,
    val signerSha256: Set<String>,
    // History is useful for update continuity, but must never satisfy a current-key pin.
    val currentSigner: String? = signerSha256.singleOrNull(),
) {
    fun toExtensionInfo(
        origin: ExtensionOrigin,
        apkPath: String,
        contentKey: String = "",
    ): ExtensionInfo = ExtensionInfo(
        packageName = packageName,
        label = label,
        versionName = versionName,
        versionCode = versionCode,
        sourceClassName = sourceClassName.orEmpty(),
        apkPath = apkPath,
        minimumApiVersion = minimumApiVersion,
        origin = origin,
        signerSha256 = signerSha256,
        contentKey = contentKey,
        hasSharedCopy = origin == ExtensionOrigin.SHARED,
        hasPrivateCopy = origin == ExtensionOrigin.PRIVATE,
    )
}

/** Minimal installed-package summary used for continuity and anti-downgrade checks. */
data class ExistingExtensionCopy(
    val versionCode: Long,
    val signerSha256: Set<String>,
    val currentSigner: String? = signerSha256.singleOrNull(),
)

@Singleton
class ExtensionPackageParser @Inject constructor() {

    fun getInstalledPackagesWithMetaAndSigners(pm: PackageManager): List<PackageInfo> {
        val flags = signingAndMetaFlags()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.getInstalledPackages(flags)
        }
    }

    fun getInstalledPackageSummary(pm: PackageManager, packageName: String): ExistingExtensionCopy? {
        val pkg = runCatching {
            val flags = signingFlags()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(flags.toLong()))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(packageName, flags)
            }
        }.getOrNull() ?: return null
        return ExistingExtensionCopy(
            versionCode = PackageInfoCompat.getLongVersionCode(pkg),
            signerSha256 = extractSignerSha256(pkg),
            currentSigner = currentSigner(pkg),
        )
    }

    fun isInstalledOnSystem(pm: PackageManager, packageName: String): Boolean =
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(packageName, 0)
            }
            true
        }.getOrDefault(false)

    /** Maps a system-installed [PackageInfo] to [ExtensionInfo], or null if not a Grimoire extension. */
    fun toInstalledInfo(pm: PackageManager, pkg: PackageInfo): ExtensionInfo? {
        val appInfo = pkg.applicationInfo ?: return null
        val meta = appInfo.metaData ?: return null
        if (!meta.getBoolean(META_EXTENSION, false)) return null
        val className = meta.getString(META_CLASS)?.takeIf { it.isNotBlank() } ?: return null
        val minApi = if (meta.containsKey(META_MIN_API)) {
            meta.getString(META_MIN_API).orEmpty()
        } else {
            null
        }
        return ExtensionInfo(
            packageName = pkg.packageName,
            label = pm.getApplicationLabel(appInfo).toString(),
            versionName = pkg.versionName.orEmpty(),
            versionCode = PackageInfoCompat.getLongVersionCode(pkg),
            sourceClassName = className,
            apkPath = appInfo.sourceDir,
            minimumApiVersion = minApi,
            origin = ExtensionOrigin.SHARED,
            signerSha256 = extractSignerSha256(pkg),
            hasSharedCopy = true,
            hasPrivateCopy = false,
        )
    }

    /**
     * Parses an uninstalled APK/EXT archive on disk without executing any code
     * from it. Sets `sourceDir` / `publicSourceDir` on the archive's
     * [ApplicationInfo] so `loadLabel(pm)` resolves resources from the file.
     */
    fun parseArchive(pm: PackageManager, apkFile: File): ParsedExtensionArchive? {
        if (!apkFile.isFile) return null
        val flags = signingAndMetaFlags()
        val pkg = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageArchiveInfo(apkFile.path, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageArchiveInfo(apkFile.path, flags)
        } ?: return null

        val appInfo = pkg.applicationInfo ?: return null
        appInfo.sourceDir = apkFile.path
        appInfo.publicSourceDir = apkFile.path

        val meta = appInfo.metaData
        val isExt = meta?.getBoolean(META_EXTENSION, false) == true
        val className = meta?.getString(META_CLASS)
        val minApi = if (meta?.containsKey(META_MIN_API) == true) {
            meta.getString(META_MIN_API).orEmpty()
        } else {
            null
        }
        val label = runCatching { appInfo.loadLabel(pm).toString() }
            .getOrDefault(pkg.packageName)
        val zipInspection = inspectArchiveZip(apkFile) ?: return null

        return ParsedExtensionArchive(
            packageName = pkg.packageName,
            label = label,
            versionName = pkg.versionName.orEmpty(),
            versionCode = PackageInfoCompat.getLongVersionCode(pkg),
            isGrimoireExtension = isExt,
            sourceClassName = className,
            minimumApiVersion = minApi,
            hasCode = zipInspection.hasDexCode,
            hasNativeLibs = zipInspection.hasNativeLibs,
            currentSigner = currentSigner(pkg),
            signerSha256 = extractSignerSha256(pkg),
        )
    }

    private fun currentSigner(pkg: PackageInfo): String? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            pkg.signingInfo?.takeUnless { it.hasMultipleSigners() }
                ?.apkContentsSigners?.singleOrNull()?.let { sha256Hex(it.toByteArray()) }
        } else {
            @Suppress("DEPRECATION")
            pkg.signatures?.singleOrNull()?.let { sha256Hex(it.toByteArray()) }
        }

    fun extractSignerSha256(pkg: PackageInfo): Set<String> {
        val certs: List<ByteArray> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signingInfo = pkg.signingInfo ?: return emptySet()
            buildList {
                signingInfo.apkContentsSigners?.forEach { add(it.toByteArray()) }
                if (signingInfo.hasPastSigningCertificates()) {
                    signingInfo.signingCertificateHistory?.forEach { add(it.toByteArray()) }
                }
            }
        } else {
            @Suppress("DEPRECATION")
            pkg.signatures?.map { it.toByteArray() }.orEmpty()
        }
        return certs.map(::sha256Hex).toSet()
    }

    private fun signingFlags(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_SIGNATURES
        }

    private fun signingAndMetaFlags(): Int =
        PackageManager.GET_META_DATA or signingFlags()

    companion object {
        const val META_EXTENSION = "grimoire.extension"
        const val META_CLASS = "grimoire.extension.class"
        const val META_MIN_API = "grimoire.extension.minApi"

        data class ArchiveZipInspection(
            val hasDexCode: Boolean,
            val hasNativeLibs: Boolean,
        )

        /**
         * Single-pass ZIP inspection of an extension APK archive:
         * - verifies `classes.dex` is present (reliable across all API levels,
         *   unlike `ApplicationInfo.FLAG_HAS_CODE` from `getPackageArchiveInfo`),
         * - checks for any native library entry under `lib/` (defense in depth:
         *   Grimoire extensions are pure JVM).
         * Returns null if the archive cannot be opened as a valid ZIP.
         */
        fun inspectArchiveZip(archiveFile: File): ArchiveZipInspection? = runCatching {
            ZipFile(archiveFile).use { zip ->
                var hasDexCode = false
                var hasNativeLibs = false
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (entry.isDirectory) continue
                    if (entry.name == "classes.dex") hasDexCode = true
                    if (entry.name.startsWith("lib/")) hasNativeLibs = true
                    if (hasDexCode && hasNativeLibs) break
                }
                ArchiveZipInspection(hasDexCode = hasDexCode, hasNativeLibs = hasNativeLibs)
            }
        }.getOrNull()

        /**
         * Returns true if [archiveFile] contains any native library entry under
         * `lib/` (defense in depth: Grimoire extensions are pure JVM).
         */
        fun archiveContainsNativeLibs(archiveFile: File): Boolean =
            inspectArchiveZip(archiveFile)?.hasNativeLibs ?: true

        /** Returns true if [archiveFile] contains a `classes.dex` entry. */
        fun archiveContainsDexCode(archiveFile: File): Boolean =
            inspectArchiveZip(archiveFile)?.hasDexCode ?: false

        fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256")
                .digest(bytes)
                .joinToString("") { "%02x".format(it) }
    }
}
