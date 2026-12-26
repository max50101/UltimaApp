package app.ultima.desktop

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.*
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.ByteArrayOutputStream
import kotlinx.serialization.json.*

private val inline = Regex("""\*\*([^*\n]+)\*\*|`([^`\n]+)`|(!?)\[([^\]\n]{0,256})]\(([^()\n]{1,2048})\)""")
private val heading = Regex("""^#{1,6}\s+(.+)""")
private val fence = Regex("""(?m)^```[^\n]*\n([\s\S]*?)(?:^```[ \t]*$|\z)""")

// Links are resolved by the viewer only after a click. Never open a Markdown URI automatically.
internal fun chatText(source: String, codeBackground: Color, link: ((String) -> Unit)? = null): AnnotatedString = buildAnnotatedString {
    for ((index, line) in source.lines().withIndex()) {
        if (index != 0) append('\n')
        val title = heading.matchEntire(line)
        if (title != null) pushStyle(SpanStyle(fontWeight = FontWeight.Bold, fontSize = 17.sp))
        val content = title?.groupValues?.get(1) ?: if (line.startsWith("- ")) "• " + line.drop(2) else line
        var position = 0
        for (match in inline.findAll(content)) {
            append(content.substring(position, match.range.first))
            val parts = match.groupValues
            when {
                parts[1].isNotEmpty() -> withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(parts[1]) }
                parts[2].isNotEmpty() -> withStyle(SpanStyle(fontFamily = FontFamily.Monospace,
                    background = codeBackground, fontSize = 14.sp)) { append(parts[2]) }
                else -> {
                    val label = parts[4].ifBlank { parts[5].substringAfterLast('/') }
                    if (parts[3].isNotEmpty() || link == null) append(label) else {
                        withLink(LinkAnnotation.Clickable(parts[5], styles = TextLinkStyles(style = SpanStyle(
                            textDecoration = androidx.compose.ui.text.style.TextDecoration.Underline)),
                            linkInteractionListener = { link(parts[5]) })) { append(label) }
                    }
                }
            }
            position = match.range.last + 1
        }
        append(content.substring(position))
        if (title != null) pop()
    }
}

@Composable
private fun ChatChecklist(list: AnswerBlock.Checklist, style: TextStyle, link: (String) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val firstLine = with(LocalDensity.current) { style.lineHeight.toDp() }
    val shape = RoundedCornerShape(4.dp)
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        for (task in list.entries) {
            Row(Modifier.padding(start = (task.indent.coerceAtMost(12) * 9).dp).semantics(mergeDescendants = true) {
                role = Role.Checkbox
                toggleableState = ToggleableState(task.checked)
                disabled()
            }, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                Box(Modifier.height(firstLine), contentAlignment = Alignment.Center) {
                    val mark = if (task.checked) Modifier.background(Color(0xFF178657), shape)
                        else Modifier.border(1.5.dp, colors.onSurfaceVariant.copy(alpha = 0.7f), shape)
                    Box(Modifier.size(16.dp).then(mark), contentAlignment = Alignment.Center) {
                        if (task.checked) Glyph(ChatGlyph.CHECK, Color.White, 14)
                    }
                }
                Text(remember(task.text, colors.surfaceVariant) { chatText(task.text, colors.surfaceVariant, link) }, style = style)
            }
        }
    }
}

@Composable
private fun FormattedAnswer(source: String, link: (String) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp, lineHeight = 23.sp)
    @Composable fun paragraph(text: String) {
        for (block in remember(text) { answerBlocks(text) }) {
            when (block) {
                is AnswerBlock.Table -> ChatTable(block, link)
                is AnswerBlock.Checklist -> ChatChecklist(block, style, link)
                is AnswerBlock.Paragraph -> if (block.text.isNotBlank()) {
                    Text(remember(block.text, colors.surfaceVariant) { chatText(block.text.trim(), colors.surfaceVariant, link) },
                        style = style)
                }
            }
        }
    }
    SelectionContainer {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            var position = 0
            for (match in fence.findAll(source)) {
                paragraph(source.substring(position, match.range.first))
                ChatCode(match.value.substringBefore('\n').drop(3).trim(), match.groupValues[1].trimEnd())
                position = match.range.last + 1
            }
            paragraph(source.substring(position))
        }
    }
}

