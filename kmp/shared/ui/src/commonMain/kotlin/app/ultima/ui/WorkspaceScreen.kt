package app.ultima.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import app.ultima.presentation.WorkspaceState

@Composable
fun WorkspaceScreen(state: WorkspaceState, retry: () -> Unit) {
    MaterialTheme {
        Surface(Modifier.fillMaxSize()) {
            Column(
                Modifier.fillMaxSize()
                    .safeDrawingPadding()
                    .verticalScroll(rememberScrollState())
                    .padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text("Ultima", style = MaterialTheme.typography.headlineLarge)
                when (state) {
                    WorkspaceState.Loading -> CircularProgressIndicator()
                    is WorkspaceState.Ready -> {
                        Text(state.workspace.name, style = MaterialTheme.typography.headlineSmall)
                        Text("Your workspace is available offline.")
                        Text("Tasks, time and reminders are coming next.")
                    }
                    is WorkspaceState.Failed -> {
                        Text(
                            "Could not open local storage. Your data has been preserved.",
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        )
                        AppButton(onClick = retry) { Text("Retry") }
                    }
                }
            }
        }
    }
}
