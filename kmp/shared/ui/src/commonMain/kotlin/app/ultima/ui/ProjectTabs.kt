package app.ultima.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import app.ultima.domain.*
import app.ultima.presentation.*

private data class Destination(val project: ProjectRow, val thread: String? = null, val title: String = project.name)
private val tabKeys = listOf(Key.One, Key.Two, Key.Three, Key.Four, Key.Five, Key.Six, Key.Seven, Key.Eight, Key.Nine)
private val badges = listOf(0xFF7051D9, 0xFF2661CF, 0xFFAC4C24, 0xFF007D72, 0xFFAC3665)

@Composable
internal fun ProjectBadge(project: ProjectRow) {
    val tint = Color(badges[project.id.hashCode().ushr(1) % badges.size])
    Box(Modifier.size(21.dp).background(tint, RoundedCornerShape(6.dp)), contentAlignment = Alignment.Center) {
        Text(project.name.substringAfter('-').firstOrNull()?.uppercase() ?: "•", fontSize = 12.sp,
            lineHeight = 14.sp, fontWeight = FontWeight.Bold, color = Color.White, maxLines = 1)
    }
}

@Composable
private fun ActivityMark(state: TerminalsState, device: String?, entry: Destination) {
    val indicator = state.indicator(device, entry.project.id, entry.thread)
    val color = MaterialTheme.colorScheme
    if (indicator != null) {
        Box(Modifier.size(18.dp).semantics { contentDescription = indicator.label }, contentAlignment = Alignment.Center) {
            when (indicator) {
                ProjectIndicator.WORKING -> CircularProgressIndicator(Modifier.size(13.dp), color.primary, strokeWidth = 2.dp)
                ProjectIndicator.UNREAD -> Text("✓", color = color.primary, fontWeight = FontWeight.Bold)
                else -> Text("!", color = indicator.tint, fontWeight = FontWeight.Bold)
            }
        }
    } else if (state.projectSource == device && state.projectActivity.any {
            it.project == entry.project.id && (entry.thread == null || it.thread == entry.thread)
        }) ProjectSymbol(Symbol.CHAT, color.onSurfaceVariant)
}

