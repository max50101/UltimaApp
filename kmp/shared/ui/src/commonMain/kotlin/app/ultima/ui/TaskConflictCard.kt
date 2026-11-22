package app.ultima.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import app.ultima.domain.TaskSyncConflict
import app.ultima.presentation.*

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TaskConflictCard(
    conflict: TaskSyncConflict,
    busy: Boolean,
    onIntent: (ServerIntent) -> Unit,
) {
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Task needs review", style = MaterialTheme.typography.titleMedium)
            Text("Your draft: ${conflict.localTitle}")
            Text(
                when {
                    conflict.serverAbsent -> "Task has not been accepted by the server."
                    conflict.serverDeleted -> "The task was deleted on the server."
                    else -> "Server task: ${conflict.serverTitle}"
                }
            )
            var expanded by remember(conflict) { mutableStateOf(false) }
            TextButton(onClick = { expanded = !expanded }) {
                Text(if (expanded) "Hide details" else "Compare task details")
            }
            if (expanded)
                SelectionContainer {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Your draft: ${conflict.localDraft.reviewText()}")
                        if (!conflict.serverAbsent)
                            Text("Server version: ${conflict.serverDraft.reviewText()}")
                    }
                }
            Text(conflict.reason)
            Text(
                "Applying your draft places it at the end of its destination column. Rejected placement intent remains archived.",
                style = MaterialTheme.typography.bodySmall,
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                AppButton(
                    onClick = { onIntent(ServerIntent.Resolve(conflict.id, true)) },
                    enabled = !busy,
                ) {
                    Text(if (conflict.serverDeleted) "Keep draft as new task" else "Apply my draft")
                }
                AppOutlinedButton(
                    onClick = { onIntent(ServerIntent.Resolve(conflict.id, false)) },
                    enabled = !busy,
                ) {
                    Text(if (conflict.serverAbsent) "Discard local task" else "Use server version")
                }
            }
        }
    }
}

private fun app.ultima.domain.TaskDraft.reviewText(): String =
    "$title\n${status.label} · Area: ${area.ifBlank { "None" }} · Date: ${plannedDate.ifBlank { "None" }} · Estimate: ${estimateMinutes.ifBlank { "None" }}\nNotes: ${notes.ifBlank { "None" }}"
