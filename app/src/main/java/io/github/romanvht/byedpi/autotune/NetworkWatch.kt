package io.github.romanvht.byedpi.autotune

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import io.github.romanvht.byedpi.autotune.core.StopReason
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Notices a change of the network under test. The app's own VPN is stopped for the whole session,
 * so its transport is only waited out at the start and never taken for a change.
 */
internal class NetworkWatch(context: Context) : AutoCloseable {
    enum class Type { WIFI, CELLULAR, VPN, OTHER, NONE }

    private val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val changed = CompletableDeferred<StopReason>()
    private var initial: String? = null
    var type: Type = Type.NONE
        private set

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = check()
        override fun onLost(network: Network) = check()
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) = check()
    }

    /** Returns false when there is no network. */
    suspend fun start(): Boolean {
        withTimeoutOrNull(5_000) { while (current().first == Type.VPN) delay(100) }
        val (kind, key) = current()
        type = kind
        if (kind == Type.NONE) return false
        initial = key
        manager.registerNetworkCallback(
            NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), callback)
        return true
    }

    suspend fun awaitChange(): StopReason = changed.await()

    private fun check() {
        val (kind, key) = current()
        when {
            initial == null || key == initial -> Unit
            kind == Type.NONE -> changed.complete(StopReason.NETWORK_LOST)
            else -> changed.complete(StopReason.NETWORK_CHANGED)
        }
    }

    @Suppress("DEPRECATION")
    private fun current(): Pair<Type, String> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val network = manager.activeNetwork ?: return Type.NONE to ""
            val capabilities = manager.getNetworkCapabilities(network) ?: return Type.NONE to ""
            val kind = when {
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> Type.VPN
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> Type.WIFI
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> Type.CELLULAR
                else -> Type.OTHER
            }
            return kind to network.toString()
        }
        val info = manager.activeNetworkInfo?.takeIf { it.isConnected } ?: return Type.NONE to ""
        val kind = when (info.type) {
            ConnectivityManager.TYPE_VPN -> Type.VPN
            ConnectivityManager.TYPE_WIFI -> Type.WIFI
            ConnectivityManager.TYPE_MOBILE -> Type.CELLULAR
            else -> Type.OTHER
        }
        return kind to "${info.type}/${info.extraInfo}"
    }

    override fun close() {
        if (initial == null) return
        initial = null
        try {
            manager.unregisterNetworkCallback(callback)
        } catch (_: IllegalArgumentException) {
        }
    }
}
