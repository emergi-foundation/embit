package eco.emergi.embit.platform

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * Fires once whenever the server rejects the current bearer token (401), so the app can
 * drop the user back to signed-out state. Uses replay = 0: a collector that subscribes after
 * an emission sees nothing until the next 401 — it is a notification, not a sticky state.
 */
interface SignedOutSignal {
    val events: SharedFlow<Unit>
    suspend fun emit()
}

class DefaultSignedOutSignal : SignedOutSignal {
    private val _events = MutableSharedFlow<Unit>(replay = 0, extraBufferCapacity = 1)
    override val events: SharedFlow<Unit> = _events.asSharedFlow()

    override suspend fun emit() {
        _events.emit(Unit)
    }
}
