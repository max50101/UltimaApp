package app.ultima.domain

import kotlin.test.*

/** Announcements are untrusted input (ADR-032): only a private address with HTTPS and a port passes. */
class ServerAnnouncementTest {
    @Test
    fun privateAndLinkLocalAddressesPassInANormalForm() {
        val accepted =
            mapOf(
                "https://192.168.0.100:8443" to "https://192.168.0.100:8443",
                " https://10.0.0.5:443/ " to "https://10.0.0.5:443",
                "https://172.16.4.2:8443" to "https://172.16.4.2:8443",
                "https://172.31.255.254:1" to "https://172.31.255.254:1",
                "https://169.254.10.20:8443" to "https://169.254.10.20:8443",
                "HTTPS://192.168.1.2:8443" to "https://192.168.1.2:8443",
                "https://[fd12:3456:789a::1]:8443" to "https://[fd12:3456:789a::1]:8443",
                "https://[FC00::2]:443" to "https://[fc00::2]:443",
            )
        for ((text, normal) in accepted) assertEquals(normal, ServerAnnouncement.accept(text), text)
    }

    @Test
    fun everythingElseIsRefused() {
        val refused =
            listOf(
                "",
                "http://192.168.0.100:8443",
                "https://192.168.0.100",
                "https://192.168.0.100:8443/path",
                "https://192.168.0.100:8443?x=1",
                "https://user@192.168.0.100:8443",
                "https://8.8.8.8:443",
                "https://172.15.0.1:443",
                "https://172.32.0.1:443",
                "https://127.0.0.1:8443",
                "https://0.0.0.0:8443",
                "https://192.168.0.256:8443",
                "https://192.168.00.1:8443",
                "https://192.168.0.1:0",
                "https://192.168.0.1:65536",
                "https://server.local:8443",
                "https://evil.example:443",
                "https://[2001:db8::1]:443",
                "https://[fe80::1]:443",
                "https://[::1]:443",
                "https://[fd00:::1]:443",
                "https://[fd00::1::2]:443",
                "https://192.168.0.1:8443" + " ".repeat(10) + "x",
                "https://10.0.0.1:443" + "/".repeat(60),
            )
        for (text in refused) assertNull(ServerAnnouncement.accept(text), text)
    }
}
