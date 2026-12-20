package app.ultima.platform.desktop

import app.ultima.domain.ProjectGitReport
import app.ultima.domain.ProjectPage
import app.ultima.domain.ProjectRequest
import app.ultima.domain.ProjectRow
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import kotlin.io.encoding.Base64

/** In-memory launch boundary. Keep metadata for dirty paths, never a copy of the user's files. */
internal class SessionGitSnapshot private constructor(
    private val head: String, private val branch: String, private val dirty: Map<String, String>,
) {
    companion object {
        private const val TITLE = "Changes since launch"

        suspend fun capture(git: ProjectGit, folder: Path): SessionGitSnapshot? {
            val dotGit = folder.resolve(".git")
            if (!Files.exists(dotGit) || Files.isSymbolicLink(dotGit)) return null
            return try {
                val root = git.git(folder, "rev-parse", "--show-toplevel").removeSuffix("\n")
                if (Path.of(root).toRealPath() != folder) return null
                val output = git.git(folder, "status", "--porcelain=v2", "--branch", "-z", "--no-renames",
                    "--untracked-files=all", "--ignore-submodules=none")
                val files = mutableMapOf<String, String>()
                var head: String? = null
                var branch: String? = null
                for (line in output.split('\u0000')) {
                    when {
                        line.startsWith("# branch.oid ") -> head = line.removePrefix("# branch.oid ")
                        line.startsWith("# branch.head ") -> branch = line.removePrefix("# branch.head ")
                        line.startsWith("#") || line.isEmpty() -> continue
                        else -> {
                            if (files.size >= 10000) return null
                            val fields = when (line.first()) { '?' -> 2; '1' -> 9; 'u' -> 11; else -> return null }
                            val path = line.split(' ', limit = fields).last()
                            val file = folder.resolve(path).normalize()
                            if (!file.startsWith(folder)) return null
                            val stamp = try {
                                val attrs = Files.readAttributes(file, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                                "${attrs.size()}:${attrs.lastModifiedTime()}"
                            } catch (_: java.nio.file.NoSuchFileException) { "deleted" }
                            files[path] = "${line.dropLast(path.length)}$stamp"
                        }
                    }
                }
                SessionGitSnapshot(head ?: return null, branch ?: return null, files)
            } catch (_: IOException) {
                null // Codex can still start with an unavailable Git installation or worktree.
            }
        }
    }

    suspend fun compare(git: ProjectGit, folder: Path, request: ProjectRequest): ProjectPage {
        fun message(text: String) = ProjectGitReport(TITLE, text).page(request.id)
        val now = capture(git, folder) ?: return message("Git status is unavailable for this folder.")
        if (branch != now.branch) return message("The branch changed. Check Git status on the computer.")
        val committed = try {
            when {
                head == now.head -> ""
                head == "(initial)" -> git.git(folder, "ls-tree", "-r", "--name-only", "-z", now.head)
                else -> git.git(folder, "diff", "--no-ext-diff", "--no-textconv", "--no-renames",
                    "--name-only", "-z", head, now.head, "--")
            }.split('\u0000').filter(String::isNotEmpty).toSet()
        } catch (_: IOException) { return message("Git history changed. Check status on the computer.") }
        val paths = (dirty.keys + now.dirty.keys + committed).filter {
            dirty[it] != now.dirty[it] || it in committed
        }.sorted()
        if (paths.isEmpty()) return message("No file changes detected on ${cleanLabel(branch)}.")
        val session = request.argument.substringBefore(':')
        val offset = request.argument.substringAfter(':', "0").toInt()
        if (offset >= paths.size) return message("The file list changed. Refresh this session.")
        val rows = message("${paths.size} paths · ${cleanLabel(branch)} · Includes edits from other tools.").rows.toMutableList()
        val text = StringBuilder()
        var end = offset
        for (path in paths.drop(offset)) {
            val kind = when {
                path in now.dirty -> "Working tree"
                path in committed -> "Committed"
                else -> "Clean again"
            }
            val line = "$kind  ${cleanLabel(path)}\n"
            if ((text.toString() + line).encodeToByteArray().size > 660) break
            text.append(line)
            end++
        }
        rows += ProjectRow(request.id, "PATCH", Base64.encode(text.toString().encodeToByteArray()))
        if (end < paths.size && end <= 10000) rows += ProjectRow(session, "GIT_SESSION", "$session:$end Next files")
        return ProjectPage(rows)
    }
}
