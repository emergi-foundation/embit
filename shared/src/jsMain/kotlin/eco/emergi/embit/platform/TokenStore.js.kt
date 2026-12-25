package eco.emergi.embit.platform

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * In-memory [TokenStore] for the JS/Web target (planned platform, no persistence yet).
 */
private class InMemoryTokenStore : TokenStore {
    private val _tokenFlow = MutableStateFlow<String?>(null)
    override val tokenFlow: Flow<String?> = _tokenFlow.asStateFlow()

    override suspend fun getToken(): String? = _tokenFlow.value

    override suspend fun saveToken(token: String) {
        _tokenFlow.value = token
    }

    override suspend fun clear() {
        _tokenFlow.value = null
    }
}

actual class TokenStoreFactory {
    actual fun create(): TokenStore = InMemoryTokenStore()
}
