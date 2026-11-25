package app.ultima.platform.desktop

import app.ultima.domain.ServerAnnouncement
import javax.jmdns.JmDNS
import javax.jmdns.ServiceInfo
import kotlin.test.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue

/**
 * Announce and browse on this computer's own network through multicast. Skipped on a machine
 * without a private IPv4 address; some networks and containers drop multicast entirely.
 */
class LanServerDiscoveryTest {
    @Test
    fun anAnnouncedServerIsFoundAndForgedAnnouncementsAreDropped() = runBlocking<Unit> {
        val address = privateAddresses().firstOrNull()
        assumeTrue("A private IPv4 address is required", address != null)
        val discovery = LanServerDiscovery({ listOf(address!!) })
        // Unique per run, so another Ultima on the network does not decide the outcome.
        val port = 20_000 + (System.nanoTime() % 40_000).toInt()
        val endpoint = "https://192.168.77.${1 + port % 250}:$port"
        // Announcements anyone could send: a public address, a host name, another format.
        val forger = JmDNS.create(address, "ultima-test-forger")
        try {
            for ((name, properties) in listOf(
                "Forged public" to mapOf("v" to "1", "url" to "https://8.8.8.8:$port"),
                "Forged name" to mapOf("v" to "1", "url" to "https://evil.example:$port"),
                "Forged version" to mapOf("v" to "2", "url" to "https://192.168.77.99:$port"),
            ))
                forger.registerService(ServiceInfo.create(ServerAnnouncement.SERVICE_TYPE, name, port, 0, 0, properties))
            val announcing = launch(Dispatchers.IO) { discovery.announce(endpoint) }
            try {
                delay(1500)
                val found = discovery.browse(4000)
                assertContains(found, endpoint)
                assertTrue(found.none { "8.8.8.8" in it || "evil" in it || "192.168.77.99" in it }, found.toString())
                assertEquals(found.distinct(), found)
            } finally {
                announcing.cancel()
                announcing.join()
            }
        } finally {
            forger.close()
        }
    }

    @Test
    fun anAddressANewDeviceWouldRefuseIsNeverAnnounced() = runBlocking<Unit> {
        val discovery = LanServerDiscovery({ emptyList() })
        assertFailsWith<IllegalArgumentException> { discovery.announce("https://8.8.8.8:443") }
        assertFailsWith<IllegalArgumentException> { discovery.announce("https://server.example:8443") }
    }
}
