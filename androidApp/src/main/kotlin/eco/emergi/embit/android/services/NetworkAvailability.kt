package eco.emergi.embit.android.services

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow

/**
 * Emits whenever the device regains network connectivity. Used by [AppStateManager] so a
 * bearer-validation retry waiting out its backoff delay (EMBIT-A18 round 4 item 1) runs
 * immediately on reconnect instead of waiting for the rest of that delay to elapse.
 */
interface NetworkAvailability {
    val events: Flow<Unit>
}

class AndroidNetworkAvailability(private val context: Context) : NetworkAvailability {
    override val events: Flow<Unit> = callbackFlow {
        val connectivityManager =
            context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                trySend(Unit)
            }
        }
        connectivityManager.registerDefaultNetworkCallback(callback)
        awaitClose { connectivityManager.unregisterNetworkCallback(callback) }
    }
}
