package app.ultima.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import app.ultima.domain.*
import app.ultima.presentation.*

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun FocusRuleEditor(
    state: FocusState,
    draft: FocusPolicy,
    onDraft: (FocusPolicy) -> Unit,
    onRemoveTask: (String) -> Unit,
) {
    val editable = !state.policy.enabled && !state.busy
    Text("Release when", style = MaterialTheme.typography.titleMedium)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        FocusMatch.entries.forEach { match ->
            FilterChip(
                selected = draft.match == match,
                onClick = { onDraft(draft.copy(match = match)) },
                enabled = editable,
                label = {
                    Text(
                        if (match == FocusMatch.ANY) "ANY condition (OR)"
                        else "ALL conditions (AND)"
                    )
                },
            )
        }
    }
    FocusToggle(draft.tasksEnabled, "Selected tasks are all Done", editable) {
        onDraft(draft.copy(tasksEnabled = it))
    }
    if (draft.tasksEnabled) {
        FocusTaskSelection(state, draft, onDraft, onRemoveTask)
    }
    FocusToggle(draft.timeEnabled, "Local time reaches the daily release time", editable) {
        onDraft(draft.copy(timeEnabled = it))
    }
    if (draft.timeEnabled) {
        ScreenFormColumns(
            first = {
                OutlinedTextField(
                    draft.releaseTime,
                    { onDraft(draft.copy(releaseTime = it)) },
                    label = { Text("Daily release (HH:mm)") },
                    enabled = editable,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            second = {
                OutlinedTextField(
                    draft.zoneId,
                    { onDraft(draft.copy(zoneId = it)) },
                    label = { Text("IANA timezone") },
                    enabled = editable,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
        )
        ScreenNote(
            "Each local midnight resets the time condition and today's override. Gaps advance to the next valid time; repeated times use the first occurrence."
        )
    }
    state.day?.let {
        Text("Today's release: ${it.releaseLabel}")
        it.notice?.let { notice -> ScreenNote(notice) }
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    Text("Distractions", style = MaterialTheme.typography.titleMedium)
    state.capability.applications.forEach { app ->
        FocusToggle(app.id in draft.appIds, app.name, editable && app.available) { selected ->
            onDraft(
                draft.copy(appIds = if (selected) draft.appIds + app.id else draft.appIds - app.id)
            )
        }
        ScreenNote(app.detail)
    }
    FocusWebsites(state, draft, editable, onDraft)
}

/** User-entered website targets; they live in the same id list as catalogued distractions. */
@Composable
private fun FocusWebsites(
    state: FocusState,
    draft: FocusPolicy,
    editable: Boolean,
    onDraft: (FocusPolicy) -> Unit,
) {
    val custom = draft.appIds.mapNotNull(::focusSiteDomain).sorted()
    if (!state.capability.websites && custom.isEmpty()) return
    var input by remember { mutableStateOf("") }
    var rejected by remember { mutableStateOf(false) }
    custom.forEach { domain ->
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(domain, Modifier.weight(1f).padding(vertical = 8.dp))
            TextButton(
                onClick = { onDraft(draft.copy(appIds = draft.appIds - "site:$domain")) },
                enabled = editable,
            ) {
                Text("Remove $domain")
            }
        }
    }
    if (!state.capability.websites) {
        Text("Website blocking is unavailable on this device; these websites are not blocked.")
        return
    }
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OutlinedTextField(
            input,
            {
                input = it
                rejected = false
            },
            label = { Text("Website to block (example.com)") },
            enabled = editable,
            singleLine = true,
            isError = rejected,
            modifier = Modifier.weight(1f),
        )
        AppOutlinedButton(
            onClick = {
                val id = focusSiteId(input)
                rejected = id == null
                if (id != null) {
                    onDraft(draft.copy(appIds = draft.appIds + id))
                    input = ""
                }
            },
            enabled = editable && input.isNotBlank(),
        ) {
            Text("Add website")
        }
    }
    if (rejected) Text("Enter a domain such as example.com.", color = MaterialTheme.colorScheme.error)
    ScreenNote("The domain and all its subdomains are blocked.")
}

@Composable
private fun FocusToggle(
    checked: Boolean,
    text: String,
    enabled: Boolean,
    onChange: (Boolean) -> Unit,
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Checkbox(
            checked,
            onChange,
            enabled = enabled,
            modifier = Modifier.semantics { contentDescription = text },
        )
        Text(text, Modifier.weight(1f).padding(vertical = 8.dp))
    }
}
