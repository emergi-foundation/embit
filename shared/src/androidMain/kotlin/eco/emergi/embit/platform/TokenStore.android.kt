package eco.emergi.embit.platform

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.IOException
import java.security.GeneralSecurityException

private const val PREFS_NAME = "eco.emergi.embit.token_store"
private const val KEY_TOKEN = "bearer_token"

/**
 * [TokenStore] backed by [EncryptedSharedPreferences], so the bearer token is encrypted at rest.
 * Recovers once from a corrupt Keystore/prefs file by deleting and recreating it.
 */
private class AndroidTokenStore(context: Context) : TokenStore {
    private val prefs: SharedPreferences = createPrefsWithRecovery(
        create = { buildEncryptedPrefs(context) },
        recover = {
            context.deleteSharedPreferences(PREFS_NAME)
            buildEncryptedPrefs(context)
        }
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
}

private fun buildEncryptedPrefs(context: Context): SharedPreferences = EncryptedSharedPreferences.create(
    context,
    PREFS_NAME,
    MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
    EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
    EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
)

/**
 * Creates [SharedPreferences] via [create], falling back to [recover] once if the Keystore or an
 * existing encrypted file is corrupt ([GeneralSecurityException] or [IOException]). Any other
 * failure propagates rather than being silently masked.
 */
internal fun createPrefsWithRecovery(
    create: () -> SharedPreferences,
    recover: () -> SharedPreferences
): SharedPreferences = try {
    create()
} catch (e: GeneralSecurityException) {
    recover()
} catch (e: IOException) {
    recover()
}

actual class TokenStoreFactory(private val context: Context) {
    actual fun create(): TokenStore = AndroidTokenStore(context)
}
