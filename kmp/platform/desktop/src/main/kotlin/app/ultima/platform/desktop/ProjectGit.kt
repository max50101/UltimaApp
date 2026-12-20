package app.ultima.platform.desktop

import app.ultima.domain.*
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Git runs on the computer that registered the folder. No command, ref or path comes from the viewer. */
internal class ProjectGit {
    private val gate = Mutex()
    private val previews = mutableMapOf<String, Pair<String, Status>>()

    private val workspace = GitWorkspace(this)

    internal data class Status(
        val branch: String, val head: String, val upstream: String?, val target: String?,
        val changed: Int, val ahead: Int, val behind: Int, val inProgress: Boolean,
    ) {
        val canPull get() = changed == 0 && !inProgress && ahead == 0 && behind > 0 && target != null

        fun report(prefix: String = "", token: String? = null): ProjectGitReport {
            val state = when {
                branch == "(detached)" -> "Detached HEAD"
                head == "(initial)" -> "No commits yet"
                upstream == null -> "No upstream configured"
                target == null -> "Upstream unavailable"
                else -> "${cleanLabel(upstream)} · $ahead ahead · $behind behind"
            }
            val edits = when (changed) {
                0 -> "Clean"
                1 -> "1 local change"
                else -> "$changed local changes"
            }
            val reason = when {
                inProgress -> " · Git operation in progress"
                behind > 0 && ahead > 0 -> " · Branches diverged"
                behind > 0 && changed > 0 -> " · Resolve local changes before pulling"
                else -> ""
            }
            return ProjectGitReport(cleanLabel(branch), "$prefix$edits · $state$reason", token)
        }
    }

    suspend fun run(request: ProjectRequest, folder: Path, allowed: suspend () -> Boolean): ProjectPage = gate.withLock {
        val id = request.id
        val preview = previews.remove(id)
        fun message(text: String) = ProjectGitReport("Git", text).page(id)
        val dotGit = folder.resolve(".git")
        if (Files.notExists(dotGit)) return message("This folder is not a Git repository root.")
        if (Files.isSymbolicLink(dotGit) || folder.toRealPath() != folder)
            return message("Check the registered repository folder.")
        try {
            if (!allowed()) throw SyncFailure("Project access changed.")
            val root = git(folder, "rev-parse", "--show-toplevel").removeSuffix("\n")
            if (Path.of(root).toRealPath() != folder) return message("The Git worktree does not match the project folder.")
            val before = status(folder)
            when (request.op) {
                ProjectOp.GIT_STATUS -> before.report("Local snapshot · ").page(id)
                ProjectOp.GIT_FETCH -> {
                    if (before.upstream == null || before.branch == "(detached)")
                        return before.report().page(id)
                    // Fetch only the configured upstream into its remote-tracking ref. A deleted
                    // branch must fail the fetch rather than offer a stale tracking tip for pull.
                    val tracking = git(folder, "for-each-ref",
                        "--format=%(upstream:remotename)%09%(upstream:remoteref)%09%(upstream)",
                        "refs/heads/${before.branch}").trimEnd().split('\t')
                    if (tracking.size != 3 || tracking[0].isBlank() || tracking[0] == "." ||
                        !tracking[1].startsWith("refs/heads/") || !tracking[2].startsWith("refs/remotes/"))
                        return message("Configure a remote tracking branch on the computer.")
                    if (!allowed()) throw SyncFailure("Project access changed.")
                    git(folder, "fetch", "--no-tags", "--no-prune", "--no-recurse-submodules",
                        "--no-write-fetch-head", "--no-auto-maintenance", "--refmap=", "--",
                        tracking[0], "${tracking[1]}:${tracking[2]}")
                    val after = status(folder)
                    if (after.branch != before.branch || after.upstream != before.upstream)
                        return message("Branch changed during fetch. Check status again.")
                    val token = if (after.canPull) UUID.randomUUID().toString() else null
                    if (token != null) previews[id] = token to after
                    after.report("Fetched · ", token).page(id)
                }
                ProjectOp.GIT_PULL -> {
                    if (!before.canPull || preview != (request.argument to before))
                        return message("The project changed or the preview expired. Fetch again before pulling.")
                    if (!allowed()) throw SyncFailure("Project access changed.")
                    git(folder, "merge", "--quiet", "--ff-only", "--no-autostash", "--no-overwrite-ignore",
                        "--no-edit", "--", checkNotNull(before.target))
                    status(folder).report("Fast-forward complete · ").page(id)
                }
                else -> workspace.execute(request, folder, before, allowed)
            }
        } catch (_: IOException) {
            message(when (request.op) {
                ProjectOp.GIT_FETCH -> "Fetch failed. Check Git, the upstream and sign-in on the computer."
                ProjectOp.GIT_PULL -> "Could not confirm the update. Check Git status on the computer."
                ProjectOp.GIT_PUSH -> "Push could not be confirmed. Fetch and check the branch and sign-in on the computer."
                ProjectOp.GIT_COMMIT -> "Commit could not be confirmed. Check status, Git identity, signing and hooks on the computer."
                ProjectOp.GIT_CREATE, ProjectOp.GIT_SWITCH -> "Check the branch name, open worktrees and local changes."
                ProjectOp.GIT_DIFF -> "Cannot preview this change. Check the file on the computer."
                else -> "Cannot complete the Git request. Check Git and the folder on the computer."
            })
        }
    }

