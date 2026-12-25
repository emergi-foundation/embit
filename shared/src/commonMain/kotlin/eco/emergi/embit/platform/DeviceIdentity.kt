package eco.emergi.embit.platform

/**
 * Supplies a stable per-install device identifier (UUIDv4), generated once and persisted.
 * Replaces the previous ad hoc schemes keyed off `Build.MODEL`/`Build.DEVICE` or the platform
 * settings secure id. The Android implementation lives in `DeviceIdentity.android.kt`.
 */
interface DeviceIdentity {
    fun getOrCreateDeviceId(): String
}
