package app.ultima.desktop

import app.ultima.domain.ServerConnection
import app.ultima.presentation.HostAction
import java.nio.file.Files
import kotlin.test.*
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class LocalDockerServerTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun onlyRegisteredHostCanOperateAndFailedBackupRestartsServer() = runBlocking<Unit> {
        val home = folder.root.toPath()
        val account = ServerConnection("https://pc:8443", "ab".repeat(32))
        val commands = mutableListOf<String>()
        val docker = LocalDockerServer(home) { args, _ ->
            commands += args.first()
            when (args.first()) {
                "inspect" -> {
                    val service = if (args.last() == "backend-backend-1") "backend" else "database"
                    "${"1".repeat(64)}|true|unless-stopped|${if (service == "database") "healthy" else ""}|sha256:123|$service|/test"
                }
                "logs" -> "2026-01-01T10:00:00Z WARN private-request"
                "exec" -> error("Simulated dump failure")
                else -> ""
            }
        }
        assertNull(docker.manage(account, HostAction.STOP))
        val config = Files.createDirectories(home.resolve(".config/ultima"))
        Files.writeString(config.resolve("lan-host"), "${account.endpoint}\n${account.certificatePin}\n/test\n")
        assertNull(docker.manage(account.copy(certificatePin = "cd".repeat(32)), HostAction.STOP))
        assertNull(docker.manage(account.copy(endpoint = "https://other"), HostAction.STOP))
        assertTrue(commands.isEmpty())
        val result = assertNotNull(docker.manage(account, HostAction.LOGS))
        assertTrue(result.first.autoStart)
        assertEquals("2026-01-01T10:00:00Z  Warning", result.second)
        assertFailsWith<IllegalStateException> { docker.manage(account, HostAction.BACKUP) }
        assertEquals(listOf("stop", "exec", "start"), commands.takeLast(3))
    }
}
