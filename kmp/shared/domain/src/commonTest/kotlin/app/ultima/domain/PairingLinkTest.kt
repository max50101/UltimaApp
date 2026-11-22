package app.ultima.domain

import kotlin.io.encoding.Base64
import kotlin.test.*

class PairingLinkTest {
    private val code = "ab".repeat(32)
    private val pin = "cd".repeat(32)

    private fun link(json: String) = "ultima-pair:1:" + Base64.UrlSafe.encode(json.encodeToByteArray())

    @Test
    fun linkCarriesServerFingerprintAndCodeAndSurvivesCopying() {
        val coloned = pin.uppercase().chunked(2).joinToString(":")
        val text = PairingLink(ServerConnection("https://192.168.0.100:8443", coloned), code).encode()
        assertTrue(text.startsWith("ultima-pair:1:"))
        assertFalse(code in text || pin in text)
        val parsed = PairingLink.parse("  $text\n")
        assertEquals(ServerConnection("https://192.168.0.100:8443", pin), parsed.connection)
        assertEquals(code, parsed.code)
        // A publicly trusted server has no fingerprint; loopback development uses plain HTTP.
        for (url in listOf("https://ultima.example", "http://127.0.0.1:8080", "http://[::1]:8080", "https://[fd00::1]:8443"))
            assertEquals(url, PairingLink.parse(PairingLink(ServerConnection(url), code).encode()).connection.endpoint)
    }

    @Test
    fun anythingElseIsRejectedWithAMessageAndNeverTrusted() {
        val bad =
            listOf(
                "",
                code,
                "https://192.168.0.100:8443",
                "ultima-pair:1:",
                "ultima-pair:1:not base64 !!",
                "ultima-pair:2:" + "A".repeat(40),
                link("""{"u":"http://192.168.0.100:8080","f":"","c":"$code"}"""),
                link("""{"u":"https://host/path","f":"","c":"$code"}"""),
                link("""{"u":"https://user@host","f":"","c":"$code"}"""),
                link("""{"u":"https://host?x=1","f":"","c":"$code"}"""),
                link("""{"u":"ftp://host","f":"","c":"$code"}"""),
                link("""{"u":"https://host","f":"abc","c":"$code"}"""),
                link("""{"u":"https://host","f":"$pin","c":"short"}"""),
                link("""{"u":"https://host","f":"$pin","c":"${code.uppercase()}"}"""),
                link("""{"u":"https://host","f":"$pin","c":"$code","x":"1"}"""),
                link("""{"c":"$code","u":"https://host","f":"$pin"}"""),
                link("""{"u":"https://host\\u0041","f":"$pin","c":"$code"}"""),
                link("""{"u":"https://${"a".repeat(2000)}","f":"$pin","c":"$code"}"""),
            )
        for (text in bad) assertFailsWith<SyncFailure>(text.take(60)) { PairingLink.parse(text) }
        assertContains(assertFailsWith<SyncFailure> { PairingLink.parse("ultima-pair:2:AAAA") }.message.orEmpty(), "newer")
        assertFailsWith<SyncFailure> { PairingLink(ServerConnection("http://192.168.0.5"), code).encode() }
    }
}
