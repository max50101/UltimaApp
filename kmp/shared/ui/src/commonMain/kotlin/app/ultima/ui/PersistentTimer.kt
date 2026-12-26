package app.ultima.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import app.ultima.domain.*
import app.ultima.presentation.*

/** Bottom dock reserves its own layout space so scrolling/focus is never hidden behind it. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PersistentTimer(
    state: ActivityState,
    onIntent: (ActivityIntent) -> Unit,
    workspaceActions: @Composable () -> Unit = {},
) {
    Surface(
        Modifier.fillMaxWidth()
            .testTag("persistent-timer")
            .softShadow(RoundedCornerShape(17.dp), 18),
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(17.dp),
        border = BorderStroke(1.dp, if (darkSurface) WorkspaceStyle.line else Color.White),
    ) {
        Column(
            Modifier.padding(horizontal = 18.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val current = state.time.current
                val label: @Composable () -> Unit = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Box(
                            Modifier.size(38.dp)
                                .background(WorkspaceStyle.soft, RoundedCornerShape(12.dp)),
                            contentAlignment = Alignment.Center,
                        ) {
                            WorkspaceIcon(WorkspaceDestination.TIME, WorkspaceStyle.accent)
                        }
                        Column(Modifier.widthIn(max = 360.dp)) {
                            Text(
                                current?.activity ?: "No active timer",
                                style = MaterialTheme.typography.titleSmall,
                            )
                            Text(
                                if (current == null) "Make room for your next focused session"
                                else "${current.status.name.lowercase()} · on this device",
                                style = MaterialTheme.typography.bodySmall,
                                color = WorkspaceStyle.muted,
                            )
                            if (current?.estimated == true)
                                Text(
                                    "Includes estimated time after restart/reboot.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            if (current?.clockChanged == true)
                                Text(
                                    "Clock continuity changed; review the session.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                        }
                    }
                }
                val controls: @Composable () -> Unit = {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                        itemVerticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (current != null) {
                            Text(
                                formatElapsed(current.elapsedMillis),
                                style = MaterialTheme.typography.headlineSmall,
                                modifier = Modifier.padding(end = 8.dp),
                            )
                            AppOutlinedButton(
                                onClick = {
                                    onIntent(
                                        if (current.status == TimerStatus.RUNNING)
                                            ActivityIntent.Pause(current.id)
                                        else ActivityIntent.Resume(current.id)
                                    )
                                },
                                enabled = !state.busy,
                            ) {
                                Text(
                                    if (current.status == TimerStatus.RUNNING) "Pause" else "Resume"
                                )
                            }
                            AppOutlinedButton(
                                onClick = { onIntent(ActivityIntent.Stop(current.id)) },
                                enabled = !state.busy,
                            ) {
                                Text("Stop")
                            }
                        }
                        TextButton(
                            onClick = {
                                onIntent(ActivityIntent.Navigate(WorkspaceDestination.TIME))
                            }
                        ) {
                            Text(if (current == null) "Track time" else "History")
                        }
                    }
                }
                if (maxWidth >= 760.dp)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        Box(Modifier.weight(1f)) { label() }
                        controls()
                    }
                else
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        label()
                        controls()
                    }
            }
            workspaceActions()
        }
    }
}
