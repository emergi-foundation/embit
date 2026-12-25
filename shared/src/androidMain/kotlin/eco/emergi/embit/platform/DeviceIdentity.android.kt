package eco.emergi.embit.platform

import android.content.Context
import java.util.UUID

/**
 * Persists a UUIDv4 generated once per install in plain SharedPreferences (the value itself
 * carries no sensitive information, unlike the bearer token in [TokenStore]). [getOrCreateDeviceId]
 * synchronizes on a class-wide lock, not the instance, so concurrent callers racing through
 * separate [DeviceIdentity] instances backed by the same prefs file still read-or-create atomically.
 */
actual class DeviceIdentity(private val context: Context) {

    actual fun getOrCreateDeviceId(): String = synchronized(lock) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.getString(KEY_DEVICE_ID, null)?.let { return@synchronized it }

        val newId = UUID.randomUUID().toString()
        prefs.edit().putString(KEY_DEVICE_ID, newId).apply()
        newId
    }

    private companion object {
        const val PREFS_NAME = "eco.emergi.embit.device_identity"
        const val KEY_DEVICE_ID = "device_id"
        val lock = Any()
    }
}
