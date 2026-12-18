package io.grimoire.app.extension.repo

import io.grimoire.api.model.lang.Language
import io.grimoire.api.source.AdultContent
import io.grimoire.app.extension.ExtensionLoadFailure
import io.grimoire.app.extension.ExtensionOrigin
import io.grimoire.app.extension.LoadedExtension

sealed interface ExtensionItem {
    val packageName: String
    val name: String
    val lang: String
    val versionName: String
    val iconUrl: String?
    val adultContent: AdultContent
    val requiredApiVersion: String? get() = when (this) {
        is Installed -> loaded.requiredApiVersion
        is InstalledOnly -> loaded.requiredApiVersion
        is Available -> null
    }
    val isCompatible: Boolean get() = when (this) {
        is Installed -> loaded.isCompatible
        is InstalledOnly -> loaded.isCompatible
        is Available -> true
    }
    val loadFailure: ExtensionLoadFailure? get() = when (this) {
        is Installed -> loaded.loadFailure
        is InstalledOnly -> loaded.loadFailure
        is Available -> null
    }
    val origin: ExtensionOrigin? get() = when (this) {
        is Installed -> loaded.origin
        is InstalledOnly -> loaded.origin
        is Available -> null
    }
    val installedVersionCode: Long? get() = when (this) {
        is Installed -> loaded.info.versionCode
        is InstalledOnly -> loaded.info.versionCode
        is Available -> null
    }
    val hasSharedCopy: Boolean get() = when (this) {
        is Installed -> loaded.info.hasSharedCopy
        is InstalledOnly -> loaded.info.hasSharedCopy
        is Available -> false
    }
    val hasPrivateCopy: Boolean get() = when (this) {
        is Installed -> loaded.info.hasPrivateCopy
        is InstalledOnly -> loaded.info.hasPrivateCopy
        is Available -> false
    }
    val privateCopyFailure: ExtensionLoadFailure? get() = when (this) {
        is Installed -> loaded.privateCopyFailure
        is InstalledOnly -> loaded.privateCopyFailure
        is Available -> null
    }
    val hasConflictingPrivateCopy: Boolean get() = when (this) {
        is Installed -> loaded.hasConflictingPrivateCopy
        is InstalledOnly -> loaded.hasConflictingPrivateCopy
        is Available -> false
    }
    /** True when Grimoire is running a newer private copy while an older Android app copy is still installed. */
    val hasShadowedSharedCopy: Boolean
        get() = origin == ExtensionOrigin.PRIVATE && hasSharedCopy

    /** Whether the source serves any adult content (PARTIAL or FULL) — drives the 18+ badge. */
    val isAdult: Boolean get() = adultContent != AdultContent.NONE

    data class InstalledOnly(
        val loaded: LoadedExtension,
    ) : ExtensionItem {
        override val packageName = loaded.info.packageName
        override val name = loaded.info.label.substringAfter(": ", loaded.info.label)
        override val lang = loaded.lang ?: Language.UNKNOWN.code
        override val versionName = loaded.info.versionName
        override val iconUrl: String? = null
        override val adultContent = loaded.adultContent
    }

    data class Available(
        val remote: RemoteExtension,
    ) : ExtensionItem {
        override val packageName = remote.pkg
        override val name = remote.name
        override val lang = remote.lang
        override val versionName = remote.versionName
        override val iconUrl: String? = remote.iconUrl
        override val adultContent = parseAdultContent(remote.adultContent)
    }

    data class Installed(
        val loaded: LoadedExtension,
        val remote: RemoteExtension,
    ) : ExtensionItem {
        override val packageName = loaded.info.packageName
        override val name = remote.name
        override val lang = loaded.lang ?: remote.lang
        override val versionName = loaded.info.versionName
        override val iconUrl: String? = remote.iconUrl
        override val adultContent = loaded.adultContent
        val hasUpdate: Boolean = remote.versionCode > loaded.info.versionCode
        val remoteVersionName: String = remote.versionName
        val apkUrl: String = remote.url
    }
}

/** Resolve an index.json adult-content name to [AdultContent], tolerant of case / unknowns. */
private fun parseAdultContent(raw: String): AdultContent =
    AdultContent.entries.firstOrNull { it.name.equals(raw.trim(), ignoreCase = true) }
        ?: AdultContent.NONE
