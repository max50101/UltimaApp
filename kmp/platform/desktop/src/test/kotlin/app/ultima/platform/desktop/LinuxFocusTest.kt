package app.ultima.platform.desktop

import app.ultima.domain.FocusFailure
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlin.test.*
import kotlinx.coroutines.*

class LinuxFocusTest {
    @Test
    fun dailyReleaseHandlesDstAndMidnightInThePolicyZone() {
        val calendar = DesktopFocusCalendar()
        fun at(value: String) = Instant.parse(value).toEpochMilli()
        val gap = calendar.day(at("2027-03-28T00:00:00Z"), "02:30", "Europe/Berlin")
        assertEquals(at("2027-03-28T01:00:00Z"), gap.releaseAt)
        assertNotNull(gap.notice)
        val overlap = calendar.day(at("2027-10-31T00:00:00Z"), "02:30", "Europe/Berlin")
        assertEquals(at("2027-10-31T00:30:00Z"), overlap.releaseAt)
        assertEquals(
            "2027-01-02",
            calendar.day(at("2027-01-01T21:00:00Z"), "20:00", "Europe/Moscow").key,
        )
        assertFailsWith<FocusFailure> { calendar.day(0, "25:00", "UTC") }
    }

    /** [ignoreTerm] starts the fixture with SIGTERM ignored, which survives exec. */
    private suspend fun fixture(
        ignoreTerm: Boolean = false,
        block: suspend (Path, Process, FocusProcessJournal, LinuxProcessSignals) -> Unit,
    ) {
        val directory = Files.createTempDirectory("ultima-focus-test-")
        val executable = directory.resolve("focus-fixture")
        Files.copy(Path.of("/usr/bin/sleep"), executable)
        check(executable.toFile().setExecutable(true))
        val process =
            if (ignoreTerm)
                ProcessBuilder("/bin/sh", "-c", "trap '' TERM; exec \"$1\" 120", "sh", "$executable")
                    .start()
            else ProcessBuilder(executable.toString(), "120").start()
        val signals = LinuxProcessSignals()
        val journal = FocusProcessJournal(directory.resolve("leases"))
        try {
            withTimeout(3000) {
                while (LinuxProcesses().matching(setOf(executable)).isEmpty()) delay(10)
            }
            block(executable, process, journal, signals)
        } finally {
            process.destroyForcibly().waitFor()
            directory.toFile().deleteRecursively()
        }
    }

    private fun exited(process: Process) = process.waitFor(3, TimeUnit.SECONDS)

    private suspend fun waitStopped(pid: Long, stopped: Boolean) =
        withTimeout(3000) {
            while (LinuxProcesses().read(pid)?.stopped != stopped) delay(10)
        }

    @Test
    fun closesTheExactFixtureOnceAndClosesItAgainWhenRestarted() = runBlocking {
        fixture { executable, process, journal, signals ->
            assertTrue(signals.available())
            val enforcer =
                LinuxFocusEnforcer(journal, mapOf("steam" to executable), "x11", signals, false)
            assertTrue(enforcer.capability().available)
            val first = enforcer.apply(setOf("steam"))
            assertTrue(first.available)
            assertEquals(0, first.keptClosed)
            assertFalse(first.closedNow)
            assertTrue(exited(process))
            // Steam swaps its launcher process while starting: still one close, reported when gone.
            val replacement = ProcessBuilder(executable.toString(), "120").start()
            try {
                withTimeout(3000) {
                    while (LinuxProcesses().matching(setOf(executable)).isEmpty()) delay(10)
                }
                assertFalse(enforcer.apply(setOf("steam")).closedNow)
                assertTrue(exited(replacement))
            } finally {
                replacement.destroyForcibly().waitFor()
            }
            val closed = enforcer.apply(setOf("steam"))
            assertEquals(1, closed.keptClosed)
            assertTrue(closed.closedNow)
            assertFalse(enforcer.apply(setOf("steam")).closedNow)
            val restarted = ProcessBuilder(executable.toString(), "120").start()
            try {
                withTimeout(3000) {
                    while (LinuxProcesses().matching(setOf(executable)).isEmpty()) delay(10)
                }
                enforcer.apply(setOf("steam"))
                assertTrue(exited(restarted))
                assertTrue(enforcer.apply(setOf("steam")).closedNow)
            } finally {
                restarted.destroyForcibly().waitFor()
            }
            assertTrue(journal.read().isEmpty())
        }
    }

    @Test
    fun forcesOnlyAfterTheBoundedWaitAndReleaseStopsClosing() = runBlocking {
        fixture(ignoreTerm = true) { executable, process, journal, signals ->
            var time = 0L
            val enforcer =
                LinuxFocusEnforcer(
                    journal,
                    FocusApplicationCatalog { mapOf("steam" to setOf(executable)) },
                    "x11",
                    signals,
                    false,
                    now = { time },
                )
            enforcer.apply(setOf("steam"))
            time = 9_000_000_000L
            enforcer.apply(setOf("steam"))
            assertFalse(process.waitFor(300, TimeUnit.MILLISECONDS))
            // Release forgets the pending close, so the next block starts with a new request.
            enforcer.release()
            time = 20_000_000_000L
            enforcer.apply(setOf("steam"))
            assertFalse(process.waitFor(300, TimeUnit.MILLISECONDS))
            time = 30_000_000_000L
            assertFalse(enforcer.apply(setOf("steam")).closedNow)
            assertTrue(exited(process))
            assertTrue(enforcer.apply(setOf("steam")).closedNow)
        }
    }

