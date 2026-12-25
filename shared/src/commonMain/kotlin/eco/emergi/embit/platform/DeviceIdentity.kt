package eco.emergi.embit.platform

/**
 * Per-install device identifier (UUIDv4), generated once and persisted.
 * Replaces the legacy device model/secure-settings-derived identifiers.
 */
expect class DeviceIdentity {
    fun getOrCreateDeviceId(): String
}
