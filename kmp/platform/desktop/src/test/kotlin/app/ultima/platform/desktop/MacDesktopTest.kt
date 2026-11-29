package app.ultima.platform.desktop

import app.ultima.domain.Reminder
import app.ultima.domain.ReminderStatus
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.*
import kotlinx.coroutines.runBlocking

/**
 * What the macOS notification and login start-up adapters hand to the system (ADR-038). A script
 * stands in for `osascript`; nothing here proves what macOS itself shows or starts.
 */
class MacDesktopTest {
    private val directory: Path = Files.createTempDirectory("ultima mac desktop ")

    @AfterTest fun remove() {
        directory.toFile().deleteRecursively()
    }

    private fun tool(body: String): Path =
        directory.resolve("osascript").also {
            it.writeText("#!/bin/sh\n$body\n")
            Files.setPosixFilePermissions(it, PosixFilePermissions.fromString("rwx------"))
        }

    private fun reminder(title: String) =
        Reminder("id", "task", title, 0, "2026-11-29 09:00", "Europe/Kyiv", "occurrence",
            ReminderStatus.DISPATCHING, 1, 1)

    @Test fun aReminderIsHandedOverAsArgumentsAndNeverAsScriptText() = runBlocking<Unit> {
        // One argument per line, so the test sees exactly where each one starts and ends.
        val tool = tool("for a in \"\$@\"; do printf '%s\\n' \"\$a\"; done > \"\$(dirname \"\$0\")/arguments\"")
        val title = "-e \"quit\" & display dialog \\\"x\\\""
        val notifications = MacNotifications(tool)
        assertTrue(notifications.availability().available)
        assertTrue(notifications.submit(reminder(title)).accepted)

        val arguments = directory.resolve("arguments").readText().trimEnd('\n').lines()
        // Three fixed script lines, then the time line, then the title, whole and last.
        assertEquals(8, arguments.size)
        assertEquals(listOf("-e", "-e", "-e"), listOf(arguments[0], arguments[2], arguments[4]))
        assertFalse(arguments.take(6).any { "quit" in it || "dialog" in it })
        // The first argument after the script never starts with a dash, so the tool reads no
        // option after it and a title that looks like one stays a title.
        assertEquals("Task reminder · 2026-11-29 09:00 (Europe/Kyiv)", arguments[6])
        assertEquals(title, arguments[7])
    }

    @Test fun aRefusingHangingOrMissingToolIsReportedAsNotSubmitted() = runBlocking<Unit> {
        assertFalse(MacNotifications(tool("exit 1")).submit(reminder("Task")).accepted)
        assertFalse(MacNotifications(tool("exec sleep 30")).submit(reminder("Task")).accepted)

        val absent = MacNotifications(directory.resolve("absent"))
        assertFalse(absent.availability().available)
        assertFalse(absent.submit(reminder("Task")).accepted)
    }

    @Test fun theLaunchAgentIsWrittenAndRemovedOnlyOnRequestAndRunsTheLauncher() {
        // The folder name holds spaces and characters the file format reserves.
        val bundle = Files.createDirectories(directory.resolve("Tools & <apps>/ultima-mac"))
        val launcher = Files.createFile(bundle.resolve("ultima.command"))
        check(launcher.toFile().setExecutable(true))
        val agents = directory.resolve("Library/LaunchAgents")
        val startup = MacLoginStartup(directory, launcher)
        assertTrue(startup.state().available)
        assertFalse(startup.state().enabled)
        assertFalse(Files.exists(agents))

        assertTrue(startup.set(true).enabled)
        val entry = agents.resolve("app.ultima.desktop.plist").readText()
        val escaped = launcher.toString().replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        assertTrue("<array><string>$escaped</string></array>" in entry, entry)
        assertTrue("<key>RunAtLoad</key><true/>" in entry)
        assertTrue("<key>Label</key><string>app.ultima.desktop</string>" in entry)
        assertFalse("KeepAlive" in entry)
        // The file is well-formed and gives the path back unchanged.
        val parsed =
            javax.xml.parsers.DocumentBuilderFactory.newInstance()
                .apply { setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
                .newDocumentBuilder()
                .parse(entry.byteInputStream())
        assertEquals(
            launcher.toString(),
            parsed.getElementsByTagName("array").item(0).textContent,
        )

        assertEquals(
            "rw-r--r--",
            PosixFilePermissions.toString(
                Files.getPosixFilePermissions(agents.resolve("app.ultima.desktop.plist"))
            ),
        )

        // Another copy of Ultima does not count this file as its own, and takes it over on request.
        val copy = Files.createDirectories(directory.resolve("copy")).resolve("ultima.command")
        check(Files.createFile(copy).toFile().setExecutable(true))
        val other = MacLoginStartup(directory, copy)
        assertFalse(other.state().enabled)
        assertTrue("another copy" in other.state().message)
        assertTrue(other.set(true).enabled)
        assertFalse(startup.state().enabled)

        assertFalse(startup.set(false).enabled)
        assertFalse(Files.exists(agents.resolve("app.ultima.desktop.plist")))
    }

    @Test fun openAtLoginIsUnavailableWithoutALauncherThatCanRun() {
        val notExecutable = Files.createFile(directory.resolve("ultima.command"))
        // macOS would refuse to start a launcher in these folders at login, without a word.
        val guarded =
            Files.createDirectories(directory.resolve("Downloads/ultima-mac")).resolve("ultima.command")
        check(Files.createFile(guarded).toFile().setExecutable(true))
        for (launcher in listOf(null, notExecutable, directory.resolve("missing"), guarded)) {
            val startup = MacLoginStartup(directory, launcher)
            assertFalse(startup.state().available)
            assertFailsWith<IllegalStateException> { startup.set(true) }
            assertFalse(Files.exists(directory.resolve("Library")))
        }
        assertTrue("outside Downloads" in MacLoginStartup(directory, guarded).state().message)
    }
}
