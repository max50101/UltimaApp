package app.ultima.domain

import kotlin.io.encoding.Base64

/**
 * Everything a new device needs to join, in one text (ADR-030): the server address, the pinned
 * certificate fingerprint and the one-use pairing code. It is as secret as the code inside it:
 * never logged, never stored, hidden once used or expired.
 *
 * Format: `ultima-pair:1:<base64url of {"u":url,"f":fingerprint,"c":code}>`. The fingerprint is
 * empty when the server has a publicly trusted certificate or is plain HTTP on loopback.
 */
data class PairingLink(val connection: ServerConnection, val code: String) {
    fun encode(): String {
        val pin = connection.certificatePin.replace(":", "").lowercase()
        validate(connection.endpoint, pin, code)
        val json = """{"u":"${connection.endpoint}","f":"$pin","c":"$code"}"""
        return PREFIX + Base64.UrlSafe.encode(json.encodeToByteArray()).trimEnd('=')
    }

    companion object {
        private const val PREFIX = "ultima-pair:1:"
        private const val MAX_LENGTH = 1024
        private val shape = Regex("""^\{"u":"([^"\\]{1,300})","f":"([^"\\]{0,64})","c":"([^"\\]{1,64})"\}$""")
        private val hex = Regex("[0-9a-f]{64}")
        private val origin = Regex("""^(https?)://([A-Za-z0-9.-]{1,253}|\[[0-9A-Fa-f:]{2,45}\])(:\d{1,5})?$""")

        /** Throws [SyncFailure] with a message for the user when [text] is not a usable link. */
        fun parse(text: String): PairingLink {
            val trimmed = text.trim()
            if (trimmed.length > MAX_LENGTH || !trimmed.startsWith("ultima-pair:"))
                throw SyncFailure("This is not an Ultima connection link. Copy it again from a connected device.")
            if (!trimmed.startsWith(PREFIX))
                throw SyncFailure("This connection link is from a newer Ultima. Update this app first.")
            val json =
                try {
                    Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT_OPTIONAL)
                        .decode(trimmed.removePrefix(PREFIX))
                        .decodeToString(throwOnInvalidSequence = true)
                } catch (_: Exception) {
                    throw damaged()
                }
            val (url, pin, code) = shape.matchEntire(json)?.destructured ?: throw damaged()
            validate(url, pin, code)
            return PairingLink(ServerConnection(url, pin), code)
        }

        private fun validate(url: String, pin: String, code: String) {
            val match = origin.matchEntire(url) ?: throw damaged()
            val loopbackHttp =
                match.groupValues[1] == "http" && match.groupValues[2] in setOf("127.0.0.1", "[::1]")
            // The link decides which server this device trusts: only HTTPS, or HTTP to this machine.
            if (match.groupValues[1] != "https" && !loopbackHttp) throw damaged()
            if (pin.isNotEmpty() && !hex.matches(pin)) throw damaged()
            if (!hex.matches(code)) throw damaged()
        }

        private fun damaged() =
            SyncFailure("This connection link is damaged or incomplete. Copy it again from a connected device.")
    }
}
