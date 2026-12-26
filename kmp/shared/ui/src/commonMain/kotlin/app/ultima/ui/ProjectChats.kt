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
    fun running(chat: ProjectRow) = native && (chat.detail.isEmpty() || live.any { it.thread == chat.id })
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
                else Modifier).clickable(enabled = enabled) { show() }.padding(start = 12.dp, end = 3.dp, top = 10.dp, bottom = 10.dp),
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
                        DropdownMenuItem({ Text("Open chat") }, { menu = false; show() }, enabled = enabled)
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
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(22.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Text("Overview", style = MaterialTheme.typography.headlineSmall)
            Text(name, color = colors.onSurfaceVariant)
            Row(Modifier.fillMaxWidth().padding(vertical = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val counts = listOf(projects.size to "Projects", groups["Working"].orEmpty().size to "Working",
                    groups["Needs attention"].orEmpty().size to "Attention")
                for ((count, label) in counts) {
                    Column(Modifier.weight(1f).background(colors.surfaceVariant, RoundedCornerShape(14.dp)).padding(12.dp)) {
                        Text(count.toString(), style = MaterialTheme.typography.headlineSmall,
                            color = if (label == "Attention" && count > 0) ProjectIndicator.APPROVAL.tint else colors.primary)
                        Text(label, style = MaterialTheme.typography.labelLarge)
                    }
                }
            }
            if (sessions.isEmpty()) Text("No live Codex chats reported. Open a project to start a chat.",
                color = colors.onSurfaceVariant)
        }
        for (title in listOf("Needs attention", "Working", "Completed", "Open")) {
            val rows = groups[title] ?: continue
            item { Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 8.dp)) }
            items(rows.size, key = { rows[it].thread }) { index ->
                val chat = rows[index]
                val project = known.getValue(chat.project)
                val status = state.indicator(device, chat.project, chat.thread)
                val label = state.chats[device to chat.project]?.rows?.find { it.id == chat.thread }?.name
                fun open(op: ProjectOp) {
                    send(TerminalsIntent.Project(device, ProjectRequest(op, project.id,
                        if (op == ProjectOp.CODEX) chat.thread else "")))
                }
                OutlinedCard(Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp)) {
                    Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (status != null) IndicatorDot(status)
                        Column(Modifier.weight(1f).clickable { choose(project.id) }) {
                            Text(project.name, style = MaterialTheme.typography.titleMedium)
                            Text((status?.label ?: title) + " · " + (label ?: chat.thread.take(8)),
                                maxLines = 2, overflow = TextOverflow.Ellipsis, color = colors.onSurfaceVariant)
                        }
                        if (chat.phase == ChatPhase.OPEN && chat.reply != null)
                            TextButton({ open(ProjectOp.RESULTS) }, enabled = !state.busy) { Text("Results") }
                        TextButton({ open(ProjectOp.CODEX) }, enabled = !state.busy) {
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
        item { Text("All projects", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 8.dp)) }
        items(projects.size, key = { "project-" + projects[it].id }) { index ->
            val row = projects[index]
            Row(Modifier.fillMaxWidth().clickable { choose(row.id) }.padding(vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                ProjectMark(colors.primary)
                Text(row.name, Modifier.weight(1f))
                Text(row.detail, color = colors.onSurfaceVariant)
            }
        }
    }
}
