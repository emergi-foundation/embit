package eco.emergi.embit.domain.models

import kotlin.random.Random

/**
 * Generate a random UUID (v4) string without relying on platform-specific APIs,
 * so it works identically across every KMP target.
 */
fun generateClientUuid(): String {
    val bytes = Random.nextBytes(16)
    bytes[6] = (bytes[6].toInt() and 0x0F or 0x40).toByte() // version 4
    bytes[8] = (bytes[8].toInt() and 0x3F or 0x80).toByte() // variant 10xx

    val hex = bytes.joinToString("") { byte -> byte.toUByte().toString(16).padStart(2, '0') }
    return buildString {
        append(hex, 0, 8); append('-')
        append(hex, 8, 12); append('-')
        append(hex, 12, 16); append('-')
        append(hex, 16, 20); append('-')
        append(hex, 20, 32)
    }
}
