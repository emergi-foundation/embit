package eco.emergi.embit.platform

import kotlinx.coroutines.flow.StateFlow

/**
 * Persists the emrgi bearer token. The Android implementation lives in
 * `TokenStore.android.kt` and backs this with EncryptedSharedPreferences; declared as an
 * interface (rather than expect/actual) so tests can supply an in-memory fake.
 */
interface TokenStore {
    val tokenFlow: StateFlow<String?>
    suspend fun getToken(): String?
    suspend fun saveToken(token: String)
    suspend fun clear()
}
