package app.ultima.platform.desktop

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.*
import kotlinx.coroutines.*

class SteamLauncherTest {
    private fun launcher(path: Path): Path {
        Files.createDirectories(path.parent)
        Files.copy(Path.of("/usr/bin/sleep"), path)
        check(path.toFile().setExecutable(true))
        return path.toRealPath()
    }

    @Test
    fun discoversNativeAndFlatpakTogetherAndDeduplicatesDataAliases() {
        val home = Files.createTempDirectory("ultima-steam-catalog-")
        try {
            val native = launcher(home.resolve(".local/share/Steam/ubuntu12_32/steam"))
            val modernNative = launcher(home.resolve(".local/share/Steam/steamrt64/steam"))
            val root = home.resolve(".var/app/com.valvesoftware.Steam")
            val flatpak = launcher(root.resolve(".local/share/Steam/ubuntu12_32/steam"))
            val modernFlatpak = launcher(root.resolve(".local/share/Steam/steamrt64/steam"))
            Files.createSymbolicLink(root.resolve("data"), Path.of(".local/share"))
            assertEquals(
                setOf(native, modernNative, flatpak, modernFlatpak),
                NativeSteamCatalog(home).applications()["steam"],
            )
        } finally {
            home.toFile().deleteRecursively()
        }
    }

    @Test
    fun flatpakCatalogRejectsEscapedAliasesScriptsAndNonExecutableFiles() {
        val home = Files.createTempDirectory("ultima-steam-catalog-")
        try {
            val outside = launcher(home.resolve("unrelated/ubuntu12_32/steam"))
            val root = home.resolve(".var/app/com.valvesoftware.Steam")
            val candidate = root.resolve("data/Steam/ubuntu12_32/steam")
            Files.createDirectories(candidate.parent)
            Files.createSymbolicLink(candidate, outside)
            assertTrue(NativeSteamCatalog(home).applications().isEmpty())
            Files.delete(candidate)
            Files.writeString(candidate, "#!/bin/sh\nexit 0\n")
            check(candidate.toFile().setExecutable(true))
            assertTrue(NativeSteamCatalog(home).applications().isEmpty())
            Files.delete(candidate)
            launcher(candidate)
            check(candidate.toFile().setExecutable(false, false))
            assertTrue(NativeSteamCatalog(home).applications().isEmpty())
        } finally {
            home.toFile().deleteRecursively()
        }
    }

    private suspend fun awaitRunning(executables: Set<Path>, count: Int) =
        withTimeout(10000) {
            while (LinuxProcesses().matching(executables).size < count) delay(25)
        }

    @Test
    fun productionCatalogClosesEveryLauncherLayoutWithoutTouchingOtherApps() = runBlocking {
        val home = Files.createTempDirectory("ultima-steam-launchers-")
        val processes = mutableListOf<Process>()
        try {
            val executables =
                listOf(
                    launcher(home.resolve(".local/share/Steam/ubuntu12_32/steam")),
                    launcher(home.resolve(".local/share/Steam/steamrt64/steam")),
                    launcher(
                        home.resolve(
                            ".var/app/com.valvesoftware.Steam/.local/share/Steam/ubuntu12_32/steam"
                        )
                    ),
                    launcher(
                        home.resolve(
                            ".var/app/com.valvesoftware.Steam/.local/share/Steam/steamrt64/steam"
                        )
                    ),
                    launcher(home.resolve("communication-app")),
                )
            executables.forEach { processes.add(ProcessBuilder(it.toString(), "120").start()) }
            awaitRunning(executables.toSet(), 5)
            val journal = FocusProcessJournal(home.resolve("workspace/focus-processes"))
            val enforcer =
                LinuxFocusEnforcer(
                    journal,
                    NativeSteamCatalog(home),
                    "x11",
                    LinuxProcessSignals(),
                    false,
                )
            assertTrue(enforcer.capability().available)
            assertTrue(enforcer.apply(setOf("steam")).available)
            assertTrue(processes.take(4).all { it.waitFor(3, TimeUnit.SECONDS) })
            assertTrue(enforcer.apply(setOf("steam")).closedNow)
            assertTrue(processes.last().isAlive)
            assertFalse(Files.exists(home.resolve("workspace/focus-processes")))
        } finally {
            processes.forEach { it.destroyForcibly().waitFor() }
            home.toFile().deleteRecursively()
        }
    }

