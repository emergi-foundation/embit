package eco.emergi.embit.platform

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * Fires whenever the server rejects the current bearer token (401), so the app can drop the
 * user back to signed-out state. Uses replay = 1 (EMBIT-A18): the collector that matters most
 * - the application-scoped handler in `AppStateManager`, which signs Firebase out even when no
 * ViewModel is alive to react to it - must not miss a 401 that fires before it starts
 * collecting (e.g. a race during app startup). A late subscriber therefore still receives the
 * most recently emitted signal instead of only ones emitted after it subscribes.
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
