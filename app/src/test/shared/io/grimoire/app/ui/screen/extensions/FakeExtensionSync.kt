package io.grimoire.app.ui.screen.extensions

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/** A local source for screen tests and preview fixtures. No network or installer. */
internal class FakeExtensionSync(initial: ExtensionSyncState) : ExtensionSync {
    override val state = MutableStateFlow(initial)
    var reviews = 0
    var reviewResult: suspend (RepoOffer) -> List<OfferedExtension> = { it.extensions }
    var onInstall: suspend (RepoOffer, List<String>) -> Unit = { _, _ -> }

    override fun answer(enabled: Boolean) {
        state.update { it.copy(choices = it.choices.copy(enabled = enabled, answered = true)) }
    }

    override fun dismiss(offer: RepoOffer) {
        state.update {
            it.copy(
                offers = it.offers - offer,
                dismissed = it.dismissed + DismissedOffer(offer.id, offer.name, offer.name),
                choices = it.choices.copy(dismissed = it.choices.dismissed + offer.id),
            )
        }
    }

    override fun restore(offer: DismissedOffer) {
        state.update {
            it.copy(dismissed = it.dismissed - offer, choices = it.choices.copy(dismissed = it.choices.dismissed - offer.token))
        }
    }

    override suspend fun review(request: OfferRequest): List<OfferedExtension> {
        reviews++
        return reviewResult(request.offer)
    }

    override suspend fun install(request: OfferRequest, selection: List<OfferedExtension>, review: ReviewedOffer?) {
        request.requireCurrent()
        onInstall(request.offer, selection.map { it.pkg })
    }
}
