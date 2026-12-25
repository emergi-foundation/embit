package eco.emergi.embit.platform

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.IOException
import java.security.GeneralSecurityException

private const val PREFS_FILE_NAME = "embit_token_store"
private const val KEY_TOKEN = "bearer_token"

/**
 * EncryptedSharedPreferences-backed [TokenStore]. If the Keystore-backed master key or the
 * encrypted file is corrupt (a device migration, Keystore reset, etc. can trigger this), the
 * prefs file is deleted and recreated exactly once rather than crashing the app; a second
 * failure propagates. [prefsFactory] is injectable so tests can simulate that corruption
 * without touching a real Android Keystore.
 */
class AndroidTokenStore(
    private val context: Context,
    private val prefsFactory: () -> SharedPreferences = { buildEncryptedPrefs(context) }
) : TokenStore {

    private val prefs: SharedPreferences = createPrefs()
    private val _tokenFlow = MutableStateFlow(readTokenSafely())
    override val tokenFlow: StateFlow<String?> = _tokenFlow

    override suspend fun getToken(): String? = _tokenFlow.value

    override suspend fun saveToken(token: String) {
        prefs.edit().putString(KEY_TOKEN, token).apply()
        _tokenFlow.value = token
    }

    override suspend fun clear() {
        prefs.edit().remove(KEY_TOKEN).apply()
        _tokenFlow.value = null
    }

    private fun createPrefs(): SharedPreferences = try {
        prefsFactory()
    } catch (e: GeneralSecurityException) {
        recreateAfterCorruption()
    } catch (e: IOException) {
        recreateAfterCorruption()
    }

    private fun recreateAfterCorruption(): SharedPreferences {
        context.deleteSharedPreferences(PREFS_FILE_NAME)
        return prefsFactory()
    }

    private fun readTokenSafely(): String? = try {
        prefs.getString(KEY_TOKEN, null)
    } catch (e: GeneralSecurityException) {
        null
    } catch (e: IOException) {
        null
    }
}

private fun buildEncryptedPrefs(context: Context): SharedPreferences {
    val masterKey = MasterKey.Builder(context)
        .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
        .build()
    return EncryptedSharedPreferences.create(
        context,
        PREFS_FILE_NAME,
        masterKey,
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )
}
