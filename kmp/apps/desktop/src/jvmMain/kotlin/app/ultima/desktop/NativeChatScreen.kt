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
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import app.ultima.domain.*
import app.ultima.platform.desktop.ChatImages
import app.ultima.platform.desktop.chooseTransferFile
import app.ultima.platform.desktop.pasteTransferImage
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.ImageBitmap
import java.awt.Toolkit
import java.awt.datatransfer.Clipboard
import java.awt.datatransfer.DataFlavor
import app.ultima.presentation.*
import app.ultima.ui.LocalAppearance
import app.ultima.ui.LocalChangeAppearance
import app.ultima.ui.ThemeMode
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

private fun JsonObject.value(key: String) = this[key]?.jsonPrimitive?.contentOrNull
private fun JsonObject.rows(key: String) = getValue(key).jsonArray.map { it.jsonObject }

private class UploadInterrupted(cause: Exception) : Exception(cause)

private class ReceiptUnavailable(val id: String, cause: Exception) : Exception(cause)

internal suspend fun sendChatAction(
    action: JsonObject, remote: Boolean = false, fetch: suspend (String) -> String,
) {
    val payload = action.toString()
    val bytes = payload.encodeToByteArray()
    // A single "last" with offset zero also gets a receipt on existing hosts.
    // Closing destroys the live chat and therefore cannot be checked afterwards.
    if (bytes.size <= 960 && (!remote || action.value("op") == "close")) {
        check(fetch(payload) == "ok")
        return
    }
    val id = UUID.randomUUID().toString()
    val encoded = Base64.getEncoder().encodeToString(bytes)
    val size = if ("images" in action) 240_000 else 880
    var offset = 0
    // Keep the only executable fragment small enough for a direct request. Large fragments
    // require a reverse transfer, which can be busy or lose its acknowledgement.
    while (encoded.length - offset > 880) {
        val end = minOf(offset + size, encoded.length - 4)
        val query = "part $id $offset " + encoded.substring(offset, end)
        for (attempt in 0..2) {
            try {
                check(fetch(query) == "next")
                break
            } catch (e: SyncFailure) {
                if (attempt == 2) throw UploadInterrupted(e)
                delay(500L * (attempt + 1))
            }
        }
        offset = end
    }
    try {
        check(fetch("last $id $offset " + encoded.substring(offset)) == "ok")
    } catch (e: SyncFailure) {
        // Never replay a send or steer. A newer host can confirm it without executing it again.
        val receipt = try {
            fetch("receipt $id")
        } catch (lost: SyncFailure) {
            throw ReceiptUnavailable(id, lost)
        }
        if (receipt != "ok") throw e
    }
}

@Composable
internal fun NativeChatScreen(
    state: TerminalsState, target: NativeChatTarget, send: (TerminalsIntent) -> Unit,
    chatDraft: ChatDraft = rememberChatDraft(target),
    exchange: suspend (String, String) -> String,
) {
    val appearance = LocalAppearance.current
    val change = LocalChangeAppearance.current
    val dark = appearance.workspace.isDark()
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
            // Only project gallery operations use the independent history grant. Inline images,
            // messages and chat actions always belong to the live chat.
            val resultsScope = when {
                target.scope == null -> null
                target.device == null -> "P:" + target.project
                else -> state.chatResultsScope
            }
            // Reset the old snapshot, history cursors and polling jobs when the grant rotates.
            key(target) {
                ChatWorkspace(state, target, send, resultsScope, { query ->
                    // Before a project grant is requested, a clicked link can only
                    // resolve against publications of this exact chat session.
                    val scope = target.scope ?: throw SyncFailure("Waiting for chat access.")
                    exchange(if (isGalleryQuery(query) && resultsScope != null) resultsScope else scope, query)
                }, dark, chatDraft) {
                    change?.invoke(appearance.copy(workspace = if (dark) ThemeMode.LIGHT else ThemeMode.DARK))
                }
            }
        }
    }
}

