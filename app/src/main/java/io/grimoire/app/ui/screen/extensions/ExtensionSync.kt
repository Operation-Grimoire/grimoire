package io.grimoire.app.ui.screen.extensions

import androidx.compose.runtime.staticCompositionLocalOf
import io.grimoire.app.BuildConfig
import io.grimoire.app.auth.account.AccountState
import io.grimoire.app.auth.account.AccountSyncState
import io.grimoire.app.data.preferences.ExtensionChoices
import io.grimoire.app.data.sync.ExtensionOwner
import io.grimoire.app.extension.InstallGuard
import io.grimoire.app.extension.repo.ExtensionRepository
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.StateFlow
import java.security.MessageDigest

/** Only live, reconciled offers cross this boundary. No network work on observation. */
internal interface ExtensionSync {
    val state: StateFlow<ExtensionSyncState?>
    fun answer(enabled: Boolean)
    fun dismiss(offer: RepoOffer)
    fun restore(offer: DismissedOffer)

    // Use the supplied snapshot. Recheck request.requireCurrent() after suspension and
    // immediately before each request or local write. Carry installGuard through staging.
    suspend fun review(request: OfferRequest): List<OfferedExtension>
    suspend fun install(request: OfferRequest, selection: List<OfferedExtension>, review: ReviewedOffer?)
}

internal val LocalExtensionSync = staticCompositionLocalOf<ExtensionSync?> { null }

internal data class ExtensionSyncState(
    val account: String,
    val choices: ExtensionChoices,
    val offers: List<RepoOffer> = emptyList(),
    val dismissed: List<DismissedOffer> = emptyList(),
    val localOnlyUrls: Set<String> = emptySet(),
    val excessUrls: Set<String> = emptySet(),
    val extensionLimit: Boolean = false,
    val systemInstaller: Boolean = false,
) {
    fun visibleOffers(privacy: OfferPrivacy?) = if (privacy?.allows(account) == true && choices.enabled) {
        offers.filter { it.shows }
    } else {
        emptyList()
    }

    /**
     * Whether locked hidden categories keep offers from showing. True no matter if there is an offer, so
     * saying it tells nobody that one is waiting. False while the switch is off, or before the lock is known.
     */
    fun offersLocked(privacy: OfferPrivacy?) =
        choices.enabled && privacy?.account == account && privacy.locked

    /** Under the same rule as the offers themselves. */
    fun visibleDismissed(privacy: OfferPrivacy?) =
        if (privacy?.allows(account) == true && choices.enabled) dismissed else emptyList()
}

/** An offer the reader turned down that shows again as soon as they want it back. */
internal data class DismissedOffer(
    val token: String,
    val name: String,
    /** The host of a repository, or the repository an extension is from. Never a whole address. */
    val from: String,
    /** Null for a repository. */
    val lang: String? = null,
    /** The session it was shown in. Null in screen tests only. */
    val owner: ExtensionOwner? = null,
)

/** The shared adapter decodes the platform key. Copy its bytes into immutable, canonical hex. */
@JvmInline
internal value class OfferKey private constructor(val hex: String) {
    companion object {
        fun fromBytes(bytes: ByteArray): OfferKey {
            require(bytes.size == 32)
            return OfferKey(bytes.toHexString())
        }
    }
}

internal sealed interface OfferEndpoint {
    val url: String
    val key: OfferKey?

    data object Official : OfferEndpoint {
        override val url = ExtensionRepository.DEFAULT_REPO_INDEX_URL
        override val key = OfferKey.fromBytes(BuildConfig.OFFICIAL_EXTENSION_SIGNER_SHA256.hexToByteArray())
    }

    data class Custom(
        override val url: String,
        val host: String,
        override val key: OfferKey? = null,
        val usable: Boolean = true,
    ) : OfferEndpoint
}

internal data class RepoOffer(
    // Opaque local revision, renewed on any change, including a change back.
    val id: String,
    val name: String,
    val extensions: List<OfferedExtension>,
    val endpoint: OfferEndpoint,
    val localUrl: String? = null,
    val localEnabled: Boolean = false,
    val binding: OfferBinding? = null,
) {
    val official get() = endpoint === OfferEndpoint.Official
    val enrolled get() = localEnabled && localUrl == endpoint.url
    val newRepo get() = !official && localUrl == null
    /** An offer of a repository that is off here does not show. */
    val shows get() = newRepo || enrolled
    val usable get() = (endpoint as? OfferEndpoint.Custom)?.usable != false
    val direct get() = usable && enrolled && extensions.size == 1

    /** From the official repository's own catalogue, which only an offer of that repository carries. */
    fun iconUrl(extension: OfferedExtension) = extension.remote?.iconUrl?.takeIf { official && enrolled }
}

internal data class OfferedExtension(
    val pkg: String,
    val name: String,
    val lang: String,
    val versionName: String = "",
    val signerSha256: OfferKey? = null,
    val remote: io.grimoire.app.extension.repo.RemoteExtension? = null,
)

