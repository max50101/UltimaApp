package app.ultima.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.*
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.input.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.ultima.domain.*
import app.ultima.presentation.*
import kotlinx.coroutines.delay

internal fun openProjects() = TerminalsIntent.Project(null, ProjectRequest(ProjectOp.LIST))

private val colors @Composable get() = MaterialTheme.colorScheme
private val type @Composable get() = MaterialTheme.typography
private val dark @Composable get() = colors.background.luminance() < .5f
private val panel @Composable get() = if (dark) colors.surface else colors.surfaceVariant
private val paper @Composable get() = if (dark) colors.background else colors.surface
private val live @Composable get() = if (dark) Color(0xFF70D3A6) else WorkspaceStyle.green

val LocalCodex = staticCompositionLocalOf<(@Composable (TerminalsState, NativeChatTarget, (TerminalsIntent) -> Unit) -> Unit)?> { null }

@Composable
internal fun ProjectsWorkspace(state: TerminalsState, send: (TerminalsIntent) -> Unit) {
    var device by remember { mutableStateOf<String?>(null) }
    var selected by remember(device) { mutableStateOf<String?>(null) }
    var search by remember(device) { mutableStateOf("") }
    var adding by remember(device) { mutableStateOf(false) }
    val remote = state.sharing.starters.find { it.deviceId == device }
    val name = remote?.name ?: state.sharing.devices.find { it.id == device }?.name ?: "This computer"
    val locked = remote?.needsPassword == true
    val offline = device != null && remote == null
    val ready = !locked && !offline
    val page = state.projects[device]
    val focus = remember { FocusRequester() }
    val searchFocus = remember { FocusRequester() }
    fun close() { if (!state.busy) send(TerminalsIntent.CloseProjects) }
    fun catalog(op: ProjectOp = ProjectOp.LIST, argument: String = "", password: String = "") {
        send(TerminalsIntent.Project(device, ProjectRequest(op, argument = argument), password))
    }
    fun switch(id: String?) {
        device = id
        selected = null
        if (id == null || state.sharing.starters.any { it.deviceId == id && !it.needsPassword })
            send(TerminalsIntent.Project(id, ProjectRequest(ProjectOp.LIST)))
    }
    val chat = state.nativeChat
    val native = LocalCodex.current
    if (chat != null && native != null) {
        native(state, chat, send)
        return
    }
    if (adding && ready) {
        AddProjectDialog(name, device == null, { adding = false }) { op, folder ->
            adding = false
            selected = null
            search = ""
            catalog(op, folder)
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize().background(paper)) {
        val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
        val split = maxWidth >= 740.dp * scale
        val rows = page?.rows.orEmpty()
        val project = rows.find { it.id == selected } ?: rows.firstOrNull().takeIf { split && device == null }
        val library = split || project == null || locked
        fun request(op: ProjectOp, arg: String) {
            if (project != null && ready && !state.busy)
                send(TerminalsIntent.Project(device, ProjectRequest(op, project.id, arg)))
        }
        // A failed request never retries itself. Wait for the catalog request to finish first.
        var attempted by remember(device, project?.id, ready) { mutableStateOf(false) }
        LaunchedEffect(device, project?.id, ready, state.busy) {
            if (project != null && ready && !state.busy && !attempted) {
                attempted = true
                val id = device to project.id
                if (id !in state.gitReports && id !in state.chats && id !in state.projectSessions)
                    request(ProjectOp.OVERVIEW, "")
            }
        }
        Column(Modifier.fillMaxSize().onPreviewKeyEvent {
            if (it.type != KeyEventType.KeyDown || adding) false
            else if (library && it.key == Key.F && (it.isCtrlPressed || it.isMetaPressed)) {
                searchFocus.requestFocus()
                true
            } else if (it.key != Key.Escape) false
            else {
                if (!split && !library) selected = null
                else if (search.isNotEmpty()) search = ""
                else close()
                true
            }
        }.focusRequester(focus).focusable()) {
            LaunchedEffect(Unit) { focus.requestFocus() }
            if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth().height(3.dp))
            state.error?.let {
                Text(it, Modifier.fillMaxWidth().background(colors.error.copy(alpha = .09f))
                    .padding(12.dp).semantics { liveRegion = LiveRegionMode.Polite }, color = colors.error)
            }
            Row(Modifier.weight(1f)) {
                if (library) {
                    ProjectLibrary(state, device, page, project?.id, search, { search = it }, ::switch,
                        searchFocus = searchFocus,
                        pin = { id, pinned ->
                            // The focused row may leave the viewport when it moves between groups.
                            focus.requestFocus()
                            send(TerminalsIntent.PinProject(device, id, pinned))
                        },
                        choose = { selected = it }, add = { adding = true }, load = { catalog(argument = it) },
                        unlock = { catalog(password = it) }, close = if (split) null else ::close,
                        modifier = if (split) Modifier.width(256.dp * scale) else Modifier.fillMaxWidth())
                }
                if (split) VerticalDivider(color = colors.outlineVariant)
                if (split || !library) Column(Modifier.weight(1f).fillMaxHeight()) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        if (!split) TextButton({ selected = null }) { Text("‹ Projects") }
                        else {
                            WorkspaceIcon(WorkspaceDestination.SERVER, colors.onSurfaceVariant)
                            Spacer(Modifier.width(8.dp))
                        }
                        Text(name, Modifier.weight(1f), color = colors.onSurfaceVariant, style = type.titleSmall,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        TextButton(::close, enabled = !state.busy) { Text("Back to terminals") }
                    }
                    HorizontalDivider(color = colors.outlineVariant)
                    if (locked || project == null) {
                        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(28.dp),
                            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                            FolderMark(Modifier.size(76.dp))
                            Spacer(Modifier.height(16.dp))
                            Text(when {
                                locked -> "Password required"
                                offline -> "Computer offline"
                                state.busy -> "Loading projects…"
                                rows.isNotEmpty() -> "Choose a folder on $name"
                                else -> "No projects yet"
                            }, style = type.headlineSmall)
                            if (rows.isEmpty() && ready && !state.busy) {
                                Text("Create a project or import an existing folder on $name.",
                                    Modifier.padding(vertical = 12.dp), style = type.bodyLarge, color = colors.onSurfaceVariant)
                                AppButton({ adding = true }) { Text("Add project") }
                            }
                        }
                    } else key(device, project.id) {
                        ProjectDetail(state, device, project, name, !state.busy && ready, ::request) { session ->
                            send(device?.let { TerminalsIntent.View(it, session.id) } ?: TerminalsIntent.Select(session.id))
                            close()
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ProjectLibrary(
    state: TerminalsState, device: String?, page: ProjectPage?, current: String?, search: String,
    updateSearch: (String) -> Unit, switch: (String?) -> Unit, choose: (String) -> Unit,
    searchFocus: FocusRequester, pin: (String, Boolean) -> Unit,
    add: () -> Unit, load: (String) -> Unit, unlock: (String) -> Unit, close: (() -> Unit)?, modifier: Modifier,
) {
    val target = state.sharing.starters.find { it.deviceId == device }
    val offline = device != null && target == null
    val enabled = !state.busy && !offline && target?.needsPassword != true
    val rows = page?.rows.orEmpty()
    val query = search.trim()
    val (pinned, folders) = remember(rows, query, device, state.projectPins) {
        rows.filter { it.name.contains(query, true) || it.detail.contains(query, true) }
            .partition { (device to it.id) in state.projectPins }
    }
    val list = rememberLazyListState()
    LaunchedEffect(device, query) { list.scrollToItem(0) }
    val missingPin = remember(rows, device, state.projectPins) {
        state.projectPins.any { (source, id) -> source == device && rows.none { it.id == id } }
    }
    val offset = state.projectOffsets[device] ?: rows.size
    val searchingMore = page?.more == true && !offline && target?.needsPassword != true &&
        (query.isNotEmpty() || missingPin) && state.error == null
    if (searchingMore && enabled) {
        // Leave the picker interactive during the relay cooldown. Cancel on host change or close.
        LaunchedEffect(device, offset) {
            delay(REMOTE_PROJECT_INTERVAL_MS)
            load(offset.toString())
        }
    }
    Column(modifier.fillMaxHeight().background(panel).padding(horizontal = 12.dp)) {
        Row(Modifier.fillMaxWidth().padding(start = 8.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text("Projects", Modifier.weight(1f), style = type.titleLarge)
            if (close != null) TextButton(close, enabled = !state.busy) { Text("Done") }
            IconButton(add, enabled = enabled, modifier = Modifier.semantics { contentDescription = "Add project" }) {
                ProjectSymbol(Symbol.PLUS, if (enabled) colors.primary else colors.onSurfaceVariant)
            }
        }
        ProjectSearch(search, updateSearch, searchFocus)
        LazyColumn(Modifier.fillMaxWidth().weight(1f), state = list, contentPadding = PaddingValues(bottom = 16.dp)) {
            item {
                Text("Computers", Modifier.padding(start = 9.dp, top = 20.dp, bottom = 6.dp),
                    color = colors.onSurfaceVariant, style = type.titleSmall)
                HostRow("This computer", device == null, !state.busy) { switch(null) }
            }
            items(state.sharing.starters) { host ->
                HostRow(host.name, device == host.deviceId, !state.busy) { switch(host.deviceId) }
            }
            items(state.sharing.devices.filter { host -> host.id in state.projects && !host.revoked &&
                state.sharing.starters.none { it.deviceId == host.id } }) { host ->
                HostRow("${host.name} · Offline", device == host.id, !state.busy, offline = true) { switch(host.id) }
            }
            item {
                HorizontalDivider(Modifier.padding(top = 14.dp), color = colors.outlineVariant)
                Row(Modifier.fillMaxWidth().padding(start = 9.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(if (pinned.isNotEmpty() && target?.needsPassword != true) "Pinned" else "Folders",
                        Modifier.weight(1f), style = type.titleSmall, color = colors.onSurfaceVariant)
                    IconButton({ load("") }, enabled = enabled,
                        modifier = Modifier.semantics { contentDescription = "Refresh projects" }) {
                        ProjectSymbol(Symbol.REFRESH, colors.onSurfaceVariant)
                    }
                }
                if (offline) Text("Offline or remote starts disabled. Showing saved names.",
                    Modifier.padding(8.dp), style = type.bodyMedium, color = colors.onSurfaceVariant)
            }
            if (target?.needsPassword == true) {
                item {
                    var password by remember(target) { mutableStateOf("") }
                    val valid = !state.busy && password.isNotBlank()
                    fun submit() {
                        if (valid) {
                            unlock(password)
                            password = ""
                        }
                    }
                    Text(target.deviceId, Modifier.padding(8.dp), style = type.bodyMedium)
                    OutlinedTextField(password, { if (it.length <= 256) password = it }, singleLine = true,
                        label = { Text("Remote start password") }, visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { submit() }), modifier = Modifier.fillMaxWidth())
                    Text("Remembered until you quit Ultima.", Modifier.padding(8.dp),
                        style = type.bodyMedium, color = colors.onSurfaceVariant)
                    AppButton(::submit, enabled = valid, modifier = Modifier.fillMaxWidth()) { Text("Unlock projects") }
                }
            } else {
                items(pinned, key = { it.id }) { row ->
                    ProjectFolder(row, current == row.id, true, !state.busy, choose, pin)
                }
                if (pinned.isNotEmpty() && folders.isNotEmpty()) item {
                    Text("Folders", Modifier.padding(start = 9.dp, top = 14.dp, bottom = 8.dp),
                        style = type.titleSmall, color = colors.onSurfaceVariant)
                }
                items(folders, key = { it.id }) { row ->
                    ProjectFolder(row, current == row.id, false, !state.busy, choose, pin)
                }
                if (searchingMore) item {
                    Text("Loading more projects…", Modifier.padding(10.dp), style = type.bodyMedium, color = colors.onSurfaceVariant)
                } else if (pinned.isEmpty() && folders.isEmpty() && !state.busy) item {
                    Text(if (query.isEmpty()) "No folders listed" else "No matching folders",
                        Modifier.padding(10.dp), style = type.bodyMedium, color = colors.onSurfaceVariant)
                }
                if (page?.more == true && !searchingMore) item {
                    TextButton({ load(offset.toString()) }, enabled = enabled) { Text("Load more projects") }
                }
            }
        }
        HorizontalDivider(color = colors.outlineVariant)
        TextButton(add, enabled = enabled, modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
            Text("Create or import…")
        }
    }
}

@Composable
private fun ProjectFolder(
    row: ProjectRow, chosen: Boolean, pinned: Boolean, enabled: Boolean,
    choose: (String) -> Unit, pin: (String, Boolean) -> Unit,
) {
    val tint = if (chosen) colors.onPrimary else colors.onSurface
    Row(Modifier.fillMaxWidth().testTag("project-${row.id}").clip(RoundedCornerShape(9.dp))
        .background(if (chosen) colors.primary else Color.Transparent)
        .clickable(enabled = enabled) { choose(row.id) }.semantics { selected = chosen }
        .padding(start = 10.dp, end = 2.dp, top = 7.dp, bottom = 7.dp),
        verticalAlignment = Alignment.CenterVertically) {
        FolderMark(Modifier.size(25.dp), small = true, selected = chosen)
        Column(Modifier.weight(1f).padding(start = 10.dp)) {
            Text(row.name, color = tint, style = type.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(row.detail, color = if (chosen) tint else colors.onSurfaceVariant,
                style = type.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        IconButton({ pin(row.id, !pinned) }, modifier = Modifier.size(36.dp).semantics {
            contentDescription = if (pinned) "Unpin ${row.name}" else "Pin ${row.name}"
        }) {
            ProjectSymbol(if (pinned) Symbol.PINNED else Symbol.PIN, when {
                chosen -> tint
                pinned -> colors.primary
                else -> colors.onSurfaceVariant.copy(alpha = .75f)
            })
        }
    }
}

@Composable
private fun ProjectSearch(value: String, update: (String) -> Unit, requester: FocusRequester) {
    var focus by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(9.dp)
    BasicTextField(value, update, singleLine = true, textStyle = type.bodyLarge.copy(color = colors.onSurface),
        cursorBrush = SolidColor(colors.primary),
        modifier = Modifier.fillMaxWidth().focusRequester(requester).semantics { contentDescription = "Search projects" }
            .onFocusChanged { focus = it.isFocused }.background(paper, shape)
            .border(if (focus) 2.dp else 1.dp, if (focus) colors.primary else colors.outlineVariant, shape),
        decorationBox = { input ->
            Row(Modifier.heightIn(min = 38.dp).padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                ProjectSymbol(Symbol.SEARCH, colors.onSurfaceVariant)
                Box(Modifier.weight(1f).padding(start = 6.dp)) {
                    if (value.isEmpty()) Text("Search name or branch", color = colors.onSurfaceVariant, style = type.bodyMedium)
                    input()
                }
                if (value.isNotEmpty()) IconButton({ update("") }, modifier = Modifier.size(30.dp)
                    .semantics { contentDescription = "Clear search" }) {
                    TerminalControlIcon(ControlIcon.CLOSE, colors.onSurfaceVariant)
                }
            }
        })
}

@Composable
private fun HostRow(name: String, chosen: Boolean, enabled: Boolean, offline: Boolean = false, choose: () -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(9.dp))
        .background(if (chosen) paper else Color.Transparent)
        .clickable(enabled = enabled, onClick = choose).semantics { selected = chosen }
        .padding(10.dp), horizontalArrangement = Arrangement.spacedBy(9.dp), verticalAlignment = Alignment.CenterVertically) {
        WorkspaceIcon(WorkspaceDestination.SERVER, if (chosen) colors.primary else colors.onSurfaceVariant)
        Text(name, Modifier.weight(1f), style = if (chosen) type.titleSmall else type.bodyMedium,
            maxLines = 2, overflow = TextOverflow.Ellipsis)
        Box(Modifier.size(7.dp).background(if (offline) colors.onSurfaceVariant else live, CircleShape))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProjectDetail(
    state: TerminalsState, device: String?, project: ProjectRow, computer: String, enabled: Boolean,
    request: (ProjectOp, String) -> Unit, open: (ProjectRow) -> Unit,
) {
    val id = device to project.id
    val report = state.gitReports[id]
    val sessions = state.projectSessions[id]
    val chats = state.chats[id]
    val active = sessions?.rows.orEmpty().filter { item ->
        if (device == null) state.sessions.any { it.id == item.id && it.running }
        else state.sharing.remote.any { it.sourceDeviceId == device && it.id == item.id }
    }
    var git by remember { mutableStateOf(false) }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val inset = if (maxWidth < 540.dp) 16.dp else 30.dp
        val wide = maxWidth >= 710.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(inset),
            verticalArrangement = Arrangement.spacedBy(14.dp)) {
            val native = LocalCodex.current != null
            val launch: @Composable () -> Unit = {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    AppButton({ request(ProjectOp.SHELL, "") }, enabled = enabled) {
                        WorkspaceIcon(WorkspaceDestination.TERMINALS, LocalContentColor.current)
                        Spacer(Modifier.width(8.dp))
                        Text("Start in Terminal", style = type.titleSmall)
                    }
                    AppOutlinedButton({ request(if (native) ProjectOp.CODEX else ProjectOp.NEW, "") }, enabled = enabled) {
                        ProjectSymbol(Symbol.PLUS, LocalContentColor.current)
                        Spacer(Modifier.width(5.dp))
                        Text("New Codex chat", style = type.titleSmall)
                    }
                    if (native) TextButton({ request(ProjectOp.NEW, "") }, enabled = enabled) {
                        Text("New in Terminal")
                    }
                    if (LocalResults.current != null) AppOutlinedButton({ request(ProjectOp.RESULTS, "") }, enabled = enabled) {
                        Text("Results", style = type.titleSmall)
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                FolderMark(Modifier.size(58.dp))
                Column(Modifier.weight(1f)) {
                    Text(project.name, style = type.headlineSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        ProjectSymbol(Symbol.BRANCH, colors.onSurfaceVariant)
                        Text(project.detail, style = type.bodyLarge, color = colors.onSurfaceVariant)
                    }
                }
                if (wide) launch()
            }
            if (!wide) launch()
            Column {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(22.dp)) {
                        for (tab in listOf("Sessions", "Git")) {
                            val chosen = git == (tab == "Git")
                            Column(Modifier.width(IntrinsicSize.Max).clickable(role = Role.Tab) { git = tab == "Git" }
                                .semantics { selected = chosen }) {
                                Text(tab, Modifier.padding(vertical = 12.dp, horizontal = 4.dp),
                                    color = if (chosen) colors.primary else colors.onSurfaceVariant, style = type.titleMedium)
                                Box(Modifier.fillMaxWidth().height(3.dp).background(if (chosen) colors.primary else Color.Transparent))
                            }
                        }
                    }
                    if (!git) IconButton({ request(ProjectOp.OVERVIEW, "") }, enabled = enabled,
                        modifier = Modifier.semantics { contentDescription = "Refresh overview" }) {
                        ProjectSymbol(Symbol.REFRESH, colors.primary)
                    }
                }
                HorizontalDivider(color = colors.outlineVariant)
            }
            if (git) {
                ProjectGitPanel(project, computer, device, state, report, enabled, request)
            } else {
                if (report != null) {
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(panel)
                        .clickable { git = true }.padding(12.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        ProjectSymbol(Symbol.BRANCH, colors.primary)
                        Text(report.summary.removePrefix("Local snapshot · "), Modifier.weight(1f), style = type.bodyMedium)
                        Text("Git ›", color = colors.primary, style = type.titleSmall)
                    }
                }
                Text("Active sessions", style = type.titleLarge)
                Text("Terminals and Codex chats running from this project. Open reconnects to the same session.",
                    color = colors.onSurfaceVariant, style = type.bodyMedium)
                if (active.isEmpty()) {
                    if (sessions == null && !state.busy) TextButton({ request(ProjectOp.SESSIONS, "") }, enabled = enabled) {
                        Text("Find active sessions")
                    } else Text(if (sessions == null) "Checking sessions…" else "No active sessions in this project.",
                        color = colors.onSurfaceVariant, style = type.bodyLarge)
                } else Column(Modifier.fillMaxWidth().border(1.dp, colors.outlineVariant, RoundedCornerShape(12.dp))) {
                    active.forEachIndexed { index, session ->
                        if (index > 0) HorizontalDivider(color = colors.outlineVariant)
                        val shell = session.detail == "shell"
                        val title = chats?.rows?.find { it.id == session.detail }?.name
                            ?: state.sharing.remote.find { it.sourceDeviceId == device && it.id == session.id }?.title
                            ?: session.name
                        val changes: @Composable () -> Unit = {
                            TextButton({
                                git = true
                                request(ProjectOp.GIT_SESSION, session.id)
                            }, enabled = enabled, modifier = Modifier.padding(start = 9.dp)) { Text("Changes since launch") }
                        }
                        Row(Modifier.fillMaxWidth().clickable(enabled = !state.busy) { open(session) }
                            .padding(14.dp), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Box(Modifier.size(36.dp).background(live.copy(alpha = .11f), RoundedCornerShape(9.dp)),
                                contentAlignment = Alignment.Center) {
                                WorkspaceIcon(WorkspaceDestination.TERMINALS, live)
                            }
                            Column(Modifier.weight(1f)) {
                                Text(title, style = type.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Text(if (shell) "Shell · Running" else "Codex · Running", style = type.bodyMedium, color = live)
                            }
                            if (wide && !shell) changes()
                            Text("Open", style = type.titleSmall, color = colors.primary)
                        }
                        if (!wide && !shell) changes()
                    }
                }
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Recent Codex chats", Modifier.padding(vertical = 10.dp), style = type.titleLarge)
                    TextButton({ request(ProjectOp.LATEST, "") }, enabled = enabled) { Text("Continue latest") }
                }
                if (chats == null) {
                    if (!state.busy) TextButton({ request(ProjectOp.CHATS, "") }, enabled = enabled) { Text("Load Codex chats") }
                } else {
                    val saved = chats.rows.filter { row -> active.none { it.detail == row.id } }
                    var expanded by remember(project.id, device) { mutableStateOf(false) }
                    if (saved.isEmpty() && !chats.more) Text("No other saved chats in this folder.",
                        style = type.bodyLarge, color = colors.onSurfaceVariant)
                    Column {
                        for (row in if (expanded) saved else saved.take(4)) {
                            Row(Modifier.fillMaxWidth().clickable(enabled = enabled) { request(if (native) ProjectOp.CODEX else ProjectOp.RESUME, row.id) }
                                .padding(horizontal = 8.dp, vertical = 13.dp), verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                ProjectSymbol(Symbol.CHAT, colors.onSurfaceVariant)
                                Text(row.name, Modifier.weight(1f), style = type.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                if (native) TextButton({ request(ProjectOp.RESUME, row.id) }, enabled = enabled) {
                                    Text("Resume in Terminal")
                                } else Text("Resume", color = colors.primary, style = type.titleSmall)
                            }
                            HorizontalDivider(color = colors.outlineVariant)
                        }
                    }
                    if (saved.size > 4) TextButton({ expanded = !expanded }) {
                        Text(if (expanded) "Show recent only" else "Show all loaded chats (${saved.size})")
                    }
                    if (chats.more && (expanded || saved.size <= 4)) TextButton({ request(ProjectOp.CHATS, chats.rows.size.toString()) }, enabled = enabled) {
                        Text("Load more chats")
                    }
                }
            }
        }
    }
}

@Composable
internal fun FolderMark(modifier: Modifier, small: Boolean = false, selected: Boolean = false) {
    val tint = if (selected) colors.onPrimary else colors.primary
    Canvas(modifier) {
        scale(size.width / 48, size.height / 48, Offset.Zero) {
            drawRoundRect(tint, Offset(2f, 6f), Size(21f, 16f), CornerRadius(4f))
            drawRoundRect(tint, Offset(2f, 10f), Size(44f, 32f), CornerRadius(5f))
            if (!selected) {
                drawRoundRect(Brush.verticalGradient(listOf(Color(0xFF66CCFF), Color(0xFF0874DD)), 14f, 42f),
                    Offset(2f, 14f), Size(44f, 28f), CornerRadius(5f))
                if (!small) {
                    fun line(a: Float, b: Float, c: Float, d: Float) =
                        drawLine(Color.White, Offset(a, b), Offset(c, d), 2.6f, StrokeCap.Round)
                    line(15f, 22f, 21f, 28f)
                    line(21f, 28f, 15f, 34f)
                    line(25f, 34f, 33f, 34f)
                }
            }
        }
    }
}

private enum class Symbol { PLUS, REFRESH, SEARCH, BRANCH, CHAT, PIN, PINNED }

@Composable
private fun ProjectSymbol(symbol: Symbol, tint: Color) {
    Canvas(Modifier.size(18.dp)) {
        scale(size.width / 20, size.height / 20, Offset.Zero) {
            val stroke = Stroke(1.65f, cap = StrokeCap.Round)
            fun line(a: Float, b: Float, c: Float, d: Float) =
                drawLine(tint, Offset(a, b), Offset(c, d), 1.65f, StrokeCap.Round)
            when (symbol) {
                Symbol.PLUS -> {
                    line(3f, 10f, 17f, 10f)
                    line(10f, 3f, 10f, 17f)
                }
                Symbol.PIN, Symbol.PINNED -> {
                    val pin = Path().apply {
                        moveTo(6f, 2f)
                        lineTo(14f, 2f)
                        lineTo(13f, 8f)
                        lineTo(16f, 11f)
                        lineTo(16f, 12f)
                        lineTo(4f, 12f)
                        lineTo(4f, 11f)
                        lineTo(7f, 8f)
                        close()
                    }
                    drawPath(pin, tint, style = stroke)
                    if (symbol == Symbol.PINNED) drawPath(pin, tint)
                    line(10f, 12f, 10f, 18f)
                }
                Symbol.SEARCH -> {
                    drawCircle(tint, 6f, Offset(8f, 8f), style = stroke)
                    line(12.5f, 12.5f, 17.5f, 17.5f)
                }
                Symbol.REFRESH -> {
                    drawArc(tint, -42f, 298f, false, Offset(3f, 3f), Size(14f, 14f), style = stroke)
                    line(16f, 1f, 16f, 6f)
                    line(16f, 6f, 11f, 6f)
                }
                Symbol.CHAT -> {
                    drawRoundRect(tint, Offset(2f, 3f), Size(16f, 12f), CornerRadius(4f), style = stroke)
                    line(5f, 15f, 5f, 18f)
                    line(5f, 18f, 9f, 15f)
                }
                Symbol.BRANCH -> {
                    for (p in listOf(Offset(5f, 4f), Offset(5f, 16f), Offset(15f, 5f))) drawCircle(tint, 2f, p, style = stroke)
                    line(5f, 6f, 5f, 14f)
                    drawArc(tint, 0f, 90f, false, Offset(-5f, 2f), Size(20f, 10f), style = stroke)
                }
            }
        }
    }
}