@Composable
private fun ChatWorkspace(
    state: TerminalsState, target: NativeChatTarget, send: (TerminalsIntent) -> Unit,
    resultsScope: String?, fetch: suspend (String) -> String,
    dark: Boolean, chatDraft: ChatDraft, toggleTheme: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val jobs = rememberCoroutineScope()
    val gate = chatDraft.gate
    var view by remember { mutableStateOf<JsonObject?>(null) }
    var access by remember { mutableStateOf<String?>(null) }
    var models by remember { mutableStateOf(listOf<JsonObject>()) }
    var failure by chatDraft.failure
    var pending by chatDraft.pending
    var busy by chatDraft.busy
    val preview = target.scope == null
    var paused by remember { mutableStateOf(target.openError != null) }
    var accessDenied by remember { mutableStateOf(false) }
    val relayDown = target.device != null && state.sharing.linked && state.sharing.relay != RelayState.ONLINE
    var waitingForHost by remember { mutableStateOf(false) }
    var retryingRead by remember { mutableStateOf(false) }
    var refreshAfterAction by chatDraft.refreshAfterAction
    var gallery by remember { mutableStateOf(false) }
    var inspector by remember { mutableStateOf(false) }
    // Chat and Android reads share one request slot. Let the active chat go first.
    val android = if (preview) false else androidAvailable(state, target.device, target.project, deferRead = view == null && !paused)
    var emulator by remember { mutableStateOf(false) }
    var screenshot by remember { mutableStateOf<ByteArray?>(null) }
    var ending by remember { mutableStateOf(false) }
    var collapsed by chatDraft.collapsed
    var files by remember { mutableStateOf<List<PublishedFile>?>(null) }
    var unavailable by remember { mutableStateOf(false) }
    var refreshResults by remember { mutableStateOf(0) }
    var changes by remember { mutableStateOf(false) }
    val edits = remember(view) { chatEdits(view?.rows("messages").orEmpty()) }
    val project = state.projects[target.device]?.rows?.find { it.id == target.project }
    val chats = state.chats[target.device to target.project]?.rows.orEmpty()
    val starter = state.sharing.starters.find { it.deviceId == target.device }
    val host = starter?.name
        ?: if (target.device == null) "This computer" else "Remote computer"
    val row = chats.find { it.id == target.thread }
    val title = row?.name
    val firstPrompt = (view ?: chatDraft.transcript)?.rows("messages")?.firstOrNull { it.value("role") == "USER" }?.value("text")
    val heading = title?.takeUnless { it == "New chat" } ?: firstPrompt?.take(64) ?: title ?: project?.name ?: "Codex"
    val connected = !relayDown && !paused && !retryingRead && view?.value("connected") == "true"
    val ping = state.sharing.chatPing?.takeIf { connected && it.device == target.device }
    val quality = ping?.let {
        when {
            it.millis < 150 -> "Good"
            it.millis < 400 -> "Fair"
            else -> "Slow"
        }
    }
    val signal = when {
        !connected -> colors.onSurfaceVariant
        quality == "Slow" -> colors.error
        quality == "Fair" -> if (dark) Color(0xFFFFC266) else Color(0xFF976000)
        dark -> Color(0xFF65DAA5)
        else -> Color(0xFF159668)
    }
    fun request(op: ProjectOp, arg: String = "") {
        if (!state.busy || (state.readingProject && op == ProjectOp.CODEX && arg.isNotEmpty()))
            send(TerminalsIntent.Project(target.device, ProjectRequest(op, target.project, arg)))
    }
    // Only an explicit reconnect may obtain a new grant. Never repeat a message or approval.
    fun reopen(password: String = "") {
        waitingForHost = false
        if (state.busy || busy) return
        send(TerminalsIntent.Project(target.device, ProjectRequest(ProjectOp.CODEX, target.project, target.thread),
            password, forChat = target))
    }
    if (waitingForHost) {
        if (starter == null) {
            LaunchedEffect(Unit) {
                send(TerminalsIntent.Reconnect)
                delay(30_000)
                waitingForHost = false
            }
        } else if (starter.needsPassword) {
            app.ultima.ui.StartPasswordDialog(starter, onDismiss = { waitingForHost = false },
                reconnectChat = true, onSubmit = ::reopen)
        } else if (!state.busy && !busy) {
            LaunchedEffect(Unit) { reopen() }
        }
    }
    fun openResults(sidePanel: Boolean = false) {
        if (preview || (state.busy && resultsScope == null)) return
        if (sidePanel) inspector = true else gallery = true
        // A remote chat alone grants no project history. Only an explicit open or retry
        // may request it, using the same password and cooldown as Projects → Results.
        if (target.device != null && (resultsScope == null || unavailable) && !state.busy) {
            send(TerminalsIntent.Project(target.device, ProjectRequest(ProjectOp.RESULTS, target.project),
                forChat = target))
        }
        refreshResults++
    }
    fun back() {
        send(TerminalsIntent.CloseChat)
        if (!preview && (target.device == null || target.device to target.project !in state.chats)) request(ProjectOp.CHATS)
    }
    suspend fun refresh() {
        // A tab may display its transcript immediately, but actions stay disabled until
        // this exact grant receives a fresh host response, even for an unchanged chat.
        val previous = view ?: chatDraft.lastRead?.takeIf { it.first == target }?.second
        val revision = previous?.value("revision")
        val response = fetch(if (revision == null) "state" else "state $revision")
        currentCoroutineContext().ensureActive()
        if (response == "same") {
            view = checkNotNull(previous)
        } else {
            val fresh = Json.parseToJsonElement(response).jsonObject
            view = fresh
            chatDraft.lastRead = if (target.device != null && fresh.value("connected") == "true" &&
                fresh.rows("approvals").isEmpty()) target to fresh else null
            // The read-only fallback never includes a cursor or actionable approval.
            chatDraft.transcript = buildJsonObject {
                put("messages", fresh.getValue("messages"))
                put("earlier", fresh.value("earlier") == "true")
                put("approvals", JsonArray(emptyList()))
            }
        }
        // Poll only the receipt after a lost reply. A renewed grant for this thread
        // may confirm it even if the previous connection died during the send.
        val delivery = pending ?: return
        val confirmed = try {
            fetch("receipt ${delivery.id}") == "ok"
        } catch (_: SyncFailure) {
            if (++delivery.misses < 3) return
            false
        }
        pending = null
        if (confirmed) {
            if (delivery.op == "send") access = null
            delivery.success()
        } else failure = unconfirmedAction(delivery.op)
    }
    fun act(action: JsonObject, success: () -> Unit = {}) {
        if (preview || busy || pending != null || paused || retryingRead || relayDown) return
        busy = true
        failure = null
        val op = action.value("op")
        // A submitted message belongs to the chat even during a visit to Settings.
        val scope = if (op == "send" || op == "steer" || op == "queue" || op == "unqueue") chatDraft.scope else jobs
        scope.launch {
            try {
                gate.withLock {
                    val sending = op == "send"
                    val request = if (sending && access != null) buildJsonObject {
                        action.forEach { (k, v) -> put(k, v) }
                        put("access", access)
                    } else action
                    withContext(Dispatchers.IO) { sendChatAction(request, target.device != null, fetch) }
                    if (sending) access = null
                    success()
                }
            } catch (e: CancellationException) { throw e }
            catch (_: UploadInterrupted) {
                failure = "Upload interrupted. Message not sent. Your draft is ready to retry."
            } catch (lost: ReceiptUnavailable) {
                pending = PendingDelivery(lost.id, op, success)
            } catch (_: Exception) {
                failure = unconfirmedAction(op)
            } finally {
                busy = false
                if (op != "close") refreshAfterAction++
            }
        }
    }
    // A failed read after a successful send must never be treated as a failed send.
    val localPaused = target.device == null && paused
    LaunchedEffect(gallery, relayDown, waitingForHost, accessDenied, localPaused, refreshAfterAction) {
        if (preview || gallery || waitingForHost || accessDenied || localPaused) return@LaunchedEffect
        if (relayDown) {
            chatDraft.lastRead = null
            paused = true
            return@LaunchedEffect
        }
        var retries = 0
        var backoff = 4_000L
        while (isActive) {
            try {
                gate.withLock { refresh() }
                retries = 0
                backoff = 4_000L
                paused = false
                retryingRead = false
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                val denied = e is SyncFailure && e.accessDenied
                if (target.device != null && !denied && !paused && retries < 2) {
                    retryingRead = true
                    retries++
                    delay(750L * retries)
                    continue
                }
                retryingRead = false
                paused = true
                if (target.device == null || denied) {
                    chatDraft.lastRead = null
                    accessDenied = denied
                    break
                }
                // Retry only state reads with the existing grant. A relay return wakes this immediately.
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(32_000L)
                continue
            }
            delay(if (view?.value("active") == null) 2000L else if (target.device == null) 160L else 450L)
        }
    }
    LaunchedEffect(view != null, paused) {
        if (view == null || paused) return@LaunchedEffect
        val known = chatDraft.modelCatalog?.takeIf { it.first == target }
        if (known != null) {
            models = known.second
            return@LaunchedEffect
        }
        try {
            models = Json.parseToJsonElement(fetch("models")).jsonArray.map { it.jsonObject }
            if (target.device != null) chatDraft.modelCatalog = target to models
        }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { /* Default model remains available. */ }
    }
    LaunchedEffect(resultsScope, view?.value("active"), gallery, inspector, refreshResults, paused) {
        if (resultsScope == null || gallery || paused) return@LaunchedEffect
        while (isActive) {
            try {
                val listed = PublishedFile.parse(fetch("list"))
                ensureActive()
                files = listed
                unavailable = false
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                files = null
                unavailable = true
                break
            }
            delay(if (inspector) 4500L else 15000L)
        }
    }
    LaunchedEffect(gallery, resultsScope, state.error) {
        if (gallery && resultsScope == null && state.error != null) gallery = false
    }
    if (changes) AlertDialog(onDismissRequest = { changes = false },
        title = { Text("Changes in this chat") },
        text = {
            Column {
                Text("Completed file edits reported by Codex in the loaded messages.", color = colors.onSurfaceVariant)
                LazyColumn(Modifier.padding(top = 12.dp)) { items(edits.size) { ChangeRow(edits[it]) } }
            }
        },
        confirmButton = { TextButton({ changes = false }) { Text("Done") } })
    if (ending) AlertDialog(onDismissRequest = { ending = false },
        title = { Text("End this chat session?") },
        text = { Text("This stops Codex on $host for everyone viewing this chat. Saved history stays in Projects.") },
        confirmButton = { TextButton({
            ending = false
            act(buildJsonObject { put("op", "close") }) {
                chatDraft.lastRead = null
                send(TerminalsIntent.CloseChat)
                request(ProjectOp.CHATS)
            }
        }) { Text("End session") } },
        dismissButton = { TextButton({ ending = false }) { Text("Cancel") } })
    if (gallery && resultsScope != null) key(resultsScope) {
        ResultsButton({ gallery = false }, null, null, remote = target.device != null,
            onCount = { unavailable = it == null }, fetch = fetch)
    }
    BoxWithConstraints(Modifier.fillMaxSize().background(colors.background)) {
        val spacious = maxWidth >= 820.dp
        val inline = emulator && maxWidth >= 875.dp
        val wide = spacious && !collapsed && (!inline || maxWidth >= 1260.dp)
        val canInspect = maxWidth >= 960.dp
        val panel = inspector && canInspect && !emulator
        if (emulator && !inline) AndroidDialog(state, target.device, target.project, send,
            { screenshot = it; emulator = false }) { emulator = false }
        Row(Modifier.fillMaxSize()) {
            if (wide) {
                ChatSidebar(state, target, heading, host, signal, busy,
                    view?.rows("approvals").orEmpty().size, files?.size, edits.size, dark,
                    ::back, { collapsed = true }, toggleTheme, { changes = true }, { openResults() }, send, ::request)
                VerticalDivider()
            }
            Column(Modifier.weight(1f).fillMaxHeight()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!wide && spacious && !inline) IconButton({ collapsed = false },
                        Modifier.semantics { contentDescription = "Show sidebar" }) {
                        Glyph(ChatGlyph.PANEL, colors.onSurfaceVariant, 21)
                    }
                    if (!spacious || (inline && !wide)) TextButton(::back, enabled = !busy && state.canNavigateProjects) { Text("‹ Projects") }
                    Column(Modifier.weight(1f)) {
                        Text(heading, fontSize = 17.sp, fontWeight = FontWeight.SemiBold,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Box(Modifier.size(8.dp).background(signal, CircleShape))
                            Text(when {
                                connected -> listOfNotNull(project?.name, host, project?.detail?.takeIf { it.isNotBlank() }).joinToString(" · ")
                                paused -> "Disconnected"
                                view == null && chatDraft.transcript != null -> "Updating chat…"
                                else -> "Connecting…"
                            },
                                Modifier.weight(1f, fill = false), fontSize = 12.sp, color = colors.onSurfaceVariant,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (ping != null) {
                                val route = state.sharing.streamRoute.takeIf { it.isNotBlank() }
                                Text(listOfNotNull(route, "${ping.millis} ms", quality).joinToString(" · "),
                                    color = signal, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                    Row(Modifier.background(colors.surfaceVariant, RoundedCornerShape(12.dp))
                        .border(1.dp, colors.outlineVariant, RoundedCornerShape(12.dp)).padding(4.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        if (spacious) Surface(shape = RoundedCornerShape(9.dp), shadowElevation = 1.dp) {
                            Row(Modifier.padding(horizontal = 13.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                                Glyph(ChatGlyph.CHAT, size = 17)
                                Text("Chat", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                        Row(Modifier.clickable(enabled = !preview && !busy && !state.busy) { request(ProjectOp.SHELL) }
                            .padding(horizontal = 12.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                            Glyph(ChatGlyph.TERM, colors.onSurfaceVariant, 17)
                            Text("Terminal", fontSize = 14.sp, color = colors.onSurfaceVariant)
                        }
                    }
                    if (spacious) VerticalDivider(Modifier.padding(horizontal = 6.dp).height(24.dp))
                    if (android == true || emulator) TextButton({
                        inspector = false
                        emulator = !emulator
                    }) { Text(if (emulator) "Hide device" else "Android") }
                    TextButton({ emulator = false; if (panel) inspector = false else openResults(sidePanel = canInspect) },
                        enabled = !preview && (!state.busy || panel),
                        colors = ButtonDefaults.textButtonColors(contentColor = if (panel) colors.primary else colors.onSurface)) {
                        Glyph(ChatGlyph.IMAGES)
                        Spacer(Modifier.width(7.dp))
                        Text("Results", fontWeight = FontWeight.SemiBold)
                    }
                    var menu by remember { mutableStateOf(false) }
                    Box {
                        IconButton({ menu = true }, Modifier.semantics { contentDescription = "Chat options" }) {
                            Glyph(ChatGlyph.MORE, size = 21)
                        }
                        DropdownMenu(menu, { menu = false }) {
                            DropdownMenuItem({ Text(if (dark) "Light theme" else "Dark theme") }, { menu = false; toggleTheme() })
                            DropdownMenuItem({ Text("Changes") }, { menu = false; changes = true }, enabled = edits.isNotEmpty())
                            if (android == true || (target.device != null && android == null))
                                DropdownMenuItem({ Text("Android Actions") }, {
                                    menu = false
                                    inspector = false
                                    emulator = true
                                })
                            DropdownMenuItem({ Text("Project results") }, { menu = false; openResults() }, enabled = !preview && !state.busy)
                            DropdownMenuItem({ Text("End session", color = colors.error) },
                                { menu = false; ending = true }, enabled = connected && !busy)
                            HorizontalDivider(Modifier.padding(horizontal = 12.dp), color = colors.outlineVariant)
                            Column(Modifier.width(244.dp).padding(horizontal = 16.dp, vertical = 6.dp)) {
                                if (connected) UsageLimits(fetch, inMenu = true)
                                else Text("Codex limits · Offline", color = colors.onSurfaceVariant, fontSize = 13.sp)
                            }
                        }
                    }
                }
                HorizontalDivider()
                if (state.busy || busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                val enabled = !busy && pending == null && !state.busy && connected
                val active = view?.value("active")
                val error = when {
                    !paused && pending != null -> "Checking delivery…"
                    !paused -> failure ?: state.error ?: view?.value("error")
                    waitingForHost && starter == null -> "Waiting for the computer…"
                    waitingForHost -> "Reconnecting to chat…"
                    state.busy -> "Reconnecting to chat…"
                    state.error != null -> state.error
                    target.openError != null -> target.openError
                    accessDenied -> "Chat access expired or was revoked. Reconnect to request access."
                    target.device != null -> "Connection lost. Retrying automatically…"
                    else -> "Chat disconnected. Reconnect to continue this conversation."
                }
                if (error != null) Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(error, Modifier.weight(1f), color = if (waitingForHost || state.busy || (!paused && pending != null) ||
                        (paused && target.device != null && !accessDenied && state.error == null)) colors.onSurfaceVariant else colors.error)
                    if (paused && waitingForHost && starter == null) {
                        TextButton({ waitingForHost = false }) { Text("Cancel") }
                    } else if (paused) {
                        TextButton({
                            if (target.device == null) {
                                // A local reattach may return the same scope when the process survived.
                                if (!preview) paused = false
                                reopen()
                            } else waitingForHost = true
                        }, enabled = !waitingForHost && !state.busy && !busy) { Text("Reconnect") }
                    } else if (failure != null) TextButton({ failure = null }) { Text("Dismiss") }
                }
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    val current = view ?: chatDraft.transcript
                    if (current == null && !paused) Column(
                        Modifier.widthIn(max = 600.dp).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                        row?.preview?.takeUnless { it.isBlank() || it == heading }?.let {
                            Text(it, color = colors.onSurfaceVariant, maxLines = 4, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    if (current != null) Conversation(current, chatDraft, enabled, connected, fetch, target.device == null, { openResults() },
                        { send(TerminalsIntent.SawReply(target, it)) }) { act(it) }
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
                    Composer(models, view?.value("model"), view?.value("effort"), active,
                        enabled && (active != null || view?.value("status") == "IDLE"), ::act,
                        imagesSupported = view?.value("imageInput") == "true",
                        queueLimit = view?.value("queueLimit")?.toIntOrNull() ?: 0,
                        queued = view?.get("queued")?.jsonArray?.map { it.jsonObject }.orEmpty(),
                        screenshot = screenshot, consumed = { screenshot = null }, chatDraft = chatDraft)
                    PermissionLine(view, project?.detail, enabled && active == null, target.device == null,
                        access, { access = it }, fetch)
                }
            }
            if (inline) AndroidSplit(state, target, send, this@BoxWithConstraints.maxWidth, { screenshot = it }) { emulator = false }
            if (panel) {
                VerticalDivider()
                Column(Modifier.width(276.dp).fillMaxHeight().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Project results", style = MaterialTheme.typography.titleMedium)
                    when {
                        state.busy && target.device != null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                        unavailable || resultsScope == null -> Text("Project results unavailable. Check access and refresh.")
                        files == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                        files?.isEmpty() == true -> Text("No files published in this project.")
                    }
                    LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        val listed = files.orEmpty()
                        items(listed.size, key = { listed[it].id }) { i ->
                            val file = listed[i]
                            Column(Modifier.fillMaxWidth().clickable { openResults() }) {
                                if (file.image) ResultPicture(file, true, fetch, Modifier.fillMaxWidth().height(132.dp))
                                Text(file.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                    Button({ openResults() }, Modifier.fillMaxWidth(), enabled = !state.busy && resultsScope != null && !unavailable) {
                        Text("Open gallery")
                    }
                    TextButton({ openResults(sidePanel = true) }, enabled = !state.busy) { Text("Refresh") }
                }
            }
        }
    }
}

@Composable
private fun BoxScope.Conversation(
    view: JsonObject, draft: ChatDraft, enabled: Boolean, connected: Boolean, fetch: suspend (String) -> String, local: Boolean,
    openResults: () -> Unit, sawReply: (String) -> Unit, action: (JsonObject) -> Unit,
) {
    var older by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var page by remember { mutableStateOf<JsonObject?>(null) }
    var loading by remember { mutableStateOf(false) }
    var retry by remember { mutableStateOf(false) }
    val cursor = (page ?: view).value("history")
    val messages = remember(older, view) {
        val recent = view.rows("messages")
        val ids = recent.mapNotNull { it.value("id") }.toSet()
        older.filterNot { it.value("id") in ids } + recent
    }
    val approvals = view.rows("approvals")
    val saved = remember { draft.position }
    val list = rememberLazyListState(saved?.first ?: 0, saved?.second ?: 0)
    DisposableEffect(list) {
        onDispose {
            // History pages use cursors scoped to a single grant. Restore only the recent window.
            draft.position = if (older.isEmpty() && list.canScrollForward)
                list.firstVisibleItemIndex to list.firstVisibleItemScrollOffset else null
        }
    }
    val colors = MaterialTheme.colorScheme
    val end = messages.size + approvals.size
    val earlier = (page ?: view).value("earlier") == "true"
    var requested by remember { mutableStateOf(false) }
    var anchor by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    LaunchedEffect(page) {
        // Wait for LazyColumn to have the new item count before restoring the position.
        anchor?.let { (index, offset) -> list.scrollToItem(index, offset) }
        anchor = null
    }
    val atTop by remember { derivedStateOf { !list.canScrollBackward && list.canScrollForward } }
    // Loading a page changes the cursor while the header is still on screen.
    // Wait for a new scroll to the top instead of fetching the whole history.
    LaunchedEffect(atTop, requested, connected) {
        if (!connected || cursor == null || (!requested && (!atTop || retry))) return@LaunchedEffect
        loading = true
        try {
            val result = Json.parseToJsonElement(fetch("history $cursor")).jsonObject
            val rows = result.rows("messages")
            val known = messages.mapNotNull { it.value("id") }.toSet()
            val added = rows.filterNot { it.value("id") in known }
            if (atTop && added.isNotEmpty()) {
                // Keep the first previously visible message near its old position.
                val header = if (result.value("earlier") == "true") 1 else 0
                val offset = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == 1 }?.offset ?: 0
                anchor = added.size + header to -offset.coerceAtLeast(0)
            }
            older = added + older
            page = result
            retry = false
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { retry = true }
        finally { loading = false; requested = false }
    }
    // The final spacer is a stable target even when the last answer is taller than the viewport.
    val bottom = end + if (earlier) 1 else 0
    // Read the previous layout before the new text is measured. A scrollbar drag or a wheel
    // movement away from the bottom must take precedence over streaming updates.
    val follow = remember(view) {
        (saved == null || list.layoutInfo.totalItemsCount > 0) && !list.canScrollForward && !list.isScrollInProgress
    }
    LaunchedEffect(view) {
        // The cached transcript can appear on the very first layout after navigation.
        // Schedule the scroll instead of forcing a nested measure of the lazy list.
        if (follow && end > 0 && !list.isScrollInProgress) list.requestScrollToItem(bottom)
    }
    val reply = view.value("reply").takeIf { connected }
    val focused = LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(reply, focused, list.canScrollForward, bottom) {
        if (focused && reply != null && !list.canScrollForward && messages.lastOrNull()?.value("role") == "ASSISTANT") {
            withFrameNanos { }
            if (!list.canScrollForward && list.layoutInfo.visibleItemsInfo.lastOrNull()?.index == bottom) sawReply(reply)
        }
    }
    if (end == 0 && !earlier) {
        Text("What should we work on?", style = MaterialTheme.typography.headlineSmall)
        return
    }
    LazyColumn(Modifier.widthIn(max = 810.dp).fillMaxSize(), state = list,
        contentPadding = PaddingValues(22.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
        if (earlier) item(key = "history") {
            if (cursor == null) Text("Showing recent messages only", color = colors.onSurfaceVariant)
            else TextButton({ requested = true }, enabled = connected && !loading) {
                Text(if (loading) "Loading…" else if (retry) "Retry loading earlier messages" else "Load earlier messages")
            }
        }
        items(messages.size, key = { "msg:" + (messages[it].value("id") ?: it) }) { i ->
            val time = chatTime(messages[i].value("at"))
            Column(Modifier.fillMaxWidth()) {
                if (time != null && time.toLocalDate() != chatTime(messages.getOrNull(i - 1)?.value("at"))?.toLocalDate()) {
                    Text(chatDay(time.toLocalDate()) + ", " + time.format(chatClock),
                        Modifier.align(Alignment.CenterHorizontally).padding(bottom = 20.dp),
                        fontSize = 12.sp, color = colors.onSurfaceVariant)
                }
                ChatMessage(messages[i], fetch, openResults, local)
            }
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
    VerticalScrollbar(
        adapter = rememberScrollbarAdapter(list),
        modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight().padding(vertical = 4.dp, horizontal = 3.dp)
            .semantics { contentDescription = "Chat scrollbar" },
        style = LocalScrollbarStyle.current.copy(
            thickness = 9.dp,
            unhoverColor = colors.onSurface.copy(alpha = .30f),
            hoverColor = colors.onSurface.copy(alpha = .56f),
        ),
    )
    if (list.canScrollForward) {
        val scope = rememberCoroutineScope()
        FilledTonalIconButton(
            onClick = { scope.launch { list.scrollToItem(bottom) } },
            modifier = Modifier.align(Alignment.BottomEnd).padding(end = 22.dp, bottom = 12.dp)
                .size(42.dp).semantics { contentDescription = "Scroll to bottom" },
            colors = IconButtonDefaults.filledTonalIconButtonColors(
                containerColor = colors.primaryContainer, contentColor = colors.primary,
            ),
        ) {
            Text("↓", fontSize = 23.sp)
        }
    }
}

@Composable
private fun PermissionLine(view: JsonObject?, branch: String?, enabled: Boolean, local: Boolean,
                           selected: String?, select: (String?) -> Unit, fetch: suspend (String) -> String) {
    var menu by remember { mutableStateOf(false) }
    var warning by remember { mutableStateOf(false) }
    var usage by remember { mutableStateOf(false) }
    if (usage) UsageDialog(view, fetch) { usage = false }
    if (warning) AlertDialog(onDismissRequest = { warning = false },
        title = { Text("Allow full access on this computer?") },
        text = { Text("Codex may run commands outside the project, access the network and change files without asking. This applies to this chat, including remote viewers, until changed.") },
        confirmButton = { TextButton({ select("dangerFullAccess"); warning = false }) { Text("Allow full access") } },
        dismissButton = { TextButton({ warning = false }) { Text("Cancel") } })
    val colors = MaterialTheme.colorScheme
    val policy = when (val mode = view?.value("approvalPolicy")) {
        "on-request" -> "On request"
        "on-failure" -> "On failure"
        "untrusted" -> "Untrusted commands"
        "never" -> "Never ask"
        else -> mode ?: "Unknown"
    }
    val sandbox = when (val mode = selected ?: view?.value("sandbox")) {
        "workspaceWrite" -> "Workspace write"
        "readOnly" -> "Read only"
        "dangerFullAccess" -> "Full access"
        "externalSandbox" -> "External sandbox"
        else -> mode ?: "Sandbox unknown"
    }
    Row(Modifier.fillMaxWidth().padding(top = 8.dp, start = 6.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
        Box(Modifier.weight(1f)) {
            Row(Modifier.clickable(enabled = enabled && view?.value("accessPicker") == "true") { menu = true }
                .padding(vertical = 5.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Glyph(ChatGlyph.SHIELD, colors.onSurfaceVariant, 16)
                val label = if (selected == null) "Permissions · $policy" else "Next message"
                Text("$label · $sandbox", Modifier.weight(1f, fill = false), fontSize = 12.sp,
                    color = if (sandbox == "Full access") colors.error else colors.onSurfaceVariant)
                if (enabled && view?.value("accessPicker") == "true") Glyph(ChatGlyph.DOWN, size = 13)
            }
            DropdownMenu(menu, { menu = false }) {
                Text("Applies from your next message", Modifier.padding(12.dp), style = MaterialTheme.typography.labelSmall)
                DropdownMenuItem({ Text("Keep current permissions") }, { select(null); menu = false })
                DropdownMenuItem({ Text("Read only") }, { select("readOnly"); menu = false })
                DropdownMenuItem({ Text("Workspace write · On request") }, { select("workspaceWrite"); menu = false })
                if (local) DropdownMenuItem({ Text("Full access…", color = colors.error) }, { warning = true; menu = false })
            }
        }
        Text(contextLabel(view), Modifier.clickable { usage = true }.padding(5.dp),
            color = colors.primary, fontSize = 12.sp)
        if (!branch.isNullOrBlank()) {
            Glyph(ChatGlyph.GIT, colors.onSurfaceVariant, 15)
            Text(branch, Modifier.widthIn(max = 140.dp), fontSize = 12.sp,
                color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

private fun contextLabel(view: JsonObject?): String {
    val tokens = view?.value("tokens")?.toLongOrNull() ?: return "Usage"
    val limit = view.value("contextWindow")?.toLongOrNull()?.takeIf { it > 0 } ?: return "$tokens tokens"
    return "Context " + (tokens.toDouble() * 100 / limit).toInt() + "%"
}

@Composable
private fun UsageDialog(view: JsonObject?, fetch: suspend (String) -> String, close: () -> Unit) {
    AlertDialog(onDismissRequest = close, title = { Text("Codex usage") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            val tokens = view?.value("tokens")
            Text(if (tokens == null) "Waiting for context data from Codex." else
                "Context · $tokens / " + (view.value("contextWindow") ?: "unknown") + " tokens")
            UsageLimits(fetch, inMenu = false)
        }
    }, confirmButton = { TextButton(close) { Text("Done") } })
}

@Composable
private fun UsageLimits(fetch: suspend (String) -> String, inMenu: Boolean) {
    val colors = MaterialTheme.colorScheme
    var request by remember { mutableIntStateOf(0) }
    var limits by remember(request) { mutableStateOf<List<JsonObject>?>(null) }
    var failed by remember(request) { mutableStateOf(false) }
    LaunchedEffect(request) {
        try {
            limits = Json.parseToJsonElement(fetch("limits")).jsonArray.map { it.jsonObject }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { failed = true }
    }
    val loading = !failed && limits == null
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("Codex limits", Modifier.weight(1f), fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        TextButton({ request++ }, enabled = !loading, contentPadding = PaddingValues(horizontal = 4.dp)) {
            Text("Refresh", fontSize = 12.sp)
        }
    }
    when {
        loading -> LinearProgressIndicator(Modifier.fillMaxWidth())
        failed -> Text("Couldn’t load limits. Try refreshing.", color = colors.onSurfaceVariant, fontSize = 13.sp)
        limits.isNullOrEmpty() -> Text("Usage limits unavailable for this account.", color = colors.onSurfaceVariant, fontSize = 13.sp)
        else -> for (window in limits.orEmpty()) {
            val minutes = window.value("minutes")?.toLongOrNull()
            val period = when {
                minutes == null || minutes <= 0 -> "Limit"
                minutes == 1440L -> "1 day"
                minutes % 1440 == 0L -> "${minutes / 1440} days"
                minutes % 60 == 0L -> "${minutes / 60} h"
                else -> "$minutes min"
            }
            val used = window.value("used")?.toIntOrNull()?.coerceIn(0, 100) ?: continue
            Column(Modifier.fillMaxWidth().padding(bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (inMenu) {
                    val remaining = 100 - used
                    val tint = if (remaining <= 10) colors.error else colors.primary
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(period, Modifier.weight(1f), fontSize = 13.sp)
                        Text("$remaining% left", color = tint, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    }
                    Box(Modifier.fillMaxWidth().height(4.dp).clip(CircleShape).background(colors.outlineVariant)) {
                        Box(Modifier.fillMaxHeight().fillMaxWidth(remaining / 100f).background(tint, CircleShape))
                    }
                } else Text("$period · $used% used")
                chatTime(window.value("reset"))?.let {
                    Text("Resets " + it.format(java.time.format.DateTimeFormatter.ofPattern("MMM d, HH:mm")),
                        color = colors.onSurfaceVariant, fontSize = 12.sp)
                }
            }
        }
    }
}

@Composable
internal fun rememberChatDraft(target: NativeChatTarget? = null): ChatDraft {
    // DesktopApplication owns this scope until the workspace locks. Navigation must
    // neither cancel an upload nor redirect its acknowledgement into a different draft.
    val scope = rememberCoroutineScope()
    val drafts = remember { linkedMapOf<Triple<String?, String, String>, ChatDraft>() }
    return remember(target?.device, target?.project, target?.thread) {
        if (target == null) return@remember ChatDraft(scope)
        val key = Triple(target.device, target.project, target.thread)
        val draft = drafts.remove(key) ?: ChatDraft(scope)
        while (drafts.size >= 12) {
            val idle = drafts.entries.firstOrNull { (_, old) ->
                !old.busy.value && old.pending.value == null && old.text.value.isEmpty() && old.pictures.isEmpty()
            } ?: break
            drafts.remove(idle.key)
        }
        drafts[key] = draft
        draft
    }
}

private fun unconfirmedAction(op: String?) = when (op) {
    "send", "steer", "queue" -> "Delivery unconfirmed. Your draft is still here. Check the chat before sending again."
    "interrupt" -> "Stop unconfirmed. Check whether Codex is still working."
    "decide" -> "Decision unconfirmed. Check whether approval is still requested."
    else -> "Could not confirm the action. Check the chat before retrying."
}

internal class PendingDelivery(val id: String, val op: String?, val success: () -> Unit) {
    var misses = 0
}

// Kept in memory only, scoped to the unlocked workspace and the current chat.
internal class ChatDraft(val scope: CoroutineScope) {
    var transcript: JsonObject? by mutableStateOf(null)
    var lastRead: Pair<NativeChatTarget, JsonObject>? = null
    var modelCatalog: Pair<NativeChatTarget, List<JsonObject>>? = null
    var position: Pair<Int, Int>? = null
    val collapsed = mutableStateOf(false)
    val gate = Mutex()
    val failure = mutableStateOf<String?>(null)
    val pending = mutableStateOf<PendingDelivery?>(null)
    val busy = mutableStateOf(false)
    val refreshAfterAction = mutableStateOf(0)
    val text = mutableStateOf("")
    val model = mutableStateOf<JsonObject?>(null)
    val effort = mutableStateOf<String?>(null)
    val pictures = mutableStateListOf<DraftPicture>()
}

internal class DraftPicture(val bytes: ByteArray, val bitmap: ImageBitmap, val encoded: String)

@Composable
private fun DraftPictures(pictures: List<DraftPicture>, remove: (DraftPicture) -> Unit) {
    var preview by remember { mutableStateOf<DraftPicture?>(null) }
    preview?.let { picture -> ImageViewer("Attached image", { preview = null }) { picture.bytes } }
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(start = 6.dp)) {
        pictures.forEachIndexed { index, picture ->
            Box {
                Image(picture.bitmap, "Attached image " + (index + 1),
                    Modifier.padding(6.dp).size(88.dp, 72.dp).clip(RoundedCornerShape(10.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant).clickable { preview = picture })
                IconButton({ remove(picture) }, Modifier.align(Alignment.TopEnd).size(25.dp)
                    .semantics { contentDescription = "Remove image " + (index + 1) },
                    colors = IconButtonDefaults.iconButtonColors(containerColor = MaterialTheme.colorScheme.onSurface,
                        contentColor = MaterialTheme.colorScheme.surface)) { Text("×", fontSize = 17.sp) }
            }
        }
    }
}

@Composable
internal fun Composer(
    models: List<JsonObject>, currentModel: String?, currentEffort: String?,
    active: String?, enabled: Boolean, act: (JsonObject, () -> Unit) -> Unit,
    imagesSupported: Boolean, imageClipboard: Clipboard? = null,
    screenshot: ByteArray? = null, consumed: () -> Unit = {},
    chatDraft: ChatDraft = rememberChatDraft(),
    queueLimit: Int = 0, queued: List<JsonObject> = emptyList(),
    pickImage: suspend () -> java.nio.file.Path? = { chooseTransferFile(save = false, imagesOnly = true) },
) {
    var draft by chatDraft.text
    var model by chatDraft.model
    var effort by chatDraft.effort
    val colors = MaterialTheme.colorScheme
    val selected = model ?: models.find { it.value("id") == currentModel }
    val level = effort ?: if (model == null) currentEffort else null
    @Suppress("DEPRECATION")
    val clipboard = LocalClipboardManager.current
    val jobs = rememberCoroutineScope()
    val focus = remember { FocusRequester() }
    val pictures = chatDraft.pictures
    var reading by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    fun attach(paste: Boolean, captured: ByteArray? = null) {
        if (reading) return
        if (!imagesSupported || pictures.size >= ChatImages.LIMIT) {
            problem = if (!imagesSupported) "Update Ultima on the host to send images." else "Up to 4 images per message."
            return
        }
        reading = true
        problem = null
        jobs.launch {
            try {
                val bytes = captured ?: if (paste) ChatImages.prepare(pasteTransferImage(imageClipboard))
                    else ChatImages.fromFile(pickImage() ?: return@launch)
                pictures.add(withContext(Dispatchers.Default) {
                    DraftPicture(bytes, decodePicture(bytes), Base64.getEncoder().encodeToString(bytes))
                })
                if (captured == null) focus.requestFocus()
            } catch (e: CancellationException) { throw e }
            catch (e: SyncFailure) { problem = e.message }
            catch (_: Exception) { problem = "Couldn't read this image. Try a PNG or JPEG." }
            finally { reading = false }
        }
    }
    LaunchedEffect(screenshot, reading) {
        if (screenshot != null && !reading) {
            attach(false, screenshot)
            consumed()
        }
    }
    val canSend = enabled && !reading && (draft.isNotBlank() || pictures.isNotEmpty()) &&
        draft.length <= 65536 && (pictures.isEmpty() || imagesSupported)
    val canQueue = canSend && active != null && queued.size < queueLimit
    fun submit(later: Boolean = false) {
        if (!canSend || later && !canQueue) return
        val text = draft
        val attached = pictures.toList()
        act(buildJsonObject {
            put("op", if (later) "queue" else if (active == null) "send" else "steer")
            put("text", text)
            if (attached.isNotEmpty()) putJsonArray("images") { attached.forEach { add(it.encoded) } }
            if (active != null) put("turn", active) else {
                model?.let { put("model", it.value("id")) }
                effort?.let { put("effort", it) }
            }
        }) {
            if (draft == text) draft = ""
            pictures.removeAll(attached)
            problem = null
        }
    }
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant), shadowElevation = 4.dp) {
        Column(Modifier.padding(8.dp)) {
            if (queued.isNotEmpty()) {
                var expanded by remember { mutableStateOf(false) }
                Box {
                    TextButton({ expanded = true }) {
                        Text("Queued · ${queued.size}/$queueLimit")
                        Glyph(ChatGlyph.DOWN, size = 15)
                    }
                    DropdownMenu(expanded, { expanded = false }) {
                        queued.forEachIndexed { index, row ->
                            val preview = row.value("text").orEmpty().ifBlank { "Images · ${row.value("images")}" }
                            DropdownMenuItem({
                                Text("Remove ${index + 1} · $preview", maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }, {
                                expanded = false
                                act(buildJsonObject { put("op", "unqueue"); put("id", row.value("id")) }) {}
                            }, enabled = enabled)
                        }
                    }
                }
            }
            if (pictures.isNotEmpty()) DraftPictures(pictures) { pictures.remove(it); problem = null; focus.requestFocus() }
            if (reading) LinearProgressIndicator(Modifier.fillMaxWidth())
            problem?.let { Text(it, Modifier.padding(8.dp), color = colors.error, fontSize = 13.sp) }
            BasicTextField(draft, { draft = it }, Modifier.fillMaxWidth().padding(11.dp).focusRequester(focus).onPreviewKeyEvent {
                if (it.key == Key.V && (it.isCtrlPressed || it.isMetaPressed) && !it.isShiftPressed && !it.isAltPressed &&
                    it.type == KeyEventType.KeyDown && runCatching {
                        (imageClipboard ?: Toolkit.getDefaultToolkit().systemClipboard).isDataFlavorAvailable(DataFlavor.imageFlavor)
                    }.getOrDefault(false)) {
                    attach(paste = true)
                    true
                } else if (it.key == Key.Tab && canQueue && !it.isShiftPressed && !it.isCtrlPressed &&
                    !it.isMetaPressed && !it.isAltPressed) {
                    if (it.type == KeyEventType.KeyDown) submit(later = true)
                    true
                } else if (it.key != Key.Enter || it.isShiftPressed) false else {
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
                var adding by remember { mutableStateOf(false) }
                Box {
                    IconButton({ adding = true }, Modifier.semantics { contentDescription = "Add attachment or text" },
                        colors = IconButtonDefaults.iconButtonColors(containerColor = colors.surfaceVariant)) {
                        Glyph(ChatGlyph.PLUS, size = 22)
                    }
                    DropdownMenu(adding, { adding = false }) {
                        DropdownMenuItem({ Text("Attach image…") }, { adding = false; attach(paste = false) },
                            enabled = !reading, leadingIcon = { Glyph(ChatGlyph.IMAGES) })
                        DropdownMenuItem({ Text("Paste image") }, { adding = false; attach(paste = true) }, enabled = !reading)
                        HorizontalDivider()
                        DropdownMenuItem({ Text("Paste text") }, {
                            draft += clipboard.getText()?.text.orEmpty()
                            adding = false
                        })
                        DropdownMenuItem({ Text("Insert code from clipboard") }, {
                            val code = clipboard.getText()?.text.orEmpty()
                            val fence = "`".repeat(maxOf(3, (Regex("`+").findAll(code).maxOfOrNull { it.value.length } ?: 0) + 1))
                            draft += "\n$fence\n$code\n$fence\n"
                            adding = false
                        })
                    }
                }
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.widthIn(max = 210.dp).weight(1.5f, fill = false)) {
                        var choosing by remember { mutableStateOf(false) }
                        TextButton({ choosing = true }, enabled = models.isNotEmpty() && active == null,
                            colors = ButtonDefaults.textButtonColors(contentColor = colors.onSurface, disabledContentColor = colors.onSurface)) {
                            Text(selected?.value("name") ?: currentModel ?: "Codex default", Modifier.weight(1f, fill = false),
                                fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (models.isNotEmpty() && active == null) Glyph(ChatGlyph.DOWN, size = 15)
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
                    val efforts = selected?.get("efforts")?.jsonArray.orEmpty()
                    if (efforts.isNotEmpty() || level != null) {
                        var choosing by remember { mutableStateOf(false) }
                        Box(Modifier.weight(1f, fill = false)) {
                            TextButton({ choosing = true }, enabled = efforts.isNotEmpty() && active == null,
                                colors = ButtonDefaults.textButtonColors(contentColor = colors.onSurfaceVariant,
                                    disabledContentColor = colors.onSurfaceVariant)) {
                                Text(level?.replaceFirstChar { it.uppercase() } ?: "Reasoning", maxLines = 1)
                                if (efforts.isNotEmpty() && active == null) Glyph(ChatGlyph.DOWN, size = 15)
                            }
                            DropdownMenu(choosing, { choosing = false }) {
                                for (option in efforts) DropdownMenuItem({ Text(option.jsonPrimitive.content) }, {
                                    model = selected
                                    effort = option.jsonPrimitive.content
                                    choosing = false
                                })
                            }
                        }
                    }
                }
                if (active != null && queueLimit > 0) {
                    TextButton({ submit(later = true) }, enabled = canQueue) { Text("Queue · Tab") }
                }
                if (active != null) TextButton({ act(buildJsonObject {
                    put("op", "interrupt")
                    put("turn", active)
                }) {} }, enabled = enabled) { Text(if (queued.isEmpty()) "Stop" else "Stop all") }
                Button({ submit() }, enabled = canSend,
                    contentPadding = PaddingValues(0.dp), modifier = Modifier.size(37.dp).semantics {
                        contentDescription = if (active == null) "Send" else "Steer"
                    }, shape = CircleShape) {
                    Glyph(ChatGlyph.UP, size = 22)
                }
            }
        }
    }
}
