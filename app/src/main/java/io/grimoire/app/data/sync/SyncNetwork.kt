package io.grimoire.app.data.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicLong

/** Whether the device has a usable network right now. */
enum class NetworkState {
    /** No active network with internet capability (e.g. airplane mode, no signal, or blocked background data). */
    OFFLINE,

    /** A network with internet capability is up, not yet validated (connecting, captive portal, or blocked probe). */
    UNVALIDATED,

    /** A usable, validated internet network is up. */
    USABLE,
}

/**
 * Current network state together with a monotonic [generation] that advances whenever the
 * default network switches to a different network handle or returns from [NetworkState.OFFLINE],
 * so make-before-break Wi-Fi/mobile/VPN switches are never conflated by [StateFlow].
 */
data class NetworkSnapshot(
    val state: NetworkState,
    val generation: Long = 0L,
)

/** Observes usable network availability without polling. */
interface SyncNetwork {
    val snapshot: StateFlow<NetworkSnapshot>

    val current: NetworkState get() = snapshot.value.state

    companion object {
        val AlwaysUsable: SyncNetwork = object : SyncNetwork {
            override val snapshot: StateFlow<NetworkSnapshot> = MutableStateFlow(NetworkSnapshot(NetworkState.USABLE, 0L))
        }
    }
}

/**
 * Watches Android's default network through [ConnectivityManager.registerDefaultNetworkCallback].
 * Never polls; falls back to [NetworkState.USABLE] if connectivity state cannot be read.
 */
class AndroidSyncNetwork(context: Context) : SyncNetwork {
    private val manager = context.getSystemService(ConnectivityManager::class.java)
    private val generation = AtomicLong(0L)
    private val _snapshot = MutableStateFlow(NetworkSnapshot(currentState(), 0L))
    override val snapshot: StateFlow<NetworkSnapshot> = _snapshot.asStateFlow()

    @Volatile private var activeNetwork: Network? = null
    @Volatile private var activeCaps: NetworkCapabilities? = null
    @Volatile private var activeBlocked: Boolean = false

    private fun publish(newState: NetworkState, switched: Boolean) {
        val prev = _snapshot.value
        val nextGen = if (switched || (prev.state == NetworkState.OFFLINE && newState != NetworkState.OFFLINE)) {
            generation.incrementAndGet()
        } else {
            generation.get()
        }
        _snapshot.value = NetworkSnapshot(newState, nextGen)
    }

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val switched = activeNetwork != null && activeNetwork != network
            activeNetwork = network
            activeBlocked = false
            val caps = runCatching { manager?.getNetworkCapabilities(network) }.getOrNull()
            activeCaps = caps
            // onAvailable can precede capability population on some builds; treat as at least unvalidated.
            val next = caps?.let(::classify) ?: NetworkState.UNVALIDATED
            publish(next, switched = switched)
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            val switched = activeNetwork != null && activeNetwork != network
            activeNetwork = network
            activeCaps = networkCapabilities
            val next = if (activeBlocked) NetworkState.OFFLINE else classify(networkCapabilities)
            publish(next, switched = switched)
        }

        override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
            if (activeNetwork != null && activeNetwork != network) return
            activeNetwork = network
            activeBlocked = blocked
            val caps = activeCaps ?: runCatching { manager?.getNetworkCapabilities(network) }.getOrNull()
            val next = if (blocked) NetworkState.OFFLINE else classify(caps)
            publish(next, switched = false)
        }

        override fun onLost(network: Network) {
            if (activeNetwork == null || activeNetwork == network) {
                activeNetwork = null
                activeCaps = null
                activeBlocked = false
                publish(NetworkState.OFFLINE, switched = false)
            }
        }

        override fun onUnavailable() {
            activeNetwork = null
            activeCaps = null
            activeBlocked = false
            publish(NetworkState.OFFLINE, switched = false)
        }
    }

    init {
        if (manager != null) {
            try {
                activeNetwork = manager.activeNetwork
                activeCaps = activeNetwork?.let { manager.getNetworkCapabilities(it) }
                manager.registerDefaultNetworkCallback(callback)
            } catch (failure: Exception) {
                Log.w("GrimoireSync", "Could not register network callback", failure)
                _snapshot.value = NetworkSnapshot(NetworkState.USABLE, 0L)
            }
        }
    }

    private fun currentState(): NetworkState {
        val cm = manager ?: return NetworkState.USABLE
        return try {
            val active = cm.activeNetwork ?: return NetworkState.OFFLINE
            classify(cm.getNetworkCapabilities(active))
        } catch (_: Exception) {
            NetworkState.USABLE
        }
    }

    companion object {
        internal fun classify(capabilities: NetworkCapabilities?): NetworkState {
            if (capabilities == null) return NetworkState.OFFLINE
            if (!capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return NetworkState.OFFLINE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED)
            ) {
                return NetworkState.OFFLINE
            }
            return if (capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                NetworkState.USABLE
            } else {
                NetworkState.UNVALIDATED
            }
        }
    }
}
