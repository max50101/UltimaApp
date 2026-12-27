package app.ultima.platform.desktop

import app.ultima.domain.*
import java.nio.file.*
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

/** Only this workspace knows the mapping from a project UUID to a canonical local path. */
class DesktopProjects(
    workspace: Path,
    private val home: Path = Path.of(System.getProperty("user.home")),
    private val codex: CodexChats = CodexChats(),
    androidHost: AdbScreenHost? = null,
) {
    internal val results = DesktopResults(workspace)
    internal val git = ProjectGit()
    internal val android = AndroidProjects(workspace, androidHost, results, ::resolve)
    private val index = workspace.resolve("projects.json")
    private val entries by lazy {
        if (Files.notExists(index)) linkedMapOf() else
            Json.parseToJsonElement(Files.readString(index)).jsonObject.entries.associateTo(linkedMapOf()) {
                require(ProjectRequest.uuid.matches(it.key))
                it.key to Path.of(it.value.jsonPrimitive.content)
            }
    }

    private fun save() {
        val temp = Files.createTempFile(index.parent, "projects-", ".tmp",
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        try {
            Files.writeString(temp, buildJsonObject { entries.forEach { (id, path) -> put(id, path.toString()) } }.toString())
            Files.move(temp, index, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    private fun folder(request: ProjectRequest, remote: Boolean): Path {
        val input = Path.of(request.argument)
        val create = request.op == ProjectOp.CREATE
        if (!remote && input.isAbsolute) {
            if (create) Files.createDirectory(input)
            return input.toRealPath()
        }
        // Remote registration can only address one visible child of the host's Projects folder.
        if (input.isAbsolute || input.nameCount != 1 || request.argument.startsWith(".") ||
            input.toString() != request.argument) throw SyncFailure("Use a folder name under ~/Projects.")
        val root = home.toRealPath().resolve("Projects")
        if (create && Files.notExists(root)) Files.createDirectory(root)
        val path = root.resolve(input)
        require(root.toRealPath() == root && !Files.isSymbolicLink(path))
        if (create) Files.createDirectory(path)
        require(path.toRealPath() == path)
        return path
    }

    private fun row(id: String, path: Path): ProjectRow {
        if (!Files.isDirectory(path) || path.toRealPath() != path)
            return ProjectRow(id, cleanLabel(path.fileName.toString()), "Folder missing")
        val branch = runCatching {
            val head = path.resolve(".git/HEAD")
            require(!Files.isSymbolicLink(path.resolve(".git")) && Files.isRegularFile(head, LinkOption.NOFOLLOW_LINKS))
            val ref = Files.newInputStream(head).use { it.readNBytes(256).decodeToString().trim() }
            if (ref.startsWith("ref: refs/heads/")) ref.removePrefix("ref: refs/heads/") else "Git"
        }.getOrNull()
        return ProjectRow(id, cleanLabel(path.fileName.toString()), cleanLabel(branch ?: "Folder"))
    }

    @Synchronized private fun register(request: ProjectRequest, remote: Boolean): ProjectRow {
        val projects = entries
        val path = folder(request, remote)
        require(path.parent != null && Files.isDirectory(path) && path.fileName.toString().isNotBlank())
        projects.entries.find { it.value == path }?.let { return row(it.key, path) }
        val id = UUID.randomUUID().toString()
        projects[id] = path
        try { save() } catch (e: Exception) { projects.remove(id); throw e }
        return row(id, path)
    }

    @Synchronized internal fun resolve(id: String): Path {
        val path = entries[id] ?: throw SyncFailure("Project unavailable. Refresh Projects.")
        if (!Files.isDirectory(path) || path.toRealPath() != path) throw SyncFailure("Project folder moved or missing.")
        return path
    }

    @Synchronized private fun snapshot() = entries.toList()

    @Synchronized internal fun sidebarProject(id: String): ProjectRow? =
        entries[id]?.fileName?.let { ProjectRow(id, cleanLabel(it.toString()), "") }

    /** As in the standalone publisher, a nested registration takes precedence. */
    internal fun projectAt(directory: Path): String? {
        val path = directory.toRealPath()
        val entry = snapshot().filter { (id, folder) ->
            id != ProjectRequest.ROOT && folder.parent != null && path.startsWith(folder)
        }.maxByOrNull { it.second.nameCount } ?: return null
        return entry.first.takeIf { entry.second.toRealPath() == entry.second }
    }

    internal suspend fun close() {
        android.close()
        codex.close()
    }

    internal suspend fun codexLimits() = codex.limits()
    internal suspend fun codexModels() = codex.models()

    internal suspend fun openNativeChat(projectId: String, threadId: String? = null) =
        codex.openNative(projectId, threadId) { resolve(projectId) }

    internal fun activity() = codex.activity()

    private val opening = Mutex()

    internal suspend fun exchange(key: String, grant: String, query: String, viewer: String = grant,
        queuedAllowed: (suspend () -> Boolean)? = null, allowed: suspend () -> Boolean) =
        withContext(Dispatchers.IO) {
            val chat = codex.find(key) ?: throw SyncFailure("Chat closed. Reopen it from Projects.")
            chat.exchange.request(this@DesktopProjects, grant, query, viewer, queuedAllowed, allowed)
        }

    private suspend fun attach(request: ProjectRequest, allowed: suspend () -> Boolean) = opening.withLock {
        val project = request.id
        val folder = resolve(project)
        if (!allowed()) throw SyncFailure("Access changed.")
        val current = codex.active(project).find { it.state.value.threadId == request.argument }
        val thread = request.argument.ifEmpty { null }
        if (current == null) {
            codex.makeRoom(folder, thread, allowed)
            if (!allowed()) throw SyncFailure("Access changed.")
        }
        val chat = current ?: codex.openNative(project, thread,
            results.create(project, UUID.randomUUID().toString())) { resolve(project) }
        if (!allowed()) {
            if (current == null) chat.close()
            throw SyncFailure("Access changed.")
        }
        current?.exchange?.viewed()
        ProjectRow(chat.key, checkNotNull(chat.state.value.threadId), "")
    }

    internal fun activeNativeChats(projectId: String) = codex.active(projectId)

    internal fun resumeNativeChat(projectId: String, threadId: String) =
        codex.resumeNative(threadId) { resolve(projectId) }

    internal suspend fun chatHistory(
        projectId: String, threadId: String, cursor: String? = null, limit: Int = 10,
    ): CodexHistoryPage = withContext(Dispatchers.IO) {
        codex.history(resolve(projectId), threadId, cursor, limit)
    }

    suspend fun page(request: ProjectRequest, remote: Boolean, allowed: suspend () -> Boolean = { true }): ProjectPage = withContext(Dispatchers.IO) {
        require(request.valid())
        if (request.op.git) return@withContext git.run(request, resolve(request.id), allowed)
        var moreFolders = false
        val rows = when (request.op) {
            ProjectOp.CREATE, ProjectOp.IMPORT -> listOf(register(request, remote))
            ProjectOp.LIST -> {
                val remaining = snapshot().drop(request.offset)
                // Only the remote catalog needs to fit the encrypted exchange frame.
                if (!remote) return@withContext ProjectPage(remaining.map { (id, path) -> row(id, path) })
                moreFolders = remaining.size > 16
                remaining.take(16).map { (id, path) -> row(id, path) }
            }
            ProjectOp.CODEX -> listOf(attach(request, allowed))
            ProjectOp.CHATS -> {
                val active = codex.active(request.id).mapNotNull { chat ->
                    val view = chat.state.value
                    val title = view.turns.flatMap { it.messages }.firstOrNull { it.role == CodexRole.USER }
                        ?.text?.take(64)?.filterNot { it.isISOControl() || it.category == CharCategory.FORMAT }
                    view.threadId?.let { ProjectRow(it, title?.takeIf(String::isNotBlank) ?: "New chat", "") }
                }
                val saved = try { codex.list(resolve(request.id), request.offset + 16) }
                catch (e: SyncFailure) { if (active.isEmpty()) throw e else emptyList() }
                (active + saved).distinctBy { it.id }.drop(request.offset)
            }
            else -> throw SyncFailure("Invalid project operation.")
        }
        val page = mutableListOf<ProjectRow>()
        for (next in rows) {
            if (ProjectPage(page + next).encode().encodeToByteArray().size > 1480) break
            page.add(next)
        }
        ProjectPage(page, moreFolders || rows.size > page.size)
    }

    internal data class Launch(val path: Path, val command: List<String>, val chat: String?)

    internal suspend fun prepare(request: ProjectRequest, shell: List<String>): Launch = withContext(Dispatchers.IO) {
        require(request.valid() && request.launch)
        val path = resolve(request.id)
        if (request.op == ProjectOp.SHELL) return@withContext Launch(path, shell, null)
        val executable = codex.executable()
        val chat = when (request.op) {
            ProjectOp.NEW -> null
            ProjectOp.LATEST -> codex.list(path, 1).firstOrNull()?.id ?: throw SyncFailure("No saved chats in this project.")
            else -> codex.list(path, 10016, request.argument).find { it.id == request.argument }?.id
                ?: throw SyncFailure("Chat unavailable in this project.")
        }
        if (chat != null) return@withContext Launch(resolve(request.id), codex.resumeCommand(executable, chat), chat)
        // Scope notifications to new chats. Leave config.toml and external notify hooks alone.
        val args = listOf(
            executable,
            "-c", """tui.notifications=["agent-turn-complete"]""",
            "-c", "tui.notification_method=\"osc9\"",
            "-c", "tui.notification_condition=\"always\"",
        )
        Launch(resolve(request.id), args, null)
    }
}

internal fun cleanLabel(text: String) = text.map {
    if (it.isISOControl() || it.category == CharCategory.FORMAT || it == '\u2028' || it == '\u2029') ' ' else it
}.joinToString("").trim().take(80).ifBlank { "Untitled" }
