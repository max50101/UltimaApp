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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.ByteArrayOutputStream
import kotlinx.serialization.json.*

private val inline = Regex("""\*\*([^*\n]+)\*\*|`([^`\n]+)`|!\[([^\]\n]{0,256})]\(([^()\n]{1,2048})\)""")
private val heading = Regex("""^#{1,6}\s+(.+)""")
private val fence = Regex("""(?m)^```[^\n]*\n([\s\S]*?)(?:^```[ \t]*$|\z)""")

// Render only text styles. Never navigate to an arbitrary URI or read a path supplied by Markdown.
internal fun chatText(source: String, codeBackground: Color): AnnotatedString = buildAnnotatedString {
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
                else -> append(parts[3].ifBlank { parts[4].substringAfterLast('/') })
            }
            position = match.range.last + 1
        }
        append(content.substring(position))
        if (title != null) pop()
    }
}

@Composable
private fun FormattedAnswer(source: String) {
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp, lineHeight = 23.sp)
    @Composable fun paragraph(text: String) {
        if (text.isNotBlank()) Text(remember(text, colors.surfaceVariant) { chatText(text.trim(), colors.surfaceVariant) },
            style = style)
    }
    SelectionContainer {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            var position = 0
            for (match in fence.findAll(source)) {
                paragraph(source.substring(position, match.range.first))
                Text(match.groupValues[1].trimEnd(), Modifier.fillMaxWidth()
                    .background(colors.surfaceVariant, RoundedCornerShape(12.dp))
                    .horizontalScroll(rememberScrollState()).padding(14.dp),
                    fontFamily = FontFamily.Monospace, fontSize = 13.sp, lineHeight = 20.sp)
                position = match.range.last + 1
            }
            paragraph(source.substring(position))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ChatMessage(message: JsonObject, fetch: suspend (String) -> String, openResults: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val text = message.getValue("text").jsonPrimitive.content
    if (message["role"]?.jsonPrimitive?.content == "USER") {
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
            SelectionContainer {
                Column(Modifier.widthIn(max = 590.dp).background(colors.primaryContainer,
                    RoundedCornerShape(18.dp, 18.dp, 5.dp, 18.dp)).padding(horizontal = 17.dp, vertical = 13.dp)) {
                    Text(text, fontSize = 15.sp, lineHeight = 22.sp)
                    message["images"]?.jsonPrimitive?.intOrNull?.takeIf { it > 0 }?.let { Text("Images · $it") }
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
            Text("</>", color = colors.surface, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(9.dp)) {
            Text("Codex", Modifier.padding(top = 4.dp), fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
            FormattedAnswer(text)
            if (pictures.isNotEmpty()) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    for (file in pictures) key(file.id) {
                        Column(Modifier.widthIn(max = 332.dp).clip(RoundedCornerShape(16.dp))
                            .background(colors.surfaceVariant).clickable(onClickLabel = "View image") { preview = file }
                            .padding(10.dp)) {
                            ResultPicture(file, true, { fetch("image-$it") }, Modifier.fillMaxWidth().height(246.dp))
                            Text(file.name, Modifier.padding(top = 8.dp), color = colors.onSurfaceVariant,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            } else if (text.contains("](sandbox:") && text.contains("![")) {
                TextButton(openResults) { Text("Image unavailable here · Check Results") }
            }
            @Suppress("DEPRECATION")
            val clipboard = LocalClipboardManager.current
            var copied by remember(text) { mutableStateOf(false) }
            Text(if (copied) "Copied" else "Copy", modifier = Modifier.clickable {
                clipboard.setText(AnnotatedString(text))
                copied = true
            }.padding(vertical = 5.dp), color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelLarge)
        }
    }
}
