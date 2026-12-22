package app.ultima.platform.desktop

import app.ultima.domain.TERMINAL_SESSION_LIMIT
import app.ultima.domain.TERMINAL_TITLE_LIMIT
import app.ultima.domain.TerminalHost
import app.ultima.domain.ProjectRequest
import app.ultima.domain.ProjectOp
import app.ultima.domain.ProjectRow
import app.ultima.domain.ProjectPage
import app.ultima.domain.ProjectSession
import app.ultima.domain.SyncFailure
import app.ultima.domain.TerminalIo
import app.ultima.domain.TerminalSession
import com.pty4j.PtyProcess
import com.pty4j.PtyProcessBuilder
import com.pty4j.WinSize
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Runs shell sessions through a PTY. Each session keeps the latest [RING_BYTES] of raw output in
 * memory only, so a widget (and later a remote viewer) attached after the fact can be brought up to
 * date. Nothing is written to disk.
 */
class PtyTerminalHost(
    private val command: List<String> = listOf(shell(), "-i"),
    private val directory: String = System.getProperty("user.home"),
    private val projects: DesktopProjects? = null,
    private val appCommands: (() -> String?)? = null,
) : TerminalHost {
    private val lock = Any()
    private val starting = Mutex()
    private val open = LinkedHashMap<String, Session>()
    private var started = 0
    private val listed = MutableStateFlow(emptyList<TerminalSession>())
    override val sessions: StateFlow<List<TerminalSession>> = listed.asStateFlow()

    private fun announce() {
        listed.value = synchronized(lock) { open.values.map { it.describe() } }
    }

    // A local and a remote start can race for the last slot. Serialize admission through
    // publication without holding the session monitor while the OS opens the PTY.
    override suspend fun start(): String = starting.withLock { startSession() }

    override suspend fun folderFiles(folder: app.ultima.domain.SharedFolder, query: String) = withContext(Dispatchers.IO) {
        checkNotNull(projects).results.browse(folder, query)
    }

    override suspend fun activity(id: String) = withContext(Dispatchers.IO) {
        val session = synchronized(lock) { checkNotNull(open[id]) }
        session.activity(checkNotNull(projects).results)
    }

    override fun projectForSession(id: String): String? = synchronized(lock) { open[id]?.project }

    /** Resolved only for the local CLI. The viewer never supplies a filesystem path. */
    fun resultDirectory(id: String): String? = synchronized(lock) {
        open[id]?.takeIf { it.describe().running }?.outputDirectory
    }

    override suspend fun results(project: Boolean, id: String, query: String): String = withContext(Dispatchers.IO) {
        val registry = checkNotNull(projects)
        if (!project && query == "publish-helper") {
            checkNotNull(resultDirectory(id))
            return@withContext checkNotNull(appCommands?.invoke()).substringAfterLast('/') + " " + id
        }
        if (!project && query.startsWith("preview-")) {
            val session = synchronized(lock) { checkNotNull(open[id]) }
            return@withContext session.pictures.request(query) { token, png ->
                registry.results.savePreview(session.project ?: ProjectRequest.ROOT, id, token, png)
            }
        }
        val owner = if (project) {
            registry.resolve(id)
            id
        } else synchronized(lock) { checkNotNull(open[id]).project ?: ProjectRequest.ROOT }
        registry.results.read(owner, if (project) null else id, query)
    }

    override suspend fun projects(request: ProjectRequest, remote: Boolean, allowed: suspend () -> Boolean): ProjectPage {
        val registry = projects ?: throw SyncFailure("Projects unavailable.")
        require(request.valid())
        if (request.op != ProjectOp.SESSIONS && request.op != ProjectOp.GIT_SESSION)
            return registry.page(request, remote, allowed)
        if (!allowed()) throw SyncFailure("Project access changed.")
        val sessions = synchronized(lock) {
            open.values.filter { it.project == request.id && it.describe().running }
        }
        if (request.op == ProjectOp.SESSIONS) {
            return ProjectPage(sessions.map {
                ProjectRow(it.id, cleanLabel(it.describe().label).take(32),
                    if (it.shell) "shell" else it.chat ?: "new")
            })
        }
        val session = sessions.find { it.id == request.argument.substringBefore(':') && !it.shell }
            ?: throw SyncFailure("This Codex session has ended.")
        val baseline = session.baseline ?: return app.ultima.domain.ProjectGitReport("Changes since launch",
            "No Git snapshot was available when this session started.").page(request.id)
        return withContext(Dispatchers.IO) {
            baseline.compare(registry.git, registry.resolve(request.id), request)
        }
    }

    override suspend fun startProject(request: ProjectRequest, allowed: () -> Boolean): ProjectSession = starting.withLock {
        val launch = projects?.prepare(request, command) ?: throw SyncFailure("Projects unavailable.")
        // Discovery can take seconds. A disconnect or changed policy must cancel the launch.
        if (!allowed()) throw SyncFailure("Project access changed.")
        val chat = launch.chat
        if (chat != null) {
            synchronized(lock) { open.values.find { it.chat == chat && it.describe().running } }?.let {
                return@withLock ProjectSession(it.id, reused = true)
            }
        }
        val baseline = if (request.op == ProjectOp.SHELL) null else withContext(Dispatchers.IO) {
            SessionGitSnapshot.capture(projects.git, launch.path)
        }
        ProjectSession(startSession(launch, allowed, request, baseline))
    }

    private suspend fun startSession(
        launch: DesktopProjects.Launch? = null, allowed: () -> Boolean = { true },
        request: ProjectRequest? = null, baseline: SessionGitSnapshot? = null,
    ): String =
        withContext(Dispatchers.IO) {
            val number =
                synchronized(lock) {
                    check(open.size < TERMINAL_SESSION_LIMIT) { "Terminal limit reached" }
                    ++started
                }
            val id = UUID.randomUUID().toString()
            // An unavailable Results folder must never prevent an ordinary terminal launch.
            val output = try {
                projects?.results?.create(request?.id ?: ProjectRequest.ROOT, id)
            } catch (_: IOException) { null } catch (_: IllegalArgumentException) { null }
            // Codex cannot confirm a new --add-dir before resuming a saved chat.
            // Keep ULTIMA_OUTPUT_DIR available under the resumed session's own permissions.
            val argv = if (output != null && launch != null && request?.op == ProjectOp.NEW) {
                launch.command.take(1) + listOf("--add-dir", output.toString()) + launch.command.drop(1)
            } else launch?.command ?: command
            val bin = if (launch != null && argv != command) java.nio.file.Path.of(argv.first()).parent.toString() + ":" else ""
            val tools = appCommands?.invoke()
            val path = (tools?.let { "$it:" } ?: "") + bin + (System.getenv("PATH") ?: "/usr/bin:/bin")
            check(allowed())
            val process =
                PtyProcessBuilder(argv.toTypedArray())
                    // The launcher may suppress its own colours. The interactive PTY and
                    // remote viewer both support indexed and full RGB escape sequences.
                    .setEnvironment(
                        (System.getenv() - "NO_COLOR" - "ULTIMA_OUTPUT_DIR" - "ULTIMA_SESSION_ID") +
                            mapOf("PATH" to path) +
                            (if (output == null) emptyMap() else mapOf("ULTIMA_OUTPUT_DIR" to output.toString())) +
                            // Advertise the graphics dialect while keeping standard xterm key bindings.
                            mapOf("TERM" to "xterm-256color", "COLORTERM" to "truecolor", "TERM_PROGRAM" to "kitty") +
                            (if (tools == null) emptyMap() else mapOf("ULTIMA_SESSION_ID" to id))
                    )
                    .setDirectory(launch?.path?.toString() ?: directory)
                    .setInitialColumns(80)
                    .setInitialRows(24)
                    .start()
            val session =
                Session(id, "Terminal $number", process, ::announce, launch?.chat, request?.id,
                    request?.op == ProjectOp.SHELL, baseline, output?.toString())
            synchronized(lock) { open[session.id] = session }
            announce()
            session.read()
            session.id
        }

    override suspend fun close(id: String) {
        val session = synchronized(lock) { open.remove(id) } ?: return
        announce()
        withContext(Dispatchers.IO) { session.stop() }
    }

    override suspend fun rename(id: String, title: String?) {
        val session = synchronized(lock) { open[id] } ?: return
        session.named = clean(title.orEmpty())
        announce()
    }

    override fun io(id: String): TerminalIo? = synchronized(lock) { open[id] }

    override suspend fun closeAll() {
        val all =
            synchronized(lock) {
                open.values.toList().also { open.clear() }
            }
        announce()
        withContext(Dispatchers.IO) { all.forEach { it.stop() } }
    }

    private class Session(
        val id: String,
        private val fallback: String,
        private val process: PtyProcess,
        private val changed: () -> Unit,
        val chat: String?,
        val project: String?,
        val shell: Boolean,
        val baseline: SessionGitSnapshot?,
        val outputDirectory: String?,
    ) : TerminalIo {
        private val ring = ByteArray(RING_BYTES)
        private var written = 0L
        private val collectors = mutableSetOf<Channel<ByteArray>>()
        /** Made when a screen copy is first asked for, then fed with everything printed. */
        private var mirror: ScreenMirror? = null
        @Volatile private var cols = 80
        @Volatile private var rows = 24

        /** The user's own name for the session; wins over what the shell sets. */
        @Volatile var named: String? = null
        @Volatile private var fromShell: String? = null
        private val titles = TitleScanner()
        val pictures = TerminalPictures()

        private var screenshots = emptySet<String>()
        private var revision = 0L
        @Synchronized fun activity(results: DesktopResults): Pair<Long, Long> {
            val current = results.screenshots(project ?: ProjectRequest.ROOT, id)
            if (current.any { it !in screenshots }) revision++
            screenshots = current
            return (if (project != null && !shell) titles.turns else 0L) to revision
        }

        fun describe() =
            TerminalSession(id, named ?: fromShell ?: fallback, cols, rows, process.isAlive, named ?: fallback)

        fun read() {
            thread(isDaemon = true, name = "ultima-terminal-$id") {
                val buffer = ByteArray(8192)
                try {
                    while (true) {
                        val count = process.inputStream.read(buffer)
                        if (count < 0) break
                        if (count > 0) {
                            val text = pictures.filter(buffer.copyOf(count))
                            if (text.isNotEmpty()) publish(text)
                        }
                    }
                } catch (_: IOException) {
                    // The PTY closes with its process; the session then reports "not running".
                }
                process.waitFor(2, TimeUnit.SECONDS)
                changed()
            }
        }

        private fun publish(bytes: ByteArray) {
            titles.scan(bytes)?.let {
                val title = clean(it)
                if (title != fromShell) {
                    fromShell = title
                    changed()
                }
            }
            synchronized(ring) {
                for (byte in bytes) ring[(written++ % RING_BYTES).toInt()] = byte
                mirror?.feed(bytes)
                // Unlimited buffers: a slow collector delays itself, never the shell reader.
                collectors.forEach { it.trySend(bytes) }
            }
        }

        override val output: Flow<ByteArray> = replayThenLive(false) { kept() }

        override fun screenThenOutput(maxBytes: Int): Flow<ByteArray> = replayThenLive(true) {
            val screen = mirror ?: ScreenMirror(cols, rows).also {
                it.feed(kept())
                mirror = it
            }
            screen.render(maxBytes)
        }

        private fun kept(): ByteArray {
            val size = minOf(written, RING_BYTES.toLong()).toInt()
            return ByteArray(size) { ring[((written - size + it) % RING_BYTES).toInt()] }
        }

        /** [first] runs under the output lock, together with the registration for live output. */
        private fun replayThenLive(always: Boolean, first: () -> ByteArray): Flow<ByteArray> = flow {
            val live = Channel<ByteArray>(Channel.UNLIMITED)
            // Replay and registration share the lock, so no byte is lost or delivered twice.
            val kept =
                synchronized(ring) {
                    collectors += live
                    first()
                }
            try {
                if (always || kept.isNotEmpty()) emit(kept)
                for (bytes in live) emit(bytes)
            } finally {
                synchronized(ring) { collectors -= live }
            }
        }

        override fun input(bytes: ByteArray) {
            try {
                process.outputStream.write(bytes)
                process.outputStream.flush()
            } catch (_: IOException) {
                // Typing into a shell that has just exited is not an error worth surfacing.
            }
        }

        override fun resize(cols: Int, rows: Int) {
            if (cols <= 0 || rows <= 0 || !process.isAlive) return
            if (cols == this.cols && rows == this.rows) return
            this.cols = cols
            this.rows = rows
            synchronized(ring) { mirror?.resize(cols, rows) }
            changed()
            try {
                process.winSize = WinSize(cols, rows)
            } catch (_: IOException) {
                // Lost the race with the shell exiting.
            }
        }

        fun stop() {
            process.destroy()
            if (!process.waitFor(2, TimeUnit.SECONDS)) process.destroyForcibly()
        }
    }

    /**
     * Finds the window title a shell or program sets (OSC 0 or 2, ended by BEL or ESC backslash)
     * in raw output, also when the sequence is split between two chunks. Only the reader thread
     * of one session uses an instance.
     */
    internal class TitleScanner {
        @Volatile var turns = 0L
            private set
        private var state = 0
        private var code = 0
        private val text = java.io.ByteArrayOutputStream()

        /** The last complete title in [bytes], or null when there is none. */
        fun scan(bytes: ByteArray): String? {
            var found: String? = null
            for (byte in bytes) {
                val value = byte.toInt() and 0xff
                when (state) {
                    0 -> if (value == 0x1b) state = 1
                    1 -> {
                        state = if (value == ']'.code) 2 else if (value == 0x1b) 1 else 0
                        code = 0
                    }
                    2 ->
                        when {
                            value in '0'.code..'9'.code && code < 1000 -> code = code * 10 + (value - '0'.code)
                            value == ';'.code && code == 9 -> state = 4
                            value == ';'.code && (code == 0 || code == 2) -> {
                                text.reset()
                                state = 3
                            }
                            else -> state = if (value == 0x1b) 1 else 0
                        }
                    // OSC 9 is enabled by DesktopProjects for Codex turns. Ignore the payload.
                    4 -> when (value) {
                        7 -> { turns++; state = 0 }
                        27 -> state = 5
                    }
                    5 -> {
                        if (value == '\\'.code) turns++
                        state = if (value == ']'.code) 2 else 0
                        code = 0
                    }
                    else ->
                        when {
                            value == 0x07 || value == 0x1b -> {
                                found = text.toString(Charsets.UTF_8)
                                state = if (value == 0x1b) 1 else 0
                            }
                            text.size() >= MAX_TITLE_BYTES -> state = 0
                            else -> text.write(value)
                        }
                }
            }
            return found
        }
    }

    private companion object {
        const val RING_BYTES = 256 * 1024
        const val MAX_TITLE_BYTES = 1024

        /** A title fit for a tab: no control characters, trimmed, bounded; null when empty. */
        fun clean(title: String): String? =
            title.filterNot { it.isISOControl() }.trim().take(TERMINAL_TITLE_LIMIT).ifEmpty { null }

        fun shell(): String =
            System.getenv("SHELL")?.takeIf { java.io.File(it).canExecute() } ?: "/bin/bash"
    }
}
