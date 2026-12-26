package app.ultima.domain

// No titles, paths, prompts or action capabilities cross the activity channel.
enum class ChatPhase { OPEN, WORKING, APPROVAL, INPUT, FAILED }
data class ProjectChatActivity(val project: String, val thread: String, val phase: ChatPhase, val reply: String?) {
    fun encode() = "$project $thread $phase " + (reply ?: "-")

    companion object {
        const val SCOPE = "A:" + ProjectRequest.ROOT

        fun decode(value: String): List<ProjectChatActivity> {
            if (value.isEmpty()) return emptyList()
            require(value.length <= 160 * TERMINAL_SESSION_LIMIT)
            val threads = mutableSetOf<String>()
            return value.lines().also { require(it.size <= TERMINAL_SESSION_LIMIT) }.map { row ->
                val fields = row.split(' ')
                require(fields.size == 4 && ProjectRequest.uuid.matches(fields[0]) && ProjectRequest.uuid.matches(fields[1]))
                require(threads.add(fields[1]))
                val reply = fields[3].takeUnless { it == "-" }
                require(reply == null || ProjectRequest.uuid.matches(reply))
                ProjectChatActivity(fields[0], fields[1], ChatPhase.valueOf(fields[2]), reply)
            }
        }
    }
}

data class ProjectSession(val id: String, val reused: Boolean = false)

enum class ProjectOp {
    LIST, IMPORT, CREATE, CHATS, RESULTS, OVERVIEW, SESSIONS, SHELL, NEW, LATEST, RESUME, GIT_SESSION, GIT_STATUS, GIT_FETCH, GIT_PULL,
    GIT_CHANGES, GIT_DIFF, GIT_STAGE, GIT_UNSTAGE, GIT_COMMIT, GIT_BRANCHES, GIT_CREATE, GIT_SWITCH, GIT_SYNC, GIT_PUSH, CODEX, ANDROID;

    val git get() = name.startsWith("GIT_")
    val needsText get() = this == GIT_COMMIT || this == GIT_CREATE
    val needsConfirmation get() = needsText || this == GIT_PULL || this == GIT_PUSH || this == GIT_SWITCH
}

data class ProjectRequest(val op: ProjectOp, val id: String = ROOT, val argument: String = "") {
    val launch get() = op in setOf(ProjectOp.SHELL, ProjectOp.NEW, ProjectOp.LATEST, ProjectOp.RESUME)
    val offset get() = argument.toIntOrNull() ?: 0

    fun valid(): Boolean {
        if (!uuid.matches(id) || (id == ROOT) != (op in setOf(ProjectOp.LIST, ProjectOp.IMPORT, ProjectOp.CREATE))) return false
        return when (op) {
            ProjectOp.GIT_SESSION -> {
                val session = argument.substringBefore(':')
                session != ROOT && uuid.matches(session) && (':' !in argument ||
                    (argument.substringAfter(':').toIntOrNull() ?: -1) in 1..10000)
            }
            ProjectOp.ANDROID, ProjectOp.RESULTS, ProjectOp.OVERVIEW, ProjectOp.SESSIONS, ProjectOp.SHELL, ProjectOp.NEW, ProjectOp.LATEST, ProjectOp.GIT_STATUS, ProjectOp.GIT_FETCH, ProjectOp.GIT_SYNC -> argument.isEmpty()
            ProjectOp.GIT_PULL, ProjectOp.GIT_DIFF, ProjectOp.GIT_STAGE, ProjectOp.GIT_UNSTAGE,
            ProjectOp.GIT_SWITCH, ProjectOp.GIT_PUSH -> argument != ROOT && uuid.matches(argument)
            ProjectOp.GIT_CREATE, ProjectOp.GIT_COMMIT -> {
                val value = argument.substringAfter(' ', "")
                val token = argument.substringBefore(' ')
                uuid.matches(token) && token != ROOT && value.isNotBlank() && value.encodeToByteArray().size <= 300 &&
                    value.none { it.isISOControl() || it.category == CharCategory.FORMAT } &&
                    (op != ProjectOp.GIT_CREATE || branch.matches(value))
            }
            ProjectOp.CODEX -> argument.isEmpty() || (argument != ROOT && uuid.matches(argument))
            ProjectOp.RESUME -> uuid.matches(argument)
            ProjectOp.LIST, ProjectOp.CHATS, ProjectOp.GIT_BRANCHES, ProjectOp.GIT_CHANGES -> argument.isEmpty() || (argument.toIntOrNull() ?: -1) in 0..10000
            ProjectOp.IMPORT, ProjectOp.CREATE -> argument.isNotBlank() && argument.encodeToByteArray().size <= 384 &&
                argument.none { it.isISOControl() || it.category == CharCategory.FORMAT }
        }
    }

    companion object {
        const val ROOT = "00000000-0000-0000-0000-000000000000"
        private val branch = Regex("[a-zA-Z0-9][a-zA-Z0-9._/-]{0,119}")
        val uuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    }
}

// Local preview text is never included in the three-field remote catalog.
data class ProjectRow(val id: String, val name: String, val detail: String, val preview: String? = null)
data class ProjectPage(val rows: List<ProjectRow>, val more: Boolean = false) {
    // Limit the entire encrypted reply to the existing exchange frame budget.
    fun encode(): String = buildString {
        append(if (more) "more" else "done")
        for (row in rows) append("\n${row.id}\t${row.name}\t${row.detail}")
    }

