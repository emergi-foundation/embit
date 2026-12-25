package eco.emergi.embit.platform

import android.content.Context
import java.util.UUID

private const val PREFS_FILE_NAME = "embit_device_identity"
private const val KEY_DEVICE_ID = "device_id"

/**
 * SharedPreferences-backed [DeviceIdentity]. Generates a UUIDv4 once per install and persists
 * it, so every [AndroidDeviceIdentity] instance over the app's lifetime (and across process
 * restarts) returns the same id. `@Synchronized` makes the read-or-create check-then-act
 * atomic across concurrent callers.
 */
class AndroidDeviceIdentity(private val context: Context) : DeviceIdentity {

    @Synchronized
    override fun getOrCreateDeviceId(): String {
        val prefs = context.getSharedPreferences(PREFS_FILE_NAME, Context.MODE_PRIVATE)
        prefs.getString(KEY_DEVICE_ID, null)?.let { return it }

        val newId = UUID.randomUUID().toString()
        prefs.edit().putString(KEY_DEVICE_ID, newId).apply()
        return newId
    }
}
