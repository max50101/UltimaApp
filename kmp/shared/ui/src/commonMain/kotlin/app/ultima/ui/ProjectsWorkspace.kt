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

val LocalProjectCount = staticCompositionLocalOf<(suspend (String) -> Int)?> { null }
val LocalProjectGallery = staticCompositionLocalOf<(@Composable (String?, String, (Int?) -> Unit) -> Unit)?> { null }
val LocalProjectDate = staticCompositionLocalOf<(String) -> Pair<String, String>?> { { null } }
class ProjectAndroidActions(val confirmed: Boolean, val open: () -> Unit)
val LocalAndroidProject = staticCompositionLocalOf<(@Composable (TerminalsState, String?, ProjectRow, (TerminalsIntent) -> Unit) -> ProjectAndroidActions?)?> { null }
val LocalCodex = staticCompositionLocalOf<(@Composable (TerminalsState, NativeChatTarget, (TerminalsIntent) -> Unit) -> Unit)?> { null }

@Composable
internal fun ProjectsWorkspace(state: TerminalsState, send: (TerminalsIntent) -> Unit) {
    var device by remember { mutableStateOf(state.nativeChat?.device ?: state.projectSource) }
    var selected by remember(device) { mutableStateOf(state.nativeChat?.project) }
    var previewResults by remember(device) { mutableStateOf(false) }
    var overview by remember(device) { mutableStateOf(false) }
    var recent by remember(device) { mutableStateOf(emptyList<String>()) }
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
        overview = false
        selected = null
        if (id == null || state.sharing.starters.any { it.deviceId == id && !it.needsPassword })
            send(TerminalsIntent.Project(id, ProjectRequest(ProjectOp.LIST)))
    }
    val chat = state.nativeChat
    val native = LocalCodex.current
    LaunchedEffect(chat?.project, chat?.thread) {
        if (chat != null) {
            selected = chat.project
            overview = false
            previewResults = false
        }
    }
    fun navigate(project: String?, thread: String?) {
        if (project != null && thread != null && ready) {
            send(TerminalsIntent.Project(device, ProjectRequest(ProjectOp.CODEX, project, thread)))
            return
        }
        overview = project == null
        selected = project
        previewResults = false
        if (chat != null) send(TerminalsIntent.CloseChat)
    }
    ProjectNavigation(state, device, selected, overview, ready, ::navigate) {
        if (chat != null && native != null) {
            native(state, chat, send)
            return@ProjectNavigation
        }
        // A selected remote can return after the catalog was opened. Only replay a read,
        // once per outage. A password submission already loads the catalog itself.
        var reloadOnReturn by remember(device) { mutableStateOf(false) }
        LaunchedEffect(device, offline, locked, state.busy) {
            when {
                // An in-flight project request already owns its connection recovery.
                offline && !state.busy -> reloadOnReturn = true
                locked -> reloadOnReturn = false
                reloadOnReturn && !state.busy -> {
                    reloadOnReturn = false
                    catalog()
                }
            }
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
            val project = if (overview) null else rows.find { it.id == selected } ?: rows.firstOrNull().takeIf { split && device == null }
            val library = split || (project == null && !overview) || !ready
            fun request(op: ProjectOp, arg: String) {
                val selectChat = op == ProjectOp.CODEX && arg.isNotEmpty()
                if (project != null && ready && (!state.busy || (selectChat && state.readingProject)))
                    send(TerminalsIntent.Project(device, ProjectRequest(op, project.id, arg)))
            }
            // A failed request never retries itself. Wait for the catalog request to finish first.
            var attempted by remember(device, project?.id, ready) { mutableStateOf(false) }
            LaunchedEffect(device, project?.id, ready, state.busy) {
                if (project != null && !previewResults && ready && !state.busy && !attempted) {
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
                    if (overview) overview = false
                    else if (!split && !library) selected = null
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
                            searchFocus = searchFocus, recent = recent,
                            pin = { id, pinned ->
                                // The focused row may leave the viewport when it moves between groups.
                                focus.requestFocus()
                                send(TerminalsIntent.PinProject(device, id, pinned))
                            },
                            choose = { id ->
                                overview = false
                                previewResults = false
                                // Remote liveness comes from the shared overview. Reloading history on
                                // every selection would also throttle the next explicit chat open.
                                if (native != null && device == null && id != project?.id && !state.busy &&
                                    state.chats[device to id]?.rows?.any { it.detail.isEmpty() } == true)
                                    send(TerminalsIntent.Project(device, ProjectRequest(ProjectOp.CHATS, id)))
                                recent = listOf(id) + (recent - id)
                                selected = id
                            }, add = { adding = true }, load = {
                                reloadOnReturn = false
                                catalog(argument = it)
                            },
                            unlock = { catalog(password = it) }, switchToTerminals = ::close, close = if (split) null else ::close,
                            modifier = if (split) Modifier.width(286.dp * scale) else Modifier.fillMaxWidth())
                    }
                    if (split) VerticalDivider(color = colors.outlineVariant)
                    if (split || !library) Column(Modifier.weight(1f).fillMaxHeight()) {
                        if (!split) TextButton({ selected = null; overview = false }) { Text("‹ Projects") }
                        if (overview && ready) ProjectOverviewPanel(state, device, name, rows, {
                            selected = it
                            overview = false
                        }, { intent ->
                            if (intent is TerminalsIntent.Project && intent.request.op == ProjectOp.RESULTS) {
                                selected = intent.request.id
                                previewResults = true
                                overview = false
                            }
                            send(intent)
                        })
                        else if (locked || project == null) {
                            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(28.dp),
                                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                                FolderMark(Modifier.size(76.dp))
                                Spacer(Modifier.height(16.dp))
                                Text(when {
                                    locked -> "Password required"
                                    offline -> "Waiting for computer…"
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
                            ProjectDetail(state, device, project, name, !state.busy && ready, ::request, send, previewResults) { session ->
                                send(device?.let { TerminalsIntent.View(it, session.id) } ?: TerminalsIntent.Select(session.id))
                                close()
                            }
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
    searchFocus: FocusRequester, recent: List<String>, pin: (String, Boolean) -> Unit,
    add: () -> Unit, load: (String) -> Unit, unlock: (String) -> Unit, switchToTerminals: () -> Unit, close: (() -> Unit)?, modifier: Modifier,
) {
    val target = state.sharing.starters.find { it.deviceId == device }
    val offline = device != null && target == null
    val enabled = !state.busy && !offline && target?.needsPassword != true
    val rows = page?.rows.orEmpty()
    val query = search.trim()
    var alphabetical by remember { mutableStateOf(false) }
    val (pinned, folders) = remember(rows, query, device, state.projectPins, alphabetical, recent) {
        rows.filter { it.name.contains(query, true) || it.detail.contains(query, true) }
            .let { matches ->
                if (alphabetical) matches.sortedBy { it.name.lowercase() }
                else matches.sortedBy { row -> recent.indexOf(row.id).takeIf { it >= 0 } ?: Int.MAX_VALUE }
            }.partition { (device to it.id) in state.projectPins }
    }
    val section = when {
        alphabetical -> "All projects"
        recent.isEmpty() -> "Projects on device"
        else -> "Recent"
    }
    val list = rememberLazyListState()
    LaunchedEffect(device, query, alphabetical) { list.scrollToItem(0) }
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
            IconButton({ alphabetical = !alphabetical }, Modifier.semantics {
                contentDescription = if (alphabetical) "Sort by recent" else "Sort by name"
            }) {
                if (alphabetical) Text("A–Z", color = colors.primary, style = type.titleSmall)
                else ProjectSymbol(Symbol.SORT, colors.onSurfaceVariant)
            }
        }
        var choosing by remember { mutableStateOf(false) }
        Box(Modifier.fillMaxWidth().padding(bottom = 10.dp)) {
            HostRow(target?.name ?: state.sharing.devices.find { it.id == device }?.name ?: "This computer",
                chosen = true, enabled = !state.busy, offline = offline) { choosing = true }
            DropdownMenu(choosing, { choosing = false }) {
                fun pick(id: String?) { choosing = false; switch(id) }
                DropdownMenuItem({ Text("This computer") }, { pick(null) })
                for (host in state.sharing.starters) DropdownMenuItem({ Text(host.name) }, { pick(host.deviceId) })
                // A computer can still be sharing a terminal or emulator after remote starts stop.
                for (host in state.sharing.devices) {
                    if (host.revoked || state.sharing.starters.any { it.deviceId == host.id }) continue
                    if (host.id in state.projects || host.id in state.sharing.emulatorHosts ||
                        state.sharing.remote.any { it.sourceDeviceId == host.id })
                        DropdownMenuItem({ Text(host.name + " · Unavailable") }, { pick(host.id) })
                }
            }
        }
        ProjectSearch(search, updateSearch, searchFocus)
        LazyColumn(Modifier.fillMaxWidth().weight(1f), state = list, contentPadding = PaddingValues(bottom = 16.dp)) {
            item {
                Spacer(Modifier.height(8.dp))
                Row(Modifier.fillMaxWidth().padding(start = 9.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(if (pinned.isNotEmpty() && target?.needsPassword != true) "Pinned" else section,
                        Modifier.weight(1f), style = type.titleSmall, color = colors.onSurfaceVariant)
                    IconButton({ load("") }, enabled = enabled,
                        modifier = Modifier.semantics { contentDescription = "Refresh projects" }) {
                        ProjectSymbol(Symbol.REFRESH, colors.onSurfaceVariant)
                    }
                }
                if (offline) {
                    Text("Waiting for project access. The list will refresh when this computer responds.",
                        Modifier.padding(8.dp), style = type.bodyMedium, color = colors.onSurfaceVariant)
                    TextButton({ load("") }, enabled = !state.busy) { Text("Check connection") }
                }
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
                    ProjectFolder(row, current == row.id, true, state.canNavigateProjects, state.indicator(device, row.id), choose, pin)
                }
                if (pinned.isNotEmpty() && folders.isNotEmpty()) item {
                    Text(section, Modifier.padding(start = 9.dp, top = 14.dp, bottom = 8.dp),
                        style = type.titleSmall, color = colors.onSurfaceVariant)
                }
                items(folders, key = { it.id }) { row ->
                    ProjectFolder(row, current == row.id, false, state.canNavigateProjects, state.indicator(device, row.id), choose, pin)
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
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(add, enabled = enabled, modifier = Modifier.weight(1f).semantics { contentDescription = "Add project" }) {
                ProjectSymbol(Symbol.PLUS, LocalContentColor.current)
                Spacer(Modifier.width(8.dp))
                Text("Create or import…")
            }
            if (close == null) IconButton({ switchToTerminals() }, Modifier.semantics { contentDescription = "Back to terminals" }) {
                WorkspaceIcon(WorkspaceDestination.TERMINALS, colors.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun ProjectFolder(
    row: ProjectRow, chosen: Boolean, pinned: Boolean, enabled: Boolean, indicator: ProjectIndicator?,
    choose: (String) -> Unit, pin: (String, Boolean) -> Unit,
) {
    val tint = if (chosen) colors.primary else colors.onSurface
    Row(Modifier.fillMaxWidth().testTag("project-${row.id}").clip(RoundedCornerShape(10.dp))
        .background(if (chosen) colors.primary.copy(alpha = .11f) else Color.Transparent)
        .clickable(enabled = enabled) { choose(row.id) }.semantics { selected = chosen }
        .padding(start = 11.dp, end = 2.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        ProjectSymbol(Symbol.FOLDER, colors.primary)
        Text(row.name, Modifier.weight(1f).padding(horizontal = 10.dp), color = tint,
            style = if (chosen) type.titleMedium else type.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (indicator != null) IndicatorDot(indicator)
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
        .background(paper).border(1.dp, colors.outlineVariant, RoundedCornerShape(9.dp))
        .clickable(enabled = enabled, onClick = choose).semantics { contentDescription = "Choose computer" }
        .padding(10.dp), horizontalArrangement = Arrangement.spacedBy(9.dp), verticalAlignment = Alignment.CenterVertically) {
        WorkspaceIcon(WorkspaceDestination.SERVER, if (chosen) colors.primary else colors.onSurfaceVariant)
        Text(name, Modifier.weight(1f), style = if (chosen) type.titleSmall else type.bodyMedium,
            maxLines = 2, overflow = TextOverflow.Ellipsis)
        Box(Modifier.size(7.dp).background(if (offline) colors.onSurfaceVariant else live, CircleShape))
        ProjectSymbol(Symbol.DOWN, colors.onSurfaceVariant)
    }
}

@Composable
internal fun ProjectMark(tint: Color, modifier: Modifier = Modifier.size(22.dp)) {
    Canvas(modifier) {
        scale(size.width / 24f, size.height / 24f, Offset.Zero) {
            for (y in listOf(7f, 12f, 17f)) {
                val path = Path().apply {
                    moveTo(2f, y)
                    lineTo(12f, y + 5f)
                    lineTo(22f, y)
                    if (y == 7f) { lineTo(12f, 2f); close() }
                }
                drawPath(path, tint, style = Stroke(1.9f, cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProjectDetail(
    state: TerminalsState, device: String?, project: ProjectRow, computer: String, enabled: Boolean,
    request: (ProjectOp, String) -> Unit, send: (TerminalsIntent) -> Unit, previewResults: Boolean, open: (ProjectRow) -> Unit,
) {
    val id = device to project.id
    val report = state.gitReports[id]
    val sessions = state.projectSessions[id]
    val chats = state.chats[id]
    val native = LocalCodex.current != null
    val gallery = LocalProjectGallery.current
    val active = sessions?.rows.orEmpty().filter { item ->
        if (device == null) state.sessions.any { it.id == item.id && it.running }
        else state.sharing.remote.any { it.sourceDeviceId == device && it.id == item.id }
    }
    var tab by remember { mutableStateOf(if (previewResults) "Results" else if (native) "Chats" else "Terminals") }
    var query by remember { mutableStateOf("") }
    var searching by remember { mutableStateOf(false) }
    var count by remember { mutableStateOf<Int?>(null) }
    val localCount = LocalProjectCount.current
    LaunchedEffect(tab, project.id) {
        if (device == null && localCount != null && tab != "Results") {
            try { count = localCount(project.id) }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { count = null }
        }
    }
    var actions by remember { mutableStateOf(false) }
    val android = LocalAndroidProject.current?.invoke(state, device, project, send)
    val sections = buildList {
        add("Chats")
        add("Terminals")
        if (gallery != null || LocalResults.current != null) add("Results")
        add("Git")
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
        val inset = if (maxWidth < 590.dp) 15.dp else 30.dp
        val wide = maxWidth >= 630.dp * scale
        val launch: @Composable () -> Unit = {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                AppOutlinedButton({ request(ProjectOp.SHELL, "") }, enabled = enabled) {
                    WorkspaceIcon(WorkspaceDestination.TERMINALS, LocalContentColor.current)
                    Spacer(Modifier.width(7.dp))
                    Text(if (native) "Terminal" else "Start in Terminal", style = type.titleSmall)
                }
                AppButton({ request(if (native) ProjectOp.CODEX else ProjectOp.NEW, "") }, enabled = enabled) {
                    ProjectSymbol(Symbol.PLUS, LocalContentColor.current)
                    Spacer(Modifier.width(6.dp))
                    Text("New chat", style = type.titleSmall)
                }
                Box {
                    IconButton({ actions = true }, Modifier.semantics { contentDescription = "Project actions" }) {
                        ProjectSymbol(Symbol.MORE, colors.onSurfaceVariant)
                    }
                    DropdownMenu(actions, { actions = false }) {
                        if (android != null) DropdownMenuItem({ Text("Android Actions") },
                            { actions = false; android.open() }, enabled = enabled)
                        if (native) DropdownMenuItem({ Text("New in Terminal") },
                            { actions = false; request(ProjectOp.NEW, "") }, enabled = enabled)
                        DropdownMenuItem({ Text("Continue latest in Terminal") },
                            { actions = false; request(ProjectOp.LATEST, "") }, enabled = enabled)
                        DropdownMenuItem({ Text("Back to terminals") },
                            { actions = false; send(TerminalsIntent.CloseProjects) }, enabled = !state.busy)
                    }
                }
            }
        }
        Column(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxWidth().padding(start = inset, end = inset, top = 20.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    Box(Modifier.size(49.dp).background(Brush.linearGradient(listOf(Color(0xFF9974FA),
                        Color(0xFF5433CD))), RoundedCornerShape(14.dp)), Alignment.Center) {
                        ProjectMark(Color.White, Modifier.size(29.dp))
                    }
                    Column(Modifier.weight(1f)) {
                        Text(project.name, style = type.headlineSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Row(Modifier.clickable { tab = "Git" }, verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            ProjectSymbol(Symbol.BRANCH, colors.onSurfaceVariant)
                            val summary = report?.summary?.removePrefix("Local snapshot · ")?.substringBefore(" · ")
                            Text(listOfNotNull(project.detail, summary?.takeUnless { it == project.detail }).joinToString("  ·  "),
                                style = type.bodyMedium, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    if (wide) launch()
                }
                if (!wide) launch()
                if (android?.confirmed == true) AndroidProjectBar(android)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(if (wide) 19.dp else 8.dp)) {
                        for (name in sections) {
                            val chosen = tab == name
                            val tint = if (chosen) colors.primary else colors.onSurfaceVariant
                            Column(Modifier.width(IntrinsicSize.Max).clickable(role = Role.Tab) {
                                if (name != "Results" || gallery != null) tab = name
                                if (name == "Results" && !chosen) request(ProjectOp.RESULTS, "")
                            }.semantics { selected = chosen }) {
                                Row(Modifier.padding(vertical = 12.dp, horizontal = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                                    if (wide) when (name) {
                                        "Terminals" -> WorkspaceIcon(WorkspaceDestination.TERMINALS, tint, Modifier.size(18.dp))
                                        "Results" -> ProjectSymbol(Symbol.FOLDER, tint)
                                        "Git" -> ProjectSymbol(Symbol.BRANCH, tint)
                                        else -> ProjectSymbol(Symbol.CHAT, tint)
                                    }
                                    Text(name, color = tint, style = type.titleSmall)
                                    val number = when (name) {
                                        "Terminals" -> active.size.takeIf { it > 0 }
                                        "Results" -> count
                                        else -> null
                                    }
                                    if (number != null) Text(number.toString(), Modifier.background(tint.copy(alpha = .1f),
                                        RoundedCornerShape(7.dp)).padding(horizontal = 6.dp), color = tint, style = type.labelMedium)
                                }
                                Box(Modifier.fillMaxWidth().height(2.dp).background(if (chosen) colors.primary else Color.Transparent))
                            }
                        }
                    }
                    if (tab == "Chats") IconButton({ searching = !searching; query = "" },
                        Modifier.semantics { contentDescription = "Search chats" }) {
                        ProjectSymbol(Symbol.SEARCH, colors.onSurfaceVariant)
                    }
                    IconButton({ request(if (tab == "Results") ProjectOp.RESULTS else ProjectOp.OVERVIEW, "") }, enabled = enabled,
                        modifier = Modifier.semantics { contentDescription = "Refresh overview" }) {
                        ProjectSymbol(Symbol.REFRESH, colors.onSurfaceVariant)
                    }
                }
            }
            HorizontalDivider(color = colors.outlineVariant)
            if (tab == "Results") {
                val scope = state.projectResults?.takeIf { it.first == device && state.projectResultsFor == project.id }?.second
                if (scope != null && gallery != null) gallery(device, scope) { count = it }
                else Box(Modifier.fillMaxSize(), Alignment.Center) {
                    if (state.busy) CircularProgressIndicator()
                    else TextButton({ request(ProjectOp.RESULTS, "") }, enabled = enabled) { Text("Load project results") }
                }
            } else {
                if (tab == "Chats" && searching) {
                    val focus = remember { FocusRequester() }
                    OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth().padding(horizontal = inset, vertical = 6.dp)
                        .focusRequester(focus), placeholder = { Text("Search chats") }, singleLine = true)
                    LaunchedEffect(Unit) { focus.requestFocus() }
                }
                key(tab, query) {
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                        .padding(horizontal = inset, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                        when (tab) {
                            "Git" -> ProjectGitPanel(project, computer, device, state, report, enabled, request)
                            "Chats" -> ProjectChats(state, device, project.id, computer, active, query.trim(), enabled, request, send)
                            "Terminals" -> {
                                if (active.isEmpty()) {
                                    Text("No active terminals in this project.", color = colors.onSurfaceVariant)
                                    if (sessions == null) TextButton({ request(ProjectOp.SESSIONS, "") }, enabled = enabled) {
                                        Text("Find active sessions")
                                    }
                                } else Column(Modifier.fillMaxWidth().border(1.dp, colors.outlineVariant, RoundedCornerShape(12.dp))) {
                                    active.forEachIndexed { index, session ->
                                        if (index > 0) HorizontalDivider(color = colors.outlineVariant)
                                        val shell = session.detail == "shell"
                                        val title = chats?.rows?.find { it.id == session.detail }?.name
                                            ?: state.sharing.remote.find { it.sourceDeviceId == device && it.id == session.id }?.title
                                            ?: session.name
                                        val changes: @Composable () -> Unit = {
                                            TextButton({
                                                tab = "Git"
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
                            }
                        }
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

internal enum class Symbol { SORT, DOWN, FOLDER, MORE, PLUS, REFRESH, SEARCH, BRANCH, CHAT, PIN, PINNED }

@Composable
internal fun ProjectSymbol(symbol: Symbol, tint: Color) {
    Canvas(Modifier.size(18.dp)) {
        scale(size.width / 20, size.height / 20, Offset.Zero) {
            val stroke = Stroke(1.65f, cap = StrokeCap.Round)
            fun line(a: Float, b: Float, c: Float, d: Float) =
                drawLine(tint, Offset(a, b), Offset(c, d), 1.65f, StrokeCap.Round)
            when (symbol) {
                Symbol.SORT -> {
                    line(2f, 5f, 18f, 5f)
                    line(5f, 10f, 15f, 10f)
                    line(8f, 15f, 12f, 15f)
                }
                Symbol.DOWN -> {
                    line(5f, 8f, 10f, 13f)
                    line(10f, 13f, 15f, 8f)
                }
                Symbol.MORE -> for (x in listOf(4f, 10f, 16f)) drawCircle(tint, 1.6f, Offset(x, 10f))
                Symbol.FOLDER -> {
                    drawPath(Path().apply {
                        moveTo(2f, 4f)
                        lineTo(8f, 4f)
                        lineTo(10f, 6f)
                        lineTo(18f, 6f)
                        lineTo(18f, 17f)
                        lineTo(2f, 17f)
                        close()
                    }, tint, style = stroke)
                    line(2f, 9f, 18f, 9f)
                }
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

@Composable
private fun AndroidProjectBar(android: ProjectAndroidActions) {
    Row(Modifier.fillMaxWidth().background(colors.surfaceVariant.copy(alpha = .55f), RoundedCornerShape(14.dp))
        .padding(horizontal = 14.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Android", style = MaterialTheme.typography.titleSmall)
            Text("Emulator · Build · Tests", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
        FilledTonalButton(android.open) { Text("Run & test") }
    }
}
