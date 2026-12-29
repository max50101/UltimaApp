package app.ultima.desktop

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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.ultima.domain.*
import app.ultima.presentation.*
import java.time.*
import java.time.format.DateTimeFormatter

// 24-unit paths from docs/design/ultima-codex.html.
internal enum class ChatGlyph(val data: String) {
    BACK("M15 5l-7 7 7 7"),
    RIGHT("M9 5l7 7-7 7"),
    DOWN("M6 9l6 6 6-6"),
    NEXT("M5 12h14m-6-6 6 6-6 6"),
    UP("M12 20V4m-7 7 7-7 7 7"),
    PANEL("M4 4h16q2 0 2 2v12q0 2-2 2H4q-2 0-2-2V6q0-2 2-2M9 4v16"),
    TERM("M4 4h16q2 0 2 2v12q0 2-2 2H4q-2 0-2-2V6q0-2 2-2M6 9l3 3-3 3m6 0h5"),
    PLUS("M12 4v16M4 12h16"),
    MORE("M4.5 12h.2m7.2 0h.2m7.2 0h.2"),
    CHAT("M21 11.5c0 4.7-3.9 8-9 8-1.6 0-3-.3-4.1-.9L3 20l1.5-4A7.6 7.6 0 0 1 3 11.5C3 6.8 7 4 12 4s9 2.8 9 7.5Z"),
    GIT("M6 3a2.5 2.5 0 1 0 .01 0M18 3a2.5 2.5 0 1 0 .01 0M6 16a2.5 2.5 0 1 0 .01 0M6 8v8M18 8q0 5-6 5t-6 4"),
    WAVE("M3 10v4M7.5 6v12M12 3v18M16.5 7v10M21 10v4"),
    SUN("M16 12a4 4 0 1 0-8 0 4 4 0 0 0 8 0M12 2v2m0 16v2M2 12h2m16 0h2M5 5l1.4 1.4m11.2 11.2L19 19M5 19l1.4-1.4M17.6 6.4 19 5"),
    MOON("M20.5 14A9 9 0 0 1 10 3.5a9.1 9.1 0 1 0 10.5 10.5Z"),
    SHIELD("M12 2 3.5 5.5V12Q4 19 12 22q8-3 8.5-10V5.5ZM8.5 12l2.5 2.5 5-5"),
    CHECK("M4 12l5 5L20 6"),
    COPY("M10 8h9q2 0 2 2v9q0 2-2 2h-9q-2 0-2-2v-9q0-2 2-2M5 16H4q-1 0-1-1V5q0-2 2-2h10q1 0 1 1v1"),
    IMAGES("M7 4h13q2 0 2 2v12q0 2-2 2H7q-2 0-2-2V6q0-2 2-2ZM2 8v12q0 2 2 2h12M6 17l5-5 3 3 3-3 5 5M17 8a1 1 0 1 1-2 0 1 1 0 1 1 2 0"),
    CODE("M8 6l-6 6 6 6M16 6l6 6-6 6M14 4l-4 16"),
    EDIT("M12 5H5q-2 0-2 2v12q0 2 2 2h12q2 0 2-2v-7M10 15l1-4L20 2l3 3-9 9Z"),
    CLOCK("M21 12a9 9 0 1 1-18 0 9 9 0 0 1 18 0ZM12 6v6l4 2"),
    PIN("M9 3h7l-1 6 4 4v1H5v-1l4-4ZM12 14v7")
}