@Composable
internal fun ProjectNavigation(
    state: TerminalsState, device: String?, selected: String?, overview: Boolean, ready: Boolean,
    navigate: (project: String?, thread: String?) -> Unit, content: @Composable () -> Unit,
) {
    if (LocalCodex.current == null) {
        content()
        return
    }
    val projects = state.projects[device]?.rows.orEmpty()
    val chat = state.nativeChat
    val current = chat?.project ?: selected.takeUnless { overview }
    val tabs = remember(device) { mutableStateListOf<Destination>() }
    val list = rememberLazyListState()
    var searching by remember(device) { mutableStateOf(false) }
    val active = tabs.indexOfFirst { it.project.id == current }
    val enabled = state.canNavigateProjects
    // Keep only navigation metadata here. Closing a tab never ends a host process.
    LaunchedEffect(current, chat?.thread, projects) {
        val project = projects.find { it.id == current } ?: return@LaunchedEffect
        val index = tabs.indexOfFirst { it.project.id == current }
        if (index < 0) tabs.add(Destination(project, chat?.thread))
        else tabs[index] = Destination(project, chat?.thread ?: tabs[index].thread)
    }
    LaunchedEffect(active, tabs.size) {
        if (active >= 0 && list.layoutInfo.visibleItemsInfo.none {
                it.index == active && it.offset >= 0 && it.offset + it.size <= list.layoutInfo.viewportEndOffset
            }) list.requestScrollToItem(active)
    }
    fun open(entry: Destination?) {
        if (!enabled) return
        searching = false
        if (entry?.thread != null && chat?.thread == entry.thread && chat.project == entry.project.id) return
        navigate(entry?.project?.id, entry?.thread)
    }
    fun close(index: Int) {
        if (!enabled) return
        tabs.removeAt(index)
        if (active == index) open(tabs.getOrNull(index.coerceAtMost(tabs.lastIndex)).takeIf { ready })
    }
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(9.dp)
    Column(Modifier.fillMaxSize().onPreviewKeyEvent { key ->
        if (key.type != KeyEventType.KeyDown || !(key.isCtrlPressed || key.isMetaPressed) ||
            key.isAltPressed || key.isShiftPressed || searching) return@onPreviewKeyEvent false
        when {
            key.key == Key.Zero -> open(null)
            key.key == Key.K && ready -> searching = true
            key.key == Key.W && active >= 0 -> close(active)
            key.key in tabKeys && ready -> open(tabs.getOrNull(tabKeys.indexOf(key.key)) ?: return@onPreviewKeyEvent false)
            else -> return@onPreviewKeyEvent false
        }
        true
    }) {
        Row(Modifier.fillMaxWidth().background(colors.surfaceVariant).padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            val home = overview && chat == null
            Row(Modifier.clip(shape).background(if (home) colors.surface else Color.Transparent)
                .clickable(enabled = enabled, role = Role.Tab) { open(null) }
                .semantics { this.selected = home }.heightIn(min = 36.dp).padding(horizontal = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(7.dp), verticalAlignment = Alignment.CenterVertically) {
                ProjectMark(colors.primary, Modifier.size(18.dp))
                Text("Overview", style = MaterialTheme.typography.labelLarge,
                    color = if (home) colors.primary else colors.onSurface)
            }
            VerticalDivider(Modifier.height(20.dp))
            LazyRow(Modifier.weight(1f), state = list, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                itemsIndexed(tabs, key = { _, tab -> tab.project.id }) { index, tab ->
                    val chosen = active == index
                    Row(Modifier.width(180.dp).heightIn(min = 36.dp).clip(shape)
                        .background(if (chosen) colors.surface else Color.Transparent)
                        .clickable(enabled = enabled && ready, role = Role.Tab) { open(tab) }
                        .semantics { this.selected = chosen }.padding(start = 9.dp, end = 2.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        ProjectBadge(tab.project)
                        Text(tab.project.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.labelLarge, fontWeight = if (chosen) FontWeight.Bold else FontWeight.Medium,
                            color = if (chosen) colors.onSurface else colors.onSurfaceVariant)
                        // The tab represents all the project's chats, including background approvals.
                        ActivityMark(state, device, tab.copy(thread = null))
                        Box(Modifier.size(30.dp).clip(shape).clickable(enabled, role = Role.Button) { close(index) }
                            .semantics { contentDescription = "Close tab " + tab.project.name }, contentAlignment = Alignment.Center) {
                            Text("×", color = colors.onSurfaceVariant, fontSize = 16.sp)
                        }
                    }
                }
            }
            Box(Modifier.size(34.dp).clip(shape).clickable(enabled && ready) { searching = true }
                .semantics { contentDescription = "Open project tab" }, contentAlignment = Alignment.Center) {
                ProjectSymbol(Symbol.PLUS, colors.onSurfaceVariant)
            }
            Row(Modifier.clip(shape).background(colors.surface).clickable(enabled && ready) { searching = true }
                .heightIn(min = 34.dp).padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                ProjectSymbol(Symbol.SEARCH, colors.onSurfaceVariant)
                Text("Search", color = colors.onSurface, style = MaterialTheme.typography.labelLarge)
            }
        }
        HorizontalDivider(color = colors.outlineVariant)
        Box(Modifier.weight(1f)) { content() }
    }
    if (searching && ready) ProjectSwitcher(state, device, projects, { searching = false }, ::open)
}

@Composable
private fun ProjectSwitcher(
    state: TerminalsState, device: String?, projects: List<ProjectRow>, dismiss: () -> Unit, open: (Destination) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    var query by remember { mutableStateOf("") }
    val entries = remember(projects, state.chats, state.projectActivity, state.projectSource, query) {
        val chats = projects.flatMap { project ->
            val known = state.chats[device to project.id]?.rows.orEmpty().map { Destination(project, it.id, it.name) }
            val live = state.projectActivity.filter { state.projectSource == device && it.project == project.id }
                .map { Destination(project, it.thread, "Codex · " + it.thread.take(8)) }
            (known + live).distinctBy { it.thread }
        }
        val term = query.trim()
        (projects.map { Destination(it) } + chats).filter {
            it.title.contains(term, true) || it.project.name.contains(term, true) || it.project.detail.contains(term, true)
        }
    }
    val focus = remember { FocusRequester() }
    val list = rememberLazyListState()
    var selected by remember(query) { mutableStateOf(0) }
    Dialog(onDismissRequest = dismiss) {
        Surface(Modifier.widthIn(max = 540.dp).fillMaxWidth().onPreviewKeyEvent {
            if (it.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
            when (it.key) {
                Key.DirectionDown -> selected = (selected + 1).coerceAtMost(entries.lastIndex.coerceAtLeast(0))
                Key.DirectionUp -> selected = (selected - 1).coerceAtLeast(0)
                Key.Enter, Key.NumPadEnter -> entries.getOrNull(selected)?.let(open)
                Key.Escape -> dismiss()
                else -> return@onPreviewKeyEvent false
            }
            true
        }, shape = RoundedCornerShape(18.dp), color = colors.surface) {
            Column(Modifier.padding(14.dp)) {
                Row(Modifier.fillMaxWidth().padding(8.dp), horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    ProjectSymbol(Symbol.SEARCH, colors.onSurfaceVariant)
                    BasicTextField(query, { query = it }, Modifier.weight(1f).focusRequester(focus),
                        textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface), singleLine = true,
                        cursorBrush = androidx.compose.ui.graphics.SolidColor(colors.primary), decorationBox = { field ->
                            if (query.isEmpty()) Text("Search projects and chats", color = colors.onSurfaceVariant)
                            field()
                        })
                    Text("Esc", Modifier.clickable(onClick = dismiss), color = colors.onSurfaceVariant)
                }
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                if (entries.isEmpty()) Text("No matches", Modifier.padding(12.dp))
                LazyColumn(Modifier.heightIn(max = 350.dp).weight(1f, fill = false), state = list) {
                    itemsIndexed(entries) { index, entry ->
                        if (index == 0 || (entry.thread != null && entries[index - 1].thread == null))
                            Text(if (entry.thread == null) "Projects" else "Chats", Modifier.padding(8.dp),
                                color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
                        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                            .background(if (index == selected) colors.primaryContainer else Color.Transparent)
                            .clickable { open(entry) }.padding(9.dp), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            if (entry.thread == null) ProjectBadge(entry.project) else ProjectSymbol(Symbol.CHAT, colors.onSurfaceVariant)
                            Text(entry.title, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (entry.thread != null) Text(entry.project.name, Modifier.widthIn(max = 130.dp),
                                color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            ActivityMark(state, device, entry)
                        }
                    }
                }
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                Text("↑ ↓  Select      Enter  Open      Esc  Close", Modifier.padding(start = 8.dp),
                    color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
            }
        }
        LaunchedEffect(Unit) { focus.requestFocus() }
        LaunchedEffect(selected, entries.size) {
            if (selected > entries.lastIndex) selected = 0
            else if (list.layoutInfo.visibleItemsInfo.none { it.index == selected }) list.requestScrollToItem(selected)
        }
    }
}
