package io.grimoire.app.extension

data class ExtensionInfo(
    val packageName: String,
    val label: String,
    val versionName: String,
    val versionCode: Long,
    val sourceClassName: String,
    val apkPath: String,
    val minimumApiVersion: String? = null,
    val origin: ExtensionOrigin = ExtensionOrigin.SHARED,
    val signerSha256: Set<String> = emptySet(),
    val contentKey: String = "",
    val hasSharedCopy: Boolean = origin == ExtensionOrigin.SHARED,
    val hasPrivateCopy: Boolean = origin == ExtensionOrigin.PRIVATE,
)