    companion object {
        fun decode(text: String): ProjectPage {
            val lines = text.split('\n')
            require(text.encodeToByteArray().size <= 1480 && lines.first() in listOf("more", "done"))
            val rows = lines.drop(1).map { line ->
                val fields = line.split('\t')
                require(fields.size == 3 && ProjectRequest.uuid.matches(fields[0]) && fields[1].isNotBlank())
                ProjectRow(fields[0], fields[1], fields[2])
            }
            return ProjectPage(rows, lines.first() == "more")
        }
    }
}

/** Decodes the bounded overview sent by DesktopTerminalSharing. No action tokens are accepted here. */
data class ProjectOverview(val git: ProjectGitReport, val sessions: ProjectPage, val chats: ProjectPage?) {
    companion object {
        fun read(page: ProjectPage, id: String): ProjectOverview {
            val rows = page.rows
            val marker = rows.indexOfFirst { it.id == ProjectRequest.ROOT }
            require(marker in 1..(TERMINAL_SESSION_LIMIT + 1) && rows[marker].name == "CHATS")
            val git = ProjectGitReport.read(ProjectPage(rows.take(1)), ProjectRequest(ProjectOp.GIT_STATUS, id))
            val sessions = rows.subList(1, marker)
            require(sessions.distinctBy { it.id }.size == sessions.size && sessions.all {
                it.detail == "new" || it.detail == "shell" || ProjectRequest.uuid.matches(it.detail)
            })
            val previews = rows.drop(marker + 1)
            val chats = when (rows[marker].detail) {
                "available" -> {
                    require(previews.size <= 3 && previews.distinctBy { it.id }.size == previews.size && previews.all {
                        it.id != ProjectRequest.ROOT && (it.detail.isEmpty() || it.detail.toLongOrNull() != null)
                    })
                    ProjectPage(previews, page.more)
                }
                else -> {
                    require(rows[marker].detail == "unavailable" && previews.isEmpty() && !page.more)
                    null
                }
            }
            return ProjectOverview(git, ProjectPage(sessions), chats)
        }
    }
}

/** Only the fingerprint of the shared remote and a bounded commit history leave the host. */
data class ProjectLink(val repository: String, val branch: String, val history: List<String>) {
    fun comparison(other: ProjectLink): String = when {
        repository != other.repository -> "Different repositories"
        history.first() == other.history.first() -> "Same commit"
        history.first() in other.history -> "Other computer is ahead"
        other.history.first() in history -> "This computer is ahead"
        history.any { it in other.history } -> "Histories diverged"
        else -> "Different commits · fetch to check ancestry"
    }
}

data class ProjectGitAction(val op: ProjectOp, val label: String, val argument: String)

/** Original status/fetch/pull responses stay single-row for older viewers. */
data class ProjectGitReport(
    val title: String, val summary: String, val pull: String? = null,
    val actions: List<ProjectGitAction> = emptyList(), val patch: String? = null, val link: ProjectLink? = null,
) {
    fun page(id: String) = ProjectPage(listOf(ProjectRow(id, title, "${pull ?: "-"} $summary")))

    companion object {
        private val revision = Regex("[a-f0-9]{40}|[a-f0-9]{64}")

        fun read(page: ProjectPage, request: ProjectRequest): ProjectGitReport {
            val row = page.rows.first()
            require(request.op.git && !page.more && row.id == request.id)
            val (token, summary) = row.detail.split(' ', limit = 2)
            require(summary.isNotBlank())
            if (token != "-") require(request.op == ProjectOp.GIT_FETCH &&
                ProjectRequest(ProjectOp.GIT_PULL, row.id, token).valid())
            val actions = mutableListOf<ProjectGitAction>()
            var patch: String? = null
            var link: ProjectLink? = null
            for (extra in page.rows.drop(1)) {
                when (extra.name) {
                    "PATCH" -> {
                        require((request.op == ProjectOp.GIT_DIFF || request.op == ProjectOp.GIT_SESSION) && patch == null)
                        patch = kotlin.io.encoding.Base64.decode(extra.detail).decodeToString()
                    }
                    "LINK" -> {
                        val parts = extra.detail.split(' ')
                        require(request.op == ProjectOp.GIT_SYNC && link == null && parts.size >= 2 && parts.all(revision::matches))
                        link = ProjectLink(parts.first(), row.name, parts.drop(1))
                    }
                    else -> {
                        val op = ProjectOp.valueOf(extra.name)
                        require(op.git && op !in listOf(ProjectOp.GIT_PULL, ProjectOp.GIT_STATUS, ProjectOp.GIT_FETCH, ProjectOp.GIT_SYNC))
                        val paging = op == ProjectOp.GIT_CHANGES || op == ProjectOp.GIT_BRANCHES || op == ProjectOp.GIT_SESSION
                        if (op == ProjectOp.GIT_SESSION) require(request.op == op &&
                            extra.detail.substringBefore(':') == request.argument.substringBefore(':'))
                        val arg = if (paging) extra.detail.substringBefore(' ') else extra.id
                        val label = if (paging) extra.detail.substringAfter(' ') else extra.detail
                        require(label.isNotBlank() && ProjectRequest(op, row.id, if (op.needsText) "$arg test" else arg).valid())
                        actions += ProjectGitAction(op, label, arg)
                    }
                }
            }
            return ProjectGitReport(row.name, summary, token.takeUnless { it == "-" }, actions, patch, link)
        }
    }
}
