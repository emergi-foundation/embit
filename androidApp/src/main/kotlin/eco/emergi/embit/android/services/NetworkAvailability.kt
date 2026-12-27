package eco.emergi.embit.android.services

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * Emits whenever the device regains network connectivity after losing it. Used by
 * [AppStateManager] so a bearer-validation retry waiting out its backoff delay (EMBIT-A18
 * round 4 item 1) runs immediately on reconnect instead of waiting for the rest of that delay
 * to elapse.
 */
interface NetworkAvailability {
    val events: Flow<Unit>
}

/**
 * Registers exactly one `ConnectivityManager` callback for this instance's whole lifetime
 * (not re-registered per collector) and republishes it as a hot, no-replay [SharedFlow][events]:
 * a late collector only ever observes transitions that happen after it starts collecting,
 * never a past one. [android.net.ConnectivityManager.NetworkCallback.onAvailable] fires
 * synchronously, right at `registerDefaultNetworkCallback`, whenever a network is already up -
 * that is not a lost-then-regained transition and must not be reported as [events] (EMBIT-A18
 * round 5 item 1): only an `onAvailable` that follows an `onLost` counts.
 */
class AndroidNetworkAvailability(context: Context) : NetworkAvailability {
    private val _events = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    override val events: Flow<Unit> = _events.asSharedFlow()

    init {
        val connectivityManager =
            context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        var hasBeenUnavailable = false
        connectivityManager.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onLost(network: Network) {
                hasBeenUnavailable = true
            }

            override fun onAvailable(network: Network) {
                if (hasBeenUnavailable) {
                    hasBeenUnavailable = false
                    _events.tryEmit(Unit)
                }
            }
        })
    }
}