internal fun AccountSyncState.extensionSubject(): String? =
    (account as? AccountState.SignedIn)?.account?.subject?.takeUnless {
        libraryChoice || signOutPending || restoreFailed
    }

internal data class OfferPrivacy(val account: String?, val locked: Boolean, val revision: Long = 0) {
    fun allows(subject: String) = !locked && account == subject
}

internal fun offersLocked(unlocked: Boolean, pin: Boolean, hidden: Boolean) =
    io.grimoire.reading.sync.HiddenAccessState.from(hidden, pin, unlocked).hideOffers

/** Retain the exact tap target. Never look up a replacement by name, ID or equivalent URL. */
internal class OfferRequest(
    private val sync: ExtensionSync,
    private val privacy: StateFlow<OfferPrivacy?>,
    internal val access: OfferPrivacy,
    private val account: String,
    val offer: RepoOffer,
) {
    // Keep a bounded restore token even for a long checklist. A changed offer needs another tap.
    val token = bindingToken(
        listOf(
            account, access.revision.toString(), offer.id, offer.endpoint.url, offer.endpoint.key?.hex,
            offer.official.toString(), offer.localUrl, offer.localEnabled.toString(), offer.usable.toString(),
        ),
        offer.extensions,
    )

    private fun allowed(state: ExtensionSyncState?): Boolean =
        state != null && privacy.value == access && access.allows(account) &&
            state.account == account && state.choices.enabled

    private fun current(): Boolean {
        val state = sync.state.value ?: return false
        return allowed(state) && state.offers.singleOrNull { it.id == offer.id } == offer &&
            offer.usable && (offer.newRepo || offer.enrolled) &&
            offer.extensions.distinctBy { it.pkg }.size == offer.extensions.size
    }

    fun requireCurrent() {
        if (!current()) throw ChangedOffer()
    }

    // Enrolling a repository or installing the first item may itself remove the offer.
    // After that point the adapter checks the original source records and the enrolled
    // local row, independently of which suggestions are still visible.
    fun installGuard(sourceStillMatches: () -> Boolean): InstallGuard = object : InstallGuard {
        override fun invoke() = allowed(sync.state.value) && sourceStillMatches()
        override fun updates() = merge(privacy.map { Unit }, sync.state.map { Unit })
    }

    fun dismiss() {
        if (current()) sync.dismiss(offer)
    }

    suspend fun review(): List<OfferedExtension> {
        requireCurrent()
        val result = sync.review(this)
        requireCurrent()
        return result
    }

    suspend fun install(selection: List<OfferedExtension>, reviewed: ReviewedOffer? = null) {
        requireCurrent()
        if (reviewed == null) {
            check(offer.direct && selection == offer.extensions)
        } else {
            check(reviewed.token == token && reviewed.available.containsAll(selection))
        }
        check(selection.isNotEmpty() || offer.newRepo)
        check(selection.distinctBy { it.pkg }.size == selection.size)
        selection.forEach { selected ->
            val original = offer.extensions.single { it.pkg == selected.pkg }
            check(original.signerSha256 == null || selected.signerSha256 == original.signerSha256)
            if (offer.official) check(selected.signerSha256 == null || selected.signerSha256 == offer.endpoint.key)
        }
        sync.install(this, selection, reviewed)
    }
}

internal fun bindingToken(fields: List<String?>, extensions: List<OfferedExtension>): String {
    val digest = MessageDigest.getInstance("SHA-256")
    fun append(value: String?) {
        digest.update((value?.length ?: -1).toString().toByteArray())
        digest.update(':'.code.toByte())
        if (value != null) digest.update(value.toByteArray())
    }
    fields.forEach(::append)
    extensions.forEach {
        append(it.pkg)
        append(it.signerSha256?.hex)
        append(it.remote?.url)
        append(it.remote?.sha256)
        append(it.remote?.versionCode?.toString())
    }
    return digest.digest().toHexString()
}

internal class ChangedOffer : IllegalStateException()

internal data class ReviewedOffer(
    val token: String,
    val available: List<OfferedExtension>,
    val missing: List<OfferedExtension>,
    // Keep the listing in the review job only. Enrolling can then display it without a second request.
    val catalog: List<OfferedExtension> = available,
)

internal suspend fun reviewSelection(request: OfferRequest): ReviewedOffer {
    val offer = request.offer
    val catalog = request.review()
    val listed = catalog.groupBy { it.pkg }
    val (available, missing) = offer.extensions.partition { listed[it.pkg]?.size == 1 }
    val matching = available.map { original ->
        val found = listed.getValue(original.pkg).single()
        if (original.signerSha256 != null && original.signerSha256 != found.signerSha256) throw ChangedOffer()
        if (offer.official && found.signerSha256 != null && found.signerSha256 != offer.endpoint.key) throw ChangedOffer()
        found
    }
    return ReviewedOffer(request.token, matching, missing, catalog)
}
