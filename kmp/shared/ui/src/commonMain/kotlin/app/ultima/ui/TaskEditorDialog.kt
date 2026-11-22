package app.ultima.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import app.ultima.domain.*
import app.ultima.presentation.*

@Composable
internal fun TaskEditorDialog(
    editor: TaskEditor,
    busy: Boolean,
    error: String?,
    onIntent: (BoardIntent) -> Unit,
) {
    val draft = editor.draft
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    Dialog(onDismissRequest = { if (!busy) onIntent(BoardIntent.DismissEditor) }) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.widthIn(max = 560.dp).fillMaxWidth().heightIn(max = 760.dp),
        ) {
            Column(
                Modifier.padding(20.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    if (editor.original == null) "New task" else "Task details",
                    style = MaterialTheme.typography.headlineSmall,
                )
                OutlinedTextField(
                    draft.title,
                    { onIntent(BoardIntent.Draft(draft.copy(title = it))) },
                    label = { Text("Title") },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth().focusRequester(focus).testTag("task-title"),
                )
                OutlinedTextField(
                    draft.notes,
                    { onIntent(BoardIntent.Draft(draft.copy(notes = it))) },
                    label = { Text("Notes") },
                    enabled = !busy,
                    minLines = 2,
                    maxLines = 5,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    draft.area,
                    { onIntent(BoardIntent.Draft(draft.copy(area = it))) },
                    label = { Text("Area") },
                    enabled = !busy,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                var statusMenu by remember { mutableStateOf(false) }
                Box {
                    AppOutlinedButton(onClick = { statusMenu = true }, enabled = !busy) {
                        Text("Status: ${draft.status.label}")
                    }
                    DropdownMenu(statusMenu, { statusMenu = false }) {
                        TaskStatus.entries.forEach { status ->
                            DropdownMenuItem(
                                text = { Text(status.label) },
                                onClick = {
                                    statusMenu = false
                                    onIntent(BoardIntent.Draft(draft.copy(status = status)))
                                },
                            )
                        }
                    }
                }
                OutlinedTextField(
                    draft.plannedDate,
                    { onIntent(BoardIntent.Draft(draft.copy(plannedDate = it))) },
                    label = { Text("Planned date (YYYY-MM-DD)") },
                    enabled = !busy,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    draft.estimateMinutes,
                    { onIntent(BoardIntent.Draft(draft.copy(estimateMinutes = it))) },
                    label = { Text("Estimate in minutes") },
                    enabled = !busy,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                error?.let {
                    Text(
                        it,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = { onIntent(BoardIntent.DismissEditor) }, enabled = !busy) {
                        Text("Cancel")
                    }
                    AppButton(onClick = { onIntent(BoardIntent.Save) }, enabled = !busy) {
                        Text(if (busy) "Saving…" else "Save task")
                    }
                }
            }
        }
    }
}
