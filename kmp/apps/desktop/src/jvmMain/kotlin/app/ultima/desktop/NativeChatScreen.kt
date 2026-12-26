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
    state: TerminalsState, target: NativeChatTarget, send: (TerminalsIntent) -> Unit, fetch: suspend (String) -> String,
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
    val project = state.projects[target.device]?.rows?.find { it.id == target.project }
    val chats = state.chats[target.device to target.project]?.rows.orEmpty()
    val host = state.sharing.starters.find { it.deviceId == target.device }?.name
        ?: if (target.device == null) "This computer" else "Remote computer"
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
    LaunchedEffect(paused, gallery, state.projectResults) {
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
            delay(if (view?.value("active") == null) 2500L else if (target.device == null) 200L else 850L)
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
        val wide = maxWidth >= 800.dp
        val canInspect = maxWidth >= 960.dp
        val panel = inspector && canInspect
        Row(Modifier.fillMaxSize()) {
            if (wide) {
                Column(Modifier.width(232.dp).fillMaxHeight().background(colors.surfaceVariant.copy(alpha = .46f))
                    .padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    TextButton(::back, enabled = !busy && !state.busy) { Text("‹  Projects") }
                    Text(project?.name ?: "Codex", style = MaterialTheme.typography.titleLarge)
                    Text(host, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    Button({ request(ProjectOp.CODEX) }, Modifier.fillMaxWidth(), enabled = !state.busy && !busy) {
                        Text("+  New chat")
                    }
                    Text("Recent chats", style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                    LazyColumn(Modifier.weight(1f)) {
                        items(chats.size) { i ->
                            val chat = chats[i]
                            val selected = chat.id == target.thread
                            Surface(shape = RoundedCornerShape(10.dp),
                                color = if (selected) colors.primary.copy(alpha = .14f) else androidx.compose.ui.graphics.Color.Transparent) {
                                Text(chat.name, Modifier.fillMaxWidth().clickable(!selected && !state.busy && !busy) {
                                    request(ProjectOp.CODEX, chat.id)
                                }.padding(12.dp), maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                    TextButton({ request(ProjectOp.RESULTS) }, enabled = !state.busy) { Text("Project results") }
                }
                VerticalDivider()
            }
            Column(Modifier.weight(1f).fillMaxHeight()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    if (!wide) TextButton(::back, enabled = !busy && !state.busy) { Text("‹ Projects") }
                    Column(Modifier.weight(1f)) {
                        Text(chats.find { it.id == target.thread }?.name ?: "Codex",
                            style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(if (paused) "Disconnected" else view?.value("status")?.lowercase()?.replace('_', ' ')
                            ?.replaceFirstChar { it.uppercase() } ?: "Connecting…",
                            style = MaterialTheme.typography.labelMedium, color = colors.primary)
                    }
                    TextButton({ request(ProjectOp.SHELL) }, enabled = !busy && !state.busy) { Text("Terminal") }
                    TextButton({ if (canInspect) inspector = !inspector else gallery = true }) { Text("Results") }
                    var menu by remember { mutableStateOf(false) }
                    Box {
                        TextButton({ menu = true }) { Text("•••") }
                        DropdownMenu(menu, { menu = false }) {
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
                    if (current != null) Conversation(current, enabled) { act(it) }
                }
                Composer(models, active, enabled && (active != null || view?.value("status") == "IDLE"), ::act)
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
private fun Conversation(view: JsonObject, enabled: Boolean, action: (JsonObject) -> Unit) {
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
    LaunchedEffect(view) { if (follow && end > 0) list.scrollToItem(end) }
    if (end == 0 && view.value("earlier") != "true") {
        Text("What should we work on?", style = MaterialTheme.typography.headlineSmall)
        return
    }
    LazyColumn(Modifier.widthIn(max = 860.dp).fillMaxSize(), state = list,
        contentPadding = PaddingValues(22.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
        item { if (view.value("earlier") == "true") Text("Showing recent messages only", color = colors.onSurfaceVariant) }
        items(messages.size) { i ->
            val message = messages[i]
            val user = message.value("role") == "USER"
            Column(Modifier.fillMaxWidth(), horizontalAlignment = if (user) Alignment.End else Alignment.Start) {
                if (!user) Text("Codex", style = MaterialTheme.typography.labelLarge, color = colors.primary)
                SelectionContainer {
                    Column(if (user) Modifier.widthIn(max = 590.dp).background(colors.primary.copy(alpha = .11f),
                        RoundedCornerShape(18.dp)).padding(14.dp) else Modifier.padding(top = 5.dp)) {
                        Text(message.value("text").orEmpty(), style = MaterialTheme.typography.bodyLarge)
                        message.value("images")?.takeIf { it != "0" }?.let { Text("Images · $it") }
                    }
                }
            }
        }
        items(approvals.size, key = { approvals[it].value("token")!! }) { i ->
            val approval = approvals[i]
            OutlinedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Approval required · " + approval.value("kind")?.lowercase()?.replace('_', ' '),
                        style = MaterialTheme.typography.titleMedium)
                    approval.value("reason")?.let { Text(it) }
                    SelectionContainer {
                        Text(approval.value("details").orEmpty(),
                            Modifier.heightIn(max = 260.dp).verticalScroll(rememberScrollState()),
                            fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium)
                    }
                    Row(Modifier.horizontalScroll(rememberScrollState())) {
                        for (choice in approval.getValue("choices").jsonArray) {
                            val code = choice.jsonPrimitive.content
                            TextButton({ action(buildJsonObject {
                                put("op", "decide")
                                put("token", approval.value("token"))
                                put("decision", code)
                            }) }, enabled = enabled) {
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
    Surface(Modifier.padding(16.dp).fillMaxWidth(), shape = RoundedCornerShape(20.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant), shadowElevation = 3.dp) {
        Column(Modifier.padding(8.dp)) {
            TextField(draft, { draft = it }, Modifier.fillMaxWidth().onPreviewKeyEvent {
                if (it.key != Key.Enter || it.isShiftPressed) false else {
                    if (it.type == KeyEventType.KeyDown) submit()
                    true
                }
            }, placeholder = { Text(if (active != null) "Add instructions…" else "Ask Codex…") }, maxLines = 6,
                isError = draft.length > 65536,
                colors = TextFieldDefaults.colors(focusedContainerColor = MaterialTheme.colorScheme.surface,
                    unfocusedContainerColor = MaterialTheme.colorScheme.surface,
                    focusedIndicatorColor = androidx.compose.ui.graphics.Color.Transparent,
                    unfocusedIndicatorColor = androidx.compose.ui.graphics.Color.Transparent))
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
                Button(::submit, enabled = enabled && draft.isNotBlank() && draft.length <= 65536) {
                    Text(if (active == null) "Send ↑" else "Steer ↑")
                }
            }
        }
    }
}
