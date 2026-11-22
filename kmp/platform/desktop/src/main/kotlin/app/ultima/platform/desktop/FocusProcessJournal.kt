package app.ultima.platform.desktop

import app.ultima.domain.FocusFailure
import java.nio.file.*
import java.util.Base64

/**
 * Legacy pause journal (ADR-027). Builds that paused Steam recorded ownership here; it is now only
 * read to resume those processes and rewritten to drop resumed entries. Remove one release later.
 */
internal class FocusProcessJournal(private val path: Path) {
    fun read(): List<ProcessIdentity> {
        if (!Files.exists(path)) return emptyList()
        if (Files.size(path) > 100_000)
            throw FocusFailure("Focus recovery journal is too large; protection is unavailable.")
        return try {
            Files.readAllLines(path).filter(String::isNotBlank).map { line ->
                val parts = line.split('\t')
                require(parts.size == 4)
                ProcessIdentity(
                    parts[0].toLong(),
                    parts[1],
                    Path.of(String(Base64.getDecoder().decode(parts[3]), Charsets.UTF_8)),
                    parts[2],
                )
            }
        } catch (_: IllegalArgumentException) {
            throw FocusFailure("Focus recovery journal needs attention; no processes were changed.")
        }
    }

    fun write(processes: Collection<ProcessIdentity>) {
        Files.createDirectories(path.parent)
        val temporary = Files.createTempFile(path.parent, "focus-", ".tmp")
        Files.writeString(
            temporary,
            processes.joinToString("\n") {
                "${it.pid}\t${it.start}\t${it.boot}\t${Base64.getEncoder().encodeToString(it.executable.toString().toByteArray())}"
            },
        )
        try {
            Files.move(
                temporary,
                path,
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING)
        }
    }
}