    @Test
    fun staleIdentityIsNeverSignalled() = runBlocking {
        fixture { _, process, _, signals ->
            val identity = requireNotNull(LinuxProcesses().read(process.pid())).identity
            for (signal in FocusSignal.entries) assertEquals(
                SignalResult.GONE,
                signals.send(identity.copy(start = "0"), signal),
            )
            assertFalse(process.waitFor(300, TimeUnit.MILLISECONDS))
        }
    }

    @Test
    fun legacyJournalResumesAProcessPausedByAnOlderBuildWithoutClosingIt() = runBlocking {
        fixture { _, process, journal, signals ->
            val identity = requireNotNull(LinuxProcesses().read(process.pid())).identity
            assertEquals(0, ProcessBuilder("kill", "-STOP", "${process.pid()}").start().waitFor())
            waitStopped(process.pid(), true)
            journal.write(listOf(identity))
            LinuxFocusEnforcer(journal, emptyMap(), "x11", signals, false).release()
            waitStopped(process.pid(), false)
            assertTrue(journal.read().isEmpty())
            assertTrue(process.isAlive)
        }
    }

    @Test
    fun unsupportedSessionAndPermissionLossNeverReportProtection() = runBlocking {
        fixture { executable, process, journal, _ ->
            val denied =
                object : ProcessSignals {
                    override fun available() = true

                    override fun send(process: ProcessIdentity, signal: FocusSignal) =
                        SignalResult.DENIED
                }
            assertFalse(
                LinuxFocusEnforcer(journal, mapOf("steam" to executable), "wayland", denied, false)
                    .capability()
                    .available
            )
            val enforcer =
                LinuxFocusEnforcer(journal, mapOf("steam" to executable), "x11", denied, false)
            val status = enforcer.apply(setOf("steam"))
            assertFalse(status.available || status.closedNow)
            // A legacy pause that cannot be resumed stays journaled for a later retry.
            journal.write(listOf(requireNotNull(LinuxProcesses().read(process.pid())).identity))
            assertFailsWith<FocusFailure> { enforcer.release() }
            assertTrue(journal.read().isNotEmpty())
        }
    }

    @Test
    fun explicitRetryDiscoversNewTargetsAndTimedProbeDetectsTheirRemoval() = runBlocking {
        fixture { executable, process, journal, signals ->
            var current = emptyMap<String, Set<Path>>()
            var time = 0L
            val enforcer =
                LinuxFocusEnforcer(
                    journal,
                    FocusApplicationCatalog { current },
                    "x11",
                    signals,
                    false,
                    now = { time },
                )
            assertFalse(enforcer.capability().available)
            current = mapOf("steam" to setOf(executable))
            assertFalse(enforcer.capability().available)
            assertTrue(enforcer.refreshCapability().available)
            current = emptyMap()
            time = 6_000_000_000L
            assertFalse(enforcer.apply(setOf("steam")).available)
            assertFalse(process.waitFor(300, TimeUnit.MILLISECONDS))
        }
    }

    @Test
    fun catalogCannotAliasSteamToAnUnrelatedSystemExecutable() {
        val directory = Files.createTempDirectory("ultima-steam-catalog-")
        try {
            val candidate = directory.resolve(".local/share/Steam/ubuntu12_32/steam")
            Files.createDirectories(candidate.parent)
            Files.createSymbolicLink(candidate, Path.of("/usr/bin/sleep"))
            assertTrue(NativeSteamCatalog(directory).applications().isEmpty())
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun unavailableConfigurationsNeverCloseEvenAnExactMatchingProcess() = runBlocking {
        fixture { executable, process, journal, signals ->
            for ((session, sandbox, dependencies) in
                listOf(
                    Triple("wayland", false, true),
                    Triple("", false, true),
                    Triple("x11", true, true),
                    Triple("x11", false, false),
                )) {
                var sends = 0
                val probe =
                    object : ProcessSignals {
                        override fun available() = dependencies

                        override fun send(
                            process: ProcessIdentity,
                            signal: FocusSignal,
                        ): SignalResult {
                            sends++
                            return signals.send(process, signal)
                        }
                    }
                val enforcer =
                    LinuxFocusEnforcer(
                        journal,
                        mapOf("steam" to executable),
                        session,
                        probe,
                        sandbox,
                    )
                assertFalse(enforcer.capability().available)
                assertFalse(enforcer.apply(setOf("steam")).available)
                assertFalse(enforcer.gameRunning(setOf("steam")))
                assertEquals(0, sends)
            }
            assertFalse(process.waitFor(300, TimeUnit.MILLISECONDS))
        }
    }

    @Test
    fun unreadableProcAndUnknownApplicationCannotReachSignalOperations() = runBlocking {
        fixture { executable, process, journal, signals ->
            val unreadable =
                object : FocusProcessAccess {
                    override fun available() = false

                    override fun read(pid: Long): ObservedProcess? =
                        error("Unavailable proc must not be read")

                    override fun matching(executables: Set<Path>): List<ObservedProcess> =
                        error("Unavailable proc must not be scanned")
                }
            val enforcer =
                LinuxFocusEnforcer(
                    journal,
                    FocusApplicationCatalog { mapOf("steam" to setOf(executable)) },
                    "x11",
                    signals,
                    false,
                    processes = unreadable,
                )
            assertFalse(enforcer.apply(setOf("steam")).available)
            val available =
                LinuxFocusEnforcer(journal, mapOf("steam" to executable), "x11", signals, false)
            assertFalse(available.apply(setOf("system-settings")).available)
            assertFalse(process.waitFor(300, TimeUnit.MILLISECONDS))
        }
    }
}
