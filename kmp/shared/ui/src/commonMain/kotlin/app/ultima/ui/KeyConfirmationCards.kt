package app.ultima.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.ultima.domain.JoinCheck
import app.ultima.domain.KeyCheck
import app.ultima.domain.KeyTrust
import app.ultima.domain.PairedDevice
import app.ultima.presentation.*

/**
 * Confirming device keys (ADR-042) as far as the user sees it. The server hands out every
 * device's keys and is not believed; what counts is a connection link made by a connected device,
 * or a number the user compared on two screens. The texts are written so that the comparison is
 * the thing asked for, not a step to click through.
 */

/** What this device thinks of [device]'s keys, in the device list. */
@Composable
internal fun KeyTrustBadge(device: PairedDevice) {
    when (device.trust) {
        KeyTrust.THIS_DEVICE -> Unit
        KeyTrust.CONFIRMED, KeyTrust.VOUCHED -> ScreenBadge("Confirmed", BadgeTone.GREEN)
        KeyTrust.UNCONFIRMED -> ScreenBadge("Not confirmed", BadgeTone.AMBER)
        KeyTrust.CHANGED -> ScreenBadge("Keys changed", BadgeTone.AMBER)
        KeyTrust.UNKNOWN -> ScreenBadge("Not checked")
        KeyTrust.REMOVED -> ScreenBadge("Removed")
    }
}

internal fun keyTrustLine(trust: KeyTrust): String =
    when (trust) {
        KeyTrust.THIS_DEVICE -> "This device"
        KeyTrust.CONFIRMED -> "Confirmed on this device"
        KeyTrust.VOUCHED -> "Confirmed by another of your devices"
        KeyTrust.UNCONFIRMED -> "Not confirmed: this device cannot tell that its keys are its own"
        KeyTrust.CHANGED -> "Its keys changed since you confirmed them: confirm it again"
        KeyTrust.UNKNOWN -> "Could not be checked now: the server did not answer"
        KeyTrust.REMOVED -> "Removed from your account: this device accepts nothing from it any more"
    }

/** Under the device list, while a device of the account is not confirmed: how to confirm it. */
@Composable
internal fun ConfirmDevicesNote(state: ServerState, ownKeys: Boolean, onIntent: (ServerIntent) -> Unit) {
    Column(Modifier.testTag("confirm-devices"), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (!ownKeys) {
            // Offering a comparison here would only end in a refusal.
            ScreenCallout(
                "This device has no usable keys of its own right now, so it can confirm no other device and none can confirm it. See the connection message above; unlock the system key store and start Ultima again, or sign in again on this device."
            )
            return@Column
        }
        ScreenCallout(
            "At least one device is not confirmed. The server tells this device which keys belong to it, and the server alone is not believed. Nothing is sent encrypted to a device that is not confirmed."
        )
        ScreenNote(
            "To confirm, open Ultima on both devices and compare a number: press the button here, then look at the other device. A device connected with a link from a connected device confirms itself. A device that keeps its credentials only until the app closes must be confirmed again after every start. The names in this list are what the server says; confirming is about keys, not names."
        )
        AppOutlinedButton(
            onClick = { onIntent(ServerIntent.CompareNumber) },
            enabled = !state.busy && state.join == null,
            modifier = Modifier.testTag("compare-number"),
        ) {
            Text("Compare a number with another device")
        }
    }
}

/** On the device that asked to compare: the number, and what to do with it on the other device. */
@Composable
internal fun KeyComparisonCard(state: ServerState, onIntent: (ServerIntent) -> Unit) {
    val join = state.join ?: return
    Card("key-comparison") {
        Text("Compare a number", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        when (join.stage) {
            JoinStage.COMPARE -> {
                Number(join.code.orEmpty(), "compare-code")
                ScreenNote(
                    "Another device of your account shows a number now. Look at both screens. Press Show the number there. Only if the two numbers are exactly the same, confirm it there and press Allow. If they differ, press Decline there: something may be standing between your devices."
                )
                TextButton(onClick = { onIntent(ServerIntent.CancelJoin) }, enabled = !state.busy) { Text("Cancel") }
            }
            JoinStage.DECLINED, JoinStage.EXPIRED, JoinStage.FAILED -> {
                Text(
                    when (join.stage) {
                        JoinStage.DECLINED -> "The other device declined. Nothing was confirmed."
                        JoinStage.EXPIRED -> "No device answered in time. Open Ultima on the other device and try again."
                        else -> state.error ?: "Comparing stopped. Nothing was confirmed."
                    },
                    color = MaterialTheme.colorScheme.error,
                )
                TextButton(onClick = { onIntent(ServerIntent.CancelJoin) }, enabled = !state.busy) { Text("Close") }
            }
            else -> {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    Text("Now go to another device of your account, with Ultima open, and press Show the number there.", Modifier.weight(1f))
                }
                TextButton(onClick = { onIntent(ServerIntent.CancelJoin) }, enabled = !state.busy) { Text("Cancel") }
            }
        }
    }
}

/**
 * After the other device allowed: this device was only told so by the server. It accepts the
 * other device's keys when its own user says the numbers were the same, and not otherwise.
 */
@Composable
internal fun KeyCheckCard(check: KeyCheck, state: ServerState, onIntent: (ServerIntent) -> Unit) {
    val number = JoinCheck.displayCode(check.code)
    Card("key-check") {
        Text(
            "Did your other device show this number?",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
        )
        Number(check.code, "key-check-code")
        ScreenNote(
            "Your other device showed a number before you pressed Allow there. Answer yes only if you looked at both and they were exactly the same. If they differed, or you did not compare, answer no: this device then keeps the other one as not confirmed, and you can compare again."
        )
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            AppButton(
                onClick = { onIntent(ServerIntent.AnswerKeyCheck(true)) },
                enabled = !state.busy,
                modifier = Modifier.testTag("key-check-same"),
            ) {
                Text("Yes, it showed $number")
            }
            TextButton(
                onClick = { onIntent(ServerIntent.AnswerKeyCheck(false)) },
                enabled = !state.busy,
                modifier = Modifier.testTag("key-check-different"),
            ) {
                Text("No, or I did not compare")
            }
        }
    }
}

@Composable
private fun Number(code: String, tag: String) {
    Text(
        JoinCheck.displayCode(code),
        Modifier.testTag(tag),
        style = MaterialTheme.typography.displaySmall,
        fontWeight = FontWeight.SemiBold,
    )
}

@Composable
private fun Card(tag: String, content: @Composable ColumnScope.() -> Unit) {
    Surface(
        Modifier.fillMaxWidth().softShadow(MaterialTheme.shapes.large).testTag(tag),
        color = MaterialTheme.colorScheme.surface,
        shape = MaterialTheme.shapes.large,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            Modifier.padding(24.dp).semantics { liveRegion = LiveRegionMode.Polite },
            verticalArrangement = Arrangement.spacedBy(12.dp),
            content = content,
        )
    }
}

/** A number comparison that ended in a way that does not happen by itself; stays until dismissed. */
@Composable
internal fun JoinWarningCard(warning: String, state: ServerState, onIntent: (ServerIntent) -> Unit) {
    Card("join-warning") {
        Text("A number comparison was cut short", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Text(warning, color = MaterialTheme.colorScheme.error)
        TextButton(
            onClick = { onIntent(ServerIntent.DismissJoinWarning) },
            enabled = !state.busy,
            modifier = Modifier.testTag("dismiss-join-warning"),
        ) {
            Text("I have read this")
        }
    }
}
