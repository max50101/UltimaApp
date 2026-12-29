package app.ultima.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.ultima.domain.*
import app.ultima.presentation.*

internal enum class ProjectIndicator(val label: String) {
    FAILED("Turn failed"), APPROVAL("Approval needed"), INPUT("Waiting for input"), WORKING("Working"), UNREAD("New reply");

    val tint: Color
        @Composable get() {
            val dark = MaterialTheme.colorScheme.background.luminance() < .5f
            return when (this) {
                FAILED -> MaterialTheme.colorScheme.error
                APPROVAL, INPUT -> if (dark) Color(0xFFFFBC61) else Color(0xFFAB5700)
                WORKING -> if (dark) Color(0xFF70D3A6) else Color(0xFF087651)
                UNREAD -> MaterialTheme.colorScheme.primary
            }
        }
}

internal fun TerminalsState.indicator(device: String?, project: String, thread: String? = null): ProjectIndicator? {
    if (device != projectSource) return null
    return projectActivity.mapNotNull { item ->
        if (item.project != project || (thread != null && item.thread != thread)) return@mapNotNull null
        when (item.phase) {
            ChatPhase.FAILED -> ProjectIndicator.FAILED
            ChatPhase.APPROVAL -> ProjectIndicator.APPROVAL
            ChatPhase.INPUT -> ProjectIndicator.INPUT
            ChatPhase.WORKING -> ProjectIndicator.WORKING
            ChatPhase.OPEN -> if (item.reply != null && seenReplies[device to item.thread] != item.reply)
                ProjectIndicator.UNREAD else null
        }
    }.minByOrNull { it.ordinal }
}

@Composable
fun ChatStatusDot(state: TerminalsState, device: String?, project: String, thread: String) {
    state.indicator(device, project, thread)?.let { IndicatorDot(it) }
}

@Composable
internal fun IndicatorDot(indicator: ProjectIndicator) {
    Box(Modifier.size(10.dp).background(indicator.tint, CircleShape)
        .semantics { contentDescription = indicator.label })
}

