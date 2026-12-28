package app.ultima.desktop

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.window.DialogWindow
import androidx.compose.ui.window.rememberDialogState
import app.ultima.domain.*
import app.ultima.presentation.*
import app.ultima.ui.DeviceNavigation
import app.ultima.ui.EmulatorScreen
import app.ultima.ui.ProjectAndroidActions
import app.ultima.ui.StopEmulatorDialog
import java.util.Base64
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

internal class AndroidClient(
    val exchange: suspend (String?, String, String) -> String,
    val source: (String) -> EmulatorSource,
) {
    // UI-thread only, one unlocked workspace. Never cache a failed read or an execution grant.
    private val detections = linkedMapOf<Pair<String, String>, Detection>()
    private class Detection(val revision: Long, val android: Boolean) {
        val checked = kotlin.time.TimeSource.Monotonic.markNow()
    }

    fun cached(device: String, project: String, revision: Long): Boolean? =
        detections[device to project]?.takeIf { it.revision == revision && it.checked.elapsedNow().inWholeSeconds < 60 }?.android

    fun record(device: String, project: String, revision: Long, android: Boolean) {
        detections[device to project] = Detection(revision, android)
        if (detections.size > 32) detections.remove(detections.keys.first())
    }
}

internal val LocalAndroidClient = staticCompositionLocalOf<AndroidClient?> { null }

// A failed catalog read says nothing about the project type. Keep a manual entry
// point for remote projects, but never request a build grant during detection.
@Composable
internal fun androidAvailable(
    state: TerminalsState, device: String?, project: String, deferRead: Boolean = false,
): Boolean? {
    val client = LocalAndroidClient.current ?: return false
    var available by remember(client, device, project) { mutableStateOf<Boolean?>(null) }
    val remote = device != null
    val online = !remote || !state.sharing.linked || state.sharing.relay == RelayState.ONLINE
    val revision = if (remote) state.projectCatalogRevision else 0L
    LaunchedEffect(client, device, project, online, revision, deferRead) {
        if (!online) return@LaunchedEffect
        if (device != null) {
            client.cached(device, project, revision)?.let {
                available = it
                return@LaunchedEffect
            }
            if (deferRead) return@LaunchedEffect
        }
        for (attempt in 0..1) {
            try {
                available = when (client.exchange(device, "D:$project", "detect")) {
                    "yes" -> true
                    "no" -> false
                    else -> null
                }
                if (device != null) available?.let { client.record(device, project, revision, it) }
                return@LaunchedEffect
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (!remote || attempt != 0 || (e is SyncFailure && e.accessDenied)) break
                delay(1200)
            }
        }
        if (available != true) available = null
    }
    return available
}

@Composable
internal fun rememberAndroidLauncher(
    state: TerminalsState, device: String?, row: ProjectRow, send: (TerminalsIntent) -> Unit,
): ProjectAndroidActions? {
    val android = androidAvailable(state, device, row.id)
    var open by remember(device, row.id) { mutableStateOf(false) }
    if (open) AndroidDialog(state, device, row.id, send, null) { open = false }
    if (android == false || (android == null && device == null)) return null
    return ProjectAndroidActions(confirmed = android == true) { open = true }
}

@Composable
internal fun AndroidDialog(
    state: TerminalsState, device: String?, project: String, send: (TerminalsIntent) -> Unit,
    attach: ((ByteArray) -> Unit)?, close: () -> Unit,
) {
    DialogWindow(onCloseRequest = close, title = "Ultima · Android",
        state = rememberDialogState(width = 450.dp, height = 740.dp)) {
        Surface(Modifier.fillMaxSize()) { AndroidPanel(state, device, project, send, attach, close) }
    }
}

@Composable
internal fun AndroidSplit(
    state: TerminalsState, target: NativeChatTarget, send: (TerminalsIntent) -> Unit, total: Dp,
    attach: (ByteArray) -> Unit, close: () -> Unit,
) {
    var width by remember { mutableStateOf(350.dp) }
    val density = LocalDensity.current
    val limit = (total * .4f).coerceIn(310.dp, 520.dp)
    Box(Modifier.width(9.dp).fillMaxHeight().draggable(rememberDraggableState { delta ->
        width = (width.coerceAtMost(limit) - with(density) { delta.toDp() }).coerceIn(310.dp, limit)
    }, Orientation.Horizontal), contentAlignment = Alignment.Center) {
        VerticalDivider()
        Box(Modifier.width(4.dp).height(36.dp).background(MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(4.dp)))
    }
    Box(Modifier.width(width.coerceAtMost(limit)).fillMaxHeight()) {
        AndroidPanel(state, target.device, target.project, send, attach, close)
    }
}

