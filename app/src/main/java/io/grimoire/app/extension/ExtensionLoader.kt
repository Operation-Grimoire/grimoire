package io.grimoire.app.extension

import android.content.Context
import dalvik.system.PathClassLoader
import dagger.hilt.android.qualifiers.ApplicationContext
import io.grimoire.api.source.Source
import io.grimoire.app.BuildConfig
import io.grimoire.app.extension.privateext.PrivateExtensionStore
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Loads an extension's [Source] from its installed APK (shared or private) and
 * **caches** the result.
 *
 * ## Why the cache exists
 *
 * [ExtensionManager.scanPackages] re-loads every installed extension on every
 * rescan, and the app rescans *often* — returning to the extensions screen,
 * opening browse, toggling a source, and each library sync all trigger one.
 *
 * A [PathClassLoader] is not cheap: it maps the APK's dex and pulls in the
 * extension's classes (and their static state) on first class load. Minting a
 * fresh one per scan churned a new class loader + source instance every time;
 * the discarded ones hold loaded `Class` objects and native dex mappings that
 * the GC reclaims slowly, so under heavy navigation they piled up faster than
 * they were collected and eventually exhausted the heap — surfacing as an
 * OutOfMemoryError on whatever thread next allocated (often the OkHttp HTTP/2
 * reader mid-download).
 *
 * Caching by package — invalidated when the APK's version, path, class name,
 * or [ExtensionInfo.contentKey] changes (an update or same-version repair) —
 * bounds this to **one class loader per installed extension** for the life of
 * the process. Reuse is safe: a [Source] is already long-lived (the same
 * instance sits in [ExtensionManager.extensions] between scans), and per-scan
 * settings are re-pushed onto it by [ExtensionManager.applyPreferences]
 * regardless of whether it was freshly loaded or served from cache.
 *
 * **Parent-first [PathClassLoader] is load-bearing**: extension APKs bundle
 * copies of `io.grimoire.api.*` and shared libraries, so delegating to the
 * host class loader first keeps `as Source` and host singletons (`SourceCookies`,
 * `SourceBrowser`) working.
 */
@Singleton
class ExtensionLoader internal constructor(
    private val privateExtsDir: File,
    private val hostApiVersion: String,
    private val instantiateSource: (ExtensionInfo) -> Source?,
) {
    @Inject constructor(
        @ApplicationContext context: Context,
    ) : this(
        privateExtsDir = File(context.filesDir, PrivateExtensionStore.EXTS_DIR_NAME),
        hostApiVersion = BuildConfig.EXTENSIONS_API_VERSION,
        instantiateSource = { info -> loadSourceFromApk(context, info) },
    )

    private class Cached(
        val versionCode: Long,
        val apkPath: String,
        val sourceClassName: String,
        val contentKey: String,
        val source: Source,
    )

    private val lock = Any()
    private val cache = HashMap<String, Cached>()

    fun load(info: ExtensionInfo): LoadedExtension? {
        if (info.origin == ExtensionOrigin.PRIVATE && !ensureSafePrivateArchive(info.apkPath)) {
            synchronized(lock) { cache.remove(info.packageName) }
            return LoadedExtension(info, null, loadFailure = ExtensionLoadFailure.INVALID_FILE)
        }
        val loaded = loadCompatibleExtension(info, hostApiVersion) { loadSource(info) }
        if (loaded?.source == null) synchronized(lock) { cache.remove(info.packageName) }
        return loaded
    }

    /**
     * Enforces Android 14+ Safer Dynamic Code Loading and canonical-path
     * containment for private archives before any [PathClassLoader] opens them.
     * If a private file somehow became writable (e.g., tampered or restored),
     * attempts to restore read-only mode; refuses to load if still writable.
     */
    private fun ensureSafePrivateArchive(apkPath: String): Boolean {
        val file = File(apkPath)
        if (java.nio.file.Files.isSymbolicLink(file.toPath())) return false
        val canonicalRoot = runCatching { privateExtsDir.canonicalFile }.getOrNull() ?: return false
        val canonicalFile = runCatching { file.canonicalFile }.getOrNull() ?: return false
        if (canonicalFile.parentFile != canonicalRoot || !canonicalFile.name.endsWith(PrivateExtensionStore.EXT_SUFFIX)) {
            return false
        }
        if (!canonicalFile.isFile) return false
        if (canonicalFile.canWrite()) {
            canonicalFile.setReadOnly()
            if (canonicalFile.canWrite()) return false
        }
        return true
    }

    private fun loadSource(info: ExtensionInfo): Source? = synchronized(lock) {
        cache[info.packageName]?.let { cached ->
            if (cached.versionCode == info.versionCode &&
                cached.apkPath == info.apkPath &&
                cached.sourceClassName == info.sourceClassName &&
                cached.contentKey == info.contentKey
            ) {
                return@synchronized cached.source
            }
        }
        val source = instantiateSource(info) ?: return@synchronized null
        cache[info.packageName] = Cached(
            versionCode = info.versionCode,
            apkPath = info.apkPath,
            sourceClassName = info.sourceClassName,
            contentKey = info.contentKey,
            source = source,
        )
        source
    }

    /**
     * Drops cached loaders for packages no longer present in [packageNames] (an
     * extension was uninstalled), so their class loaders become collectable
     * instead of lingering for the life of the process.
     */
    fun retainOnly(packageNames: Set<String>) = synchronized(lock) {
        cache.keys.retainAll(packageNames)
    }
}

private fun loadSourceFromApk(context: Context, info: ExtensionInfo): Source? = runCatching {
    val classLoader = PathClassLoader(info.apkPath, context.classLoader)
    classLoader.loadClass(info.sourceClassName)
        .getDeclaredConstructor()
        .newInstance() as Source
}.getOrNull()