internal data class ChatChange(val file: String, val added: Int, val removed: Int, val fileId: Int? = null)

internal fun chatEdits(messages: List<JsonObject>): List<ChatChange> =
    messages.flatMap { (it["edits"] as? JsonArray).orEmpty() }.mapNotNull { item ->
        val edit = item as? JsonObject ?: return@mapNotNull null
        ChatChange(edit["file"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null,
            edit["added"]?.jsonPrimitive?.intOrNull ?: 0, edit["removed"]?.jsonPrimitive?.intOrNull ?: 0,
            edit["fileId"]?.jsonPrimitive?.intOrNull)
    }.groupBy { it.fileId to it.file }.values.map { edits ->
        edits.first().copy(added = edits.sumOf { it.added }, removed = edits.sumOf { it.removed })
    }

@Composable
private fun LineCounts(added: Int, removed: Int) {
    Text("+$added", fontSize = 13.sp, color = if (MaterialTheme.colorScheme.surface == Color.White)
        Color(0xFF087854) else Color(0xFF65DAA5))
    Text("−$removed", fontSize = 13.sp, color = MaterialTheme.colorScheme.error)
}

@Composable
internal fun ChangeRow(change: ChatChange) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(change.file, Modifier.weight(1f), fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
        LineCounts(change.added, change.removed)
    }
}

@Composable
private fun EditSummary(edits: List<ChatChange>) {
    var expanded by remember(edits) { mutableStateOf(false) }
    Row(Modifier.clip(RoundedCornerShape(6.dp)).clickable { expanded = !expanded }.padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Glyph(ChatGlyph.CHECK, MaterialTheme.colorScheme.primary, 16)
        Text(if (edits.size == 1) "Changed 1 file" else "Changed " + edits.size + " files", fontSize = 13.sp)
        LineCounts(edits.sumOf { it.added }, edits.sumOf { it.removed })
        Glyph(if (expanded) ChatGlyph.DOWN else ChatGlyph.RIGHT, size = 14)
    }
    if (expanded) Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant,
        RoundedCornerShape(10.dp)).padding(12.dp)) { edits.forEach { ChangeRow(it) } }
}

