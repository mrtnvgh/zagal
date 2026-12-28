// The network the phone is on, as Android switches it (Wi-Fi ↔ mobile): what
// was connected over the one before is dead or about to be, though its
// sockets don't know yet.

package dev.herdr.mobile.session

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.util.Log
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow

class Networks(context: Context) {
    private val manager = context.getSystemService(ConnectivityManager::class.java)

    /** The default network's handle as it changes; null while there's none. */
    val current: Flow<Long?> = callbackFlow {
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                trySend(network.networkHandle)
            }

            override fun onLost(network: Network) {
                trySend(null)
            }
        }
        // Some Android 11 builds refuse it now and then: links then only have their backoff.
        val registered = runCatching { manager.registerDefaultNetworkCallback(callback) }
            .onFailure { Log.w("Zagal", "can't watch the network", it) }.isSuccess
        awaitClose { if (registered) manager.unregisterNetworkCallback(callback) }
    }
}

/** What a network change asks of the links. */
internal enum class NetworkMove {
    None,

    /** There's a network: what's down tries now. */
    Wake,

    /** Another one than before: what's up is on the old one, so everything connects again. */
    Redial,
}

internal class NetworkSwitch {
    private var last: Long? = null

    fun to(network: Long?): NetworkMove = when {
        network == null -> NetworkMove.None
        last == null || last == network -> NetworkMove.Wake
        else -> NetworkMove.Redial
    }.also { if (network != null) last = network }
}
