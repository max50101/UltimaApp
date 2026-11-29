package app.ultima.platform.desktop

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.*

/**
 * What the adapter asks of `networksetup` and how it reads each state. A script stands in for the
 * tool, so this does not prove what macOS itself does (ADR-037).
 */
class MacProxySettingsTest {
    private val directory: Path = Files.createTempDirectory("ultima-mac-proxy")
    private val tool: Path = directory.resolve("networksetup")
    private val calls: Path = directory.resolve("calls")
    private var time = 0L

    private fun settings() = MacProxySettings(tool) { time }

    private fun blocker(settings: MacProxySettings = settings()) =
        SiteBlocker(settings, true, SiteBlockerTexts.MAC) { time }

    private fun set(service: String, field: String, value: String) =
        directory.resolve("$service.$field").writeText(value)

    private fun value(service: String, field: String) =
        directory.resolve("$service.$field").takeIf { it.exists() }?.readText()?.trim()

    private fun changes() =
        if (calls.exists()) calls.readText().lines().count { it.startsWith("-set") } else 0

    /** Past the adapter's short memory and the blocker's periodic check. */
    private fun later() {
        time += 31_000_000_000L
    }

    @BeforeTest fun installTool() {
        // Keeps each service's settings as files; the mode file switches its failures on.
        tool.writeText(
            """
            #!/bin/sh
            dir=${'$'}(dirname "${'$'}0")
            mode=${'$'}(cat "${'$'}dir/mode" 2>/dev/null)
            printf '%s\n' "${'$'}*" >> "${'$'}dir/calls"
            [ "${'$'}mode" = fail ] && exit 1
            get() { cat "${'$'}dir/${'$'}1" 2>/dev/null || echo "${'$'}2"; }
            case "${'$'}1" in
              -listallnetworkservices)
                echo "An asterisk (*) denotes that a network service is disabled."
                cat "${'$'}dir/services" ;;
              -getautoproxyurl)
                echo "URL: ${'$'}(get "${'$'}2.url" "(null)")"
                echo "Enabled: ${'$'}(get "${'$'}2.auto" No)" ;;
              -getproxyautodiscovery)
                echo "Auto Proxy Discovery: ${'$'}(get "${'$'}2.discovery" Off)" ;;
              -getwebproxy|-getsecurewebproxy|-getsocksfirewallproxy)
                echo "Enabled: ${'$'}(get "${'$'}2.${'$'}{1#-get}" No)"
                echo "Server: "
                echo "Port: 0"
                echo "Authenticated Proxy Enabled: 0" ;;
              -setautoproxyurl)
                [ "${'$'}mode" = refuse ] && exit 0
                [ "${'$'}mode" = partial ] && [ "${'$'}2" = "Thunderbolt Bridge" ] && exit 0
                printf '%s' "${'$'}3" > "${'$'}dir/${'$'}2.url"
                echo Yes > "${'$'}dir/${'$'}2.auto" ;;
              -setautoproxystate)
                [ "${'$'}mode" = refuse ] && exit 0
                if [ "${'$'}3" = on ]; then echo Yes; else echo No; fi > "${'$'}dir/${'$'}2.auto" ;;
              *) exit 2 ;;
            esac
            """
                .trimIndent()
        )
        Files.setPosixFilePermissions(tool, PosixFilePermissions.fromString("rwx------"))
        directory.resolve("services").writeText("Wi-Fi\nThunderbolt Bridge\n*Old VPN\n")
    }

    @AfterTest fun removeTool() {
        directory.toFile().deleteRecursively()
    }

    @Test fun blocksOnEveryActiveServiceAndReleaseSwitchesItOff() {
        val blocker = blocker()
        assertTrue(blocker.capability().all { it.available })
        assertNull(blocker.apply(setOf("twitch", "site:example.com")))

        val url = requireNotNull(value("Wi-Fi", "url"))
        assertTrue(ultimaProxyUrl(url))
        assertEquals(url, value("Thunderbolt Bridge", "url"))
        assertEquals("Yes", value("Wi-Fi", "auto"))
        assertEquals("Yes", value("Thunderbolt Bridge", "auto"))
        // A disabled service is not touched.
        assertNull(value("Old VPN", "url"))
        assertFalse(calls.readText().lines().any { it.startsWith("-set") && "Old VPN" in it })

        // A new process after a crash recognises the block as its own and removes it.
        later()
        val restarted = settings()
        assertEquals(ProxySetting("auto", url), restarted.read())
        blocker(restarted).release()
        assertEquals("No", value("Wi-Fi", "auto"))
        assertEquals("No", value("Thunderbolt Bridge", "auto"))
        later()
        // The switched-off URL Ultima left behind does not count as the user's.
        assertEquals(ProxySetting("none", ""), settings().read())
    }

