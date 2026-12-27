package eco.emergi.embit.platform

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * Fires whenever the server rejects the current bearer token (401), so the app can drop the
 * user back to signed-out state. Uses replay = 1: the app-scoped collector of this signal
 * (`AppStateManager`, EMBIT-A18) must not depend on already being subscribed at the moment a
 * 401 happens during early startup (e.g. a validation request racing the collector's own
 * launch) - a late subscriber still sees the most recent emission instead of missing it.
 */
interface SignedOutSignal {
    val events: SharedFlow<Unit>
    suspend fun emit()
}

class DefaultSignedOutSignal : SignedOutSignal {
    private val _events = MutableSharedFlow<Unit>(replay = 1, extraBufferCapacity = 1)
    override val events: SharedFlow<Unit> = _events.asSharedFlow()

    override suspend fun emit() {
        _events.emit(Unit)
    }
}
