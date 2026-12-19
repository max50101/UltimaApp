package app.ultima.domain

data class ProjectSession(val id: String, val reused: Boolean = false)

enum class ProjectOp {
    LIST, IMPORT, CREATE, CHATS, SHELL, NEW, LATEST, RESUME, GIT_STATUS, GIT_FETCH, GIT_PULL;

    val git get() = this == GIT_STATUS || this == GIT_FETCH || this == GIT_PULL
}

data class ProjectRequest(val op: ProjectOp, val id: String = ROOT, val argument: String = "") {
    val launch get() = op in setOf(ProjectOp.SHELL, ProjectOp.NEW, ProjectOp.LATEST, ProjectOp.RESUME)
    val offset get() = argument.toIntOrNull() ?: 0

    fun valid(): Boolean {
        if (!uuid.matches(id) || (id == ROOT) != (op in setOf(ProjectOp.LIST, ProjectOp.IMPORT, ProjectOp.CREATE))) return false
        return when (op) {
            ProjectOp.SHELL, ProjectOp.NEW, ProjectOp.LATEST, ProjectOp.GIT_STATUS, ProjectOp.GIT_FETCH -> argument.isEmpty()
            ProjectOp.GIT_PULL -> argument != ROOT && uuid.matches(argument)
            ProjectOp.RESUME -> uuid.matches(argument)
            ProjectOp.LIST, ProjectOp.CHATS -> argument.isEmpty() || (argument.toIntOrNull() ?: -1) in 0..10000
            ProjectOp.IMPORT, ProjectOp.CREATE -> argument.isNotBlank() && argument.encodeToByteArray().size <= 384 &&
                argument.none { it.isISOControl() || it.category == CharCategory.FORMAT }
        }
    }

    companion object {
        const val ROOT = "00000000-0000-0000-0000-000000000000"
        val uuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    }
}

data class ProjectRow(val id: String, val name: String, val detail: String)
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

/** One project-scoped row. Only a successful fetch can offer a pull confirmation. */
data class ProjectGitReport(val title: String, val summary: String, val pull: String? = null) {
    fun page(id: String) = ProjectPage(listOf(ProjectRow(id, title, "${pull ?: "-"} $summary")))

    companion object {
        fun read(page: ProjectPage, request: ProjectRequest): ProjectGitReport {
            val row = page.rows.single()
            require(request.op.git && !page.more && row.id == request.id)
            val (token, summary) = row.detail.split(' ', limit = 2)
            require(summary.isNotBlank())
            if (token != "-") require(request.op == ProjectOp.GIT_FETCH &&
                ProjectRequest(ProjectOp.GIT_PULL, row.id, token).valid())
            return ProjectGitReport(row.name, summary, token.takeUnless { it == "-" })
        }
    }
}
