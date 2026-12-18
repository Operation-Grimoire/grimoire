package io.grimoire.app.extension

enum class ExtensionOrigin {
    SHARED,
    PRIVATE,
}

/**
 * Outcome of choosing between a system-installed ("shared") APK and a
 * Grimoire-private `.ext` copy for the same package name.
 */
data class ExtensionCandidateSelection(
    val winner: ExtensionInfo,
    /** Non-null when both copies exist with different signers; the private copy is NOT loaded. */
    val conflictPrivate: ExtensionInfo? = null,
    /** True when both copies share a signer and the shared copy is equal or newer, so the stale private file should be deleted. */
    val stalePrivateToDelete: Boolean = false,
)

/**
 * Pure precedence rule between a shared (system-installed) copy and a private
 * (`filesDir/exts/<pkg>.ext`) copy of the same extension package.
 *
 * - Only one copy present → that copy wins.
 * - Both present, different signers → shared wins; private is flagged as [ExtensionCandidateSelection.conflictPrivate] and not loaded.
 * - Both present, same signer, private strictly newer → private wins (both flags stay true so the UI can offer removing the shadowed app).
 * - Both present, same signer, shared newer or equal → shared wins (Mihon tie-breaker; keeps `adb install` fixtures authoritative) and stale private copy is marked for deletion.
 */
fun selectExtensionCandidate(
    shared: ExtensionInfo?,
    private: ExtensionInfo?,
): ExtensionCandidateSelection {
    require(shared != null || private != null) { "At least one candidate must be non-null" }
    if (shared == null) {
        return ExtensionCandidateSelection(
            winner = private!!.copy(hasSharedCopy = false, hasPrivateCopy = true),
        )
    }
    if (private == null) {
        return ExtensionCandidateSelection(
            winner = shared.copy(hasSharedCopy = true, hasPrivateCopy = false),
        )
    }

    val sameSigner = signersCompatible(shared, private)
    if (!sameSigner) {
        return ExtensionCandidateSelection(
            winner = shared.copy(hasSharedCopy = true, hasPrivateCopy = true),
            conflictPrivate = private,
        )
    }

    return if (private.versionCode > shared.versionCode) {
        ExtensionCandidateSelection(
            winner = private.copy(hasSharedCopy = true, hasPrivateCopy = true),
        )
    } else {
        ExtensionCandidateSelection(
            winner = shared.copy(hasSharedCopy = true, hasPrivateCopy = false),
            stalePrivateToDelete = true,
        )
    }
}

private fun signersCompatible(shared: ExtensionInfo, private: ExtensionInfo): Boolean {
    val sharedSigners = shared.signerSha256.normalizeSigners()
    val privateSigners = private.signerSha256.normalizeSigners()
    if (sharedSigners.isEmpty() || privateSigners.isEmpty()) return false
    if (sharedSigners == privateSigners) return true
    // Accept APK Signature Scheme v3 key rotation where the newer copy carries
    // the older copy's verified signer certificate(s) in its lineage history.
    return when {
        private.versionCode > shared.versionCode -> privateSigners.containsAll(sharedSigners)
        shared.versionCode > private.versionCode -> sharedSigners.containsAll(privateSigners)
        else -> false
    }
}

internal fun Set<String>.normalizeSigners(): Set<String> =
    mapNotNull { it.trim().lowercase().takeIf(String::isNotEmpty) }.toSet()