    @Test
    fun runningGameIsDetectedThroughTheWrapperAndHoldsTheCloseUntilItEnds() = runBlocking {
        val home = Files.createTempDirectory("ultima-steam-game-")
        val processes = mutableListOf<Process>()
        try {
            val steam = launcher(home.resolve(".local/share/Steam/steamrt64/steam"))
            val wrapper = launcher(home.resolve(".local/share/Steam/steamrt64/reaper"))
            val unrelated = launcher(home.resolve("elsewhere/reaper"))
            val enforcer =
                LinuxFocusEnforcer(
                    FocusProcessJournal(home.resolve("workspace/focus-processes")),
                    NativeSteamCatalog(home),
                    "x11",
                    LinuxProcessSignals(),
                    false,
                )
            processes.add(ProcessBuilder(unrelated.toString(), "120").start())
            awaitRunning(setOf(unrelated), 1)
            assertFalse(enforcer.gameRunning(setOf("steam")))
            processes.add(ProcessBuilder(wrapper.toString(), "120").start())
            awaitRunning(setOf(wrapper), 1)
            assertTrue(enforcer.gameRunning(setOf("steam")))
            val client = ProcessBuilder(steam.toString(), "120").start().also(processes::add)
            awaitRunning(setOf(steam), 1)
            val held = enforcer.apply(setOf("steam"))
            assertTrue(held.available && held.held)
            assertFalse(client.waitFor(300, TimeUnit.MILLISECONDS))
            // The game ends: the launcher is closed, the unrelated process is untouched.
            processes[1].destroyForcibly().waitFor()
            assertFalse(enforcer.apply(setOf("steam")).held)
            assertTrue(client.waitFor(3, TimeUnit.SECONDS))
            assertTrue(processes[0].isAlive)
        } finally {
            processes.forEach { it.destroyForcibly().waitFor() }
            home.toFile().deleteRecursively()
        }
    }

    @Test
    fun installedFlatpakRuntimeFixtureCanBeClosedFromTheHost() = runBlocking {
        org.junit.Assume.assumeTrue(System.getenv("ULTIMA_FLATPAK_FOCUS_TEST") == "true")
        val home = Files.createTempDirectory("ultima-flatpak-focus-")
        val journal = FocusProcessJournal(home.resolve("workspace/focus-processes"))
        val enforcer =
            LinuxFocusEnforcer(
                journal,
                NativeSteamCatalog(home),
                "x11",
                LinuxProcessSignals(),
                false,
            )
        val executable =
            launcher(
                home.resolve(".var/app/com.valvesoftware.Steam/.local/share/Steam/steamrt64/steam")
            )
        val process =
            ProcessBuilder(
                    "flatpak",
                    "run",
                    "--unshare=network",
                    "--nosocket=x11",
                    "--nosocket=wayland",
                    "--filesystem=$home:ro",
                    "--command=$executable",
                    "com.valvesoftware.Steam",
                    "60",
                )
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
        try {
            withTimeout(10000) {
                while (LinuxProcesses().matching(setOf(executable)).isEmpty()) {
                    check(process.isAlive) { "Flatpak fixture could not start" }
                    delay(25)
                }
            }
            assertTrue(enforcer.apply(setOf("steam")).available)
            withTimeout(5000) {
                while (LinuxProcesses().matching(setOf(executable)).isNotEmpty()) delay(25)
            }
            assertTrue(enforcer.apply(setOf("steam")).closedNow)
            assertTrue(process.waitFor(5, TimeUnit.SECONDS))
        } finally {
            process.destroyForcibly().waitFor()
            home.toFile().deleteRecursively()
        }
    }

    @Test
    fun absentLauncherIsReportedAsKeptClosed() = runBlocking {
        val home = Files.createTempDirectory("ultima-steam-waiting-")
        try {
            launcher(home.resolve(".local/share/Steam/steamrt64/steam"))
            val journal = FocusProcessJournal(home.resolve("workspace/focus-processes"))
            val enforcer =
                LinuxFocusEnforcer(
                    journal,
                    NativeSteamCatalog(home),
                    "x11",
                    LinuxProcessSignals(),
                    false,
                )
            val status = enforcer.apply(setOf("steam"))
            assertTrue(status.available)
            assertEquals(1, status.keptClosed)
            assertFalse(status.closedNow)
            assertTrue(status.message.startsWith("Steam is not running."))
        } finally {
            home.toFile().deleteRecursively()
        }
    }
}
