package app.ultima.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import app.ultima.domain.*
import app.ultima.presentation.TerminalsIntent
import app.ultima.presentation.TerminalsState

internal fun openProjects() = TerminalsIntent.Project(null, ProjectRequest(ProjectOp.LIST))

@Composable
internal fun ProjectsDialog(state: TerminalsState, send: (TerminalsIntent) -> Unit) {
    var device by remember { mutableStateOf<String?>(null) }
    var selected by remember(device) { mutableStateOf<ProjectRow?>(null) }
    var input by remember(device) { mutableStateOf("") }
    var password by remember(device, state.sharing.starters) { mutableStateOf("") }
    val remote = state.sharing.starters.find { it.deviceId == device }
    val offline = device != null && remote == null
    val enabled = !state.busy && !offline && (remote?.password != true || password.isNotEmpty())
    val project = selected
    val page = if (project == null) state.projects[device] else state.chats[device to project.id]

    fun request(op: ProjectOp, arg: String = "") {
        send(TerminalsIntent.Project(device, ProjectRequest(op, project?.id ?: ProjectRequest.ROOT, arg), password))
        password = ""
    }
    fun close() { if (!state.busy) send(TerminalsIntent.CloseProjects) }

    AlertDialog(
        onDismissRequest = ::close,
        title = { Text(project?.name ?: "Projects") },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(device == null, { device = null; selected = null; send(openProjects()) }, { Text("This computer") }, enabled = !state.busy)
                    state.sharing.starters.forEach { target ->
                        FilterChip(device == target.deviceId, {
                            device = target.deviceId
                            selected = null
                            if (!target.password) send(TerminalsIntent.Project(device, ProjectRequest(ProjectOp.LIST)))
                        }, { Text(target.name) }, enabled = !state.busy)
                    }
                    state.sharing.devices.filter { it.id in state.projects && !it.revoked && state.sharing.starters.none { s -> s.deviceId == it.id } }
                        .forEach { host ->
                            FilterChip(device == host.id, { device = host.id }, { Text("${host.name} · Offline") }, enabled = !state.busy)
                        }
                }
                if (remote?.password == true) {
                    Text(remote.deviceId, style = MaterialTheme.typography.labelSmall)
                    OutlinedTextField(password, { if (it.length <= 256) password = it }, singleLine = true,
                        label = { Text("Remote start password") }, visualTransformation = PasswordVisualTransformation())
                }
                if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (offline) Text("Offline or remote starts disabled. Showing saved names.")
                if (project == null) {
                    Text("Run ultima initialize project in an Ultima terminal or register a folder below.")
                    OutlinedTextField(input, { input = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                        label = { Text(if (device == null) "Absolute path or name in ~/Projects" else "Folder name in ~/Projects") })
                    Row {
                        TextButton({ request(ProjectOp.CREATE, input) }, enabled = enabled && input.isNotBlank()) { Text("Create") }
                        TextButton({ request(ProjectOp.IMPORT, input) }, enabled = enabled && input.isNotBlank()) { Text("Import") }
                        TextButton({ request(ProjectOp.LIST) }, enabled = enabled) { Text("Refresh") }
                    }
                    page?.rows?.forEach { row ->
                        OutlinedButton({ selected = row }, enabled = !state.busy, modifier = Modifier.fillMaxWidth()) {
                            Text("${row.name}  ·  ${row.detail}")
                        }
                    }
                    if (page?.rows?.isEmpty() == true) Text("No projects registered yet.")
                } else {
                    val report = state.gitReports[device to project.id]
                    var confirming by remember(device, project.id, report) { mutableStateOf(false) }
                    Text(report?.title ?: "Git · ${project.detail}", style = MaterialTheme.typography.titleSmall)
                    report?.let { Text(it.summary, style = MaterialTheme.typography.bodyMedium) }
                    val token = report?.pull
                    if (confirming && token != null) {
                        Text("Fast-forward ${project.name} on ${remote?.name ?: "this computer"} to the fetched commit? This updates project files.")
                        Row {
                            TextButton({ confirming = false }) { Text("Cancel") }
                            Button({ confirming = false; request(ProjectOp.GIT_PULL, token) }, enabled = enabled) {
                                Text("Confirm pull")
                            }
                        }
                    } else {
                        Row {
                            TextButton({ request(ProjectOp.GIT_STATUS) }, enabled = enabled) { Text("Status") }
                            TextButton({ request(ProjectOp.GIT_FETCH) }, enabled = enabled) { Text("Fetch") }
                            if (token != null) TextButton({ confirming = true }, enabled = enabled) { Text("Pull") }
                        }
                    }
                    if (!confirming) GitWorkspaceControls(state, project, device, remote?.name, report, enabled, ::request)
                    HorizontalDivider()
                    Button({ request(ProjectOp.SHELL) }, enabled = enabled) { Text("Start in Terminal") }
                    Row {
                        TextButton({ request(ProjectOp.NEW) }, enabled = enabled) { Text("New Codex chat") }
                        TextButton({ request(ProjectOp.LATEST) }, enabled = enabled) { Text("Continue latest") }
                    }
                    HorizontalDivider()
                    val sessions = state.projectSessions[device to project.id]
                    val active = sessions?.rows.orEmpty().filter { item ->
                        if (device == null) state.sessions.any { it.id == item.id && it.running }
                        else state.sharing.remote.any { it.sourceDeviceId == device && it.id == item.id }
                    }
                    Row {
                        TextButton({ request(ProjectOp.SESSIONS) }, enabled = enabled) { Text("Active sessions") }
                        TextButton({ request(ProjectOp.CHATS) }, enabled = enabled) { Text("Load Codex chats") }
                    }
                    if (sessions != null && active.isEmpty()) Text("No active project sessions available.")
                    active.forEach { session ->
                        val title = page?.rows?.find { it.id == session.detail }?.name
                            ?: if (session.detail == "shell") "Shell" else "Codex"
                        OutlinedButton({
                            send(device?.let { TerminalsIntent.View(it, session.id) } ?: TerminalsIntent.Select(session.id))
                            close()
                        }, enabled = !state.busy, modifier = Modifier.fillMaxWidth()) {
                            Text("Open $title · ${session.name}")
                        }
                        if (session.detail != "shell") {
                            TextButton({ request(ProjectOp.GIT_SESSION, session.id) }, enabled = enabled) {
                                Text("Changes since launch")
                            }
                        }
                    }
                    if (page?.rows?.isEmpty() == true) Text("No chats saved in this folder.")
                    page?.rows?.filter { row -> active.none { it.detail == row.id } }?.forEach { row ->
                        OutlinedButton({ request(ProjectOp.RESUME, row.id) }, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
                            Text(row.name)
                        }
                    }
                }
                if (page?.more == true) TextButton({
                    request(if (project == null) ProjectOp.LIST else ProjectOp.CHATS, page.rows.size.toString())
                }, enabled = enabled) { Text("Load more") }
            }
        },
        confirmButton = { TextButton(::close, enabled = !state.busy) { Text("Done") } },
        dismissButton = { if (selected != null) TextButton({ selected = null }, enabled = !state.busy) { Text("Back to projects") } },
    )
}

