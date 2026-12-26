package io.grimoire.app.extension

import io.grimoire.app.data.book.LOCAL_SOURCE_ID
import io.grimoire.app.data.book.LOCAL_PKG
import io.grimoire.api.source.AdultContent
import io.grimoire.api.source.Source
import io.grimoire.api.source.SourceInfo
import io.grimoire.api.source.sourceIdFor
import kotlinx.coroutines.CancellationException

/**
 * Reason a private extension archive was kept visible for management without
 * loading its code into the process.
 */
enum class ExtensionLoadFailure {
    /** A private copy exists with a different signer than the installed Android app copy. */
    CONFLICT,
    /** A private archive failed load-time signer or pin verification. */
    UNTRUSTED,
    /** A private archive failed read-only enforcement or canonical-path validation. */
    INVALID_FILE,
}

data class LoadedExtension(
    val info: ExtensionInfo,
    val source: Source?,
    val loadFailure: ExtensionLoadFailure? = null,
    /**
     * Non-null when a shared copy is loaded alongside an unloaded private copy
     * that failed validation ([ExtensionLoadFailure.CONFLICT], [ExtensionLoadFailure.UNTRUSTED],
     * or [ExtensionLoadFailure.INVALID_FILE]).
     */
    val privateCopyFailure: ExtensionLoadFailure? = null,
) {
    /** True only when the winning shared copy has a private copy signed by a different key. */
    val hasConflictingPrivateCopy: Boolean
        get() = privateCopyFailure == ExtensionLoadFailure.CONFLICT
    // Rejected API requirements keep package identity without loading a Source.
    // Legacy/supported APKs still need a metadata probe for missing API methods.
    private val metadata = runCatching {
        val current = requireNotNull(source)
        current.lang.code to (current.javaClass.getAnnotation(SourceInfo::class.java)?.adultContent ?: AdultContent.NONE)
    }.onFailure {
        if (it is CancellationException || it is VirtualMachineError || it is ThreadDeath) throw it
    }
    val lang: String? get() = metadata.getOrNull()?.first
    val isCompatible: Boolean get() = loadFailure == null && metadata.isSuccess
    val origin: ExtensionOrigin get() = info.origin
    val requiredApiVersion: String?
        get() = if (source == null && loadFailure == null) declaredExtensionApi(info.minimumApiVersion) else null

    /** Canonical identity the app keys saved novels by — derived from the package, not [Source.id]. */
    val id: Long get() = sourceIdFor(info.packageName)

    /** Adult-content rating declared on the source's `@SourceInfo`; [AdultContent.NONE] if absent. */
    val adultContent: AdultContent
        get() = metadata.getOrNull()?.second ?: AdultContent.NONE
}

/** Package that serves [sourceId], or "" when its extension is not installed. */
internal fun List<LoadedExtension>.packageNameFor(sourceId: Long): String =
    if (sourceId == LOCAL_SOURCE_ID) LOCAL_PKG
    else firstOrNull { it.id == sourceId }?.info?.packageName.orEmpty()

/**
 * Plain display name of the loaded source serving [sourceId] for sync, or null when the extension
 * did not load, is incompatible, is missing, or is the local-books source. Prefers [Source.name]
 * (plain, unprefixed, not localized by launcher labels), strips launcher prefixes (`": "`) from
 * [ExtensionInfo.label] as fallback, and never returns a raw package name.
 */
internal fun List<LoadedExtension>.syncedSourceNameFor(sourceId: Long): String? {
    if (sourceId == LOCAL_SOURCE_ID) return null
    val loaded = firstOrNull { it.id == sourceId } ?: return null
    if (!loaded.isCompatible || loaded.source == null) return null
    val candidate = loaded.source.name.trim().ifEmpty {
        loaded.info.label.substringAfter(": ", loaded.info.label).trim()
    }
    return candidate.takeIf { it.isNotEmpty() && it != loaded.info.packageName }
}

/**
 * The extension behind a novel's page. The page may have been opened without a package, while the
 * extension was missing or not found yet; then the novel's [sourceId] tells which one it is.
 */
internal fun List<LoadedExtension>.serving(packageName: String, sourceId: Long): LoadedExtension? =
    firstOrNull { it.info.packageName == packageName } ?: firstOrNull { sourceId > 0L && it.id == sourceId }
