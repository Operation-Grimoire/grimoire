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

/** Whether the device has a usable network right now. */
enum class NetworkState {
    /** No active network with internet capability (e.g. airplane mode or no signal). */
    OFFLINE,

    /** A network with internet capability is up, not yet validated (connecting, captive portal, or blocked probe). */
    UNVALIDATED,

    /** A usable, validated internet network is up. */
    USABLE,
}

/** Observes usable network availability without polling. */
interface SyncNetwork {
    val state: StateFlow<NetworkState>

    companion object {
        val AlwaysUsable: SyncNetwork = object : SyncNetwork {
            override val state: StateFlow<NetworkState> = MutableStateFlow(NetworkState.USABLE)
        }
    }
}

/**
 * Watches Android's default network through [ConnectivityManager.registerDefaultNetworkCallback].
 * Never polls; falls back to [NetworkState.USABLE] if connectivity state cannot be read.
 */
class AndroidSyncNetwork(context: Context) : SyncNetwork {
    private val manager = context.getSystemService(ConnectivityManager::class.java)
    private val _state = MutableStateFlow(currentState())
    override val state: StateFlow<NetworkState> = _state.asStateFlow()

    @Volatile private var activeNetwork: Network? = null

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            activeNetwork = network
            val caps = runCatching { manager?.getNetworkCapabilities(network) }.getOrNull()
            // onAvailable can precede capability population on some builds; treat as at least unvalidated.
            _state.value = caps?.let(::classify) ?: NetworkState.UNVALIDATED
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            activeNetwork = network
            _state.value = classify(networkCapabilities)
        }

        override fun onLost(network: Network) {
            if (activeNetwork == null || activeNetwork == network) {
                activeNetwork = null
                _state.value = NetworkState.OFFLINE
            }
        }

        override fun onUnavailable() {
            activeNetwork = null
            _state.value = NetworkState.OFFLINE
        }
    }

    init {
        if (manager != null) {
            try {
                activeNetwork = manager.activeNetwork
                manager.registerDefaultNetworkCallback(callback)
            } catch (failure: Exception) {
                Log.w("GrimoireSync", "Could not register network callback", failure)
                _state.value = NetworkState.USABLE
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