    @Test fun aProxyTheUserConfiguredIsNeverTouched() {
        val foreign =
            listOf(
                Triple("webproxy", "Yes", null),
                Triple("securewebproxy", "Yes", null),
                Triple("socksfirewallproxy", "Yes", null),
                Triple("discovery", "On", null),
                Triple("auto", "Yes", "http://proxy.example/wpad.dat"),
                Triple("auto", "No", "http://proxy.example/wpad.dat"),
            )
        for ((field, state, url) in foreign) {
            Files.list(directory).use { files ->
                files.filter { it.fileName.toString().startsWith("Thunderbolt Bridge.") }
                    .forEach(Files::delete)
            }
            set("Thunderbolt Bridge", field, state)
            url?.let { set("Thunderbolt Bridge", "url", it) }
            later()
            val blocker = blocker()
            assertFalse(blocker.capability().any { it.available }, "$field $state")
            assertNotNull(blocker.apply(setOf("twitch")), "$field $state")
            blocker.release()
        }
        assertEquals(0, changes())
        assertEquals("http://proxy.example/wpad.dat", value("Thunderbolt Bridge", "url"))
    }

    @Test fun aServiceThatAppearsWhileBlockingIsCoveredAtTheNextCheck() {
        val blocker = blocker()
        assertNull(blocker.apply(setOf("youtube")))
        directory.resolve("services").writeText("Wi-Fi\nThunderbolt Bridge\nUSB Ethernet\n")
        later()
        assertNull(blocker.apply(setOf("youtube")))
        assertEquals(value("Wi-Fi", "url"), value("USB Ethernet", "url"))
        assertEquals("Yes", value("USB Ethernet", "auto"))

        // Only one service still carries the block: release removes it there too.
        set("Wi-Fi", "auto", "No")
        set("Thunderbolt Bridge", "auto", "No")
        later()
        assertEquals("mixed", settings().read()?.mode)
        blocker.release()
        assertEquals("No", value("USB Ethernet", "auto"))
    }

    @Test fun aChangeThatDoesNotTakeIsReportedAndNotTriedAgainAtOnce() {
        directory.resolve("mode").writeText("refuse")
        val blocker = blocker()
        assertNotNull(blocker.apply(setOf("twitch")))
        val tried = changes()
        assertTrue(tried > 0)

        later()
        assertNotNull(blocker.apply(setOf("twitch")))
        assertEquals(tried, changes())

        // After a minute it is tried again, and works once macOS allows it.
        directory.resolve("mode").writeText("")
        time += 60_000_000_000L
        assertNull(blocker.apply(setOf("twitch")))
        assertEquals("Yes", value("Wi-Fi", "auto"))
    }

    @Test fun theBlockIsRemovedAlthoughAProxyOfTheUserAppearedOrAServiceWasDisabled() {
        val blocker = blocker()
        assertNull(blocker.apply(setOf("twitch")))
        // While blocking, the user sets a proxy on one service and disables another.
        set("Thunderbolt Bridge", "auto", "No")
        set("Thunderbolt Bridge", "webproxy", "Yes")
        directory.resolve("services").writeText("*Wi-Fi\nThunderbolt Bridge\nUSB Ethernet\n")
        later()
        assertEquals("mixed", settings().read()?.mode)

        blocker.release()
        assertEquals("No", value("Wi-Fi", "auto"))
        assertEquals("Yes", value("Thunderbolt Bridge", "webproxy"))
        later()
        assertEquals(ProxySetting("manual", ""), settings().read())
    }

    @Test fun aBlockThatTookOnlyOnSomeServicesIsRemovedAtOnce() {
        directory.resolve("mode").writeText("partial")
        val blocker = blocker()
        assertNotNull(blocker.apply(setOf("twitch")))
        assertEquals("Yes", value("Wi-Fi", "auto"))

        // The pause after a failed try holds back blocking only, never the removal.
        blocker.release()
        assertEquals("No", value("Wi-Fi", "auto"))
    }

    @Test fun blockingNeverWritesOverAServiceTheUserConfiguredMeanwhile() {
        val settings = settings()
        val blocker = blocker(settings)
        assertTrue(blocker.capability().all { it.available })
        // Configured after the last look, inside the time the answer is kept.
        set("Thunderbolt Bridge", "url", "http://proxy.example/wpad.dat")
        set("Thunderbolt Bridge", "auto", "Yes")
        assertNotNull(blocker.apply(setOf("twitch")))
        assertEquals("http://proxy.example/wpad.dat", value("Thunderbolt Bridge", "url"))
        blocker.release()
        assertEquals("No", value("Wi-Fi", "auto"))
        assertEquals("Yes", value("Thunderbolt Bridge", "auto"))
    }

    @Test fun aFailingOrMissingToolMeansUnavailable() {
        directory.resolve("mode").writeText("fail")
        val failing = blocker()
        assertFalse(failing.capability().any { it.available })
        assertNotNull(failing.apply(setOf("twitch")))
        failing.release()

        val absent = MacProxySettings(directory.resolve("absent")) { time }
        assertNull(absent.read())
        assertFalse(absent.write(ProxySetting("none", "")))

        // Nothing but Ultima's own script is ever written.
        directory.resolve("mode").writeText("")
        later()
        assertFalse(settings().write(ProxySetting("auto", "http://proxy.example/wpad.dat")))
        assertEquals(0, changes())
    }
}
