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
import app.ultima.domain.JoinKind
import app.ultima.domain.JoinRequestState
import app.ultima.presentation.*

/**
 * On a connected device, over any screen: a device asks to join this account by its ID (ADR-032).
 * Allow needs the code this device computed and the user's confirmation that the new device shows
 * the same one; pressing Allow on different codes would let a false server in.
 *
 * ADR-034: a device of the account signing in again is named as such, with what allowing does to
 * its previous sign-in. A device removed from the account, and a request that claims to be this
 * very device, can only be declined.
 *
 * ADR-042: the same number also speaks for both devices' keys, so the comparison is what confirms
 * them. A device that is already connected may ask only for that; allowing then changes nothing
 * about its sign-in.
 *
 * The device shows a number only for the one request the user asks it for, here, with "Show the
 * number": every number shown is a guess the server gets at the comparison, so none is given
 * unasked. The tick box below belongs to one request and one number and starts empty for each.
 */
@Composable
internal fun JoinApprovalDialog(request: JoinApproval, state: ServerState, onIntent: (ServerIntent) -> Unit) {
    val code = request.code
    var same by remember(request.id, code) { mutableStateOf(false) }
    val barred = request.kind == JoinKind.REMOVED || request.kind == JoinKind.THIS_DEVICE
    AlertDialog(
        // Only Allow or Decline end the request here; it expires by itself otherwise.
        onDismissRequest = {},
        modifier = Modifier.testTag("join-approval"),
        title = {
            Text(
                when (request.kind) {
                    JoinKind.NEW -> "Allow ${request.deviceName} to join?"
                    JoinKind.AGAIN -> "${request.deviceName} is signing in again"
                    JoinKind.REMOVED -> "${request.deviceName} was removed from this account"
                    JoinKind.THIS_DEVICE -> "A request uses this device's identity"
                    JoinKind.CONFIRM -> "Confirm ${request.deviceName}?"
                }
            )
        },
        text = {
            Column(
                Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // What happened to the request before this one, so that this one is not taken for it.
                state.joinWarning?.let { Text(it, Modifier.testTag("approval-warning"), color = MaterialTheme.colorScheme.error) }
                if (request.kind == JoinKind.AGAIN)
                    Text("Allowing gives ${request.deviceName} a new sign-in. Its previous sign-in stops working.")
                if (request.kind == JoinKind.CONFIRM)
                    Text("${request.deviceName} is already connected to your account and asks to compare a number. Allowing tells both devices that the keys the server shows for the other one are really its own. Nothing about its sign-in changes.")
                when {
                    request.kind == JoinKind.REMOVED ->
                        Text("It cannot sign in with the account ID. Decline this request. To bring the device back, connect it with a connection link.")
                    request.kind == JoinKind.THIS_DEVICE ->
                        Text("Another device asks to sign in as this one. Decline this request.")
                    code != null -> {
                        Text("Compare this code with the one ${request.deviceName} shows:")
                        Text(
                            JoinCheck.displayCode(code),
                            Modifier.testTag("approval-code"),
                            style = MaterialTheme.typography.displaySmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        ConsentCheck(same, "${request.deviceName} shows the same code", !state.busy) { same = it }
                        ScreenNote("Look at both screens before you tick the box. If the codes differ, decline: something else may be posing as your server, or standing between your devices.")
                    }
                    request.state == JoinRequestState.WAITING_FOR_APPROVER ->
                        Text("Press Show the number only if you started this on ${request.deviceName} yourself, just now. This device then shows a number to compare with the one on ${request.deviceName}. If you did not start it, decline.")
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
            if (!barred && request.state == JoinRequestState.WAITING_FOR_APPROVER)
                AppButton(
                    onClick = { onIntent(ServerIntent.ShowJoinNumber(request.id)) },
                    enabled = !state.busy,
                    modifier = Modifier.testTag("show-join-number"),
                ) {
                    Text("Show the number")
                }
            else if (!barred)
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
