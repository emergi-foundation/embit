package eco.emergi.embit.platform

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * [TokenStore] backed by [EncryptedSharedPreferences], so the bearer token is encrypted at rest.
 */
private class AndroidTokenStore(context: Context) : TokenStore {
    private val prefs = EncryptedSharedPreferences.create(
        context,
        PREFS_NAME,
        MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )

    private val _tokenFlow = MutableStateFlow(prefs.getString(KEY_TOKEN, null))
    override val tokenFlow: Flow<String?> = _tokenFlow.asStateFlow()

    override suspend fun getToken(): String? = _tokenFlow.value

    override suspend fun saveToken(token: String) {
        prefs.edit().putString(KEY_TOKEN, token).apply()
        _tokenFlow.value = token
    }

    override suspend fun clear() {
        prefs.edit().remove(KEY_TOKEN).apply()
        _tokenFlow.value = null
    }

    companion object {
        const val PREFS_NAME = "eco.emergi.embit.token_store"
        const val KEY_TOKEN = "bearer_token"
    }
}

actual class TokenStoreFactory(private val context: Context) {
    actual fun create(): TokenStore = AndroidTokenStore(context)
}
