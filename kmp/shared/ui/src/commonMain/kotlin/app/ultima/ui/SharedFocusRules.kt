package app.ultima.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.ultima.domain.SharedFocusRule
import app.ultima.presentation.*

private data class RuleImportReview(val rule: SharedFocusRule, val localRevision: Long)

@Composable
internal fun SharedFocusRules(state: FocusState, onIntent: (FocusIntent) -> Unit) {
    var selected by remember { mutableStateOf<RuleImportReview?>(null) }
    Text("Shared focus rules", style = MaterialTheme.typography.titleMedium)
    ScreenNote(
        "Publish saved settings to your paired account. Imports are disabled local copies; each desktop chooses whether to activate. Activation and override settings stay on this device; activity facts sync separately. Native executable mappings never leave it."
    )
    if (!state.sharing.linked) ScreenNote("Pair this workspace in Server to share rules.")
    else {
        AppButton(
            onClick = { onIntent(FocusIntent.Publish(state.policy.revision)) },
            enabled = !state.busy && state.policy.revision > 0,
        ) {
            Text("Publish saved focus rule")
        }
        if (state.sharing.pending)
            Text("Publication queued; use Sync now in Server, or wait for automatic sync.")
        state.sharing.message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        ScreenNote(
            "Up to 50 cached device publications. A newer publication never changes your active local rule."
        )
        state.sharing.rules.forEach { rule ->
            OutlinedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        "${rule.deviceName} · Revision ${rule.revision}",
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Text(
                        "${rule.policy.match.name} · ${rule.policy.taskIds.size} selected tasks · ${rule.policy.releaseTime} ${rule.policy.zoneId}"
                    )
                    AppOutlinedButton(
                        onClick = { selected = RuleImportReview(rule, state.policy.revision) },
                        enabled = !state.busy && !state.policy.enabled,
                    ) {
                        Text("Review shared rule")
                    }
                }
            }
        }
        if (state.policy.enabled)
            ScreenNote("Disable local focus before importing another device's rule.")
    }
    FocusActivityHistory(state, onIntent)
    selected?.let { review ->
        val rule = review.rule
        AlertDialog(
            onDismissRequest = { selected = null },
            title = { Text("Import rule from ${rule.deviceName}?") },
            text = {
                Column(
                    Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        "This replaces saved local settings and stays disabled. Activation requires a separate local confirmation and a supported application mapping."
                    )
                    Text(
                        "Match: ${rule.policy.match.name}; task condition: ${rule.policy.tasksEnabled}; time condition: ${rule.policy.timeEnabled}"
                    )
                    Text(
                        "Daily release: ${rule.policy.releaseTime} ${rule.policy.zoneId}; apps: ${rule.policy.appIds.joinToString()}"
                    )
                    val tasks = state.tasks.associateBy { it.id }
                    Text(
                        "Selected tasks: " +
                            rule.policy.taskIds.joinToString {
                                tasks[it]?.draft?.title ?: "Missing task ($it)"
                            }
                    )
                }
            },
            confirmButton = {
                AppButton(
                    onClick = {
                        onIntent(FocusIntent.Import(rule.id, rule.revision, review.localRevision))
                        selected = null
                    },
                    enabled = !state.busy && !state.policy.enabled,
                ) {
                    Text("Import disabled rule")
                }
            },
            dismissButton = { TextButton(onClick = { selected = null }) { Text("Cancel") } },
        )
    }
}
