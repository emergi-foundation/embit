package eco.emergi.embit.android.services

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import eco.emergi.embit.domain.repositories.ICrashReporter
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.emptyFlow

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
 * very reconnect wake-up this class exists to deliver (EMBIT-A18 round 6 item 1).
 *
 * The registration-time `onAvailable` Android delivers when a network is already active is
 * asynchronous, not synchronous (EMBIT-A22): it can land after a collector has already
 * subscribed - e.g. [AppStateManager.validateBearerWithRetry]'s wake-up collector - so it is not
 * simply dropped on the floor the way a *synchronous* registration-time emission would be.
 * Delivered as a genuine [events] emission, it would wrongly look like a real reconnect and cut
 * the first backoff delay short. [connectivityManager.activeNetwork][ConnectivityManager
 * .activeNetwork] is read *before* registering the callback to tell the two cases apart: when a
 * network is already active at registration time, exactly the first `onAvailable` this callback
 * ever receives is swallowed (it is that artifact, whenever it happens to arrive); when none is
 * active, the device is a genuine offline cold start and its first `onAvailable` is the real
 * reconnect wake-up this class exists to deliver, so it is never swallowed.
 *
 * [registerDefaultNetworkCallback] can throw (e.g. `SecurityException` on a device/OEM that
 * denies the permission at runtime). This constructor runs from [AppStateManager]'s default
 * `networkAvailability` argument, which in turn runs from `Application.onCreate()` in
 * production, so letting that propagate would crash app startup entirely over a feature
 * ([events]) that only ever shortcuts a retry backoff. It is caught, reported via
 * [crashReporter], and [events] falls back to a flow that never emits: callers still get correct
 * behaviour (backoff-paced retries alone, never shortcut by a connectivity wake-up), just not
 * the faster reconnect path.
 */
class AndroidNetworkAvailability(
    context: Context,
    private val crashReporter: ICrashReporter? = null
) : NetworkAvailability {
    private val _events = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    override val events: Flow<Unit> = try {
        val connectivityManager =
            context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        // Read before registering: an already-active network's registration-time onAvailable
        // can otherwise arrive at any point afterwards, not necessarily synchronously.
        var swallowNextAvailable = connectivityManager.activeNetwork != null
        connectivityManager.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (swallowNextAvailable) {
                    swallowNextAvailable = false
                    return
                }
                _events.tryEmit(Unit)
            }
        })
        _events.asSharedFlow()
    } catch (e: Exception) {
        crashReporter?.recordException(e)
        crashReporter?.log("AndroidNetworkAvailability: registerDefaultNetworkCallback failed; falling back to backoff-only retries")
        emptyFlow()
    }
}
