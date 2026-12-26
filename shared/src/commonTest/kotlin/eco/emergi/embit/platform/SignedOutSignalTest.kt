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
    fun `a late subscriber still receives the most recent emit (replay-safe)`() = runTest(UnconfinedTestDispatcher()) {
        val signal = DefaultSignedOutSignal()

        // First 401: emit before anyone is subscribed - e.g. AppStateManager's app-scoped
        // collector (EMBIT-A18) racing an early validation request's own 401 during startup.
        signal.emit()

        val received = mutableListOf<Unit>()
        val collectorJob = launch {
            signal.events.toList(received)
        }

        // replay = 1: the late subscriber must still see the already-emitted event.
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
