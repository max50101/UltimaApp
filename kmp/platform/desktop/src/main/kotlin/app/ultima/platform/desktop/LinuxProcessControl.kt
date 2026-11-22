package app.ultima.platform.desktop

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

internal data class ProcessIdentity(
    val pid: Long,
    val start: String,
    val executable: Path,
    val boot: String,
)

internal data class ObservedProcess(val identity: ProcessIdentity, val stopped: Boolean)

internal enum class SignalResult {
    SENT,
    GONE,
    DENIED,
}

/** TERM asks an application to exit, KILL forces it; CONT only resumes legacy pauses. */
internal enum class FocusSignal {
    TERM,
    KILL,
    CONT,
}

internal interface ProcessSignals {
    fun available(): Boolean

    fun send(process: ProcessIdentity, signal: FocusSignal): SignalResult
}

/** Uses pidfds for every signal, avoiding numeric-PID reuse between validation and signalling. */
internal class LinuxProcessSignals(private val python: Path = Path.of("/usr/bin/python3")) :
    ProcessSignals {
    private val script by lazy {
        requireNotNull(javaClass.getResourceAsStream("focus_signal.py")).bufferedReader().use {
            it.readText()
        }
    }

    override fun available(): Boolean =
        run(
            listOf(
                "-c",
                "import os,signal; p=os.pidfd_open(os.getpid()); os.close(p); assert hasattr(signal,'pidfd_send_signal')",
            )
        ) == 0

    override fun send(process: ProcessIdentity, signal: FocusSignal): SignalResult =
        when (
            run(
                listOf(
                    "-c",
                    script,
                    signal.name,
                    process.pid.toString(),
                    process.start,
                    process.executable.toString(),
                    process.boot,
                )
            )
        ) {
            0 -> SignalResult.SENT
            2 -> SignalResult.GONE
            else -> SignalResult.DENIED
        }

    private fun run(arguments: List<String>): Int {
        if (!Files.isExecutable(python)) return -1
        val process =
            try {
                ProcessBuilder(listOf(python.toString()) + arguments)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start()
            } catch (_: java.io.IOException) {
                return -1
            } catch (_: SecurityException) {
                return -1
            }
        if (!process.waitFor(3, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            process.waitFor()
            return -1
        }
        return process.exitValue()
    }
}

internal interface FocusProcessAccess {
    fun available(): Boolean

    fun read(pid: Long): ObservedProcess?

    fun matching(executables: Set<Path>): List<ObservedProcess>
}

internal class LinuxProcesses : FocusProcessAccess {
    private val proc = Path.of("/proc")
    private val uid by lazy {
        Files.readString(proc.resolve("self/status"))
            .lineSequence()
            .first { it.startsWith("Uid:") }
            .split(Regex("\\s+"))[1]
    }

    override fun available(): Boolean =
        try {
            uid
            Files.readString(proc.resolve("sys/kernel/random/boot_id"))
            Files.list(proc).use { it.findFirst() }
            true
        } catch (_: java.io.IOException) {
            false
        } catch (_: SecurityException) {
            false
        }

    override fun read(pid: Long): ObservedProcess? =
        try {
            val directory = proc.resolve(pid.toString())
            val owner =
                Files.readString(directory.resolve("status"))
                    .lineSequence()
                    .first { it.startsWith("Uid:") }
                    .split(Regex("\\s+"))[1]
            if (pid <= 1 || pid == ProcessHandle.current().pid() || owner != uid) null
            else {
                val fields =
                    Files.readString(directory.resolve("stat")).substringAfterLast(") ").split(' ')
                val identity =
                    ProcessIdentity(
                        pid,
                        fields[19],
                        directory.resolve("exe").toRealPath(),
                        Files.readString(proc.resolve("sys/kernel/random/boot_id")).trim(),
                    )
                ObservedProcess(identity, fields[0] in setOf("T", "t"))
            }
        } catch (_: java.io.IOException) {
            null
        }

    override fun matching(executables: Set<Path>): List<ObservedProcess> =
        Files.list(proc).use { paths ->
            paths
                .map { it.fileName.toString().toLongOrNull() }
                .filter { it != null }
                .map { read(requireNotNull(it)) }
                .filter { observed ->
                    observed != null &&
                        observed.identity.executable in executables &&
                        sameExecutable(observed.identity)
                }
                .map { requireNotNull(it) }
                .toList()
        }
}

/** Resolve path aliases and mount namespaces only when they refer to the same executable inode. */
private fun sameExecutable(identity: ProcessIdentity): Boolean =
    try {
        Files.isSameFile(Path.of("/proc/${identity.pid}/exe"), identity.executable)
    } catch (_: java.io.IOException) {
        false
    } catch (_: SecurityException) {
        false
    }