@Composable
private fun GitWorkspaceControls(
    state: TerminalsState, project: ProjectRow, device: String?, computer: String?,
    report: ProjectGitReport?, enabled: Boolean, request: (ProjectOp, String) -> Unit,
) {
    var pending by remember(device, project.id, report) { mutableStateOf<ProjectGitAction?>(null) }
    var text by remember(pending) { mutableStateOf("") }
    val confirm = pending
    if (confirm != null) {
        Text("${confirm.label} · ${project.name} on ${computer ?: "this computer"}", style = MaterialTheme.typography.titleSmall)
        if (confirm.op.needsText) {
            val commit = confirm.op == ProjectOp.GIT_COMMIT
            OutlinedTextField(text, { text = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                label = { Text(if (commit) "Commit message" else "New branch name") })
        }
        val arg = if (confirm.op.needsText) "${confirm.argument} ${text.trim()}" else confirm.argument
        val valid = ProjectRequest(confirm.op, project.id, arg).valid()
        if (!valid && text.isNotBlank()) Text(if (confirm.op == ProjectOp.GIT_COMMIT) "Use a single line of up to 300 bytes."
            else "Use a branch name like feature/mobile.", style = MaterialTheme.typography.bodySmall)
        Row {
            TextButton({ pending = null }) { Text("Cancel") }
            Button({ pending = null; request(confirm.op, arg) }, enabled = enabled && valid) {
                Text(when (confirm.op) {
                    ProjectOp.GIT_COMMIT -> "Confirm commit"
                    ProjectOp.GIT_PUSH -> "Confirm push"
                    else -> "Confirm switch"
                })
            }
        }
        return
    }
    Row(Modifier.horizontalScroll(rememberScrollState())) {
        TextButton({ request(ProjectOp.GIT_CHANGES, "") }, enabled = enabled) { Text("Changes") }
        TextButton({ request(ProjectOp.GIT_BRANCHES, "") }, enabled = enabled) { Text("Branches") }
        TextButton({ request(ProjectOp.GIT_SYNC, "") }, enabled = enabled) { Text("Sync") }
    }
    report?.link?.let { link ->
        Text("Linked computers · last checked", style = MaterialTheme.typography.titleSmall)
        val matches = state.gitLinks.filter { (key, other) -> key.first != device && other.repository == link.repository }
        if (matches.isEmpty()) Text("Open Sync for the same repository on another computer to compare commits.",
            style = MaterialTheme.typography.bodySmall)
        for ((key, other) in matches) {
            val name = if (key.first == null) "This computer" else state.sharing.devices.find { it.id == key.first }?.name ?: continue
            Text("$name · ${other.branch} · ${other.history.first().take(10)}")
            Text(link.comparison(other), style = MaterialTheme.typography.bodySmall)
        }
        Text("Use Fetch, then Pull before starting Codex here.", style = MaterialTheme.typography.bodySmall)
    }
    report?.patch?.let { patch ->
        androidx.compose.foundation.text.selection.SelectionContainer {
            Text(patch, Modifier.fillMaxWidth().heightIn(max = 230.dp).verticalScroll(rememberScrollState()),
                fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
        }
    }
    report?.actions?.forEach { action ->
        OutlinedButton({
            if (action.op.needsConfirmation) pending = action else request(action.op, action.argument)
        }, enabled = enabled, modifier = Modifier.fillMaxWidth()) { Text(action.label) }
    }
}
