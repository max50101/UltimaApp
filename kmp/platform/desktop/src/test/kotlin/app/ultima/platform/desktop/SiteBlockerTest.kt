package app.ultima.platform.desktop

import app.ultima.domain.*
import java.util.Base64
import kotlin.test.*
import kotlinx.coroutines.runBlocking

class SiteBlockerTest {
    private class Settings(var value: ProxySetting? = ProxySetting("none", "")) : ProxySettings {
        var writes = 0

        override fun read() = value

        override fun write(setting: ProxySetting): Boolean {
            writes++
            value = setting
            return true
        }
    }

    private class Apps : FocusEnforcer {
        var applied = emptySet<String>()
        var released = 0

        override suspend fun capability() = FocusCapability(true, emptyList(), "Apps")

        override suspend fun apply(appIds: Set<String>): FocusEnforcement {
            applied = appIds
            return FocusEnforcement(true, 1, "Steam is not running.")
        }

        override suspend fun gameRunning(appIds: Set<String>) = false

        override suspend fun release() {
            released++
        }
    }

    private fun blocker(settings: Settings, desktop: String = "Pantheon", time: () -> Long = { 0 }) =
        SiteBlocker(settings, gnomeSession(desktop, false), SiteBlockerTexts.LINUX, time)

    @Test
    fun blocksTwitchDomainsThroughTheProxySettingAndRestoresItOnRelease() {
        val settings = Settings()
        var time = 0L
        val blocker = blocker(settings) { time }
        assertTrue(blocker.capability().all { it.available })
        assertNull(blocker.apply(setOf("twitch")))
        val written = requireNotNull(settings.value)
        assertEquals("auto", written.mode)
        val script = String(Base64.getDecoder().decode(written.autoconfigUrl.substringAfter(",")))
        assertTrue("\"twitch.tv\"" in script && "\"ttvnw.net\"" in script)
        assertTrue("return \"DIRECT\"" in script)
        // The user switched the block off by hand: it is put back at the next periodic check.
        settings.value = ProxySetting("none", "")
        time = 1_000_000_000L
        blocker.apply(setOf("twitch"))
        assertEquals("none", settings.value?.mode)
        time = 6_000_000_000L
        blocker.apply(setOf("twitch"))
        assertEquals(written, settings.value)
        // Catalogued and user-entered websites share one script; other ids contribute nothing.
        time = 12_000_000_000L
        assertNull(blocker.apply(setOf("youtube", "site:example.com", "site:\"bad.com", "steam")))
        val combined =
            String(
                Base64.getDecoder()
                    .decode(requireNotNull(settings.value).autoconfigUrl.substringAfter(","))
            )
        assertTrue("\"googlevideo.com\"" in combined && "\"example.com\"" in combined)
        assertFalse("bad.com" in combined || "twitch.tv" in combined || "steam" in combined)
        blocker.release()
        assertEquals(ProxySetting("none", ""), settings.value)
    }

    @Test
    fun neverOverwritesOrRemovesAProxyTheUserConfigured() {
        for (foreign in
            listOf(
                ProxySetting("manual", ""),
                ProxySetting("auto", "http://proxy.example/wpad.dat"),
                ProxySetting("none", "http://proxy.example/wpad.dat"),
            )) {
            val settings = Settings(foreign)
            val blocker = blocker(settings)
            assertFalse(blocker.capability().any { it.available })
            assertNotNull(blocker.apply(setOf("twitch")))
            blocker.release()
            assertEquals(foreign, settings.value)
            assertEquals(0, settings.writes)
        }
    }

    @Test
    fun startupReleaseRemovesABlockLeftByAKilledProcessAndUnsupportedDesktopsAreUntouched() {
        val settings = Settings()
        blocker(settings).apply(setOf("twitch"))
        blocker(settings).release()
        assertEquals(ProxySetting("none", ""), settings.value)
        val other = Settings()
        val unsupported = blocker(other, desktop = "KDE")
        assertFalse(unsupported.capability().any { it.available })
        assertNotNull(unsupported.apply(setOf("twitch")))
        assertEquals(0, other.writes)
    }

    @Test
    fun enforcerRoutesAppsAndSitesAndFailsClosedWhenASelectedSiteCannotBeBlocked() = runBlocking {
        val settings = Settings()
        val apps = Apps()
        val enforcer = DesktopFocusEnforcer(apps, blocker(settings))
        val capability = enforcer.capability()
        assertTrue(capability.websites)
        assertEquals(
            listOf("twitch", "youtube"),
            capability.applications.filter { it.available }.map { it.id },
        )
        val both = enforcer.apply(setOf("steam", "twitch", "site:example.com"))
        assertTrue(both.available)
        assertEquals(3, both.keptClosed)
        assertEquals(setOf("steam"), apps.applied)
        assertEquals("auto", settings.value?.mode)
        // Only the website is selected: the application adapter is released, not applied.
        apps.applied = emptySet()
        assertEquals(1, enforcer.apply(setOf("twitch")).keptClosed)
        assertTrue(apps.applied.isEmpty() && apps.released > 0)
        // Twitch is deselected: its block is removed while Steam stays enforced.
        enforcer.apply(setOf("steam"))
        assertEquals(ProxySetting("none", ""), settings.value)
        settings.value = ProxySetting("manual", "")
        assertFalse(enforcer.apply(setOf("steam", "twitch")).available)
    }

    @Test
    fun aDeviceThatBlocksWebsitesOnlyIgnoresApplicationsAndNeedsAWebsiteToProtect() = runBlocking {
        val settings = Settings()
        val apps = Apps()
        val enforcer = DesktopFocusEnforcer(apps, blocker(settings), sitesOnly = true)
        val capability = enforcer.capability()
        assertTrue(capability.available && capability.websites)
        assertFalse(capability.closesApplications)
        assertTrue("does not close applications" in capability.message)
        // A rule shared from a device that closes Steam: the websites are blocked here.
        val both = enforcer.apply(setOf("steam", "twitch", "site:example.com"))
        assertTrue(both.available)
        assertEquals(2, both.keptClosed)
        assertTrue("Applications are not closed" in both.message)
        assertEquals("auto", settings.value?.mode)
        assertTrue(apps.applied.isEmpty())
        assertFalse("Applications" in enforcer.apply(setOf("twitch")).message)
        // Nothing this device can block: never reported as protected, and the block is removed.
        val appsOnly = enforcer.apply(setOf("steam"))
        assertFalse(appsOnly.available)
        assertEquals(ProxySetting("none", ""), settings.value)
        assertFalse(enforcer.gameRunning(setOf("steam")))
        // A proxy of the user makes the device say why, in the capability too.
        settings.value = ProxySetting("manual", "")
        assertFalse(enforcer.capability().available)
        assertTrue("already configured" in enforcer.capability().message)
        // The Linux path still reports that it closes applications.
        assertTrue(DesktopFocusEnforcer(apps, blocker(Settings())).capability().closesApplications)
    }
}
