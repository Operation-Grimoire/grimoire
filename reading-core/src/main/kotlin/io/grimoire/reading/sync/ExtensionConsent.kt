package io.grimoire.reading.sync

import java.security.MessageDigest

/** Keep offers hidden during startup, incomplete reads and lock transitions. */
enum class HiddenAccessState {
    UNKNOWN, LOCKED, UNLOCKED;

    val hideOffers get() = this != UNLOCKED

    companion object {
        fun from(hasHiddenCategory: Boolean?, hasPin: Boolean?, unlocked: Boolean?): HiddenAccessState = when {
            hasHiddenCategory == null || hasPin == null -> UNKNOWN
            !hasHiddenCategory && !hasPin -> UNLOCKED
            unlocked == null -> UNKNOWN
            unlocked -> UNLOCKED
            else -> LOCKED
        }
    }
}

/** Display only. Verify signatures with the full key. Matches Desktop's eight groups of four hex digits. */
fun desktopKeyFingerprint(key: String): String? {
    val raw = SyncRepoUrls.decodeDesktopPublicKey(key) ?: return null
    return MessageDigest.getInstance("SHA-256").digest(raw).take(16)
        .joinToString("") { "%02x".format(it) }.chunked(4).joinToString(" ")
}

fun SyncRecord.Repo.displayLabel(): String =
    name?.takeIf { it.isNotBlank() } ?: SyncRepoUrls.safeHostForLog(desktop?.indexUrl ?: android?.indexUrl)

fun SyncRecord.Source.displayLabel(): String = name?.takeIf { it.isNotBlank() } ?: packageName

/** Use the app's localized label for Official, never a foreign source's display name or address. */
fun ExtensionOfferRow.displayLabel(officialLabel: String = "Official"): String = when (this) {
    is ExtensionOfferRow.Direct -> if (isOfficial) officialLabel else displayName?.takeIf { it.isNotBlank() }
        ?: SyncRepoUrls.safeHostForLog(targetUrl)
    is ExtensionOfferRow.Review -> displayName?.takeIf { it.isNotBlank() } ?: SyncRepoUrls.safeHostForLog(targetUrl)
}

/**
 * Freeze the offer before the first request. Supply a fresh plan at dispatch and invalidate
 * [generation] on every lock, account, switch or trust transition, even a change back.
 * For Official pass only the app's built-in address and pin. Never infer the effective
 * repository from a nested source, which may be a foreign listing promoted to Official.
 * This check binds consent. Signature, redirect and installer checks still belong to the app.
 */
class ExtensionConsentSnapshot private constructor(
    private val account: String,
    private val generation: Long,
    val repoId: String,
    val targetUrl: String,
    val desktopPublicKey: String?,
    private val review: Boolean,
    private val sibling: Boolean,
    private val packages: Set<String>,
    private val selected: Set<String> = packages,
) {
    /** Freeze the reader's choice from the checklist. A dispatch may neither add nor swap a package. */
    fun forSelection(selectedPackages: Set<String>): ExtensionConsentSnapshot? {
        if (!selected.containsAll(selectedPackages)) return null
        return ExtensionConsentSnapshot(
            account, generation, repoId, targetUrl, desktopPublicKey, review, sibling, packages, selectedPackages.toSet(),
        )
    }

    /** Check the entire original offer before requesting the index, before any checklist selection. */
    fun verifyFetch(
        account: String,
        generation: Long,
        access: HiddenAccessState,
        row: ExtensionOfferRow?,
        requestUrl: String,
        officialIndexUrl: String? = null,
        officialPublicKey: String? = null,
    ): Boolean = verify(account, generation, access, row, requestUrl, packages, officialIndexUrl, officialPublicKey)

    fun verify(
        account: String,
        generation: Long,
        access: HiddenAccessState,
        row: ExtensionOfferRow?,
        requestUrl: String,
        selectedPackages: Set<String>,
        officialIndexUrl: String? = null,
        officialPublicKey: String? = null,
    ): Boolean {
        val next = capture(account, generation, access, row, officialIndexUrl, officialPublicKey) ?: return false
        return requestUrl == targetUrl && this.account == next.account && this.generation == next.generation &&
            repoId == next.repoId && targetUrl == next.targetUrl && desktopPublicKey == next.desktopPublicKey &&
            review == next.review && sibling == next.sibling && packages == next.packages && selected == selectedPackages
    }

    companion object {
        fun capture(
            account: String,
            generation: Long,
            access: HiddenAccessState,
            row: ExtensionOfferRow?,
            officialIndexUrl: String? = null,
            officialPublicKey: String? = null,
        ): ExtensionConsentSnapshot? {
            if (account.isBlank() || access.hideOffers || row == null) return null
            val official = row is ExtensionOfferRow.Direct && row.isOfficial
            if (official != (row.repoId == SyncRepoUrls.OFFICIAL_REPO_ID)) return null
            val address: String
            val key: String?
            when (row) {
                is ExtensionOfferRow.Direct -> {
                    address = (if (official) officialIndexUrl else row.targetUrl) ?: return null
                    key = if (official) officialPublicKey else row.desktopPublicKey
                }
                is ExtensionOfferRow.Review -> {
                    if (row.requiresTrustResolution) return null
                    address = row.targetUrl
                    key = row.desktopPublicKey
                }
            }
            when (val parsed = SyncRepoUrls.classify(address)) {
                SyncRepoUrl.Official -> if (!official) return null
                is SyncRepoUrl.Eligible -> if (parsed.repoId != row.repoId || parsed.normalizedUrl != address) return null
                SyncRepoUrl.LocalOnly -> return null
            }
            // The encoding is canonical, so comparing the entire string compares all 32 bytes.
            if (key != null && !SyncRepoUrls.isValidDesktopPublicKey(key)) return null
            return ExtensionConsentSnapshot(
                account, generation, row.repoId, address, key, row is ExtensionOfferRow.Review,
                row is ExtensionOfferRow.Review && row.probingSibling, row.extensions.mapTo(hashSetOf()) { it.packageName },
            )
        }
    }
}
