package app.ultima.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import app.ultima.domain.FocusPolicy
import app.ultima.presentation.FocusState

/** Filtering changes only the view; hidden and missing selected IDs remain in the policy. */
@Composable
internal fun FocusTaskSelection(
    state: FocusState,
    draft: FocusPolicy,
    onDraft: (FocusPolicy) -> Unit,
    onRemoveTask: (String) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    var selectedOnly by remember { mutableStateOf(false) }
    val tasks = remember(state.tasks) { state.tasks.associateBy { it.id } }
    val ids =
        remember(tasks, draft.taskIds, query, selectedOnly, state.policy.enabled) {
            (tasks.keys + draft.taskIds).filter { id ->
                (!(selectedOnly || state.policy.enabled) || id in draft.taskIds) &&
                    (query.isBlank() ||
                        (tasks[id]?.draft?.title ?: id).contains(query.trim(), true))
            }
        }
    OutlinedTextField(
        value = query,
        onValueChange = { query = it },
        label = { Text("Search focus tasks") },
        modifier = Modifier.fillMaxWidth(),
        singleLine = true,
    )
    if (!state.policy.enabled) {
        FilterChip(
            selected = selectedOnly,
            onClick = { selectedOnly = !selectedOnly },
            label = { Text("Show selected tasks only") },
        )
    }
    Text(
        "${draft.taskIds.size} selected · ${ids.size} shown",
        Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
    if (ids.isEmpty()) {
        Text(
            if (tasks.isEmpty() && draft.taskIds.isEmpty())
                "Create a task first, or use the time condition alone."
            else "No matching tasks. Hidden selections are kept."
        )
    } else {
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 320.dp).testTag("focus-task-list")) {
            items(ids, key = { it }) { id ->
                val title = tasks[id]?.draft?.title ?: "Missing/deleted task ($id)"
                Column(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
                    Row(Modifier.fillMaxWidth()) {
                        Checkbox(
                            checked = id in draft.taskIds,
                            onCheckedChange = { selected ->
                                onDraft(
                                    draft.copy(
                                        taskIds =
                                            if (selected) draft.taskIds + id else draft.taskIds - id
                                    )
                                )
                            },
                            enabled = !state.policy.enabled && !state.busy,
                            modifier =
                                Modifier.semantics {
                                    contentDescription = "Select $title for focus"
                                },
                        )
                        Text(title, Modifier.weight(1f).padding(top = 12.dp))
                    }
                    if (state.policy.enabled && id in state.policy.taskIds) {
                        TextButton(
                            onClick = { onRemoveTask(id) },
                            enabled = !state.busy && state.policy.taskIds.size > 1,
                            modifier =
                                Modifier.semantics {
                                    contentDescription = "Remove $title from focus"
                                },
                        ) {
                            Text("Remove from focus")
                        }
                    }
                }
            }
        }
    }
}