internal fun androidScreens(state: TerminalsState, device: String?): List<PaneScreen> {
    val keys = if (device == null) state.pane.screens.map { it.id }
        else state.pane.remote.filter { it.sourceDeviceId == device }.map(::remoteKey)
    return state.pane.items.filter { screen ->
        screen.key in keys && EMULATOR_SERIAL.matches(screen.key.substringAfterLast(':')) && AVD_ID.matches(screen.title)
    }
}

@Composable
private fun AndroidPanel(
    state: TerminalsState, device: String?, project: String, send: (TerminalsIntent) -> Unit,
    attach: ((ByteArray) -> Unit)?, close: () -> Unit,
) {
    val client = LocalAndroidClient.current ?: return
    val grant = if (device == null) "D:$project" else state.androidScopes[device to project]
    val colors = MaterialTheme.colorScheme
    val jobs = rememberCoroutineScope()
    val currentSend by rememberUpdatedState(send)
    val running = androidScreens(state, device)
    val starts = device == null || device in state.sharing.emulatorHosts
    var modules by remember { mutableStateOf(emptyList<String>()) }
    var profiles by remember { mutableStateOf<List<String>?>(null) }
    var selected by remember { mutableStateOf("-") }
    var module by remember { mutableStateOf("") }
    var step by remember { mutableStateOf("") }
    var failed by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    var sending by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var offline by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    val screen = running.singleOrNull { it.title == selected }
    val detached = screen != null && screen.key in state.pane.windows
    val serial = screen?.key?.substringAfterLast(':') ?: "-"
    var confirmStop by remember(selected, serial) { mutableStateOf(false) }
    val active = !sending && !working && module.isNotEmpty() && !offline
    val canStart = starts && selected in profiles.orEmpty() && screen == null
    val canUse = screen?.control == true

    DisposableEffect(client, project, device) {
        currentSend(TerminalsIntent.AndroidPanel(true))
        onDispose { currentSend(TerminalsIntent.AndroidPanel(false)) }
    }
    LaunchedEffect(screen?.key, detached) {
        send(TerminalsIntent.AndroidPanel(true, screen?.key?.takeUnless { detached }))
    }

    suspend fun exchange(query: String) = client.exchange(device, checkNotNull(grant), query)
    LaunchedEffect(grant, refresh) {
        if (grant == null) return@LaunchedEffect
        offline = false
        try {
            modules = Json.parseToJsonElement(exchange("info")).jsonArray.map { it.jsonPrimitive.content }
            check(modules.isNotEmpty())
            do {
                val status = Json.parseToJsonElement(exchange("status")).jsonObject
                fun field(key: String) = status.getValue(key).jsonPrimitive.content
                module = field("module").takeIf { it in modules } ?: modules.first()
                selected = field("avd")
                working = field("busy") == "true"
                failed = field("failed") == "true"
                step = field("step")
                if (working) delay(1000)
            } while (working)
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { offline = true; working = false }
    }
    LaunchedEffect(grant, starts, refresh) {
        profiles = null
        if (grant != null && starts) {
            try { profiles = exchange("profiles").lines().filter(AVD_ID::matches) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { profiles = emptyList() }
        }
    }

    fun action(op: String, name: String = selected, task: String = module) {
        if (sending) return
        val target = if (name == selected) serial else "-"
        sending = true
        error = null
        notice = null
        jobs.launch {
            try {
                when (val reply = exchange("$op $task $name $target")) {
                    "ok" -> {
                        if (op == "save") notice = "Screenshot saved in project Results"
                        else {
                            selected = name
                            module = task
                            if (op != "select") working = true
                            refresh++
                        }
                    }
                    "busy" -> { error = "Another build is running."; refresh++ }
                    "occupied" -> error = "Another project is using this emulator."
                    else -> {
                        check(op == "attach" && reply.length <= 262144)
                        checkNotNull(attach)(Base64.getDecoder().decode(reply))
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                error = if (device == null && e is SyncFailure) e.message
                    else "Check emulator access and refresh before retrying."
            } finally { sending = false }
        }
    }

    Column(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Android", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            if (grant != null) TextButton({ error = null; refresh++ }, enabled = !sending) { Text("Refresh") }
            IconButton(close, Modifier.semantics { contentDescription = "Close Android panel" }) {
                Text("×", style = MaterialTheme.typography.titleLarge)
            }
        }
        if (grant == null || offline) {
            Text(if (offline) "Android actions unavailable. Check your connection." else
                "Run this project’s Gradle wrapper on the selected computer. Only enable actions for a project you trust.")
            if (device != null) Button({ send(TerminalsIntent.Project(device, ProjectRequest(ProjectOp.ANDROID, project))) },
                enabled = !state.busy) { Text(if (offline) "Reconnect" else "Enable Android actions") }
            state.error?.let { Text(it, color = colors.error) }
            return@Column
        }
        if (module.isEmpty()) { LinearProgressIndicator(Modifier.fillMaxWidth()); return@Column }
        Row(verticalAlignment = Alignment.CenterVertically) {
            var devices by remember { mutableStateOf(false) }
            var options by remember { mutableStateOf(false) }
            Box(Modifier.weight(1f)) {
                OutlinedButton({ devices = true }, Modifier.fillMaxWidth(), enabled = active) {
                    Text(if (selected == "-") "Choose emulator ▾" else "$selected ▾", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                DropdownMenu(devices, { devices = false }) {
                    val names = running.map { it.title }
                    for (item in running) DropdownMenuItem({
                        Text("●  " + item.title + " · " + item.key.substringAfterLast(':'))
                    }, { devices = false; action("select", item.title) }, enabled = names.count { it == item.title } == 1)
                    if (starts && profiles == null) DropdownMenuItem({ Text("Looking for saved devices…") }, {}, enabled = false)
                    for (name in profiles.orEmpty() - names.toSet()) DropdownMenuItem({ Text("$name · Stopped") },
                        { devices = false; action("select", name) })
                    if (running.isEmpty() && profiles?.isEmpty() == true)
                        DropdownMenuItem({ Text("No devices found. Check Android CLI.") }, {}, enabled = false)
                    if (!starts) DropdownMenuItem({ Text("Remote starts disabled") }, {}, enabled = false)
                }
            }
            Box {
                TextButton({ options = true }, enabled = active) { Text("Actions ▾") }
                DropdownMenu(options, { options = false }) {
                    Text(module, Modifier.padding(12.dp), style = MaterialTheme.typography.labelMedium)
                    if (modules.size > 1) modules.forEach { path ->
                        DropdownMenuItem({ Text("Select $path") }, { options = false; action("select", task = path) })
                    }
                    HorizontalDivider()
                    for ((op, label) in listOf("build" to "Build Debug", "test" to "Run unit tests",
                        "release" to "Build Release", "install" to "Install debug APK", "start" to "Start emulator")) {
                        DropdownMenuItem({ Text(label) }, { options = false; action(op) },
                            enabled = when (op) { "start" -> canStart; "install" -> canUse; else -> true })
                    }
                    if (screen != null && canUse) DropdownMenuItem({ Text("Stop emulator", color = colors.error) },
                        { options = false; confirmStop = true }, enabled = starts)
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Button({ action("run") }, Modifier.weight(1f), enabled = active && (canUse || canStart)) {
                Text("▶  Run App")
            }
            if (screen != null) {
                TextButton({
                    send(if (detached) TerminalsIntent.AttachScreen(screen.key, show = false)
                        else TerminalsIntent.DetachScreen(screen.key))
                }) { Text(if (detached) "Bring back" else "Pop out ↗") }
            }
        }
        if (sending || working) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (step.isNotBlank()) Text(step, color = if (failed) colors.error else colors.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall, maxLines = 3, overflow = TextOverflow.Ellipsis)
        error?.let { Text(it, color = colors.error, style = MaterialTheme.typography.bodySmall) }
        notice?.let { Text(it, color = colors.primary, style = MaterialTheme.typography.bodySmall) }
        if (screen == null || detached) {
            Box(Modifier.fillMaxWidth().weight(1f).background(colors.surfaceVariant, RoundedCornerShape(18.dp))
                .padding(16.dp), contentAlignment = Alignment.Center) {
                Text(when {
                    detached -> "Open in a separate window"
                    working -> "Working on the project computer…"
                    selected == "-" -> "Choose a device to run the app, or build and test from Actions."
                    canStart -> "Run App will start $selected and install the debug build."
                    device != null -> "Check emulator sharing and remote starts on the host."
                    else -> state.pane.tools?.message ?: "Check the Android SDK and refresh."
                }, color = colors.onSurfaceVariant)
            }
        } else {
            if (!screen.control) Text("View only · Enable emulator control on the host.", style = MaterialTheme.typography.bodySmall)
            val input: (ScreenInput) -> Unit = { send(TerminalsIntent.ScreenEvent(it, screen.key)) }
            key(screen.key, screen.title) {
                EmulatorScreen(screen, input, { _, modifier, size ->
                    EmulatorPicture(remember(client) { client.source(screen.key) }, modifier, size, true)
                }, Modifier.fillMaxWidth().weight(1f), framed = true)
                DeviceNavigation(screen, input)
            }
        }
        if (screen != null) {
            if (confirmStop) StopEmulatorDialog(screen, { confirmStop = false }) {
                confirmStop = false
                send(TerminalsIntent.StopAvd(screen.key, screen.title))
            }
            state.pane.stopError?.takeIf { it.first == screen.key }?.let { Text(it.second, color = colors.error) }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceEvenly) {
                if (attach != null) FilledTonalButton({ action("attach") }, enabled = canUse && !sending) { Text("Attach screen") }
                TextButton({ action("save") }, enabled = canUse && !sending) { Text("Save to Results") }
            }
        }
    }
}