@Composable
internal fun ProjectChats(
    state: TerminalsState, device: String?, project: String, computer: String, active: List<ProjectRow>,
    query: String, enabled: Boolean, request: (ProjectOp, String) -> Unit, send: (TerminalsIntent) -> Unit,
) {
    val page = state.chats[device to project]
    val native = LocalCodex.current != null
    val canOpen = enabled || (native && state.readingProject &&
        (device == null || state.sharing.starters.any { it.deviceId == device && !it.needsPassword }))
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val date = LocalProjectDate.current
    val live = if (state.projectSource == device) state.projectActivity.filter { it.project == project } else emptyList()
    // A project overview can hold fewer rows than there are running chats. Keep every
    // actionable thread reachable even before the next page of history has loaded.
    val known = page?.rows.orEmpty()
    val missing = live.filter { item -> known.none { it.id == item.thread } }
        .map { ProjectRow(it.thread, "Codex · " + it.thread.take(8), "") }
    val rows = (known + missing).filter { chat ->
        active.none { it.detail == chat.id } &&
            (chat.name.contains(query, true) || chat.preview.orEmpty().contains(query, true))
    }
    val current = device != null && state.projectSource == device &&
        state.projectActivityStatus == ProjectActivityStatus.CURRENT
    fun running(chat: ProjectRow) = native && ((!current && chat.detail.isEmpty()) || live.any { it.thread == chat.id })
    val groups = rows.groupBy { chat ->
        when {
            running(chat) -> "Active"
            (device to chat.id) in state.chatPins -> "Pinned"
            else -> date(chat.detail)?.first ?: "Earlier"
        }
    }
    if (rows.isEmpty() && !state.busy) {
        Text(when {
            page == null -> "Chat history is unavailable."
            query.isNotEmpty() -> "No matching chats"
            else -> "No saved chats in this project."
        }, color = colors.onSurfaceVariant)
        if (page == null) TextButton({ request(ProjectOp.CHATS, "") }, enabled = enabled) { Text("Load Codex chats") }
    }
    for (group in (listOf("Active", "Pinned") + groups.keys).distinct()) {
        val entries = groups[group] ?: continue
        Text(group, Modifier.padding(top = 12.dp, bottom = 4.dp), color = colors.onSurfaceVariant, style = type.titleSmall)
        for (chat in entries) key(chat.id) {
            val opened = running(chat)
            val indicator = state.indicator(device, project, chat.id)
            val tint = indicator?.tint ?: if (opened) WorkspaceStyle.green else colors.onSurfaceVariant
            val shape = RoundedCornerShape(13.dp)
            val pinned = device to chat.id in state.chatPins
            val preview = chat.preview?.takeUnless { it.isBlank() || it == chat.name }
            fun show() = request(if (native) ProjectOp.CODEX else ProjectOp.RESUME, chat.id)
            Row(Modifier.fillMaxWidth().clip(shape).then(if (opened) Modifier.border(1.dp, colors.outlineVariant, shape)
                else Modifier).clickable(enabled = canOpen) { show() }.padding(start = 12.dp, end = 3.dp, top = 10.dp, bottom = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(37.dp).background(if (opened) tint.copy(alpha = .11f) else colors.surfaceVariant,
                    RoundedCornerShape(11.dp)), Alignment.Center) { ProjectSymbol(Symbol.CHAT, tint) }
                Column(Modifier.weight(1f)) {
                    Text(chat.name, style = type.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (opened || preview != null) Text(if (opened) "Codex · " + (indicator?.label ?: "Open on $computer")
                        else preview.orEmpty(), color = tint, style = type.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (opened) Text("Open", style = type.titleSmall, color = colors.primary)
                else if (!native) Text("Resume", color = colors.primary, style = type.titleSmall)
                else date(chat.detail)?.let { Text(it.second, color = colors.onSurfaceVariant, style = type.bodyMedium) }
                if (native) Box {
                    var menu by remember { mutableStateOf(false) }
                    IconButton({ menu = true }, Modifier.semantics { contentDescription = "Options for " + chat.name }) {
                        ProjectSymbol(Symbol.MORE, colors.onSurfaceVariant)
                    }
                    DropdownMenu(menu, { menu = false }) {
                        DropdownMenuItem({ Text("Open chat") }, { menu = false; show() }, enabled = canOpen)
                        if (!opened) DropdownMenuItem({ Text("Resume in Terminal") },
                            { menu = false; request(ProjectOp.RESUME, chat.id) }, enabled = enabled)
                        if (chat in known) DropdownMenuItem({ Text(if (pinned) "Unpin chat" else "Pin chat") }, {
                            menu = false
                            send(TerminalsIntent.PinChat(device, project, chat.id, !pinned))
                        })
                    }
                }
            }
            if (!opened) HorizontalDivider(color = colors.outlineVariant)
        }
    }
    if (page?.more == true) TextButton({ request(ProjectOp.CHATS, page.rows.size.toString()) }, enabled = enabled) {
        Text("Load more chats")
    }
}

@Composable
internal fun ProjectOverviewPanel(
    state: TerminalsState, device: String?, name: String, projects: List<ProjectRow>,
    choose: (String) -> Unit, send: (TerminalsIntent) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val known = projects.associateBy { it.id }
    val sessions = state.projectActivity.filter { device == state.projectSource && it.project in known }
    val groups = sessions.groupBy {
        when (it.phase) {
            ChatPhase.APPROVAL, ChatPhase.INPUT, ChatPhase.FAILED -> "Needs attention"
            ChatPhase.WORKING -> "Working"
            ChatPhase.OPEN -> if (it.reply != null) "Completed" else "Open"
        }
    }
    val categories = listOf("Needs attention", "Working", "Completed", "Open")
    var filter by remember(device) { mutableStateOf<String?>(null) }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(22.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Overview", style = MaterialTheme.typography.headlineSmall)
                    Text(name, color = colors.onSurfaceVariant)
                }
                if (state.projectActivityStatus == ProjectActivityStatus.CURRENT)
                    OutlinedButton({ send(TerminalsIntent.Project(device, ProjectRequest(ProjectOp.LIST))) },
                        enabled = !state.busy) { Text("Refresh") }
            }
            Row(Modifier.padding(vertical = 14.dp).horizontalScroll(rememberScrollState())
                .background(colors.surfaceVariant, RoundedCornerShape(12.dp)).padding(4.dp)) {
                for (category in listOf(null) + categories) {
                    val chosen = filter == category
                    val count = if (category == null) sessions.size else groups[category].orEmpty().size
                    Row(Modifier.clip(RoundedCornerShape(9.dp))
                        .background(if (chosen) colors.surface else Color.Transparent)
                        .clickable(role = Role.Tab) { filter = category }.semantics { selected = chosen }
                        .padding(horizontal = 10.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                        Text(category ?: "All chats", style = MaterialTheme.typography.labelLarge,
                            color = if (chosen) colors.primary else colors.onSurfaceVariant)
                        Text(count.toString(), style = MaterialTheme.typography.labelLarge,
                            color = if (category == "Needs attention" && count > 0) ProjectIndicator.APPROVAL.tint else colors.onSurfaceVariant)
                    }
                }
            }
            if (filter != null && groups[filter].isNullOrEmpty() && state.projectActivityStatus == ProjectActivityStatus.CURRENT)
                Text("No chats in this category.", color = colors.onSurfaceVariant)
            when (state.projectActivityStatus) {
                ProjectActivityStatus.LOADING -> Text("Updating chats…", color = colors.onSurfaceVariant)
                ProjectActivityStatus.CURRENT -> if (sessions.isEmpty())
                    Text("No live Codex chats reported. Open a project to start a chat.", color = colors.onSurfaceVariant)
                ProjectActivityStatus.STALE, ProjectActivityStatus.DENIED -> {
                    val message = when {
                        state.projectActivityStatus == ProjectActivityStatus.DENIED -> "Refresh Projects to verify access to chats."
                        sessions.isEmpty() -> "Couldn’t update chats. Retrying…"
                        else -> "Showing the last known chats. Retrying…"
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(message, Modifier.weight(1f), color = colors.onSurfaceVariant)
                        TextButton({ send(TerminalsIntent.Project(device, ProjectRequest(ProjectOp.LIST))) },
                            enabled = !state.busy) { Text("Refresh Projects") }
                    }
                }
            }
        }
        for (title in categories) {
            if (filter != null && filter != title) continue
            val rows = groups[title] ?: continue
            items(rows.size, key = { rows[it].project to rows[it].thread }) { index ->
                val chat = rows[index]
                val project = known.getValue(chat.project)
                val status = state.indicator(device, chat.project, chat.thread)
                val label = state.chats[device to chat.project]?.rows?.find { it.id == chat.thread }?.name
                fun open(op: ProjectOp) {
                    send(TerminalsIntent.Project(device, ProjectRequest(op, project.id,
                        if (op == ProjectOp.CODEX) chat.thread else "")))
                }
                HorizontalDivider(color = colors.outlineVariant)
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val wide = maxWidth >= 540.dp
                    Row(Modifier.fillMaxWidth().padding(vertical = 9.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Column(Modifier.weight(1f).clickable(enabled = state.canNavigateProjects) { open(ProjectOp.CODEX) }) {
                            Text(label ?: "Codex · " + chat.thread.take(8), style = MaterialTheme.typography.titleSmall,
                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text((if (wide) "" else project.name + " · ") + (status?.label ?: title),
                                style = MaterialTheme.typography.bodySmall, color = status?.tint ?: colors.onSurfaceVariant,
                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                        if (wide) Row(Modifier.weight(.65f).clickable { choose(project.id) },
                            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            ProjectBadge(project)
                            Text(project.name, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.labelLarge)
                        }
                        if (chat.phase == ChatPhase.OPEN && chat.reply != null)
                            TextButton({ open(ProjectOp.RESULTS) }, Modifier.width(80.dp), enabled = !state.busy) { Text("Results") }
                        else if (wide) Spacer(Modifier.width(80.dp))
                        TextButton({ open(ProjectOp.CODEX) }, Modifier.width(98.dp), enabled = state.canNavigateProjects) {
                            Text(when (chat.phase) {
                                ChatPhase.APPROVAL -> "Review"
                                ChatPhase.INPUT -> "Reply"
                                else -> "Open chat"
                            })
                        }
                    }
                }
            }
        }
        item {
            HorizontalDivider(color = colors.outlineVariant)
            Text("All projects", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 16.dp))
        }
        items(projects.size, key = { "project-" + projects[it].id }) { index ->
            val row = projects[index]
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable { choose(row.id) }.padding(8.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                ProjectBadge(row)
                Text(row.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(row.detail, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = 160.dp))
            }
        }
    }
}
