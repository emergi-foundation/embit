package eco.emergi.embit.platform

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DeviceIdentityTest {

    private fun contextBackedBy(prefs: FakeSharedPreferences): Context {
        val context = mockk<Context>(relaxed = true)
        every { context.getSharedPreferences(any(), any()) } returns prefs
        every { context.applicationContext } returns context
        return context
    }

    @Test
    fun `returns the same persisted id across two instances`() {
        val prefs = FakeSharedPreferences()
        val context = contextBackedBy(prefs)

        val firstId = AndroidDeviceIdentity(context).getOrCreateDeviceId()
        val secondId = AndroidDeviceIdentity(context).getOrCreateDeviceId()

        assertEquals(firstId, secondId)
    }

    @Test
    fun `is a valid UUIDv4`() {
        val id = AndroidDeviceIdentity(contextBackedBy(FakeSharedPreferences())).getOrCreateDeviceId()

        val uuidRegex = Regex("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")
        assertTrue(uuidRegex.matches(id), "expected a UUIDv4, was: $id")
    }

    @Test
    fun `concurrent callers on one instance all observe the same id`() = runBlocking(Dispatchers.Default) {
        val prefs = FakeSharedPreferences()
        val context = contextBackedBy(prefs)
        val deviceIdentity = AndroidDeviceIdentity(context)

        val ids = (1..50).map { async { deviceIdentity.getOrCreateDeviceId() } }.awaitAll().toSet()

        assertEquals(1, ids.size, "expected every concurrent caller to observe the same device id, got: $ids")
    }

    @Test
    fun `two instances racing on empty prefs produce one id`() = runBlocking(Dispatchers.Default) {
        val prefs = FakeSharedPreferences()
        val context = contextBackedBy(prefs)
        val instanceOne = AndroidDeviceIdentity(context)
        val instanceTwo = AndroidDeviceIdentity(context)

        val ids = (1..50).map { i ->
            async { if (i % 2 == 0) instanceOne.getOrCreateDeviceId() else instanceTwo.getOrCreateDeviceId() }
        }.awaitAll().toSet()

        assertEquals(1, ids.size, "expected both instances racing on empty prefs to observe one id, got: $ids")
    }
}