@Composable
internal fun Glyph(icon: ChatGlyph, tint: Color = LocalContentColor.current, size: Int = 18) {
    val path = remember(icon) { PathParser().parsePathString(icon.data).toPath() }
    val width = when (icon) {
        ChatGlyph.WAVE -> 2.5f
        ChatGlyph.MORE -> 3.8f
        else -> 1.75f
    }
    Canvas(Modifier.size(size.dp)) {
        scale(this.size.minDimension / 24f, pivot = Offset.Zero) {
            drawPath(path, tint, style = Stroke(width, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}

internal fun chatTime(value: String?): LocalDateTime? {
    val epoch = value?.toLongOrNull()?.takeIf { it > 0 } ?: return null
    val instant = if (epoch >= 1_000_000_000_000) Instant.ofEpochMilli(epoch) else Instant.ofEpochSecond(epoch)
    return instant.atZone(ZoneId.systemDefault()).toLocalDateTime()
}

internal val chatClock = DateTimeFormatter.ofPattern("HH:mm")

internal fun chatDay(day: LocalDate, today: LocalDate = LocalDate.now()) = when (day) {
    today -> "Today"
    today.minusDays(1) -> "Yesterday"
    else -> day.format(DateTimeFormatter.ofPattern("MMM d, yyyy"))
}

@Composable
private fun SidebarAction(icon: ChatGlyph, label: String, count: Int? = null, enabled: Boolean = true, click: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val tint = colors.onSurfaceVariant.copy(alpha = if (enabled) 1f else .6f)
    Row(Modifier.fillMaxWidth().height(41.dp).clip(RoundedCornerShape(10.dp)).clickable(enabled, onClick = click)
        .padding(horizontal = 11.dp), horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Glyph(icon, tint)
        Text(label, Modifier.weight(1f), color = if (enabled) colors.onSurface else tint, fontSize = 14.sp)
        if (count != null) Text(count.toString(), color = tint, fontSize = 13.sp)
    }
}

@Composable
internal fun ChatSidebar(
    state: TerminalsState, target: NativeChatTarget, heading: String, host: String, signal: Color,
    busy: Boolean, pending: Int, resultCount: Int?, changeCount: Int, dark: Boolean,
    back: () -> Unit, collapse: () -> Unit, toggleTheme: () -> Unit, showChanges: () -> Unit, showResults: () -> Unit,
    send: (TerminalsIntent) -> Unit, request: (ProjectOp, String) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val project = state.projects[target.device]?.rows?.find { it.id == target.project }
    val actionsEnabled = !busy && !state.busy && target.scope != null
    val canNavigate = !busy && state.canNavigateProjects
    val page = state.chats[target.device to target.project]
    val chats = page?.rows.orEmpty()
    val today = LocalDate.now()
    val groups = remember(chats, state.chatPins, target.device, today) {
        chats.groupBy { chat ->
            val date = chatTime(chat.detail)?.toLocalDate()
            when {
                (target.device to chat.id) in state.chatPins -> "Pinned"
                date == null -> "Open chats"
                date >= today.minusDays(1) -> chatDay(date, today)
                else -> "Earlier"
            }
        }
    }
    Column(Modifier.width(272.dp).fillMaxHeight().background(colors.surfaceVariant).padding(14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(back, enabled = canNavigate, contentPadding = PaddingValues(horizontal = 6.dp)) {
                Glyph(ChatGlyph.BACK)
                Text("Projects", fontSize = 14.sp)
            }
            Spacer(Modifier.weight(1f))
            IconButton(collapse, Modifier.semantics { contentDescription = "Hide sidebar" }) {
                Glyph(ChatGlyph.PANEL, colors.onSurfaceVariant, 21)
            }
        }
        Row(Modifier.padding(start = 6.dp, top = 10.dp, bottom = 22.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.size(42.dp).background(Brush.linearGradient(listOf(Color(0xFF9974FA),
                Color(0xFF4F36CE))), RoundedCornerShape(13.dp)), Alignment.Center) {
                Glyph(ChatGlyph.WAVE, Color.White, 26)
            }
            Column {
                Text(project?.name ?: "Codex", fontSize = 20.sp, fontWeight = FontWeight.Bold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(Modifier.size(8.dp).background(signal, CircleShape))
                    Text(host, fontSize = 12.sp, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        Surface({ request(ProjectOp.CODEX, "") }, Modifier.fillMaxWidth(), enabled = actionsEnabled,
            shape = RoundedCornerShape(10.dp), border = BorderStroke(1.dp, colors.outlineVariant), shadowElevation = 1.dp) {
            Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Glyph(ChatGlyph.EDIT, colors.primary)
                Text("New chat", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            }
        }
        LazyColumn(Modifier.weight(1f)) {
            for (label in listOf("Pinned", "Open chats", "Today", "Yesterday", "Earlier")) {
                val rows = groups[label] ?: continue
                item {
                    Text(label, Modifier.padding(start = 11.dp, top = 22.dp, bottom = 6.dp), fontSize = 12.sp,
                        color = colors.onSurfaceVariant)
                }
                items(rows.size, key = { rows[it].id }) { i ->
                    val chat = rows[i]
                    val selected = chat.id == target.thread
                    val pinned = label == "Pinned"
                    val tint = if (selected) colors.primary else colors.onSurfaceVariant
                    val name = if (selected) heading else chat.name
                    Row(Modifier.fillMaxWidth().height(44.dp).clip(RoundedCornerShape(10.dp))
                        .background(if (selected) colors.primary.copy(alpha = .11f) else Color.Transparent)
                        .clickable(!selected && canNavigate) { request(ProjectOp.CODEX, chat.id) }.padding(start = 11.dp),
                        horizontalArrangement = Arrangement.spacedBy(9.dp), verticalAlignment = Alignment.CenterVertically) {
                        Glyph(if (selected && pending > 0) ChatGlyph.SHIELD else ChatGlyph.CHAT, tint)
                        Text(name, Modifier.weight(1f), fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            color = if (selected) tint else colors.onSurface,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal)
                        if (selected && pending > 0) Text(pending.toString(), fontSize = 12.sp, color = tint)
                        else app.ultima.ui.ChatStatusDot(state, target.device, target.project, chat.id)
                        IconButton({ send(TerminalsIntent.PinChat(target.device, target.project, chat.id, !pinned)) },
                            Modifier.size(34.dp).semantics { contentDescription = if (pinned) "Unpin $name" else "Pin $name" }) {
                            Glyph(ChatGlyph.PIN, tint.copy(alpha = if (pinned) 1f else .55f), 16)
                        }
                    }
                }
            }
            if (page?.more == true) item {
                TextButton({ request(ProjectOp.CHATS, chats.size.toString()) }, enabled = actionsEnabled) { Text("Show older chats") }
            }
        }
        HorizontalDivider(Modifier.padding(6.dp))
        SidebarAction(ChatGlyph.IMAGES, "Results", resultCount, actionsEnabled, showResults)
        SidebarAction(ChatGlyph.GIT, "Changes", changeCount, changeCount > 0, showChanges)
        SidebarAction(ChatGlyph.TERM, "Terminal", enabled = actionsEnabled) { request(ProjectOp.SHELL, "") }
        Spacer(Modifier.height(18.dp))
        SidebarAction(if (dark) ChatGlyph.SUN else ChatGlyph.MOON, if (dark) "Light theme" else "Dark theme", click = toggleTheme)
    }
}