@Composable
internal fun ChatMessage(message: JsonObject, fetch: suspend (String) -> String, openResults: () -> Unit, local: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    val text = message.getValue("text").jsonPrimitive.content
    if (message["role"]?.jsonPrimitive?.content == "USER") {
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
            SelectionContainer {
                Column(Modifier.widthIn(max = 590.dp).background(colors.primaryContainer,
                    RoundedCornerShape(20.dp, 20.dp, 6.dp, 20.dp)).padding(horizontal = 17.dp, vertical = 13.dp)) {
                    if (text.isNotBlank()) Text(text, fontSize = 15.sp, lineHeight = 22.sp)
                    val sent = remember(message) {
                        message["photos"]?.jsonArray.orEmpty().mapNotNull { item ->
                            runCatching { PublishedFile.parse(item.jsonPrimitive.content).single() }.getOrNull()
                        }
                    }
                    var show by remember { mutableStateOf<PublishedFile?>(null) }
                    show?.let { file ->
                        ImageViewer(file.name, { show = null }) {
                            ByteArrayOutputStream(file.size).apply { file.read({ fetch("photo-$it") }, ::write) }.toByteArray()
                        }
                    }
                    if (sent.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState()).padding(top = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (file in sent) key(file.id) {
                            ResultPicture(file, false, { fetch("photo-$it") }, Modifier.size(118.dp, 88.dp)
                                .clip(RoundedCornerShape(10.dp)).clickable { show = file })
                        }
                    }
                    message["images"]?.jsonPrimitive?.intOrNull?.minus(sent.size)?.takeIf { it > 0 }?.let { Text("Images · $it") }
                }
            }
        }
        return
    }
    val pictures = remember(message) {
        message["pictures"]?.jsonArray.orEmpty().mapNotNull { item ->
            runCatching { PublishedFile.parse(item.jsonPrimitive.content).single() }.getOrNull()
        }.distinctBy { it.id }
    }
    var preview by remember { mutableStateOf<PublishedFile?>(null) }
    preview?.let { file ->
        ImageViewer(file.name, { preview = null }) {
            ByteArrayOutputStream(file.size).apply { file.read({ fetch("image-$it") }, ::write) }.toByteArray()
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(11.dp)) {
        Box(Modifier.size(30.dp).background(colors.onSurface, RoundedCornerShape(10.dp)), Alignment.Center) {
            Glyph(ChatGlyph.CODE, colors.surface, 18)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            val at = chatTime(message["at"]?.jsonPrimitive?.contentOrNull)
            Row(Modifier.height(30.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                Text("Codex", fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                if (at != null) Text(at.format(chatClock), fontSize = 12.sp, color = colors.onSurfaceVariant)
            }
            val edits = remember(message["edits"]) { chatEdits(listOf(message)) }
            if (edits.isNotEmpty()) EditSummary(edits)
            var path by remember { mutableStateOf<String?>(null) }
            path?.let { ChatLinkDialog(it, local, fetch, openResults) { path = null } }
            FormattedAnswer(text) { path = it }
            if (pictures.isNotEmpty()) {
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val columns = if (pictures.size > 1 && maxWidth >= 420.dp) 2 else 1
                    Column(Modifier.widthIn(max = if (columns == 1) 360.dp else maxWidth),
                        verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        for (row in pictures.chunked(columns)) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                row.forEachIndexed { index, file ->
                                    key(file.id) {
                                        val backdrop = if (index == 0) listOf(Color(0xFFF9E4D3), Color(0xFFEBB09C))
                                            else listOf(Color(0xFF653D57), Color(0xFF282C47))
                                        Box(Modifier.weight(1f).aspectRatio(1.35f).clip(RoundedCornerShape(17.dp))
                                            .background(Brush.linearGradient(backdrop))
                                            .clickable(onClickLabel = "View image") { preview = file }.padding(12.dp)) {
                                            ResultPicture(file, true, { fetch("image-$it") }, Modifier.fillMaxSize())
                                        }
                                    }
                                }
                                if (columns > row.size) Spacer(Modifier.weight(1f))
                            }
                        }
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(pictures.singleOrNull()?.name ?: (pictures.size.toString() + " images"),
                        Modifier.weight(1f), fontSize = 12.sp, color = colors.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Row(Modifier.clickable(onClick = openResults).padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Open Results", color = colors.primary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                        Glyph(ChatGlyph.NEXT, colors.primary, 16)
                    }
                }
            } else if (text.contains("](sandbox:") && text.contains("![")) {
                TextButton(openResults) { Text("Image unavailable here · Check Results") }
            }
            @Suppress("DEPRECATION")
            val clipboard = LocalClipboardManager.current
            var copied by remember(text) { mutableStateOf(false) }
            var details by remember(text) { mutableStateOf(false) }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                IconButton({
                    clipboard.setText(AnnotatedString(text))
                    copied = true
                }, Modifier.size(32.dp).semantics { contentDescription = if (copied) "Copied" else "Copy" }) {
                    Glyph(if (copied) ChatGlyph.CHECK else ChatGlyph.COPY, colors.onSurfaceVariant, 16)
                }
                if (at != null) IconButton({ details = !details },
                    Modifier.size(32.dp).semantics { contentDescription = "Message time" }) {
                    Glyph(ChatGlyph.CLOCK, colors.onSurfaceVariant, 16)
                }
                if (details && at != null) Text(at.format(java.time.format.DateTimeFormatter.ofPattern("MMM d, yyyy HH:mm:ss")),
                    color = colors.onSurfaceVariant, fontSize = 12.sp)
                Box {
                    var menu by remember { mutableStateOf(false) }
                    IconButton({ menu = true }, Modifier.size(32.dp).semantics { contentDescription = "Message options" }) {
                        Glyph(ChatGlyph.MORE, colors.onSurfaceVariant, 16)
                    }
                    DropdownMenu(menu, { menu = false }) {
                        DropdownMenuItem({ Text("Open Results") }, { menu = false; openResults() })
                        DropdownMenuItem({ Text("Copy Markdown") }, {
                            menu = false
                            clipboard.setText(AnnotatedString(text))
                            copied = true
                        })
                    }
                }
            }
        }
    }
}
