package eco.emergi.embit.platform

import android.content.Context
import java.util.UUID

private const val PREFS_FILE_NAME = "embit_device_identity"
private const val KEY_DEVICE_ID = "device_id"

/**
 * SharedPreferences-backed [DeviceIdentity]. Generates a UUIDv4 once per install and persists
 * it, so every [AndroidDeviceIdentity] instance over the app's lifetime (and across process
 * restarts) returns the same id. The read-or-create check-then-act is guarded by a process-wide
 * lock (not `@Synchronized`, which only locks per-instance) so two separate instances racing on
 * a fresh install cannot each mint their own UUID.
 */
class AndroidDeviceIdentity(private val context: Context) : DeviceIdentity {

    override fun getOrCreateDeviceId(): String = synchronized(deviceIdLock) {
        val prefs = context.getSharedPreferences(PREFS_FILE_NAME, Context.MODE_PRIVATE)
        val existing = prefs.getString(KEY_DEVICE_ID, null)
        if (existing != null) {
            existing
        } else {
            val newId = UUID.randomUUID().toString()
            prefs.edit().putString(KEY_DEVICE_ID, newId).apply()
            newId
        }
    }

    private companion object {
        private val deviceIdLock = Any()
    }
}
