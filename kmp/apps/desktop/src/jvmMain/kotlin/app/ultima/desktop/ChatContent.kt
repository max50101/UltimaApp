package app.ultima.desktop

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.awt.Desktop
import java.nio.file.Path
import kotlinx.coroutines.*

private val codeToken = Regex("""//[^\n]*|#[^\n]*|"(?:\\.|[^"\\\n])*+"|'(?:\\.|[^'\\\n])*+'|\b(?:fun|val|var|let|def|func|public|private|internal|class|object|interface|struct|enum|return|if|else|when|for|in|while|do|switch|case|break|continue|try|throw|catch|async|await|suspend|import|from|package|export|const|function|new|true|false|null|nil|None|True|False|SELECT|WHERE|FROM|INSERT|UPDATE|LIMIT|ORDER|BY)\b|\b\d+(?:\.\d+)?\b""")

internal fun highlightedCode(text: String, dark: Boolean) = buildAnnotatedString {
    append(text)
    for (match in codeToken.findAll(text).take(10000)) {
        val color = when (match.value.first()) {
            '/', '#' -> if (dark) Color(0xFF96ABBC) else Color(0xFF566779)
            '"', '\'' -> if (dark) Color(0xFF8CDBA9) else Color(0xFF13693D)
            in '0'..'9' -> if (dark) Color(0xFFFFBC81) else Color(0xFF924100)
            else -> if (dark) Color(0xFFCAB2FF) else Color(0xFF7034AD)
        }
        addStyle(SpanStyle(color = color), match.range.first, match.range.last + 1)
    }
}

@Composable
internal fun ChatCode(language: String, code: String) {
    val colors = MaterialTheme.colorScheme
    val dark = colors.surface.luminance() < .5f
    @Suppress("DEPRECATION")
    val clipboard = LocalClipboardManager.current
    var copied by remember(code) { mutableStateOf(false) }
    LaunchedEffect(copied) { if (copied) { delay(1500); copied = false } }
    Column(Modifier.fillMaxWidth().background(colors.surfaceVariant, RoundedCornerShape(12.dp)).padding(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(language.ifBlank { "Code" }, Modifier.weight(1f), color = colors.onSurfaceVariant, maxLines = 1)
            TextButton({ clipboard.setText(AnnotatedString(code)); copied = true }) { Text(if (copied) "Copied" else "Copy code") }
        }
        HorizontalDivider()
        val scroll = rememberScrollState()
        Text(remember(code, dark) { highlightedCode(code, dark) }, Modifier.horizontalScroll(scroll).padding(vertical = 10.dp),
            fontFamily = FontFamily.Monospace, fontSize = 13.sp, lineHeight = 20.sp)
        if (scroll.maxValue > 0) HorizontalScrollbar(rememberScrollbarAdapter(scroll), Modifier.fillMaxWidth())
    }
}

@Composable
internal fun ChatLinkDialog(link: String, local: Boolean, fetch: suspend (String) -> String,
                            results: () -> Unit, close: () -> Unit) {
    val name = link.substringBefore('#').substringAfterLast('/')
    val jobs = rememberCoroutineScope()
    var file by remember(link) { mutableStateOf<PublishedFile?>(null) }
    var path by remember(link) { mutableStateOf<Path?>(null) }
    var status by remember(link) { mutableStateOf("Checking project results…") }
    var preview by remember(link) { mutableStateOf<String?>(null) }
    var busy by remember(link) { mutableStateOf(false) }
    val web = link.startsWith("https://") || link.startsWith("http://")
    LaunchedEffect(link) {
        if (web) { status = "Open this address in your browser?"; return@LaunchedEffect }
        if (local) try { path = Path.of(fetch("local-link " + link.substringBefore('#'))) }
        catch (e: CancellationException) { throw e } catch (_: Exception) { }
        try { file = PublishedFile.parse(fetch("list")).singleOrNull { it.name == name } }
        catch (e: CancellationException) { throw e } catch (_: Exception) { }
        status = when {
            file != null -> "Published result with this filename"
            path != null -> "Local project file"
            else -> "No unique published match. Open Results or ask Codex to publish the file."
        }
        val entry = file ?: return@LaunchedEffect
        if (entry.category in listOf(ResultFilter.MARKDOWN, ResultFilter.TEXT)) try {
            val bytes = java.util.Base64.getDecoder().decode(fetch("read " + entry.id + " 0"))
            preview = bytes.decodeToString() + if (bytes.size < entry.size) "\n…" else ""
        } catch (e: CancellationException) { throw e } catch (_: Exception) { }
    }
    AlertDialog(onDismissRequest = close, title = { Text(if (web) "Open link" else name, maxLines = 2) },
        text = {
            Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SelectionContainer { Text(link) }
                Text(status, style = MaterialTheme.typography.bodySmall)
                if (busy) LinearProgressIndicator()
                file?.takeIf { it.image }?.let { ResultPicture(it, false, fetch, Modifier.fillMaxWidth().height(220.dp)) }
                preview?.let { SelectionContainer { Text(it) } }
                if (path != null || web) TextButton({
                    jobs.launch {
                        try {
                            withContext(Dispatchers.IO) {
                                val desktop = Desktop.getDesktop()
                                if (web) desktop.browse(java.net.URI(link)) else desktop.open(checkNotNull(path).parent.toFile())
                            }
                            close()
                        } catch (e: CancellationException) { throw e }
                        catch (_: Exception) { status = "Could not open this location." }
                    }
                }) { Text(if (web) "Open browser" else "Show folder") }
                file?.let { entry ->
                    fun download(pdf: Boolean) {
                        busy = true
                        jobs.launch {
                            try { downloadBatch(listOf(entry), fetch, { status = it }, {}, pdf) }
                            finally { busy = false }
                        }
                    }
                    Row {
                        if (entry.category == ResultFilter.PDF) TextButton({ download(true) }, enabled = !busy) { Text("Open PDF") }
                        TextButton({ download(false) }, enabled = !busy) { Text("Save to Downloads") }
                    }
                }
            }
        },
        confirmButton = { TextButton(close) { Text("Done") } },
        dismissButton = { if (!web) TextButton({ close(); results() }) { Text("Results") } })
}
