package app.ultima.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import app.ultima.domain.*
import app.ultima.presentation.TerminalsState

@Composable
internal fun AddProjectDialog(
    computer: String, local: Boolean, dismiss: () -> Unit, register: (ProjectOp, String) -> Unit,
) {
    var folder by remember { mutableStateOf("") }
    val valid = ProjectRequest(ProjectOp.IMPORT, argument = folder).valid() &&
        (local || !folder.startsWith(".") && '/' !in folder)
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("Add project") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(computer, style = MaterialTheme.typography.titleMedium)
                Text(if (local) "Enter an absolute path or a folder name in ~/Projects."
                    else "Enter a folder name in ~/Projects on the remote computer.")
                OutlinedTextField(folder, { folder = it }, singleLine = true,
                    modifier = Modifier.fillMaxWidth(), label = { Text(if (local) "Path or folder name" else "Folder name") })
                HorizontalDivider()
                Text("Or run this in the project folder in an Ultima terminal")
                SelectionContainer { Text("ultima initialize project", fontFamily = FontFamily.Monospace) }
            }
        },
        dismissButton = { TextButton(dismiss) { Text("Cancel") } },
        confirmButton = {
            TextButton({ register(ProjectOp.IMPORT, folder) }, enabled = valid) { Text("Import") }
            AppButton({ register(ProjectOp.CREATE, folder) }, enabled = valid) { Text("Create") }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ProjectGitPanel(
    project: ProjectRow, computer: String, device: String?, state: TerminalsState,
    report: ProjectGitReport?, enabled: Boolean, request: (ProjectOp, String) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    var pending by remember(report) { mutableStateOf<ProjectGitAction?>(null) }
    pending?.let { action ->
        ConfirmGitDialog(action, project, computer, enabled, { pending = null }) { argument ->
            pending = null
            request(action.op, argument)
        }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        for ((op, label) in listOf(ProjectOp.GIT_STATUS to "Status", ProjectOp.GIT_CHANGES to "Changes",
            ProjectOp.GIT_BRANCHES to "Branches", ProjectOp.GIT_SYNC to "Sync", ProjectOp.GIT_FETCH to "Fetch")) {
            AppOutlinedButton({ request(op, "") }, enabled = enabled) { Text(label) }
        }
        for (op in listOf(ProjectOp.GIT_COMMIT, ProjectOp.GIT_PUSH)) {
            val action = report?.actions?.find { it.op == op }
            val commit = op == ProjectOp.GIT_COMMIT
            AppOutlinedButton({
                if (action != null) pending = action
                else request(if (commit) ProjectOp.GIT_CHANGES else ProjectOp.GIT_SYNC, "")
            }, enabled = enabled) { Text(action?.label ?: if (commit) "Review commit" else "Review push") }
        }
        report?.pull?.let { token ->
            AppButton({ pending = ProjectGitAction(ProjectOp.GIT_PULL, "Pull fetched changes", token) },
                enabled = enabled) { Text("Pull") }
        }
    }
    if (report == null) {
        if (!state.busy) Text("Check status or fetch the upstream branch to review updates.", color = colors.onSurfaceVariant)
        return
    }
    Text(report.title, style = type.titleLarge)
    Text(report.summary, style = type.bodyLarge, color = colors.onSurfaceVariant)
    report.link?.let { link ->
        Text("Linked computers · last checked", style = type.titleMedium)
        val matches = state.gitLinks.filter { (key, other) -> key.first != device && other.repository == link.repository }
        if (matches.isEmpty()) Text("Open Sync for the same repository on another computer to compare commits.")
        for ((key, other) in matches) {
            val name = if (key.first == null) "This computer" else state.sharing.devices.find { it.id == key.first }?.name ?: continue
            Text("$name · ${other.branch} · ${other.history.first().take(10)}", style = type.titleSmall)
            Text(link.comparison(other), color = colors.onSurfaceVariant)
        }
    }
    report.patch?.let { patch ->
        SelectionContainer {
            val styled = buildAnnotatedString {
                patch.lines().forEachIndexed { index, line ->
                    if (index > 0) append("\n")
                    val tint = when {
                        line.startsWith("@@") -> colors.primary
                        line.startsWith("+") -> Color(0xFF17673D)
                        line.startsWith("-") -> colors.error
                        else -> colors.onSurface
                    }
                    withStyle(SpanStyle(color = tint)) { append(line) }
                }
            }
            Text(styled, Modifier.fillMaxWidth().background(colors.surfaceContainer, RoundedCornerShape(10.dp))
                .horizontalScroll(rememberScrollState()).padding(14.dp),
                fontFamily = FontFamily.Monospace, style = type.bodyMedium)
        }
    }
    Column {
        report.actions.filterNot { it.op == ProjectOp.GIT_COMMIT || it.op == ProjectOp.GIT_PUSH }.forEach { action ->
            HorizontalDivider(color = colors.outlineVariant)
            Row(Modifier.fillMaxWidth().clickable(enabled = enabled) {
                if (action.op.needsConfirmation) pending = action else request(action.op, action.argument)
            }.padding(horizontal = 10.dp, vertical = 13.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(action.label, Modifier.weight(1f), style = type.bodyLarge, color = colors.primary)
                Text("›", style = type.titleLarge, color = colors.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun ConfirmGitDialog(
    action: ProjectGitAction, project: ProjectRow, computer: String, enabled: Boolean,
    dismiss: () -> Unit, confirm: (String) -> Unit,
) {
    var text by remember(action) { mutableStateOf("") }
    val commit = action.op == ProjectOp.GIT_COMMIT
    val argument = if (action.op.needsText) "${action.argument} ${text.trim()}" else action.argument
    val valid = ProjectRequest(action.op, project.id, argument).valid()
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(action.label) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("${project.name} on $computer")
                if (action.op == ProjectOp.GIT_PULL) Text("Fast-forward the current branch to the fetched commit. This updates project files.")
                if (action.op.needsText) {
                    OutlinedTextField(text, { text = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                        label = { Text(if (commit) "Commit message" else "New branch name") })
                    if (!valid && text.isNotBlank()) Text(if (commit) "Use a single line of up to 300 bytes."
                        else "Use a branch name like feature/mobile.", color = MaterialTheme.colorScheme.error)
                }
            }
        },
        dismissButton = { TextButton(dismiss) { Text("Cancel") } },
        confirmButton = {
            AppButton({ confirm(argument) }, enabled = enabled && valid) {
                Text(when (action.op) {
                    ProjectOp.GIT_COMMIT -> "Confirm commit"
                    ProjectOp.GIT_PUSH -> "Confirm push"
                    ProjectOp.GIT_PULL -> "Confirm pull"
                    ProjectOp.GIT_CREATE -> "Create branch"
                    else -> "Confirm switch"
                })
            }
        },
    )
}
