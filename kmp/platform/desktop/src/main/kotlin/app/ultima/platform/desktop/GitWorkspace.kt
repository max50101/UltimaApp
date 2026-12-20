package app.ultima.platform.desktop

import app.ultima.domain.*
import app.ultima.domain.ProjectOp.*
import java.io.IOException
import java.net.URI
import java.nio.file.Path
import java.security.MessageDigest
import java.util.UUID
import kotlin.io.encoding.Base64
import kotlin.time.TimeSource

/** Runs under ProjectGit's lock. Viewer-supplied paths, refspecs and URLs are never accepted. */
internal class GitWorkspace(private val runner: ProjectGit) {
    private data class Choice(
        val op: ProjectOp, val value: String = "", val version: String = "", val offset: Int = 0,
    )
    private data class Ticket(val project: String, val state: ProjectGit.Status, val choice: Choice) {
        val created = TimeSource.Monotonic.markNow()
    }

    private val tickets = linkedMapOf<String, Ticket>()

    suspend fun execute(
        request: ProjectRequest, folder: Path, state: ProjectGit.Status, allowed: suspend () -> Boolean,
    ): ProjectPage {
        tickets.entries.removeIf { it.value.created.elapsedNow().inWholeMinutes >= 10 }
        while (tickets.size > 256) tickets.remove(tickets.keys.first())
        val menu = Menu(request.id, folder, state, allowed)
        return when (request.op) {
            GIT_CHANGES -> menu.changes(request.offset)
            GIT_BRANCHES -> menu.branches(request.offset)
            GIT_SYNC -> menu.sync()
            else -> {
                val ticket = tickets.remove(request.argument.substringBefore(' '))
                if (ticket == null || ticket.project != request.id || ticket.state != state || ticket.choice.op != request.op)
                    return menu.expired()
                menu.apply(ticket.choice, request.argument.substringAfter(' ', ""))
            }
        }
    }

