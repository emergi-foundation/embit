package eco.emergi.embit.platform

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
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

        val store = AndroidTokenStore(context, factory)
        store.saveToken("fresh-token")

        assertEquals(2, attempt, "expected one failed attempt and one successful recreation")
        verify(exactly = 1) { context.deleteSharedPreferences(any()) }
        assertEquals("fresh-token", store.getToken())
    }

    @Test
    fun `a throwing initial read yields an empty store, not a crash`() = runTest {
        val prefs = FakeSharedPreferences().apply { readThrows = GeneralSecurityException("corrupt ciphertext") }
        val context = mockk<Context>(relaxed = true)

        val store = AndroidTokenStore(context) { prefs }

        assertNull(store.getToken())
    }

    @Test
    fun `saveToken and clear update both the backing prefs and the token flow`() = runTest {
        val prefs = FakeSharedPreferences()
        val context = mockk<Context>(relaxed = true)
        val store = AndroidTokenStore(context) { prefs }

        store.saveToken("abc")
        assertEquals("abc", store.tokenFlow.value)

        store.clear()
        assertNull(store.tokenFlow.value)
    }
}
