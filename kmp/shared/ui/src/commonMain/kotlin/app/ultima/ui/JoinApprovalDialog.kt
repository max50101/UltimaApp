package app.ultima.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.ultima.domain.JoinApproval
import app.ultima.domain.JoinCheck
import app.ultima.domain.JoinRequestState
import app.ultima.presentation.*

/**
 * On a connected device, over any screen: a device asks to join this account by its ID (ADR-032).
 * Allow needs the code this device computed and the user's confirmation that the new device shows
 * the same one; pressing Allow on different codes would let a false server in.
 */
@Composable
internal fun JoinApprovalDialog(request: JoinApproval, state: ServerState, onIntent: (ServerIntent) -> Unit) {
    val code = request.code
    var same by remember(request.id, code) { mutableStateOf(false) }
    AlertDialog(
        // Only Allow or Decline end the request here; it expires by itself otherwise.
        onDismissRequest = {},
        modifier = Modifier.testTag("join-approval"),
        title = { Text("Allow ${request.deviceName} to join?") },
        text = {
            Column(
                Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                when {
                    code != null -> {
                        Text("Compare this code with the one ${request.deviceName} shows:")
                        Text(
                            JoinCheck.displayCode(code),
                            Modifier.testTag("approval-code"),
                            style = MaterialTheme.typography.displaySmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        ConsentCheck(same, "${request.deviceName} shows the same code", !state.busy) { same = it }
                        ScreenNote("If the codes differ, decline: something else may be posing as your server.")
                    }
                    request.state == JoinRequestState.READY_TO_COMPARE ->
                        Text("Another of your devices shows the check code for this request. Allow it there, or decline here.")
                    else ->
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                            Text("Waiting for ${request.deviceName} to show its code…", Modifier.weight(1f))
                        }
                }
                state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            AppButton(
                onClick = { onIntent(ServerIntent.AllowJoin(request.id)) },
                enabled = code != null && same && !state.busy,
            ) {
                Text("Allow")
            }
        },
        dismissButton = {
            TextButton(onClick = { onIntent(ServerIntent.DeclineJoin(request.id)) }, enabled = !state.busy) {
                Text("Decline")
            }
        },
    )
}