    internal suspend fun status(folder: Path): Status {
        val lines = git(folder, "status", "--porcelain=v2", "--branch", "--ahead-behind", "--no-renames",
            "--ignore-submodules=none", "--untracked-files=normal").lines()
        fun field(name: String) = lines.firstOrNull { it.startsWith("# branch.$name ") }?.substringAfter("# branch.$name ")
        val branch = field("head") ?: throw IOException()
        val head = field("oid") ?: throw IOException()
        val upstream = field("upstream")
        val counts = field("ab")?.split(" ")
        val target = if (counts == null) null else git(folder, "rev-parse", "--verify", "@{upstream}^{commit}").trim()
        val directory = Path.of(git(folder, "rev-parse", "--absolute-git-dir").trimEnd('\n'))
        val inProgress = listOf("MERGE_HEAD", "CHERRY_PICK_HEAD", "REVERT_HEAD", "rebase-merge", "rebase-apply",
            "sequencer", "BISECT_LOG", "index.lock").any { Files.exists(directory.resolve(it)) }
        return Status(branch, head, upstream, target, lines.count { it.isNotBlank() && !it.startsWith("# ") },
            counts?.first()?.removePrefix("+")?.toIntOrNull() ?: 0,
            counts?.last()?.removePrefix("-")?.toIntOrNull() ?: 0, inProgress)
    }

    internal suspend fun git(folder: Path, vararg args: String): String = coroutineScope {
        val options = listOf("git", "--no-optional-locks", "--literal-pathspecs", "-c", "core.fsmonitor=false",
            "-c", "submodule.recurse=false")
        val hooks = if (args.first() in listOf("commit", "push")) emptyList() else listOf("-c", "core.hooksPath=/dev/null")
        val builder = ProcessBuilder(options + hooks + args)
            .directory(folder.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD)
        builder.environment().apply {
            keys.removeIf { it.startsWith("GIT_") }
            put("GIT_TERMINAL_PROMPT", "0")
            put("GIT_SSH_COMMAND", "ssh -o BatchMode=yes")
            put("GIT_ASKPASS", "/usr/bin/false")
            put("LC_ALL", "C")
        }
        val process = builder.start()
        fun stop() {
            process.descendants().use { children -> children.forEach { it.destroyForcibly() } }
            process.destroyForcibly()
        }
        // Once Git starts writing the index and worktree, let it finish even if the viewer times out.
        val applying = args.first() in listOf("merge", "add", "rm", "restore", "commit", "switch")
        val watchdog = if (applying) null else launch(Dispatchers.IO) { delay(6500); stop() }
        try {
            process.outputStream.close()
            val output = process.inputStream.use { it.readNBytes(1_048_577) }
            val exit = if (applying) process.waitFor()
                else if (process.waitFor(7, TimeUnit.SECONDS)) process.exitValue() else throw IOException()
            val differences = args.first() == "diff" && "--no-index" in args && exit == 1
            if (output.size > 1_048_576 || (exit != 0 && !differences)) throw IOException()
            try { output.decodeToString(throwOnInvalidSequence = true) }
            catch (_: CharacterCodingException) { throw IOException() }
        } finally {
            watchdog?.cancel()
            if (!applying && process.isAlive) stop()
        }
    }
}
