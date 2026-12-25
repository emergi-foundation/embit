package eco.emergi.embit.platform

import kotlinx.coroutines.flow.Flow

/**
 * Persisted emrgi bearer token. [TokenStoreFactory] provides the platform-specific,
 * securely-backed implementation; this contract is what callers (e.g. EmrgiApiClient)
 * depend on so it can be faked in tests.
 */
interface TokenStore {
    val tokenFlow: Flow<String?>

    suspend fun getToken(): String?

    suspend fun saveToken(token: String)

    suspend fun clear()
}

/**
 * Creates the platform's persisted [TokenStore] (EncryptedSharedPreferences on Android).
 */
expect class TokenStoreFactory {
    fun create(): TokenStore
}
