package eco.emergi.embit.platform

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import java.security.GeneralSecurityException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TokenStoreTest {

    @Test
    fun `a corrupt prefs file on creation is deleted and recreated once`() = runTest {
        val goodPrefs = FakeSharedPreferences()
        val context = mockk<Context>(relaxed = true)
        var attempt = 0
        val factory = {
            attempt += 1
            if (attempt == 1) throw GeneralSecurityException("corrupt keystore") else goodPrefs
        }
        var masterKeyDeletions = 0

        val store = AndroidTokenStore(context, factory, deleteMasterKey = { masterKeyDeletions += 1 })
        store.saveToken("fresh-token")

        assertEquals(2, attempt, "expected one failed attempt and one successful recreation")
        verify(exactly = 1) { context.deleteSharedPreferences(any()) }
        assertEquals(1, masterKeyDeletions, "expected the master key alias to be deleted alongside the prefs file")
        assertEquals("fresh-token", store.getToken())
    }

    @Test
    fun `a SecurityException on creation is recovered the same way as GeneralSecurityException`() = runTest {
        val goodPrefs = FakeSharedPreferences()
        val context = mockk<Context>(relaxed = true)
        var attempt = 0
        val factory = {
            attempt += 1
            if (attempt == 1) throw SecurityException("bad ciphertext") else goodPrefs
        }
        var masterKeyDeletions = 0

        val store = AndroidTokenStore(context, factory, deleteMasterKey = { masterKeyDeletions += 1 })

        assertEquals(2, attempt)
        verify(exactly = 1) { context.deleteSharedPreferences(any()) }
        assertEquals(1, masterKeyDeletions)
        assertNull(store.getToken())
    }

    @Test
    fun `a throwing initial read yields an empty store, not a crash`() = runTest {
        val prefs = FakeSharedPreferences().apply { readThrows = GeneralSecurityException("corrupt ciphertext") }
        val context = mockk<Context>(relaxed = true)

        val store = AndroidTokenStore(context, prefsFactory = { prefs })

        assertNull(store.getToken())
    }

    @Test
    fun `a throwing initial read deletes the prefs file and the master key alias, then recreates both once`() = runTest {
        val recreatedPrefs = FakeSharedPreferences(mapOf("bearer_token" to "should-not-surface"))
        val corruptPrefs = FakeSharedPreferences().apply { readThrows = GeneralSecurityException("corrupt ciphertext") }
        val context = mockk<Context>(relaxed = true)
        var attempt = 0
        var masterKeyDeletions = 0
        val factory = {
            attempt += 1
            if (attempt == 1) corruptPrefs else recreatedPrefs
        }

        val store = AndroidTokenStore(context, factory, deleteMasterKey = { masterKeyDeletions += 1 })

        assertEquals(2, attempt, "expected the prefs factory to be called again after the corrupt initial read")
        verify(exactly = 1) { context.deleteSharedPreferences(any()) }
        assertEquals(1, masterKeyDeletions)
        assertNull(store.getToken(), "the recovered store must start empty, regardless of what the recreated prefs contain")
    }

    @Test
    fun `a SecurityException on the initial read is recovered the same way`() = runTest {
        val corruptPrefs = FakeSharedPreferences().apply { readThrows = SecurityException("bad ciphertext") }
        val recreatedPrefs = FakeSharedPreferences()
        val context = mockk<Context>(relaxed = true)
        var attempt = 0
        var masterKeyDeletions = 0
        val factory = {
            attempt += 1
            if (attempt == 1) corruptPrefs else recreatedPrefs
        }

        val store = AndroidTokenStore(context, factory, deleteMasterKey = { masterKeyDeletions += 1 })

        assertEquals(2, attempt)
        verify(exactly = 1) { context.deleteSharedPreferences(any()) }
        assertEquals(1, masterKeyDeletions)
        assertNull(store.getToken())
    }

    @Test
    fun `saveToken and clear update both the backing prefs and the token flow`() = runTest {
        val prefs = FakeSharedPreferences()
        val context = mockk<Context>(relaxed = true)
        val store = AndroidTokenStore(context, prefsFactory = { prefs })

        store.saveToken("abc")
        assertEquals("abc", store.tokenFlow.value)

        store.clear()
        assertNull(store.tokenFlow.value)
    }

    @Test
    fun `interleaved saveToken and clear calls leave prefs and the token flow consistent`() = runBlocking(Dispatchers.Default) {
        val prefs = FakeSharedPreferences()
        val context = mockk<Context>(relaxed = true)
        val store = AndroidTokenStore(context, prefsFactory = { prefs })

        (1..200).map { i ->
            async { if (i % 2 == 0) store.saveToken("token-$i") else store.clear() }
        }.awaitAll()

        assertEquals(
            store.tokenFlow.value,
            prefs.getString("bearer_token", null),
            "the token flow and the backing prefs must never disagree after interleaved writes"
        )
    }
}
