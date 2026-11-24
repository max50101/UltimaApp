package app.ultima.server

import java.security.MessageDigest
import java.security.SecureRandom

fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
    .digest(value.toByteArray())
    .joinToString("") { "%02x".format(it) }

fun opaqueSecret(): String = ByteArray(32)
    .also { SecureRandom().nextBytes(it) }
    .joinToString("") { "%02x".format(it) }

interface DeviceAuthenticator {
    fun authenticate(credential: String): Principal
}

interface PairingRateLimiter {
    /** Throws a 429 [ApiFailure] after [perMinute] attempts within a minute for one [scope]. */
    fun rateLimit(scope: String, now: Long, perMinute: Int = 20)
}
