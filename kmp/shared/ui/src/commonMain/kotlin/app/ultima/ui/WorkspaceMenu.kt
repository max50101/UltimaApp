package app.ultima.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** Workspace commands stay in the application root; this component only displays their menu. */
@Composable
fun WorkspaceMenu(
    name: String,
    enabled: Boolean,
    canLogout: Boolean,
    open: () -> Unit,
    create: () -> Unit,
    logout: () -> Unit,
    onExpanded: (Boolean) -> Unit = {},
) {
    var expanded by remember { mutableStateOf(false) }
    // The desktop app hides its native terminal widget while this menu could be drawn over it.
    LaunchedEffect(expanded && enabled) { onExpanded(expanded && enabled) }
    Box {
        AppOutlinedButton(
            onClick = { expanded = true },
            enabled = enabled,
            shape = RoundedCornerShape(10.dp),
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
            modifier = Modifier.semantics { contentDescription = "Workspace actions for $name" },
        ) {
            Column(Modifier.widthIn(max = 180.dp), horizontalAlignment = Alignment.Start) {
                Text(
                    "Workspace",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    name,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.labelLarge,
                )
            }
            Spacer(Modifier.width(16.dp))
            Text("▾", Modifier.clearAndSetSemantics {})
        }
        DropdownMenu(expanded = expanded && enabled, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(
                text = { Text("Open workspace") },
                onClick = {
                    expanded = false
                    open()
                },
            )
            DropdownMenuItem(
                text = { Text("New local workspace") },
                onClick = {
                    expanded = false
                    create()
                },
            )
            if (canLogout) {
                HorizontalDivider()
                DropdownMenuItem(
                    text = { Text("Log out") },
                    onClick = {
                        expanded = false
                        logout()
                    },
                )
            }
        }
    }
}
