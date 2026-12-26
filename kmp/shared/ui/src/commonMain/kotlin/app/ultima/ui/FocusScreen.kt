package app.ultima.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.ultima.domain.*
import app.ultima.presentation.*

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FocusScreen(state: FocusState, onIntent: (FocusIntent) -> Unit) {
    var draft by remember(state.policy) { mutableStateOf(state.policy) }
    var confirmation by remember { mutableStateOf<FocusIntent?>(null) }
    val editable = !state.policy.enabled && !state.busy
    // A device that blocks websites only (ADR-037) never closes Steam, whatever the rule names.
    val closesApps = state.capability.closesApplications
    val closesSteam = closesApps && "steam" in state.policy.appIds
    val blocksSites = state.policy.appIds.any { it != "steam" }
    val statusTitle =
        when {
            state.error != null || state.decision.block && !state.enforcement.available ->
                "Protection unavailable"
            !state.policy.enabled -> "Focus is off"
            state.decision.block && state.enforcement.held -> "Waiting for the game to end"
            state.decision.block && state.enforcement.keptClosed == 0 && closesApps -> "Closing Steam"
            state.decision.block -> "Selected distractions are blocked"
            closesApps -> "Selected apps released"
            else -> "Selected websites released"
        }
    ScreenSurface {
        Column(
            Modifier.fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(28.dp)
                .testTag("focus-screen"),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            ScreenHeading(
                "Protect your focus",
                "Choose what releases your distractions. Stay in control of your day.",
                eyebrow = "YOUR ATTENTION, YOUR RULES",
            )
            ScreenDashboardColumns(
                first = {
                    ScreenSection(
                        "Your focus rule",
                        action = {
                            when {
                                state.policy.enabled -> ScreenBadge("Active", BadgeTone.GREEN)
                                state.policy.revision == 0L ->
                                    ScreenBadge("Setup required", BadgeTone.AMBER)
                                else -> ScreenBadge("Off")
                            }
                        },
                    ) {
                        FocusRuleSummary(draft)
                        FocusRuleEditor(state, draft, { draft = it }) {
                            confirmation = FocusIntent.RemoveTask(it)
                        }
                        ScreenNote(
                            if (closesApps)
                                "While the rule is unfinished, Ultima closes Steam and closes it again whenever it is started. Steam is not closed while a game started from it is running; it is closed when the game ends. Other users' processes and Snap are not covered. Ultima must stay open; a short moment between start and close remains. Selected websites are blocked through your desktop proxy setting in browsers that follow it."
                            else
                                "While the rule is unfinished, selected websites are blocked through the system proxy setting in browsers that follow it. This device does not close applications. If Ultima is closed while blocking, the block stays until Ultima is opened again."
                        )
                    }
                },
                second = {
                    ScreenSection(
                        "Protection on this device",
                        action = {
                            when {
                                statusTitle == "Protection unavailable" ->
                                    ScreenBadge("Unavailable", BadgeTone.AMBER)
                                !state.policy.enabled -> ScreenBadge("Not active", BadgeTone.AMBER)
                                state.decision.block -> ScreenBadge("Blocking", BadgeTone.GREEN)
                                else -> ScreenBadge("Released", BadgeTone.BLUE)
                            }
                        },
                    ) {
                        Text(
                            statusTitle,
                            style = MaterialTheme.typography.titleLarge,
                        )
                        if (state.enforcement.message.trimEnd('.') != statusTitle.trimEnd('.'))
                            ScreenNote(state.enforcement.message)
                        state.lastClosed?.let { ScreenNote("Steam was last closed at $it.") }
                        ScreenNote(state.capability.message)
                        ScreenCallout(
                            if (closesApps)
                                "Focus runs on this device. Remote task changes apply after sync; keep Ultima open so Steam stays closed."
                            else
                                "Focus runs on this device. Remote task changes apply after sync; keep Ultima open so the block is removed on release."
                        )
                        state.error?.let {
                            Text(
                                it,
                                color = MaterialTheme.colorScheme.error,
                                modifier =
                                    Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            )
                        }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            if (!state.policy.enabled) {
                                AppButton(
                                    onClick = { onIntent(FocusIntent.Save(draft)) },
                                    enabled = editable,
                                ) {
                                    Text("Save focus settings")
                                }
                                AppOutlinedButton(
                                    onClick = { confirmation = FocusIntent.Activate },
                                    enabled =
                                        !state.loading &&
                                            !state.busy &&
                                            state.policy.revision > 0 &&
                                            state.capability.available &&
                                            draft == state.policy,
                                ) {
                                    Text("Activate focus")
                                }
                            } else {
                                AppButton(
                                    onClick = { confirmation = FocusIntent.OverrideToday },
                                    enabled = !state.busy,
                                ) {
                                    Text("Override for today")
                                }
                                AppOutlinedButton(
                                    onClick = { confirmation = FocusIntent.Disable },
                                    enabled = !state.busy,
                                ) {
                                    Text("Disable focus")
                                }
                            }
                        }
                        TextButton(
                            onClick = { onIntent(FocusIntent.Reload) },
                            enabled = !state.busy,
                        ) {
                            Text("Retry focus services")
                        }
                        if (state.policy.enabled) {
                            ScreenNote(state.decision.reason)
                            ScreenNote(
                                if (closesApps)
                                    "Task set is fixed while active. Reopening a completed task can close Steam again. Deletion does not count as completion."
                                else
                                    "Task set is fixed while active. Reopening a completed task can block the websites again. Deletion does not count as completion."
                            )
                        }
                    }
                    ScreenSection { SharedFocusRules(state, onIntent) }
                },
            )
        }
        confirmation?.let { intent ->
            AlertDialog(
                onDismissRequest = { confirmation = null },
                title = {
                    Text(
                        when (intent) {
                            FocusIntent.Activate ->
                                if (closesSteam) "Activate focus and close Steam?"
                                else "Activate focus?"
                            is FocusIntent.RemoveTask -> "Remove this task from focus?"
                            else -> if (closesApps) "Release selected apps?" else "Release selected websites?"
                        }
                    )
                },
                text = {
                    Text(
                        if (intent == FocusIntent.Activate)
                            listOfNotNull(
                                    "Steam will be closed now and closed again whenever it is started while the release rule is unfinished. Activation is refused while a game is running, and Steam is never closed under a running game; it is closed when the game ends. Nothing is reopened on release. Closing Ultima or switching workspace stops the closing. This is voluntary and best effort, not launch prevention.".takeIf { closesSteam },
                                    "Selected websites will be blocked in browsers that follow the system proxy setting while the release rule is unfinished. Ultima changes your desktop proxy setting for this and restores it on release; if Ultima is killed, the block stays until Ultima is opened again."
                                        .takeIf { blocksSites },
                                )
                                .joinToString(" ")
                                .ifEmpty {
                                    "This device blocks websites only and this rule names none, so nothing will be blocked here."
                                }
                        else if (closesApps)
                            "This explicit change is recorded locally. Ultima stops closing Steam; nothing is reopened. Override lasts until midnight in the configured timezone; disabling stops future enforcement."
                        else
                            "This explicit change is recorded locally. Ultima removes the website block. Override lasts until midnight in the configured timezone; disabling stops future enforcement."
                    )
                },
                confirmButton = {
                    AppButton(
                        onClick = {
                            onIntent(intent)
                            confirmation = null
                        }
                    ) {
                        Text("Confirm focus change")
                    }
                },
                dismissButton = {
                    TextButton(onClick = { confirmation = null }) { Text("Cancel") }
                },
            )
        }
    }
}

/** The design's grey summary box: the rule in one sentence, as it stands in the editor below. */
@Composable
private fun FocusRuleSummary(draft: FocusPolicy) {
    val conditions =
        listOfNotNull(
            "Selected tasks are complete".takeIf { draft.tasksEnabled },
            "Time reaches ${draft.releaseTime}".takeIf { draft.timeEnabled },
        )
    Surface(
        Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(12.dp),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                when {
                    conditions.isEmpty() -> "No release condition is chosen yet"
                    conditions.size == 1 -> "Unlock when this condition is met"
                    draft.match == FocusMatch.ANY -> "Unlock when any condition is met"
                    else -> "Unlock when all conditions are met"
                },
                style = MaterialTheme.typography.titleSmall,
            )
            conditions.forEachIndexed { index, condition ->
                if (index > 0)
                    Text(
                        if (draft.match == FocusMatch.ANY) "OR" else "AND",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = WorkspaceStyle.accent,
                    )
                Text(
                    condition,
                    style = MaterialTheme.typography.labelLarge,
                    color = WorkspaceStyle.muted,
                )
            }
        }
    }
}
