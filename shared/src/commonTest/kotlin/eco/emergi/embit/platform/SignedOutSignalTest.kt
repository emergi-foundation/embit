package eco.emergi.embit.platform

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class SignedOutSignalTest {

    @Test
    fun `a late subscriber still receives the most recent signal (replay-safe)`() = runTest(UnconfinedTestDispatcher()) {
        val signal = DefaultSignedOutSignal()

        // First 401: emit before anyone (e.g. the app-scoped handler in AppStateManager) is
        // subscribed yet - this can race app startup.
        signal.emit()

        val received = mutableListOf<Unit>()
        val collectorJob = launch {
            signal.events.toList(received)
        }

        // The late subscriber must still see the already-emitted event (replay = 1): a
        // collector that starts after a 401 fired must not miss it.
        assertEquals(1, received.size)

        // A fresh emit after subscribing must also be delivered.
        signal.emit()
        assertEquals(2, received.size)

        collectorJob.cancel()
    }

    @Test
    fun `each sign-out emits exactly one event`() = runTest(UnconfinedTestDispatcher()) {
        val signal = DefaultSignedOutSignal()
        val collectorJob = launch {
            val first = signal.events.take(1).first()
            assertEquals(Unit, first)
        }

        signal.emit()
        collectorJob.join()
    }
}
