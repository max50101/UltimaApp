package app.ultima.desktop

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.semantics.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import app.ultima.domain.*
import app.ultima.presentation.*
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

private fun JsonObject.value(key: String) = this[key]?.jsonPrimitive?.contentOrNull
private fun JsonObject.rows(key: String) = getValue(key).jsonArray.map { it.jsonObject }

internal suspend fun sendChatAction(payload: String, fetch: suspend (String) -> String) {
    val bytes = payload.encodeToByteArray()
    if (bytes.size <= 960) {
        check(fetch(payload) == "ok")
        return
    }
    val id = UUID.randomUUID().toString()
    val parts = Base64.getEncoder().encodeToString(bytes).chunked(880)
    parts.forEachIndexed { index, part ->
        val last = index == parts.lastIndex
        val prefix = if (last) "last" else "part"
        check(fetch("$prefix $id " + index * 880 + " $part") == if (last) "ok" else "next")
    }
}

@Composable
internal fun NativeChatScreen(
    state: TerminalsState, target: NativeChatTarget, send: (TerminalsIntent) -> Unit,
    theme: MutableState<Boolean> = remember { mutableStateOf(false) }, fetch: suspend (String) -> String,
) {
    var dark by theme
    val palette = if (dark) darkColorScheme(
        primary = Color(0xFF92BBFF), onPrimary = Color(0xFF10284B), background = Color(0xFF171D28),
        surface = Color(0xFF171D28), surfaceVariant = Color(0xFF232D3D), onSurface = Color(0xFFF3F6FC),
        onSurfaceVariant = Color(0xFFB5C4DA), primaryContainer = Color(0xFF294771), outlineVariant = Color(0xFF394860)
    ) else lightColorScheme(
        primary = Color(0xFF1558CE), onPrimary = Color.White, surface = Color.White, background = Color.White,
        surfaceVariant = Color(0xFFF3F5FA), onSurface = Color(0xFF151E30), onSurfaceVariant = Color(0xFF55647C),
        primaryContainer = Color(0xFFE6EFFF), outlineVariant = Color(0xFFDBE2EF), outline = Color(0xFFC9D5E9),
        surfaceContainer = Color.White, surfaceContainerLow = Color.White
    )
    MaterialTheme(colorScheme = palette) {
        Surface(Modifier.fillMaxSize()) {
            ChatWorkspace(state, target, send, fetch, dark) { dark = !dark }
        }
    }
}

