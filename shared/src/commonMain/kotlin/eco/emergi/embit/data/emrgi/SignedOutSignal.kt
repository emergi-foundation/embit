package eco.emergi.embit.data.emrgi

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * Broadcasts when the backend has rejected the current session (HTTP 401) so observers
 * (e.g. the auth layer) can react by signing the user out locally. Injectable so it can be
 * shared between [EmrgiApiClient] and whatever observes it, and faked in tests.
 */
class SignedOutSignal {
    private val _signedOut = MutableSharedFlow<Unit>(replay = 1, extraBufferCapacity = 1)
    val signedOut: SharedFlow<Unit> = _signedOut.asSharedFlow()

    suspend fun emit() {
        _signedOut.emit(Unit)
    }
}
