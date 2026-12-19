package app.ultima.platform.desktop

import app.ultima.domain.*
import java.nio.file.*
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

/** A short-lived local stdio client. No network listener or direct access to Codex's database. */
class CodexChats(private val path: String = System.getenv("PATH").orEmpty()) {
    internal fun executable(): String {
        val home = System.getProperty("user.home")
        val dirs = path.split(':') + listOf("$home/.local/bin", "$home/.npm-global/bin", "/opt/homebrew/bin", "/usr/local/bin", "/Applications/Codex.app/Contents/Resources")
        val fromPath = dirs.filter { it.startsWith("/") }.map { Path.of(it, "codex") }
        val nvm = Path.of(home, ".nvm/versions/node")
        val versions = if (Files.isDirectory(nvm)) Files.newDirectoryStream(nvm).use { stream ->
            stream.map { it.resolve("bin/codex") }.sortedDescending()
        } else emptyList()
        return (fromPath + versions).firstOrNull { Files.isRegularFile(it) && Files.isExecutable(it) }?.toString()
            ?: throw SyncFailure("Codex is not installed on this computer.")
    }

    internal suspend fun list(folder: Path, count: Int, match: String? = null): List<ProjectRow> = coroutineScope {
        val exe = executable()
        val builder = ProcessBuilder(exe, "app-server").redirectError(ProcessBuilder.Redirect.DISCARD)
            .directory(Path.of(System.getProperty("user.home")).toFile())
        builder.environment()["PATH"] = Path.of(exe).parent.toString() + ":" + path
        val process = builder.start()
        fun stop() {
            process.descendants().use { children -> children.forEach { it.destroy() } }
            process.destroy()
            if (!process.waitFor(250, TimeUnit.MILLISECONDS)) process.destroyForcibly()
        }
        val watchdog = launch(Dispatchers.IO) { delay(6000); stop() }
        try {
            val input = process.inputStream.bufferedReader(Charsets.UTF_8)
            val output = process.outputStream.bufferedWriter(Charsets.UTF_8)
            var counter = 0
            fun call(method: String, params: JsonObject, notify: Boolean = false): JsonObject {
                val id = ++counter
                val request = buildJsonObject {
                    if (!notify) put("id", id)
                    put("method", method)
                    put("params", params)
                }
                output.write("$request\n")
                output.flush()
                if (notify) return params
                while (true) {
                    val line = input.readLine() ?: throw SyncFailure("Codex did not answer. Check the CLI version.")
                    val reply = Json.parseToJsonElement(line).jsonObject
                    if (reply["id"]?.jsonPrimitive?.intOrNull == id && "method" !in reply)
                        return reply["result"]?.jsonObject ?: throw SyncFailure("Codex could not list chats.")
                }
            }
            call("initialize", buildJsonObject {
                putJsonObject("clientInfo") { put("name", "ultima"); put("version", "1.0") }
            })
            call("initialized", buildJsonObject {}, true)
            val rows = mutableListOf<ProjectRow>()
            var cursor: String? = null
            do {
                val result = call("thread/list", buildJsonObject {
                    put("cwd", folder.toString())
                    put("archived", false)
                    put("limit", 50)
                    put("sortKey", "updated_at")
                    cursor?.let { put("cursor", it) }
                })
                for (value in result.getValue("data").jsonArray) {
                    val item = value.jsonObject
                    fun field(key: String) = item[key]?.jsonPrimitive?.contentOrNull
                    val id = field("id") ?: continue
                    if (field("cwd") != folder.toString() || !ProjectRequest.uuid.matches(id)) continue
                    val title = field("name")?.takeIf { it.isNotBlank() } ?: "Chat ${id.take(8)}"
                    rows += ProjectRow(id, cleanLabel(title), field("updatedAt")?.toLongOrNull()?.toString().orEmpty())
                    if (id == match || rows.size == count) return@coroutineScope rows
                }
                cursor = result["nextCursor"]?.jsonPrimitive?.contentOrNull
            } while (cursor != null)
            rows
        } finally {
            watchdog.cancel()
            stop()
            process.inputStream.close()
            process.outputStream.close()
        }
    }
}
