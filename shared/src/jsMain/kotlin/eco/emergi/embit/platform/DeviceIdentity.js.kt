package eco.emergi.embit.platform

import kotlin.random.Random

/**
 * Temporary in-memory id for the JS/Web target (planned platform, no persistence yet).
 */
actual class DeviceIdentity {
    private var cachedId: String? = null

    actual fun getOrCreateDeviceId(): String {
        return cachedId ?: randomUuidV4().also { cachedId = it }
    }

    private fun randomUuidV4(): String {
        val hex = "0123456789abcdef"
        fun block(length: Int) = (1..length).map { hex[Random.nextInt(16)] }.joinToString("")
        return "${block(8)}-${block(4)}-4${block(3)}-${hex[8 + Random.nextInt(4)]}${block(3)}-${block(12)}"
    }
}
