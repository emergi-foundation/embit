package eco.emergi.embit.platform

import android.content.SharedPreferences
import io.mockk.mockk
import java.io.IOException
import java.security.GeneralSecurityException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

/**
 * [createPrefsWithRecovery] is the extracted recovery logic behind [TokenStoreFactory]'s
 * EncryptedSharedPreferences creation; exercised directly since EncryptedSharedPreferences
 * itself needs a real Android Keystore and isn't practical to unit test without Robolectric.
 */
class TokenStoreRecoveryTest {

    @Test
    fun `recovers once when creation throws GeneralSecurityException`() {
        val recovered = mockk<SharedPreferences>()
        var createAttempts = 0

        val result = createPrefsWithRecovery(
            create = { createAttempts++; throw GeneralSecurityException("corrupt keystore") },
            recover = { recovered }
        )

        assertSame(recovered, result)
        assertEquals(1, createAttempts)
    }

    @Test
    fun `recovers once when creation throws IOException`() {
        val recovered = mockk<SharedPreferences>()

        val result = createPrefsWithRecovery(
            create = { throw IOException("corrupt prefs file") },
            recover = { recovered }
        )

        assertSame(recovered, result)
    }

    @Test
    fun `unrelated failures are not masked by recovery`() {
        assertFailsWith<IllegalStateException> {
            createPrefsWithRecovery(
                create = { throw IllegalStateException("unexpected") },
                recover = { mockk() }
            )
        }
    }

    @Test
    fun `does not recover when creation succeeds`() {
        val prefs = mockk<SharedPreferences>()
        var recoverAttempts = 0

        val result = createPrefsWithRecovery(
            create = { prefs },
            recover = { recoverAttempts++; mockk() }
        )

        assertSame(prefs, result)
        assertEquals(0, recoverAttempts)
    }
}
