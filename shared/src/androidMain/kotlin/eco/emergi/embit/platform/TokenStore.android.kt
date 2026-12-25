package eco.emergi.embit.platform

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore

private const val PREFS_FILE_NAME = "embit_token_store"
private const val KEY_TOKEN = "bearer_token"

/**
 * EncryptedSharedPreferences-backed [TokenStore]. If the Keystore-backed master key or the
 * encrypted file is corrupt (a device migration, Keystore reset, bad ciphertext, etc. can
 * trigger this — surfaced as [GeneralSecurityException], [IOException] or the [SecurityException]
 * EncryptedSharedPreferences throws on bad ciphertext), both the prefs file and the master key
 * alias are deleted and recreated exactly once rather than crashing the app; a second failure
 * propagates. The same recovery covers a failure at creation time and a failure on the very
 * first read, so a throwing initial read also yields an empty store rather than a crash.
 * [prefsFactory] / [deleteMasterKey] are injectable so tests can simulate that corruption
 * without touching a real Android Keystore.
 */
class AndroidTokenStore(
    private val context: Context,
    private val prefsFactory: () -> SharedPreferences = { buildEncryptedPrefs(context) },
    private val deleteMasterKey: () -> Unit = { deleteMasterKeyAlias() }
) : TokenStore {

    private var prefs: SharedPreferences = createPrefs()
    private val _tokenFlow = MutableStateFlow(readInitialToken())
    override val tokenFlow: StateFlow<String?> = _tokenFlow
    private val writeMutex = Mutex()

    override suspend fun getToken(): String? = _tokenFlow.value

    /** Serialized with [clear] via [writeMutex] so the prefs write and the flow update never interleave. */
    override suspend fun saveToken(token: String) = writeMutex.withLock {
        prefs.edit().putString(KEY_TOKEN, token).apply()
        _tokenFlow.value = token
    }

    override suspend fun clear() = writeMutex.withLock {
        prefs.edit().remove(KEY_TOKEN).apply()
        _tokenFlow.value = null
    }

    private fun createPrefs(): SharedPreferences = try {
        prefsFactory()
    } catch (e: GeneralSecurityException) {
        recreateStorage()
    } catch (e: IOException) {
        recreateStorage()
    } catch (e: SecurityException) {
        recreateStorage()
    }

    private fun readInitialToken(): String? = try {
        prefs.getString(KEY_TOKEN, null)
    } catch (e: GeneralSecurityException) {
        prefs = recreateStorage()
        null
    } catch (e: IOException) {
        prefs = recreateStorage()
        null
    } catch (e: SecurityException) {
        prefs = recreateStorage()
        null
    }

    private fun recreateStorage(): SharedPreferences {
        context.deleteSharedPreferences(PREFS_FILE_NAME)
        deleteMasterKey()
        return prefsFactory()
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

/** Best-effort: an already-absent alias (nothing created yet) must not fail recovery. */
private fun deleteMasterKeyAlias() {
    try {
        val keyStore = KeyStore.getInstance("AndroidKeyStore")
        keyStore.load(null)
        keyStore.deleteEntry(MasterKey.DEFAULT_MASTER_KEY_ALIAS)
    } catch (e: Exception) {
        // Ignore: deletion is best-effort cleanup before recreating the master key.
    }
}
