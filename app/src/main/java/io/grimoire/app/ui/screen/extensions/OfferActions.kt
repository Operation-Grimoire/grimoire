package io.grimoire.app.ui.screen.extensions

import androidx.compose.runtime.mutableStateMapOf
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async

/** Destination-scoped work. A rotation reattaches to the same request. Nothing is replayed after process death. */
internal class OfferActions : ViewModel() {
    private var listing: Pair<String, Deferred<ReviewedOffer>>? = null
    private val pending = mutableStateMapOf<String, Deferred<Unit>>()

    suspend fun load(request: OfferRequest): ReviewedOffer {
        val cached = listing?.takeIf { it.first == request.token }?.second
        val job = cached ?: viewModelScope.async { reviewSelection(request) }.also {
            listing?.second?.cancel()
            listing = request.token to it
        }
        return job.await()
    }

    // Only explicit dismissal, invalidation or a new review forgets work. Rotation
    // keeps its pending submission so the replacement screen can consume the result.
    fun forget(token: String?) {
        if (token == null) return
        pending.remove(token)?.cancel()
        if (listing?.first == token) {
            listing?.second?.cancel()
            listing = null
        }
    }

    fun pending(token: String) = pending[token]

    fun submit(request: OfferRequest, selected: List<OfferedExtension>, review: ReviewedOffer? = null) {
        if (pending.containsKey(request.token)) return
        pending[request.token] = viewModelScope.async { request.install(selected, review) }
    }

    fun consumed(token: String, job: Deferred<Unit>) {
        if (pending[token] === job) pending.remove(token)
    }
}