@Composable
private fun ChatWorkspace(
    state: TerminalsState, target: NativeChatTarget, send: (TerminalsIntent) -> Unit, fetch: suspend (String) -> String,
    dark: Boolean, toggleTheme: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val jobs = rememberCoroutineScope()
    val gate = remember { Mutex() }
    var view by remember { mutableStateOf<JsonObject?>(null) }
    var models by remember { mutableStateOf(listOf<JsonObject>()) }
    var failure by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var paused by remember { mutableStateOf(false) }
    var gallery by remember { mutableStateOf(false) }
    var inspector by remember { mutableStateOf(false) }
    var ending by remember { mutableStateOf(false) }
    var collapsed by remember { mutableStateOf(false) }
    val project = state.projects[target.device]?.rows?.find { it.id == target.project }
    val chats = state.chats[target.device to target.project]?.rows.orEmpty()
    val host = state.sharing.starters.find { it.deviceId == target.device }?.name
        ?: if (target.device == null) "This computer" else "Remote computer"
    val title = chats.find { it.id == target.thread }?.name
    val firstPrompt = view?.rows("messages")?.firstOrNull { it.value("role") == "USER" }?.value("text")
    val heading = title?.takeUnless { it == "New chat" } ?: firstPrompt?.take(64) ?: "New chat"
    val connected = !paused && view?.value("connected") == "true"
    val signal = when {
        !connected -> colors.onSurfaceVariant
        dark -> Color(0xFF65DAA5)
        else -> Color(0xFF159668)
    }
    fun request(op: ProjectOp, arg: String = "") {
        if (!state.busy) send(TerminalsIntent.Project(target.device, ProjectRequest(op, target.project, arg)))
    }
    fun back() {
        send(TerminalsIntent.CloseChat)
        request(ProjectOp.CHATS)
    }
    suspend fun refresh() {
        val revision = view?.value("revision")
        val response = fetch(if (revision == null) "state" else "state $revision")
        if (response != "same") view = Json.parseToJsonElement(response).jsonObject
    }
    fun act(action: JsonObject, success: () -> Unit = {}) {
        if (busy || paused) return
        busy = true
        jobs.launch {
            try {
                gate.withLock {
                    sendChatAction(action.toString(), fetch)
                    success()
                    if (action.value("op") != "close") refresh()
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                paused = true
                failure = "Could not confirm the action. Check the chat before retrying."
            } finally { busy = false }
        }
    }
    LaunchedEffect(paused, gallery, state.projectResults, view?.value("active")) {
        if (paused || gallery || state.projectResults != null) return@LaunchedEffect
        while (isActive) {
            try {
                gate.withLock { refresh() }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                failure = "Chat unavailable. Reopen from Projects if access expired."
                paused = true
                break
            }
            delay(if (view?.value("active") == null) 2000L else if (target.device == null) 160L else 450L)
        }
    }
    LaunchedEffect(view != null) {
        if (view == null) return@LaunchedEffect
        try { models = Json.parseToJsonElement(fetch("models")).jsonArray.map { it.jsonObject } }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { /* Default model remains available. */ }
    }
    if (ending) AlertDialog(onDismissRequest = { ending = false },
        title = { Text("End this chat session?") },
        text = { Text("This stops Codex on $host for everyone viewing this chat. Saved history stays in Projects.") },
        confirmButton = { TextButton({
            ending = false
            act(buildJsonObject { put("op", "close") }, ::back)
        }) { Text("End session") } },
        dismissButton = { TextButton({ ending = false }) { Text("Cancel") } })
    if (gallery) ResultsButton({ gallery = false }, null, null, remote = target.device != null, fetch = fetch)
    BoxWithConstraints(Modifier.fillMaxSize().background(colors.background)) {
        val spacious = maxWidth >= 820.dp
        val wide = spacious && !collapsed
        val canInspect = maxWidth >= 960.dp
        val panel = inspector && canInspect
        Row(Modifier.fillMaxSize()) {
            if (wide) {
                Column(Modifier.width(256.dp).fillMaxHeight().background(colors.surfaceVariant)
                    .padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(::back, enabled = !busy && !state.busy) { Text("‹  Projects", fontSize = 14.sp) }
                        Spacer(Modifier.weight(1f))
                        IconButton({ collapsed = true }) {
                            Text("◫", Modifier.semantics { contentDescription = "Hide sidebar" }, fontSize = 22.sp)
                        }
                    }
                    Row(Modifier.padding(6.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Box(Modifier.size(42.dp).background(Brush.linearGradient(listOf(Color(0xFF9974FA),
                            Color(0xFF4F36CE))), RoundedCornerShape(13.dp)), Alignment.Center) {
                            Text(project?.name?.take(1)?.uppercase() ?: "C", color = Color.White,
                                fontWeight = FontWeight.Bold, fontSize = 20.sp)
                        }
                        Column {
                            Text(project?.name ?: "Codex", style = MaterialTheme.typography.titleLarge,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(host, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    OutlinedButton({ request(ProjectOp.CODEX) }, Modifier.fillMaxWidth(), enabled = !state.busy && !busy,
                        colors = ButtonDefaults.outlinedButtonColors(containerColor = colors.surface),
                        border = BorderStroke(1.dp, colors.outlineVariant), shape = RoundedCornerShape(10.dp)) {
                        Text("＋   New chat", Modifier.fillMaxWidth(), fontSize = 14.sp)
                    }
                    Text("Recent chats", Modifier.padding(start = 11.dp, top = 10.dp), fontSize = 13.sp,
                        color = colors.onSurfaceVariant)
                    LazyColumn(Modifier.weight(1f)) {
                        items(chats.size) { i ->
                            val chat = chats[i]
                            val selected = chat.id == target.thread
                            Surface(shape = RoundedCornerShape(10.dp),
                                color = if (selected) colors.primary.copy(alpha = .12f) else Color.Transparent) {
                                Row(Modifier.fillMaxWidth().clickable(!selected && !state.busy && !busy) {
                                    request(ProjectOp.CODEX, chat.id)
                                }.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(9.dp),
                                    verticalAlignment = Alignment.CenterVertically) {
                                    val tint = if (selected) colors.primary else colors.onSurfaceVariant
                                    Canvas(Modifier.size(15.dp)) {
                                        val stroke = 1.4.dp.toPx()
                                        drawOval(tint, size = size.copy(height = size.height * .8f),
                                            style = androidx.compose.ui.graphics.drawscope.Stroke(stroke))
                                        drawLine(tint, androidx.compose.ui.geometry.Offset(size.width * .2f, size.height * .73f),
                                            androidx.compose.ui.geometry.Offset(0f, size.height), stroke)
                                    }
                                    Text(if (selected) heading else chat.name, fontSize = 14.sp, maxLines = 2,
                                        color = if (selected) colors.primary else colors.onSurface,
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                        overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                    HorizontalDivider()
                    TextButton({ request(ProjectOp.RESULTS) }, enabled = !state.busy) { Text("Project results") }
                    TextButton({ request(ProjectOp.SHELL) }, enabled = !busy && !state.busy) { Text("Open terminal") }
                    TextButton(toggleTheme) { Text(if (dark) "Light theme" else "Dark theme", color = colors.onSurfaceVariant) }
                }
                VerticalDivider()
            }
            Column(Modifier.weight(1f).fillMaxHeight()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!wide && spacious) IconButton({ collapsed = false }) {
                        Text("◫", Modifier.semantics { contentDescription = "Show sidebar" }, fontSize = 22.sp)
                    }
                    if (!spacious) TextButton(::back, enabled = !busy && !state.busy) { Text("‹ Projects") }
                    Column(Modifier.weight(1f)) {
                        Text(heading, fontSize = 17.sp, fontWeight = FontWeight.SemiBold,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Box(Modifier.size(8.dp).background(signal, CircleShape))
                            Text(if (!connected) (if (view == null && !paused) "Connecting…" else "Disconnected")
                                else listOfNotNull(project?.name, host, project?.detail?.takeIf { it.isNotBlank() }).joinToString(" · "),
                                fontSize = 12.sp, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    Row(Modifier.background(colors.surfaceVariant, RoundedCornerShape(12.dp))
                        .border(1.dp, colors.outlineVariant, RoundedCornerShape(12.dp)).padding(4.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        if (spacious) Surface(shape = RoundedCornerShape(9.dp), shadowElevation = 1.dp) {
                            Text("Chat", Modifier.padding(horizontal = 15.dp, vertical = 7.dp), fontWeight = FontWeight.SemiBold)
                        }
                        Text("Terminal", Modifier.clickable(enabled = !busy && !state.busy) { request(ProjectOp.SHELL) }
                            .padding(horizontal = 12.dp, vertical = 7.dp), color = colors.onSurfaceVariant)
                    }
                    TextButton({ if (canInspect) inspector = !inspector else gallery = true }) {
                        Text("Results", color = if (panel) colors.primary else colors.onSurface, fontWeight = FontWeight.SemiBold)
                    }
                    var menu by remember { mutableStateOf(false) }
                    Box {
                        IconButton({ menu = true }) { Text("•••", Modifier.semantics { contentDescription = "Chat options" }) }
                        DropdownMenu(menu, { menu = false }) {
                            DropdownMenuItem({ Text(if (dark) "Light theme" else "Dark theme") }, { menu = false; toggleTheme() })
                            DropdownMenuItem({ Text("Project results") }, { menu = false; request(ProjectOp.RESULTS) })
                            DropdownMenuItem({ Text("End session", color = colors.error) },
                                { menu = false; ending = true }, enabled = !paused && !busy)
                        }
                    }
                }
                HorizontalDivider()
                if (state.busy || busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                val enabled = !busy && !state.busy && !paused && view?.value("connected") == "true"
                val active = view?.value("active")
                val error = failure ?: state.error ?: view?.value("error")
                if (error != null) Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(error, Modifier.weight(1f), color = colors.error)
                    if (paused) TextButton({ failure = null; paused = false }) { Text("Reconnect") }
                }
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    val current = view
                    if (current == null && !paused) CircularProgressIndicator()
                    if (current != null) Conversation(current, enabled, fetch, { gallery = true }) { act(it) }
                }
                Column(Modifier.align(Alignment.CenterHorizontally).widthIn(max = 810.dp).fillMaxWidth()
                    .padding(horizontal = 22.dp, vertical = 9.dp)) {
                    if (connected && (active != null || !view?.rows("approvals").isNullOrEmpty())) {
                        val status = when {
                            !view?.rows("approvals").isNullOrEmpty() -> "Waiting for your approval"
                            view?.value("status") == "WAITING_FOR_INPUT" -> "Waiting for your reply"
                            else -> "Codex · " + (view?.value("activity") ?: "Working…")
                        }
                        Row(Modifier.padding(bottom = 10.dp).semantics { liveRegion = LiveRegionMode.Polite },
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            CircularProgressIndicator(Modifier.size(15.dp), strokeWidth = 2.dp)
                            Text(status, fontSize = 14.sp, color = colors.primary)
                        }
                    }
                    Composer(models, active, enabled && (active != null || view?.value("status") == "IDLE"), ::act)
                    PermissionLine(view, project?.detail)
                }
            }
            if (panel) {
                VerticalDivider()
                Column(Modifier.width(276.dp).fillMaxHeight().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Chat results", style = MaterialTheme.typography.titleMedium)
                    var files by remember { mutableStateOf<List<PublishedFile>?>(null) }
                    var unavailable by remember { mutableStateOf(false) }
                    LaunchedEffect(view?.value("active"), gallery) {
                        if (!gallery) try { files = PublishedFile.parse(fetch("list")); unavailable = false }
                        catch (e: CancellationException) { throw e }
                        catch (_: Exception) { unavailable = true }
                    }
                    if (unavailable) Text("Results unavailable")
                    else if (files?.isEmpty() == true) Text("No files published in this session.")
                    LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        val listed = files.orEmpty()
                        items(listed.size) { i ->
                            val file = listed[i]
                            Column(Modifier.fillMaxWidth().clickable { gallery = true }) {
                                if (file.image) ResultPicture(file, true, fetch, Modifier.fillMaxWidth().height(132.dp))
                                Text(file.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                    Button({ gallery = true }, Modifier.fillMaxWidth()) { Text("Open gallery") }
                    TextButton({ request(ProjectOp.RESULTS) }) { Text("All project results") }
                }
            }
        }
    }
}

@Composable
private fun Conversation(view: JsonObject, enabled: Boolean, fetch: suspend (String) -> String,
                         openResults: () -> Unit, action: (JsonObject) -> Unit) {
    val messages = view.rows("messages")
    val approvals = view.rows("approvals")
    val list = rememberLazyListState()
    val colors = MaterialTheme.colorScheme
    val end = messages.size + approvals.size
    var follow by remember { mutableStateOf(true) }
    LaunchedEffect(list) {
        snapshotFlow { list.isScrollInProgress }.collect { scrolling ->
            if (!scrolling) follow = !list.canScrollForward
        }
    }
    val earlier = view.value("earlier") == "true"
    LaunchedEffect(view) {
        if (follow && end > 0) list.scrollToItem(if (earlier) end + 1 else end)
    }
    if (end == 0 && view.value("earlier") != "true") {
        Text("What should we work on?", style = MaterialTheme.typography.headlineSmall)
        return
    }
    LazyColumn(Modifier.widthIn(max = 810.dp).fillMaxSize(), state = list,
        contentPadding = PaddingValues(22.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
        if (earlier) item { Text("Showing recent messages only", color = colors.onSurfaceVariant) }
        items(messages.size) { i ->
            ChatMessage(messages[i], fetch, openResults)
        }
        items(approvals.size, key = { approvals[it].value("token")!! }) { i ->
            val approval = approvals[i]
            OutlinedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(when (approval.value("kind")) {
                        "COMMAND" -> "Allow Codex to run this command?"
                        "FILE_CHANGE" -> "Allow Codex to change these files?"
                        else -> "Allow additional permissions?"
                    }, style = MaterialTheme.typography.titleMedium)
                    approval.value("reason")?.let { Text(it) }
                    SelectionContainer {
                        Text(approval.value("details").orEmpty(),
                            Modifier.fillMaxWidth().background(colors.surfaceVariant, RoundedCornerShape(10.dp))
                                .heightIn(max = 260.dp).verticalScroll(rememberScrollState()).padding(12.dp),
                            fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium)
                    }
                    Row(Modifier.horizontalScroll(rememberScrollState())) {
                        for (choice in approval.getValue("choices").jsonArray.sortedBy {
                            listOf("ONCE", "TURN", "SESSION", "DECLINE").indexOf(it.jsonPrimitive.content)
                        }) {
                            val code = choice.jsonPrimitive.content
                            TextButton({ action(buildJsonObject {
                                put("op", "decide")
                                put("token", approval.value("token"))
                                put("decision", code)
                            }) }, enabled = enabled, colors = if (code == "ONCE" || code == "TURN")
                                ButtonDefaults.buttonColors() else ButtonDefaults.textButtonColors()) {
                                Text(when (code) {
                                    "ONCE" -> "Allow once"
                                    "TURN" -> "Allow for turn"
                                    "SESSION" -> "Allow for session"
                                    else -> "Decline"
                                })
                            }
                        }
                    }
                }
            }
        }
        item { Spacer(Modifier.height(1.dp)) }
    }
}

@Composable
private fun PermissionLine(view: JsonObject?, branch: String?) {
    val colors = MaterialTheme.colorScheme
    val policy = when (val mode = view?.value("approvalPolicy")) {
        "on-request" -> "On request"
        "on-failure" -> "On failure"
        "untrusted" -> "Untrusted commands"
        "never" -> "Never ask"
        else -> mode ?: "Unknown"
    }
    val sandbox = when (val mode = view?.value("sandbox")) {
        "workspaceWrite" -> "Workspace write"
        "readOnly" -> "Read only"
        "dangerFullAccess" -> "Full access"
        "externalSandbox" -> "External sandbox"
        else -> mode ?: "Sandbox unknown"
    }
    Row(Modifier.fillMaxWidth().padding(top = 8.dp, start = 6.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
        Canvas(Modifier.size(14.dp)) {
            val w = size.width
            val h = size.height
            drawPath(androidx.compose.ui.graphics.Path().apply {
                moveTo(w * .5f, 0f)
                lineTo(w * .93f, h * .18f)
                quadraticTo(w * .94f, h * .78f, w * .5f, h)
                quadraticTo(w * .06f, h * .78f, w * .07f, h * .18f)
                close()
            }, colors.onSurfaceVariant, style = androidx.compose.ui.graphics.drawscope.Stroke(1.35.dp.toPx()))
        }
        Text("Permissions · $policy · $sandbox", Modifier.weight(1f), fontSize = 12.sp,
            color = if (sandbox == "Full access") colors.error else colors.onSurfaceVariant)
        if (!branch.isNullOrBlank()) Text(branch, Modifier.widthIn(max = 140.dp), fontSize = 12.sp,
            color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun Composer(
    models: List<JsonObject>, active: String?, enabled: Boolean, act: (JsonObject, () -> Unit) -> Unit,
) {
    var draft by remember { mutableStateOf("") }
    var model by remember { mutableStateOf<JsonObject?>(null) }
    var effort by remember { mutableStateOf<String?>(null) }
    fun submit() {
        val text = draft
        if (!enabled || text.isBlank() || text.length > 65536) return
        act(buildJsonObject {
            put("op", if (active == null) "send" else "steer")
            put("text", text)
            if (active != null) put("turn", active) else {
                model?.let { put("model", it.value("id")) }
                effort?.let { put("effort", it) }
            }
        }) { if (draft == text) draft = "" }
    }
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant), shadowElevation = 4.dp) {
        Column(Modifier.padding(8.dp)) {
            BasicTextField(draft, { draft = it }, Modifier.fillMaxWidth().padding(11.dp).onPreviewKeyEvent {
                if (it.key != Key.Enter || it.isShiftPressed) false else {
                    if (it.type == KeyEventType.KeyDown) submit()
                    true
                }
            }, maxLines = 6, textStyle = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp,
                color = MaterialTheme.colorScheme.onSurface), cursorBrush = androidx.compose.ui.graphics.SolidColor(MaterialTheme.colorScheme.primary),
                decorationBox = { input ->
                    Box {
                        if (draft.isEmpty()) Text(if (active != null) "Add instructions…" else "Ask Codex…",
                            fontSize = 15.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        input()
                    }
                })
            if (draft.length > 65536) Text("Message too long", color = MaterialTheme.colorScheme.error)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) {
                    var choosing by remember { mutableStateOf(false) }
                    TextButton({ choosing = true }, enabled = models.isNotEmpty() && active == null) {
                        Text(model?.value("name") ?: "Codex default", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    DropdownMenu(choosing, { choosing = false }) {
                        DropdownMenuItem({ Text("Codex default") }, { model = null; effort = null; choosing = false })
                        for (option in models) DropdownMenuItem({ Text(option.value("name").orEmpty()) }, {
                            model = option
                            effort = option.value("defaultEffort")
                            choosing = false
                        })
                    }
                }
                val efforts = model?.get("efforts")?.jsonArray.orEmpty()
                if (efforts.isNotEmpty() && active == null) {
                    var choosing by remember { mutableStateOf(false) }
                    Box {
                        TextButton({ choosing = true }) { Text(effort ?: "Reasoning") }
                        DropdownMenu(choosing, { choosing = false }) {
                            for (level in efforts) DropdownMenuItem({ Text(level.jsonPrimitive.content) }, {
                                effort = level.jsonPrimitive.content
                                choosing = false
                            })
                        }
                    }
                }
                if (active != null) TextButton({ act(buildJsonObject {
                    put("op", "interrupt")
                    put("turn", active)
                }) {} }, enabled = enabled) { Text("Stop") }
                Button(::submit, enabled = enabled && draft.isNotBlank() && draft.length <= 65536,
                    contentPadding = PaddingValues(0.dp), modifier = Modifier.size(37.dp), shape = CircleShape) {
                    Text("↑", Modifier.semantics { contentDescription = if (active == null) "Send" else "Steer" }, fontSize = 21.sp)
                }
            }
        }
    }
}
