package eco.emergi.embit.platform

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** In-memory [TokenStore] test double; avoids any platform storage in commonTest. */
class FakeTokenStore(initialToken: String? = null) : TokenStore {
    private val _tokenFlow = MutableStateFlow(initialToken)
    override val tokenFlow: StateFlow<String?> = _tokenFlow

    override suspend fun getToken(): String? = _tokenFlow.value

    override suspend fun saveToken(token: String) {
        _tokenFlow.value = token
    }

    override suspend fun clear() {
        _tokenFlow.value = null
    }
}
