package io.grimoire.app.extension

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
    /** True when the winning shared copy is accompanied by an unloaded private copy with a different signer. */
    val hasConflictingPrivateCopy: Boolean = false,
) {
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
