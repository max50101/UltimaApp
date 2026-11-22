package app.ultima.ui

import androidx.compose.runtime.*
import app.ultima.domain.LinkedAccount

/** Screen-owned draft; its remembered fields survive connection/form visibility changes. */
internal class ServerPairingFormState(
    endpoint: MutableState<String>,
    pin: MutableState<String>,
    name: MutableState<String>,
    code: MutableState<String>,
    allowHttp: MutableState<Boolean>,
    linkGuest: MutableState<Boolean>,
    sessionOnly: MutableState<Boolean>,
    link: MutableState<String>,
    advanced: MutableState<Boolean>,
) {
    /** The pasted connection link (ADR-030); the manual fields are the Advanced alternative. */
    var link by link
    var advanced by advanced
    var endpoint by endpoint
    var pin by pin
    var name by name
    var code by code
    var allowHttp by allowHttp
    var linkGuest by linkGuest
    var sessionOnly by sessionOnly
}

@Composable
internal fun rememberServerPairingForm(
    account: LinkedAccount?,
    defaultName: String = "Desktop",
): ServerPairingFormState =
    ServerPairingFormState(
        remember(account?.connection) {
            mutableStateOf(account?.connection?.endpoint ?: "https://")
        },
        remember(account?.connection) {
            mutableStateOf(account?.connection?.certificatePin.orEmpty())
        },
        remember(account?.deviceName, defaultName) {
            mutableStateOf(account?.deviceName ?: defaultName)
        },
        remember { mutableStateOf("") },
        remember { mutableStateOf(account?.connection?.allowLoopbackHttp ?: false) },
        remember { mutableStateOf(false) },
        remember { mutableStateOf(false) },
        remember { mutableStateOf("") },
        remember { mutableStateOf(false) },
    )
