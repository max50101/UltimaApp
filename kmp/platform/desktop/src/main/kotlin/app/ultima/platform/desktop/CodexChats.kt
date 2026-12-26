package app.ultima.platform.desktop

import app.ultima.domain.*
import app.ultima.platform.desktop.CodexAppServer.Companion.invalidReply
import java.io.IOException
import java.nio.file.*
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.serialization.json.*

/** Workspace-local stdio client. No network listener or direct access to Codex's database. */
class CodexChats(
    private val path: String = System.getenv("PATH").orEmpty(),
    private val profile: Path? = System.getenv("CODEX_HOME")?.takeIf { it.isNotBlank() }?.let { Path.of(it) },
) {
    private val codexHome = profile ?: Path.of(System.getProperty("user.home"), ".codex")

    private val reader = CodexReader(::server)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sessions = mutableMapOf<String, CodexConversation>()
    private var closed = false

    internal suspend fun close() = withContext(NonCancellable) {
        val active = synchronized(sessions) {
            closed = true
            sessions.values.map { it.job }
        }
        scope.cancel()
        active.forEach { it.cancel() }
        reader.close()
        active.joinAll()
        scope.coroutineContext.job.join()
    }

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

    /** A shared Codex daemon runs commands with its own environment, possibly another
     * session's Results directory. Only join it when an existing writer may own this chat.
     * Codex keeps empty lock files after exit. Probe flock without changing or deleting them. */
    internal fun resumeCommand(exe: String, id: String, home: Path = codexHome): List<String> {
        require(ProjectRequest.uuid.matches(id))
        val shared = listOf(exe, "resume", id)
        val file = home.resolve("thread-writer-locks/$id.lock")
        if (writerState(file) != Writer.FREE) return shared
        // Older versions have no daemon and reject the flag.
        val help = ProcessBuilder(exe, "resume", "--help").redirectErrorStream(true)
        help.environment()["PATH"] = Path.of(exe).parent.toString() + ":" + path
        val process = try { help.start() } catch (_: IOException) { return shared }
        return try {
            process.outputStream.close()
            if (process.waitFor(2, TimeUnit.SECONDS) && process.exitValue() == 0 &&
                "--no-daemon" in process.inputStream.bufferedReader().use { it.readText() })
                listOf(exe, "--no-daemon", "resume", id)
            else shared
        } finally {
            if (process.isAlive) process.destroyForcibly()
            process.inputStream.close()
        }
    }

    private enum class Writer { FREE, BUSY, UNKNOWN }

    private fun writerState(file: Path): Writer {
        if (Files.notExists(file)) return Writer.FREE
        // Java FileChannel locks use fcntl, which does not see Codex's flock on Linux.
        val probe = """
            import fcntl, os, stat, sys
            fd = os.open(sys.argv[1], os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
            if not stat.S_ISREG(os.fstat(fd).st_mode): sys.exit(1)
            try:
                fcntl.flock(fd, fcntl.LOCK_SH | fcntl.LOCK_NB)
            except BlockingIOError:
                sys.exit(2)
        """.trimIndent()
        val process = try {
            ProcessBuilder("/usr/bin/python3", "-I", "-c", probe, file.toString())
                .redirectError(ProcessBuilder.Redirect.DISCARD).start()
        } catch (_: IOException) { return Writer.UNKNOWN }
        return try {
            if (!process.waitFor(1, TimeUnit.SECONDS)) return Writer.UNKNOWN
            when (process.exitValue()) {
                0 -> Writer.FREE
                2 -> Writer.BUSY
                else -> Writer.UNKNOWN
            }
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }

    private fun server(): ProcessBuilder {
        val exe = executable()
        val builder = ProcessBuilder(exe, "app-server")
            .directory(Path.of(System.getProperty("user.home")).toFile())
        builder.environment()["PATH"] = Path.of(exe).parent.toString() + ":" + path
        profile?.let { builder.environment()["CODEX_HOME"] = it.toString() }
        return builder
    }

    internal suspend fun list(folder: Path, count: Int, match: String? = null): List<ProjectRow> =
        reader.read {
            val rows = mutableListOf<ProjectRow>()
            val seen = mutableSetOf<String>()
            var cursor: String? = null
            do {
                val result = call("thread/list", buildJsonObject {
                    put("cwd", folder.toString())
                    put("archived", false)
                    put("limit", 50)
                    put("sortKey", "updated_at")
                    cursor?.let { put("cursor", it) }
                })
                for (item in result.objects("data")) {
                    val id = item.string("id") ?: continue
                    if (item.string("cwd") != folder.toString() || !ProjectRequest.uuid.matches(id)) continue
                    val title = item.string("name")?.takeIf { it.isNotBlank() } ?: "Chat ${id.take(8)}"
                    rows += ProjectRow(id, cleanLabel(title), item.string("updatedAt")?.toLongOrNull()?.toString().orEmpty())
                    if (id == match || rows.size == count) return@read rows
                }
                cursor = result.string("nextCursor")
            } while (cursor != null && seen.add(cursor))
            rows
        }

    /** Read persisted messages without resuming, subscribing, or claiming the writer lock. */
    internal suspend fun history(folder: Path, id: String, cursor: String?, limit: Int): CodexHistoryPage {
        require(ProjectRequest.uuid.matches(id) && limit in 1..20)
        require(cursor == null || cursor.length in 1..4096)
        return reader.read {
            val status = checkThread(folder, id)
            page(id, status, cursor, limit)
        }
    }

    private suspend fun CodexAppServer.checkThread(folder: Path, id: String): JsonObject? {
        val catalog = call("thread/list", buildJsonObject {
            put("cwd", folder.toString())
            put("archived", false)
            putJsonArray("includedThreadIds") { add(id) }
            put("limit", 1)
        })
        fun matches(thread: JsonObject) = thread.string("id") == id && thread.string("cwd") == folder.toString()
        if (catalog.objects("data").none(::matches)) throw SyncFailure("Chat unavailable in this project.")
        val thread = call("thread/read", buildJsonObject {
            put("threadId", id)
            put("includeTurns", false)
        })["thread"] as? JsonObject ?: invalidReply()
        if (!matches(thread)) throw SyncFailure("Chat unavailable in this project.")
        return thread["status"] as? JsonObject
    }

    private suspend fun CodexAppServer.page(
        id: String, status: JsonObject?, cursor: String?, limit: Int,
    ): CodexHistoryPage {
        val page = call("thread/turns/list", buildJsonObject {
            put("threadId", id)
            put("limit", limit)
            put("sortDirection", "desc")
            put("itemsView", "summary")
            cursor?.let { put("cursor", it) }
        })
        val next = page.string("nextCursor")
        if (next != null && (next == cursor || next.length !in 1..4096)) invalidReply()
        val turns = page.objects("data")
        if (turns.size > limit) invalidReply()
        val history = turns.asReversed().map { turn ->
            CodexTurn(turn.string("id") ?: invalidReply(), turn.objects("items").mapNotNull(::message))
        }
        return CodexHistoryPage(state(status, id), history, next)
    }

    internal suspend fun models(): List<CodexModel> = reader.read {
        val models = mutableListOf<CodexModel>()
        val seen = mutableSetOf<String>()
        var cursor: String? = null
        do {
            val result = call("model/list", buildJsonObject {
                put("includeHidden", false)
                put("limit", 50)
                cursor?.let { put("cursor", it) }
            })
            for (model in result.objects("data")) {
                val name = model.string("model") ?: continue
                val efforts = model.objects("supportedReasoningEfforts").mapNotNull { it.string("reasoningEffort") }
                models += CodexModel(name, model.string("displayName") ?: name, efforts, model.string("defaultReasoningEffort"))
            }
            cursor = result.string("nextCursor")
        } while (cursor != null && seen.add(cursor))
        models
    }

    internal fun active(projectId: String) = synchronized(sessions) {
        sessions.values.filter { it.projectId == projectId }
    }

    internal fun find(key: String) = synchronized(sessions) { sessions.values.find { it.key == key } }

    internal suspend fun openNative(
        projectId: String, thread: String?, output: Path? = null, resolve: () -> Path,
    ): CodexConversation {
        val chat = CodexConversation(projectId, thread, output)
        synchronized(sessions) {
            if (closed) throw SyncFailure("Workspace closed.")
            chat.job = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    runSession(chat, thread, resolve) {}
                    chat.ended(null)
                } catch (error: CancellationException) {
                    chat.ended(null)
                    throw error
                } catch (error: Exception) {
                    chat.ended(if (error is SyncFailure) error.message else "Unable to open Codex.")
                }
            }
            chat.job.start()
        }
        try {
            chat.job.invokeOnCompletion { chat.ready.completeExceptionally(SyncFailure("Chat closed.")) }
            chat.ready.await()
            return chat
        } catch (error: Exception) {
            chat.job.cancel()
            throw error
        }
    }

    /** Scoped subscription used by the local protocol probe. */
    internal fun resumeNative(id: String, resolve: () -> Path): Flow<CodexChatEvent> = channelFlow {
        val chat = CodexConversation("", id)
        chat.job = currentCoroutineContext().job
        runSession(chat, id, resolve) { send(it) }
    }

    private suspend fun runSession(
        chat: CodexConversation, thread: String?, resolve: () -> Path, emit: suspend (CodexChatEvent) -> Unit,
    ) {
        fun register(id: String) = synchronized(sessions) {
            if (closed) throw SyncFailure("Workspace closed.")
            if (id in sessions) throw SyncFailure("Chat already open in Ultima.")
            if (sessions.size >= TERMINAL_SESSION_LIMIT) throw SyncFailure("Close another Codex chat first.")
            sessions[id] = chat
        }
        var known = thread
        if (thread != null) {
            require(ProjectRequest.uuid.matches(thread))
            register(thread)
        }
        try {
            for (attempt in 0..3) {
                try {
                    CodexAppServer.connect(server().apply {
                        environment().keys.removeAll(setOf("ULTIMA_OUTPUT_DIR", "ULTIMA_SESSION_ID", "PANTHEON_TERMINAL_ID"))
                        chat.output?.let { environment()["ULTIMA_OUTPUT_DIR"] = it.toString() }
                    }) {
                        val folder = resolve()
                        val existing = known
                        if (existing != null && state(checkThread(folder, existing), existing) != CodexChatState.NOT_LOADED)
                            throw SyncFailure("Cannot take ownership of this chat. Check open terminals.")
                        val method = if (existing == null) "thread/start" else "thread/resume"
                        val result = call(method, buildJsonObject {
                            put("approvalPolicy", "on-request")
                            put("approvalsReviewer", "user")
                            chat.output?.let { output ->
                                putJsonObject("config") {
                                    putJsonObject("shell_environment_policy") {
                                        putJsonObject("set") { put("ULTIMA_OUTPUT_DIR", output.toString()) }
                                    }
                                    if (existing == null) putJsonObject("sandbox_workspace_write") {
                                        putJsonArray("writable_roots") { add(output.toString()) }
                                    }
                                }
                            }
                            if (existing == null) {
                                put("cwd", folder.toString())
                                put("sandbox", "workspace-write")
                            } else {
                                put("threadId", existing)
                                put("excludeTurns", true)
                            }
                        })
                        val info = result["thread"] as? JsonObject ?: invalidReply()
                        val id = info.string("id") ?: invalidReply()
                        if (!ProjectRequest.uuid.matches(id) || existing != null && id != existing ||
                            info.string("cwd") != folder.toString()) throw SyncFailure("Chat unavailable in this project.")
                        val status = info["status"] as? JsonObject
                        val snapshot = if (existing != null) page(id, status, null, 10) else {
                            register(id)
                            known = id
                            CodexHistoryPage(state(status, id), emptyList(), null)
                        }
                        chat.serve(this, id, snapshot, {
                            if (resolve() != folder) throw SyncFailure("Project folder changed.")
                        }, { state(it, id) }, emit = emit,
                            approvalPolicy = result.string("approvalPolicy") ?: if ("approvalPolicy" in result) "custom" else "on-request",
                            sandbox = (result["sandbox"] as? JsonObject)?.string("type")
                                ?: if (existing == null) "workspaceWrite" else null)
                    }
                    break
                } catch (_: IOException) {
                    currentCoroutineContext().ensureActive()
                    // Never replay thread/start or a turn after losing an acknowledgement.
                    if (known == null || attempt == 3) throw SyncFailure("Codex disconnected. Reopen this chat.")
                    emit(CodexChatEvent.Reconnecting)
                    delay(250L shl attempt)
                }
            }
        } finally {
            synchronized(sessions) { known?.let { sessions.remove(it, chat) } }
        }
    }

    // An independent server can report "interrupted" for a turn still running in the CLI.
    // Treat only the owning server's status as live. A lock alone cannot tell what it is doing.
    private fun state(status: JsonObject?, id: String): CodexChatState = when (status?.string("type")) {
        "notLoaded" -> when (writerState(codexHome.resolve("thread-writer-locks/$id.lock"))) {
            Writer.FREE -> CodexChatState.NOT_LOADED
            Writer.BUSY -> CodexChatState.OPEN_ELSEWHERE
            Writer.UNKNOWN -> CodexChatState.UNKNOWN
        }
        "idle" -> CodexChatState.IDLE
        "systemError" -> CodexChatState.ERROR
        "active" -> when {
            JsonPrimitive("waitingOnApproval") in status.array("activeFlags") -> CodexChatState.WAITING_FOR_APPROVAL
            JsonPrimitive("waitingOnUserInput") in status.array("activeFlags") -> CodexChatState.WAITING_FOR_INPUT
            else -> CodexChatState.RUNNING
        }
        else -> CodexChatState.UNKNOWN
    }

    private fun message(item: JsonObject): CodexMessage? = when (item.string("type")) {
        "agentMessage" -> CodexMessage(CodexRole.ASSISTANT, item.string("text") ?: invalidReply(), 0)
        "userMessage" -> {
            val content = item.objects("content")
            val text = content.filter { it.string("type") == "text" }.joinToString("\n") { it.string("text") ?: invalidReply() }
            val images = content.count { it.string("type") in listOf("image", "localImage") }
            if (text.isEmpty() && images == 0) null else CodexMessage(CodexRole.USER, text, images)
        }
        else -> null
    }

    private fun JsonObject.objects(key: String) = array(key).map { it as? JsonObject ?: invalidReply() }
    private fun JsonObject.array(key: String) = get(key) as? JsonArray ?: invalidReply()
}

internal enum class CodexChatState { NOT_LOADED, OPEN_ELSEWHERE, IDLE, RUNNING, WAITING_FOR_APPROVAL, WAITING_FOR_INPUT, ERROR, UNKNOWN }
internal enum class CodexRole { USER, ASSISTANT }
internal data class CodexMessage(val role: CodexRole, val text: String, val imageCount: Int)
internal data class CodexTurn(val id: String, val messages: List<CodexMessage>)
/** Turns are chronological within a page. Prepend the next page to load older messages. */
internal data class CodexHistoryPage(val state: CodexChatState, val turns: List<CodexTurn>, val olderCursor: String?)

/** A snapshot replaces prior display state, including any pre-disconnect partial text. */
internal sealed interface CodexChatEvent {
    data class Snapshot(val page: CodexHistoryPage) : CodexChatEvent
    data class Status(val state: CodexChatState) : CodexChatEvent
    data class Text(val turnId: String, val itemId: String, val delta: String) : CodexChatEvent
    data object Reconnecting : CodexChatEvent
    data object TurnEnded : CodexChatEvent
}

internal fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull
