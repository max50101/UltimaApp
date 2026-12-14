package app.ultima.desktop

import app.ultima.domain.ServerConnection
import app.ultima.presentation.HostAction
import app.ultima.presentation.LocalServer
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Local operator opt-in, independent of any workspace or remote device. Never run Compose from a workspace. */
internal class LocalDockerServer(
    private val home: Path = Path.of(System.getProperty("user.home")),
    private val run: (List<String>, Path?) -> String = ::docker,
) {
    private val registration = home.resolve(".config/ultima/lan-host")
    private val directoryMode = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))

    private data class Container(val id: String, val running: Boolean, val automatic: Boolean, val health: String, val image: String)

    private fun inspect(service: String, directory: String): Container {
        val format = """{{.Id}}|{{.State.Running}}|{{.HostConfig.RestartPolicy.Name}}|{{with index .State "Health"}}{{.Status}}{{end}}|{{.Image}}|{{index .Config.Labels "com.docker.compose.service"}}|{{index .Config.Labels "com.docker.compose.project.working_dir"}}"""
        val fields = run(listOf("inspect", "--type", "container", "--format", format, "backend-$service-1"), null).trim().split('|')
        check(fields.size == 7 && fields[5] == service && fields[6] == directory)
        check(fields[0].matches(Regex("[a-f0-9]{64}")))
        return Container(fields[0], fields[1] == "true", fields[2] == "unless-stopped", fields[3], fields[4].removePrefix("sha256:").take(12))
    }

    suspend fun manage(connection: ServerConnection, action: HostAction): Pair<LocalServer, String?>? = withContext(Dispatchers.IO) {
        if (!Files.isRegularFile(registration)) return@withContext null
        val lines = Files.readAllLines(registration)
        val pin = connection.certificatePin.replace(":", "").lowercase()
        if (lines.size != 3 || !pin.matches(Regex("[a-f0-9]{64}")) || lines[0] != connection.endpoint || lines[1] != pin)
            return@withContext null
        val directory = lines[2]
        val server = inspect("backend", directory)
        val database = inspect("database", directory)
        fun status(app: Container, db: Container) = LocalServer(
            app.running, if (db.running) db.health.ifEmpty { "running" } else "stopped",
            app.automatic && db.automatic, app.image,
        )
        val message = when (action) {
            HostAction.STATUS -> return@withContext status(server, database) to null
            HostAction.LOGS -> return@withContext status(server, database) to logSummary(server.id)
            HostAction.BACKUP -> {
                check(database.running && database.health == "healthy")
                "Backup saved in " + backup(server, database)
            }
            HostAction.START -> {
                if (!database.running) run(listOf("start", database.id), null)
                if (!server.running) run(listOf("start", server.id), null)
                "Server start requested."
            }
            HostAction.STOP, HostAction.RESTART -> {
                run(listOf(if (action == HostAction.STOP) "stop" else "restart", server.id), null)
                if (action == HostAction.STOP) "Server stopped. PostgreSQL stays running." else "Server restarted."
            }
            HostAction.ENABLE, HostAction.DISABLE -> {
                val policy = if (action == HostAction.ENABLE) "unless-stopped" else "no"
                run(listOf("update", "--restart", policy, database.id, server.id), null)
                "Updated the current containers. Recreating them restores the LAN profile defaults."
            }
        }
        status(inspect("backend", directory), inspect("database", directory)) to message
    }

    private fun logSummary(id: String): String {
        // Only allow known event labels and timestamps through. A log message can contain credentials.
        val lines = run(listOf("logs", "--timestamps", "--tail", "60", id), null)
        return lines.lineSequence().mapNotNull { line ->
            val time = runCatching { Instant.parse(line.substringBefore(' ')) }.getOrNull() ?: return@mapNotNull null
            val event = when {
                "ERROR" in line || "Exception" in line -> "Error"
                "WARN" in line -> "Warning"
                "Responding at" in line -> "Listening"
                "Application started" in line -> "Started"
                "INFO" in line -> "Info"
                else -> return@mapNotNull null
            }
            "$time  $event"
        }.toList().takeLast(10).joinToString("\n").ifEmpty { "No recent log events to show." }
    }

    private fun backup(server: Container, database: Container): Path {
        val root = Files.createDirectories(home.resolve("Ultima-backups"), directoryMode)
        val folder = Files.createTempDirectory(root, ".partial-", directoryMode)
        fun save(name: String, vararg args: String) {
            val file = folder.resolve(name)
            run(args.toList(), file)
            check(Files.size(file) > 0)
        }
        try {
            if (server.running) run(listOf("stop", server.id), null)
            save("ultima.dump", "exec", database.id, "pg_dump", "-U", "ultima", "-Fc", "ultima")
            save("blobs.tar", "cp", "${server.id}:/var/lib/ultima/blobs/.", "-")
            save("tls.tar", "cp", "${server.id}:/run/ultima/tls/.", "-")
        } finally {
            if (server.running) run(listOf("start", server.id), null)
        }
        return Files.move(folder, root.resolve("ultima-${System.currentTimeMillis()}"))
    }
}

private fun docker(args: List<String>, output: Path?): String {
    val builder = ProcessBuilder(listOf("/usr/bin/docker", "--host", "unix:///var/run/docker.sock") + args)
    builder.environment().keys.removeIf { it.startsWith("DOCKER_") }
    if (output != null) builder.redirectOutput(output.toFile())
    if (args.first() == "logs") builder.redirectErrorStream(true) else builder.redirectError(ProcessBuilder.Redirect.DISCARD)
    val process = builder.start()
    try {
        process.outputStream.close()
        val reader = java.util.concurrent.CompletableFuture.supplyAsync {
            process.inputStream.bufferedReader().use { stream ->
                val buffer = CharArray(4096)
                val text = StringBuilder()
                while (true) {
                    val count = stream.read(buffer)
                    if (count < 0) break
                    if (text.length < 65536) text.append(buffer, 0, count)
                }
                text.toString()
            }
        }
        check(process.waitFor(if (output == null) 35L else 600L, TimeUnit.SECONDS) && process.exitValue() == 0)
        return reader.get(5, TimeUnit.SECONDS)
    } finally {
        if (process.isAlive) process.destroyForcibly()
    }
}
