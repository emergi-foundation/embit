package eco.emergi.embit.android.services

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * Emits whenever the device's default network becomes available. Used by [AppStateManager] so
 * a bearer-validation retry waiting out its backoff delay (EMBIT-A18 round 4 item 1) runs
 * immediately on reconnect instead of waiting for the rest of that delay to elapse.
 */
interface NetworkAvailability {
    val events: Flow<Unit>
}

/**
 * Registers exactly one `ConnectivityManager` callback for this instance's whole lifetime
 * (not re-registered per collector) and republishes it as a hot, no-replay [SharedFlow][events]:
 * a late collector only ever observes transitions that happen after it starts collecting,
 * never a past one.
 *
 * Emits on *every* [android.net.ConnectivityManager.NetworkCallback.onAvailable], not only ones
 * that follow an `onLost`: a cold start that begins offline never receives an `onLost` for a
 * network that was never there to lose, so gating on a prior `onLost` silently swallowed the
 * very reconnect wake-up this class exists to deliver (EMBIT-A18 round 6 item 1). The
 * registration-time `onAvailable` Android fires synchronously, right at
 * `registerDefaultNetworkCallback`, when a network is already up does not need a gate here
 * either: this callback is registered once in `init`, before [events] has any collector, and
 * [events] has no replay, so that emission has nowhere to go and is dropped on the floor before
 * [AppStateManager.validateBearerWithRetry] ever subscribes (which, belt-and-braces, also drains
 * whatever is already pending the moment it does subscribe - EMBIT-A18 round 5 item 1).
 */
class AndroidNetworkAvailability(context: Context) : NetworkAvailability {
    private val _events = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    override val events: Flow<Unit> = _events.asSharedFlow()

    init {
        val connectivityManager =
            context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        connectivityManager.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                _events.tryEmit(Unit)
            }
        })
    }
}
