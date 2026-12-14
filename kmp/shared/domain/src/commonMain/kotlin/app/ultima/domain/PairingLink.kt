package app.ultima.domain

import kotlin.io.encoding.Base64

/**
 * Everything a new device needs to join, in one text (ADR-030): the server address, the pinned
 * certificate fingerprint and the one-use pairing code. It is as secret as the code inside it:
 * never logged, never stored, hidden once used or expired.
 *
 * Format: `ultima-pair:1:<base64url of {"u":url,"f":fingerprint,"c":code}>`. The fingerprint is
 * empty when the server has a publicly trusted certificate or is plain HTTP on loopback.
 *
 * Version 2 adds `"k"`, the [secret] (ADR-042): 32 random bytes as hexadecimal that the device
 * making the link and the device pasting it use to confirm each other's keys. Of everything in
 * the link only the code is ever sent to the server; the secret never is, in any form. A link of
 * version 1, as the server's own commands print it, still pairs and confirms no keys.
 */
data class PairingLink(val connection: ServerConnection, val code: String, val secret: String? = null) {
    fun encode(): String {
        val pin = connection.certificatePin.replace(":", "").lowercase()
        validate(connection.endpoint, pin, code)
        if (secret == null) {
            val json = """{"u":"${connection.endpoint}","f":"$pin","c":"$code"}"""
            return PREFIX + Base64.UrlSafe.encode(json.encodeToByteArray()).trimEnd('=')
        }
        if (!hex.matches(secret)) throw damaged()
        val json = """{"u":"${connection.endpoint}","f":"$pin","c":"$code","k":"$secret"}"""
        return PREFIX_2 + Base64.UrlSafe.encode(json.encodeToByteArray()).trimEnd('=')
    }

    /** The link itself must not reach a log or a message through this value. */
    override fun toString() = "PairingLink(${connection.endpoint})"

    companion object {
        private const val PREFIX = "ultima-pair:1:"
        private const val PREFIX_2 = "ultima-pair:2:"
        private const val MAX_LENGTH = 1024
        private val shape = Regex("""^\{"u":"([^"\\]{1,300})","f":"([^"\\]{0,64})","c":"([^"\\]{1,64})"\}$""")
        private val shape2 =
            Regex("""^\{"u":"([^"\\]{1,300})","f":"([^"\\]{0,64})","c":"([^"\\]{1,64})","k":"([^"\\]{1,64})"\}$""")
        private val hex = Regex("[0-9a-f]{64}")
        private val origin = Regex("""^(https?)://([A-Za-z0-9.-]{1,253}|\[[0-9A-Fa-f:]{2,45}\])(:\d{1,5})?$""")

        /** Throws [SyncFailure] with a message for the user when [text] is not a usable link. */
        fun parse(text: String): PairingLink {
            val trimmed = text.trim()
            if (trimmed.length > MAX_LENGTH || !trimmed.startsWith("ultima-pair:"))
                throw SyncFailure("This is not an Ultima connection link. Copy it again from a connected device.")
            val second = trimmed.startsWith(PREFIX_2)
            if (!second && !trimmed.startsWith(PREFIX))
                throw SyncFailure("This connection link is from a newer Ultima. Update this app first.")
            val json =
                try {
                    Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT_OPTIONAL)
                        .decode(trimmed.removePrefix(if (second) PREFIX_2 else PREFIX))
                        .decodeToString(throwOnInvalidSequence = true)
                } catch (_: Exception) {
                    throw damaged()
                }
            if (second) {
                val (url, pin, code, secret) = shape2.matchEntire(json)?.destructured ?: throw damaged()
                validate(url, pin, code)
                if (!hex.matches(secret)) throw damaged()
                return PairingLink(ServerConnection(url, pin), code, secret)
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
