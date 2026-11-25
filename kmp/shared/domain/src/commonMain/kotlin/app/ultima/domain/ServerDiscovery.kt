package app.ultima.domain

/**
 * Finding the server on the local network (ADR-032). A connected desktop application announces the
 * server address it uses; a new device browses for it before joining by account ID. Each platform
 * has its own adapter.
 *
 * An announcement says nothing but the address and a format version, and anyone on the network can
 * send one. Every address therefore goes through [ServerAnnouncement.accept], and nothing secret is
 * sent to it before the join exchange has shown matching codes.
 */
interface ServerDiscovery {
    /** Announces [endpoint] until cancelled. [endpoint] must pass [ServerAnnouncement.accept]. */
    suspend fun announce(endpoint: String)

    /** Listens for [millis] and returns the distinct accepted addresses, in no particular order. */
    suspend fun browse(millis: Long): List<String>
}

/** The announcement format shared by all adapters. */
object ServerAnnouncement {
    /** DNS-SD service type. */
    const val SERVICE_TYPE = "_ultima._tcp.local."

    /** Instance name; the discovery service makes it unique on the network when needed. */
    const val INSTANCE = "Ultima"

    /** TXT keys: format version and server address. */
    const val VERSION_KEY = "v"
    const val ADDRESS_KEY = "url"
    const val VERSION = "1"

    private const val MAX_LENGTH = 64
    private val ipv4 = Regex("https://(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3}):(\\d{1,5})")
    private val ipv6 = Regex("https://\\[([0-9a-f:]{2,39})]:(\\d{1,5})")

    /**
     * The address in a normal form when it may be used, else null: `https://` with an IPv4
     * address in a private or link-local range (10/8, 172.16/12, 192.168/16, 169.254/16) or an
     * IPv6 unique local address (fc00::/7), always with a port, without a path. A host name is
     * not accepted: it could not be checked to stay on the local network.
     */
    fun accept(text: String): String? {
        val address = text.trim().removeSuffix("/").lowercase()
        if (address.length > MAX_LENGTH) return null
        ipv4.matchEntire(address)?.let { match ->
            val parts = match.groupValues.drop(1).map { it.toInt() }
            val (a, b, c, d) = parts
            val port = parts[4]
            if (parts.take(4).any { it > 255 } || match.groupValues.drop(1).take(4).any { it.length > 1 && it.startsWith('0') })
                return null
            val private = a == 10 || a == 172 && b in 16..31 || a == 192 && b == 168 || a == 169 && b == 254
            return if (private && port in 1..65535) "https://$a.$b.$c.$d:$port" else null
        }
        ipv6.matchEntire(address)?.let { match ->
            val host = match.groupValues[1]
            val port = match.groupValues[2].toInt()
            val first = host.substringBefore(':')
            val local = first.length == 4 && (first.startsWith("fc") || first.startsWith("fd"))
            return if (local && wellFormedIpv6(host) && port in 1..65535) "https://[$host]:$port" else null
        }
        return null
    }

    /** Eight groups, or fewer around a single `::`; each group one to four hexadecimal digits. */
    private fun wellFormedIpv6(host: String): Boolean {
        fun groups(part: String) = if (part.isEmpty()) emptyList() else part.split(':')
        val halves = host.split("::")
        val all =
            when (halves.size) {
                1 -> groups(host).takeIf { it.size == 8 }
                2 -> (groups(halves[0]) + groups(halves[1])).takeIf { it.size < 8 }
                else -> null
            } ?: return false
        return all.all { it.length in 1..4 }
    }
}
