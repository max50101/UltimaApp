package app.ultima.platform.desktop

import app.ultima.domain.ServerAnnouncement
import app.ultima.domain.ServerDiscovery
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import javax.jmdns.JmDNS
import javax.jmdns.ServiceInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * DNS-SD on the local network with JmDNS (ADR-032), on Linux and macOS alike. One responder runs
 * per private IPv4 address of this computer, so a laptop on Wi-Fi and Ethernet is found on both.
 * Responders exist only while announcing or browsing and are closed afterwards.
 */
class LanServerDiscovery(
    /** The addresses to work on; by default the private IPv4 addresses of interfaces that are up. */
    private val addresses: () -> List<InetAddress> = ::privateAddresses,
    private val recheckMillis: Long = 30_000,
) : ServerDiscovery {
    override suspend fun announce(endpoint: String) {
        val address = requireNotNull(ServerAnnouncement.accept(endpoint)) { "Not an announceable address." }
        // Wi-Fi changes, docking and sleep change the addresses; the announcement follows them.
        while (true) {
            val current = withContext(Dispatchers.IO) { addresses() }.toSet()
            if (current.isEmpty()) {
                delay(recheckMillis)
                continue
            }
            coroutineScope {
                val serving = launch { serve(address, current.toList()) }
                while (withContext(Dispatchers.IO) { addresses() }.toSet() == current) delay(recheckMillis)
                serving.cancel()
            }
        }
    }

    private suspend fun serve(address: String, on: List<InetAddress>) {
        val port = address.substringAfterLast(':').toInt()
        val responders = open(on)
        try {
            withContext(Dispatchers.IO) {
                for (responder in responders) {
                    val info =
                        ServiceInfo.create(
                            ServerAnnouncement.SERVICE_TYPE,
                            ServerAnnouncement.INSTANCE,
                            port,
                            0,
                            0,
                            mapOf(
                                ServerAnnouncement.VERSION_KEY to ServerAnnouncement.VERSION,
                                ServerAnnouncement.ADDRESS_KEY to address,
                            ),
                        )
                    responder.registerService(info)
                }
            }
            awaitCancellation()
        } finally {
            close(responders)
        }
    }

    override suspend fun browse(millis: Long): List<String> {
        val responders = open(withContext(Dispatchers.IO) { addresses() })
        try {
            return coroutineScope {
                responders
                    .map { responder ->
                        async(Dispatchers.IO) {
                            responder.list(ServerAnnouncement.SERVICE_TYPE, millis).mapNotNull { info ->
                                if (info.getPropertyString(ServerAnnouncement.VERSION_KEY) != ServerAnnouncement.VERSION)
                                    null
                                else
                                    info.getPropertyString(ServerAnnouncement.ADDRESS_KEY)?.let(ServerAnnouncement::accept)
                            }
                        }
                    }
                    .awaitAll()
                    .flatten()
                    .distinct()
            }
        } finally {
            close(responders)
        }
    }

    private suspend fun open(on: List<InetAddress>): List<JmDNS> =
        withContext(Dispatchers.IO) {
            val opened = mutableListOf<JmDNS>()
            try {
                for (address in on) opened += JmDNS.create(address, "ultima-" + address.hostAddress.replace('.', '-'))
            } catch (failure: Exception) {
                opened.forEach { runCatching { it.close() } }
                throw failure
            }
            opened
        }

    private suspend fun close(responders: List<JmDNS>) =
        withContext(NonCancellable + Dispatchers.IO) {
            // Closing also withdraws the announcement from the network.
            responders.forEach { runCatching { it.close() } }
        }
}

/** Private IPv4 addresses of interfaces that are up, not loopback and not point-to-point. */
fun privateAddresses(): List<InetAddress> =
    NetworkInterface.networkInterfaces()
        .toList()
        .filter { runCatching { it.isUp && !it.isLoopback && !it.isPointToPoint && it.supportsMulticast() }.getOrDefault(false) }
        .flatMap { it.inetAddresses.toList() }
        .filterIsInstance<Inet4Address>()
        .filter { it.isSiteLocalAddress || it.isLinkLocalAddress }
        .distinct()
