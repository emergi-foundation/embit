package eco.emergi.embit.android.services

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

/**
 * Unit tests for [AndroidNetworkAvailability] (EMBIT-A18 round 6 item 1): a cold start that
 * begins offline never receives [ConnectivityManager.NetworkCallback.onLost] for a network that
 * was never there to lose, so [events] must not require a prior `onLost` before reporting an
 * `onAvailable` - otherwise the very first real connectivity transition of the process is
 * silently dropped.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NetworkAvailabilityTest {

    private fun fakeConnectivityContext(): Pair<Context, io.mockk.CapturingSlot<ConnectivityManager.NetworkCallback>> {
        val callbackSlot = slot<ConnectivityManager.NetworkCallback>()
        val connectivityManager = mockk<ConnectivityManager> {
            every { registerDefaultNetworkCallback(capture(callbackSlot)) } just Runs
        }
        val context = mockk<Context> {
            every { getSystemService(Context.CONNECTIVITY_SERVICE) } returns connectivityManager
        }
        return context to callbackSlot
    }

    @Test
    fun `onAvailable emits even when no onLost was ever delivered`() = runTest {
        val (context, callbackSlot) = fakeConnectivityContext()
        val networkAvailability = AndroidNetworkAvailability(context)

        val received = mutableListOf<Unit>()
        val collector = launch { networkAvailability.events.collect { received.add(it) } }
        runCurrent()

        // No onLost ever reaches this callback - the device was offline before it registered,
        // then connectivity simply arrives.
        callbackSlot.captured.onAvailable(mockk<Network>())
        runCurrent()

        assertEquals(1, received.size, "a connectivity transition with no prior onLost must still be reported")
        collector.cancel()
    }

    @Test
    fun `repeated onAvailable without any onLost in between each emits`() = runTest {
        val (context, callbackSlot) = fakeConnectivityContext()
        val networkAvailability = AndroidNetworkAvailability(context)

        val received = mutableListOf<Unit>()
        val collector = launch { networkAvailability.events.collect { received.add(it) } }
        runCurrent()

        callbackSlot.captured.onAvailable(mockk<Network>())
        runCurrent()
        callbackSlot.captured.onAvailable(mockk<Network>())
        runCurrent()

        assertEquals(2, received.size)
        collector.cancel()
    }
}