    private inner class Menu(
        val project: String, val folder: Path, val state: ProjectGit.Status, val allowed: suspend () -> Boolean,
    ) {
        private suspend fun git(vararg args: String) = runner.git(folder, *args)
        private val rows = mutableListOf<ProjectRow>()
        private fun start(text: String) {
            rows += ProjectRow(project, cleanLabel(state.branch), "- $text")
        }
        private fun page() = ProjectPage(rows).also { check(it.encode().encodeToByteArray().size <= 1480) }
        private fun note(text: String) = ProjectGitReport(cleanLabel(state.branch), text).page(project)
        fun expired() = note("The preview expired or the project changed. Refresh and review it again.")

        private fun offer(choice: Choice, label: String, reserve: Int = 0): Boolean {
            val token = UUID.randomUUID().toString()
            val row = ProjectRow(token, choice.op.name, label)
            if (ProjectPage(rows + row).encode().encodeToByteArray().size + reserve > 1480) return false
            rows += row
            tickets[token] = Ticket(project, state, choice)
            return true
        }

        private fun list(op: ProjectOp, items: List<Pair<Choice, String>>, offset: Int) {
            for ((index, item) in items.withIndex().drop(offset)) {
                if (!offer(item.first, item.second, reserve = 100)) {
                    if (index <= 10000) rows += ProjectRow(project, op.name, "$index More…")
                    break
                }
            }
        }

        private suspend fun write(vararg args: String) {
            if (runner.status(folder) != state || !allowed()) throw SyncFailure("Git state or project access changed.")
            git(*args)
        }

        private suspend fun stagedVersion() = digest(git("diff", "--cached", "--raw", "--no-abbrev",
            "--no-renames", "--no-ext-diff", "--no-textconv", "-z"))

        suspend fun changes(offset: Int, prefix: String = ""): ProjectPage {
            val items = mutableListOf<Pair<Choice, String>>()
            var staged = 0
            var conflicts = 0
            val files = git("status", "--porcelain=v1", "-z", "--no-renames", "--untracked-files=all", "--ignore-submodules=none")
            for (record in files.split('\u0000').filter { it.length > 3 }) {
                val xy = record.take(2)
                val path = record.drop(3)
                val name = cleanLabel(path)
                if ('U' in xy || xy == "AA" || xy == "DD") {
                    conflicts++
                    items += Choice(GIT_DIFF, path, "conflict") to "Conflict · $name"
                } else {
                    if (xy[0] !in " ?") {
                        staged++
                        items += Choice(GIT_DIFF, path, "staged") to "Staged ${xy[0]} · $name"
                    }
                    if (xy[1] != ' ') {
                        val kind = if (xy == "??") "new" else "working"
                        items += Choice(GIT_DIFF, path, kind) to (if (kind == "new") "New · $name" else "${xy[1]} · $name")
                    }
                }
            }
            val blocked = state.inProgress || conflicts > 0
            start("$prefix$staged staged · ${items.size - staged} other changes" +
                if (blocked) " · Resolve conflicts or finish the Git operation on the computer." else "")
            if (!blocked && staged > 0 && state.branch != "(detached)")
                offer(Choice(GIT_COMMIT, stagedVersion()), if (staged == 1) "Commit 1 staged change" else "Commit $staged staged changes")
            list(GIT_CHANGES, items, offset)
            return page()
        }

        private suspend fun diff(path: String, kind: String): String {
            val flags = when (kind) {
                "staged" -> arrayOf("--cached")
                "new" -> arrayOf("--no-index")
                else -> emptyArray()
            }
            val files = if (kind == "new") arrayOf("/dev/null", path) else arrayOf(path)
            return git("diff", "--no-color", "--no-ext-diff", "--no-textconv", "--no-renames", "--full-index",
                *flags, "--", *files)
        }

        private suspend fun preview(choice: Choice): ProjectPage {
            val kind = choice.version.substringBefore(':')
            val patch = diff(choice.value, kind)
            val version = "$kind:${digest(patch)}"
            if (choice.offset > 0 && version != choice.version) return expired()
            val staged = kind == "staged"
            start("${if (staged) "Staged" else "Working tree"} · ${cleanLabel(choice.value)}")
            val binary = patch.lineSequence().any { it.startsWith("Binary files ") }
            if (!state.inProgress && kind != "conflict" && !binary && (patch.isNotEmpty() || kind == "new")) {
                offer(Choice(if (staged) GIT_UNSTAGE else GIT_STAGE, choice.value, version),
                    if (staged) "Unstage file" else "Stage file")
            }
            val bytes = patch.encodeToByteArray()
            val from = choice.offset
            var end = minOf(from + 630, bytes.size)
            while (end < bytes.size && bytes[end].toInt() and 0xc0 == 0x80) end--
            val part = if (bytes.isEmpty()) "No text diff available.".encodeToByteArray() else bytes.copyOfRange(from, end)
            rows += ProjectRow(project, "PATCH", Base64.encode(part))
            if (end < bytes.size) offer(choice.copy(version = version, offset = end), "Next part of diff")
            return page()
        }

        suspend fun branches(offset: Int): ProjectPage {
            if (state.inProgress || state.changed != 0) return note("Finish the Git operation and commit or set aside local changes before switching branches.")
            if (state.head == "(initial)") return note("Create the first commit before branching.")
            val branches = git("for-each-ref", "--format=%(objectname)%09%(refname:strip=2)", "refs/heads/")
                .lineSequence().filter { it.isNotEmpty() }.mapNotNull { line ->
                    val (oid, branch) = line.split('\t', limit = 2)
                    if (branch == state.branch || branch.startsWith("-")) null
                    else Choice(GIT_SWITCH, branch, oid) to "Switch to ${cleanLabel(branch)}"
                }.toList()
            start("Local branches · ${branches.size} other branches")
            offer(Choice(GIT_CREATE), "Create and switch branch")
            list(GIT_BRANCHES, branches, offset)
            return page()
        }

        private suspend fun destination(): Choice? {
            if (state.head == "(initial)" || state.branch == "(detached)") return null
            val remote: String
            val ref: String
            if (state.upstream != null) {
                val tracking = git("for-each-ref", "--format=%(upstream:remotename)%09%(upstream:remoteref)",
                    "refs/heads/${state.branch}").trimEnd().split('\t')
                if (tracking.size != 2 || tracking[0] == "." || !tracking[1].startsWith("refs/heads/")) return null
                remote = tracking[0]
                ref = tracking[1]
            } else {
                val remotes = git("remote").lines().filter(String::isNotBlank)
                remote = remotes.firstOrNull { it == "origin" } ?: remotes.singleOrNull() ?: return null
                ref = "refs/heads/${state.branch}"
            }
            if (remote.startsWith("-") || !remote.matches(Regex("[a-zA-Z0-9._/-]+"))) return null
            val url = git("remote", "get-url", remote).trim()
            val pushUrl = git("remote", "get-url", "--push", "--all", remote).trim()
            val key = repositoryKey(url) ?: return null
            val canPush = !pushUrl.contains('\n') && repositoryKey(pushUrl) == key && !state.inProgress &&
                (state.upstream == null || state.ahead > 0 && state.behind == 0 && state.target != null)
            return Choice(GIT_PUSH, "$remote $ref", "$key ${if (canPush) digest(pushUrl) else "-"}")
        }

        suspend fun sync(): ProjectPage {
            val destination = destination() ?: return note("Configure a remote and check out a branch with commits to link computers.")
            val history = git("rev-list", "--max-count=12", "HEAD").trim().lines()
            if (history.first() != state.head) return expired()
            start(state.report("HEAD ${state.head.take(10)} · ").summary)
            val key = destination.version.substringBefore(' ')
            val budget = 1480 - ProjectPage(rows).encode().encodeToByteArray().size - key.length - 50
            val count = minOf(history.size, budget / (history.first().length + 1))
            rows += ProjectRow(project, "LINK", "$key ${history.take(count).joinToString(" ")}")
            if (!destination.version.endsWith(" -")) {
                val (remote, ref) = destination.value.split(' ')
                val label = "Push ${state.head.take(10)} to ${cleanLabel(remote)}/${cleanLabel(ref.removePrefix("refs/heads/"))}"
                if (!offer(destination, label)) {
                    rows[1] = ProjectRow(project, "LINK", "$key ${history.first()}")
                    offer(destination, label)
                }
            }
            return page()
        }

        suspend fun apply(choice: Choice, input: String): ProjectPage {
            if (choice.op == GIT_DIFF) return preview(choice)
            if (state.inProgress) return expired()
            when (choice.op) {
                GIT_STAGE, GIT_UNSTAGE -> {
                    val kind = choice.version.substringBefore(':')
                    if (choice.version != "$kind:${digest(diff(choice.value, kind))}") return expired()
                    when {
                        choice.op == GIT_STAGE -> write("add", "--", choice.value)
                        state.head == "(initial)" -> write("rm", "--cached", "--", choice.value)
                        else -> write("restore", "--staged", "--", choice.value)
                    }
                    return Menu(project, folder, runner.status(folder), allowed).changes(0,
                        if (choice.op == GIT_STAGE) "Staged · " else "Unstaged · ")
                }
                GIT_COMMIT -> {
                    if (stagedVersion() != choice.value) return expired()
                    write("commit", "--quiet", "-m", input)
                    return note("Committed staged changes. Open Sync to review the push.")
                }
                GIT_SWITCH -> {
                    if (state.changed != 0 || git("rev-parse", "--verify", "refs/heads/${choice.value}").trim() != choice.version)
                        return expired()
                    write("switch", "--no-guess", "--no-overwrite-ignore", "--", choice.value)
                    return note("Switched to ${cleanLabel(choice.value)}.")
                }
                GIT_CREATE -> {
                    if (state.changed != 0 || git("check-ref-format", "--branch", input).trim() != input) return expired()
                    write("switch", "--no-overwrite-ignore", "-c", input)
                    return note("Created and switched to $input.")
                }
                GIT_PUSH -> {
                    if (destination() != choice) return expired()
                    val (remote, ref) = choice.value.split(' ')
                    val source = if (state.upstream == null) "refs/heads/${state.branch}" else state.head
                    val flags = if (state.upstream == null) arrayOf("--set-upstream") else emptyArray()
                    write("push", "--no-force", "--no-follow-tags", "--recurse-submodules=no", *flags, "--", remote, "$source:$ref")
                    return note("Pushed ${state.head.take(10)}. Fetch on the other computer before pulling.")
                }
                else -> return expired()
            }
        }
    }

    private fun digest(value: String) = MessageDigest.getInstance("SHA-256").digest(value.encodeToByteArray())
        .joinToString("") { "%02x".format(it) }

    /** Normalize SSH and HTTPS spellings locally. Never send a URL, username or password to a viewer. */
    private fun repositoryKey(url: String): String? {
        val location = when {
            "://" in url -> {
                val uri = runCatching { URI(url) }.getOrNull() ?: return null
                val host = uri.host ?: return null
                val port = if (uri.port < 0) "" else ":${uri.port}"
                host.lowercase() + port + uri.path
            }
            url.startsWith("/") -> "local:$url"
            ':' in url -> url.substringBefore(':').substringAfterLast('@').lowercase() + "/" + url.substringAfter(':')
            else -> return null
        }
        return digest(location.trimEnd('/').removeSuffix(".git"))
    }
}
