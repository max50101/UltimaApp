package app.ultima.platform.desktop

import java.nio.file.Files
import kotlin.test.*

class LoginStartupTest {
    @Test
    fun entryIsWrittenAndRemovedOnlyOnRequestAndPointsAtTheInstalledLauncher() {
        val home = Files.createTempDirectory("ultima-startup-")
        try {
            val launcher = Files.createFile(home.resolve("Ultima"))
            check(launcher.toFile().setExecutable(true))
            val autostart = home.resolve("config/autostart")
            val startup = LinuxLoginStartup(autostart, launcher)
            assertTrue(startup.state().available)
            assertFalse(startup.state().enabled)
            assertFalse(Files.exists(autostart))
            assertTrue(startup.set(true).enabled)
            val entry = Files.readString(autostart.resolve("ultima.desktop"))
            assertTrue("Exec=$launcher\n" in entry && "Type=Application" in entry)
            assertFalse(startup.set(false).enabled)
            assertFalse(Files.exists(autostart.resolve("ultima.desktop")))
        } finally {
            home.toFile().deleteRecursively()
        }
    }

    @Test
    fun unavailableWithoutAnInstalledLauncherOrWithAPathTheEntryCannotExpress() {
        val home = Files.createTempDirectory("ultima startup ")
        try {
            val spaced = Files.createFile(home.resolve("Ultima"))
            check(spaced.toFile().setExecutable(true))
            for (launcher in listOf(null, spaced, home.resolve("missing"))) {
                val startup = LinuxLoginStartup(home.resolve("autostart"), launcher)
                assertFalse(startup.state().available)
                assertFailsWith<IllegalStateException> { startup.set(true) }
                assertFalse(Files.exists(home.resolve("autostart")))
            }
        } finally {
            home.toFile().deleteRecursively()
        }
    }
}
