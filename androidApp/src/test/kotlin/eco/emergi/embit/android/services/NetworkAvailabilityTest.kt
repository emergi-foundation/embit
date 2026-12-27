package eco.emergi.embit.android.services

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import eco.emergi.embit.domain.repositories.ICrashReporter
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Unit tests for [AndroidNetworkAvailability] (EMBIT-A18 round 6 item 1, EMBIT-A22): a cold
 * start that begins offline never receives [ConnectivityManager.NetworkCallback.onLost] for a
 * network that was never there to lose, so [events] must not require a prior `onLost` before
 * reporting an `onAvailable` - otherwise the very first real connectivity transition of the
 * process is silently dropped. Conversely, a cold start that begins *online* must swallow
 * exactly its first `onAvailable` - the registration-time artifact Android delivers
 * asynchronously for an already-active network - so it is never mistaken for a genuine
 * reconnect (EMBIT-A22).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NetworkAvailabilityTest {

    private fun fakeConnectivityContext(
        alreadyOnline: Boolean = false
    ): Pair<Context, io.mockk.CapturingSlot<ConnectivityManager.NetworkCallback>> {
        val callbackSlot = slot<ConnectivityManager.NetworkCallback>()
        val connectivityManager = mockk<ConnectivityManager> {
            every { registerDefaultNetworkCallback(capture(callbackSlot)) } just Runs
            every { activeNetwork } returns if (alreadyOnline) mockk<Network>() else null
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

    // --------------------------------------------- Registration-time artifact gating (EMBIT-A22)

    @Test
    fun `already online at registration swallows a late first onAvailable`() =
        runTest {
            val (context, callbackSlot) = fakeConnectivityContext(alreadyOnline = true)
            val networkAvailability = AndroidNetworkAvailability(context)

            val received = mutableListOf<Unit>()
            val collector = launch { networkAvailability.events.collect { received.add(it) } }
            runCurrent()

            // The registration-time onAvailable arrives asynchronously, after this collector has
            // already subscribed - exactly the race this gate exists to close.
            callbackSlot.captured.onAvailable(mockk<Network>())
            runCurrent()

            assertEquals(0, received.size, "the already-online registration artifact must never surface as an event")

            // A genuine second transition afterwards must still be reported.
            callbackSlot.captured.onAvailable(mockk<Network>())
            runCurrent()
            assertEquals(1, received.size, "a real transition after the swallowed artifact must still emit")
            collector.cancel()
        }

    @Test
    fun `offline at registration honours the first onAvailable as a real reconnect`() = runTest {
        val (context, callbackSlot) = fakeConnectivityContext(alreadyOnline = false)
        val networkAvailability = AndroidNetworkAvailability(context)

        val received = mutableListOf<Unit>()
        val collector = launch { networkAvailability.events.collect { received.add(it) } }
        runCurrent()

        callbackSlot.captured.onAvailable(mockk<Network>())
        runCurrent()

        assertEquals(1, received.size, "an offline cold start's first onAvailable is a genuine reconnect wake-up")
        collector.cancel()
    }

    // ------------------------------------------------- Registration failure resilience (EMBIT-A22)

    @Test
    fun `a SecurityException from registration is caught and never emits`() = runTest {
        val connectivityManager = mockk<ConnectivityManager> {
            every { activeNetwork } returns null
            every { registerDefaultNetworkCallback(any()) } throws SecurityException("no ACCESS_NETWORK_STATE")
        }
        val context = mockk<Context> {
            every { getSystemService(Context.CONNECTIVITY_SERVICE) } returns connectivityManager
        }
        val crashReporter = mockk<ICrashReporter>(relaxed = true)

        val networkAvailability = AndroidNetworkAvailability(context, crashReporter)

        val received = mutableListOf<Unit>()
        val collector = launch { networkAvailability.events.collect { received.add(it) } }
        runCurrent()

        assertTrue(received.isEmpty(), "a failed registration must fall back to a flow that never emits")
        verify(exactly = 1) { crashReporter.recordException(any()) }
        collector.cancel()
    }
}
