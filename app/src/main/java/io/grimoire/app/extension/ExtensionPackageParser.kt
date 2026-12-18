package io.grimoire.app.extension

import android.content.pm.ApplicationInfo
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
        val hasCode = (appInfo.flags and ApplicationInfo.FLAG_HAS_CODE) != 0
        val hasNativeLibs = archiveContainsNativeLibs(apkFile)

        return ParsedExtensionArchive(
            packageName = pkg.packageName,
            label = label,
            versionName = pkg.versionName.orEmpty(),
            versionCode = PackageInfoCompat.getLongVersionCode(pkg),
            isGrimoireExtension = isExt,
            sourceClassName = className,
            minimumApiVersion = minApi,
            hasCode = hasCode,
            hasNativeLibs = hasNativeLibs,
            signerSha256 = extractSignerSha256(pkg),
        )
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

        /**
         * Returns true if [archiveFile] contains any native library entry under
         * `lib/` (defense in depth: Grimoire extensions are pure JVM).
         */
        fun archiveContainsNativeLibs(archiveFile: File): Boolean = runCatching {
            ZipFile(archiveFile).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (!entry.isDirectory && entry.name.startsWith("lib/")) {
                        return@use true
                    }
                }
                false
            }
        }.getOrDefault(true)

        fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256")
                .digest(bytes)
                .joinToString("") { "%02x".format(it) }
    }
}
