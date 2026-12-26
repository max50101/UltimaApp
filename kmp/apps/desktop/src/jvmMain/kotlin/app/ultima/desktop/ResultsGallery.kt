package app.ultima.desktop

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindow
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.rememberWindowState
import androidx.compose.ui.input.key.*
import app.ultima.platform.desktop.TerminalPreview
import androidx.compose.ui.window.rememberDialogState
import app.ultima.domain.ProjectRequest
import app.ultima.domain.SyncFailure
import app.ultima.ui.WorkspaceTheme
import java.nio.file.*
import java.text.DateFormat
import java.util.Base64
import java.util.Date
import kotlinx.coroutines.*

internal enum class ResultFilter(val title: String) {
    ALL("All"), IMAGES("Images"), TEXT("Text"), MARKDOWN("Markdown"), PDF("PDF"), OTHERS("Others");

    fun matches(file: PublishedFile) = this == ALL || this == file.category
}

internal data class PublishedFile(val id: String, val size: Int, val time: Long, val session: String, val name: String) {
    val folder get() = size == -1
    private val extension = name.substringAfterLast('.', "").lowercase()
    // Preview support is narrower than the Images filter.
    val image get() = !folder && extension in listOf("png", "jpg", "jpeg")
    val category = when (extension) {
        "png", "jpg", "jpeg", "gif", "webp", "heic", "heif", "avif", "bmp", "tif", "tiff", "svg" -> ResultFilter.IMAGES
        "txt", "text", "log", "csv", "tsv", "json", "jsonl", "xml", "yaml", "yml", "ini", "conf", "properties" -> ResultFilter.TEXT
        "md", "markdown", "mdx", "mdown", "mkd" -> ResultFilter.MARKDOWN
        "pdf" -> ResultFilter.PDF
        else -> ResultFilter.OTHERS
    }

    companion object {
        fun parse(text: String, browsing: Boolean = false): List<PublishedFile> = if (text.isEmpty()) emptyList() else text.lines().map {
            val row = it.split('\t')
            require(row.size == 5 && ProjectRequest.uuid.matches(row[0]) && ProjectRequest.uuid.matches(row[3]))
            val name = row[4]
            require(name.isNotBlank() && !name.startsWith('.') && name.encodeToByteArray().size <= 200 &&
                name.none { c -> c.isISOControl() || c.category == CharCategory.FORMAT || c in "/\\:\u2028\u2029" })
            PublishedFile(row[0], row[1].toInt().also { n -> require(n in 1..67108864 || (browsing && n == -1)) }, row[2].toLong(), row[3], name)
        }.also { require(it.size <= (if (browsing) 201 else 100) && it.distinctBy { file -> file.id }.size == it.size) }
    }

    suspend fun read(fetch: suspend (String) -> String, write: (ByteArray) -> Unit) {
        var offset = 0
        while (offset < size) {
            currentCoroutineContext().ensureActive()
            val block = Base64.getDecoder().decode(fetch("read $id $offset"))
            require(block.size == minOf(196608, size - offset))
            write(block)
            offset += block.size
        }
    }

    suspend fun save(folder: Path, fetch: suspend (String) -> String) = save(folder, fetch) {}

    suspend fun save(folder: Path, fetch: suspend (String) -> String, progress: (Int) -> Unit) =
        saveDownload(folder, name) { out ->
            val context = currentCoroutineContext()
            read(fetch) { block ->
                out.write(block)
                progress(block.size)
                context.ensureActive()
            }
        }
}

private suspend fun saveDownload(folder: Path, name: String, write: suspend (java.io.OutputStream) -> Unit) =
    withContext(Dispatchers.IO) {
        val temp = Files.createTempFile(folder, ".ultima-", ".part")
        try {
            Files.newOutputStream(temp).use { write(it) }
            for (i in 0..999) {
                val destination = folder.resolve(if (i == 0) name else "$i-$name")
                try {
                    Files.createLink(destination, temp)
                    return@withContext
                } catch (_: FileAlreadyExistsException) { }
            }
            error("Name conflict")
        } finally { Files.deleteIfExists(temp) }
    }

private suspend fun downloadsFolder() = withContext(Dispatchers.IO) {
    Files.createDirectories(Path.of(System.getProperty("user.home"), "Downloads"))
}

private fun openInPdfViewer(path: Path) {
    // Desktop.OPEN can be unavailable on Linux even when a PDF handler is registered.
    if (System.getProperty("os.name").startsWith("Linux") && Files.isExecutable(Path.of("/usr/bin/gio"))) {
        val launcher = ProcessBuilder("/usr/bin/gio", "open", path.toString())
            .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        check(launcher.waitFor(10, java.util.concurrent.TimeUnit.SECONDS) && launcher.exitValue() == 0)
    } else {
        java.awt.Desktop.getDesktop().open(path.toFile())
    }
}

internal suspend fun previewPdf(
    file: PublishedFile, fetch: suspend (String) -> String, status: (String) -> Unit, progress: (Float) -> Unit,
    open: (Path) -> Unit = ::openInPdfViewer,
) {
    status("Opening ${file.name}…")
    var ready = false
    try {
        withContext(Dispatchers.IO) {
            require(!file.folder && file.category == ResultFilter.PDF && Path.of(file.name).fileName.toString() == file.name)
            val directory = Files.createTempDirectory("ultima-preview-")
            val path = directory.resolve(file.name)
            var opened = false
            try {
                var bytes = 0
                file.save(directory, fetch) {
                    bytes += it
                    progress(bytes.toFloat() / file.size)
                }
                val header = Files.newInputStream(path).use { it.readNBytes(5) }
                require(header.contentEquals("%PDF-".encodeToByteArray()))
                currentCoroutineContext().ensureActive()
                ready = true
                // The viewer may read lazily, after the Results window has closed.
                directory.toFile().deleteOnExit()
                path.toFile().deleteOnExit()
                open(path)
                opened = true
            } finally {
                if (!opened) {
                    Files.deleteIfExists(path)
                    Files.deleteIfExists(directory)
                }
            }
        }
        status("Opened a temporary copy. Use Save to keep the PDF in Downloads.")
    } catch (e: CancellationException) {
        status("Cancelled")
        throw e
    } catch (_: Exception) {
        status(if (ready) "Couldn’t open the default PDF viewer. Choose a PDF app or save the file instead."
            else "Couldn’t load the PDF. Check the file and connection, or save it instead.")
    }
}

internal suspend fun downloadBatch(
    files: List<PublishedFile>, fetch: suspend (String) -> String,
    status: (String) -> Unit, progress: (Float) -> Unit, preview: Boolean = false,
) {
    if (preview) return previewPdf(files.single(), fetch, status, progress)
    var completed = 0
    var bytes = 0L
    val total = files.sumOf { it.size.toLong() }
    try {
        val folder = downloadsFolder()
        for (file in files) {
            status("Saving ${completed + 1} of ${files.size} · ${file.name}")
            file.save(folder, fetch) {
                bytes += it
                progress(bytes.toFloat() / total)
            }
            completed++
        }
        status("Saved $completed to Downloads")
    } catch (e: CancellationException) {
        status("Cancelled · $completed saved")
        throw e
    } catch (_: Exception) {
        status("Saved $completed of ${files.size}. Check access and disk space.")
    }
}

@Composable
internal fun DownloadProgress(progress: Float, cancel: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        LinearProgressIndicator(progress = { progress }, modifier = Modifier.weight(1f))
        Text("${(progress * 100).toInt()}%")
        TextButton(cancel) { Text("Cancel download") }
    }
}

internal fun decodePicture(bytes: ByteArray): ImageBitmap = org.jetbrains.skia.Image.makeFromEncoded(bytes).use {
    require(it.width in 1..16384 && it.height in 1..16384 && it.width.toLong() * it.height <= 32000000)
    it.toComposeImageBitmap()
}

internal suspend fun monitorActivity(
    notifications: app.ultima.domain.DesktopNotifications,
    check: suspend () -> String, status: (String) -> Unit,
) {
    var previous: List<Long>? = null
    while (currentCoroutineContext().isActive) {
        try {
            val current = check().split(' ').map { it.toLong() }
            require(current.size == 2 && current.all { it >= 0 })
            val before = previous
            previous = current
            var hint = "Watching for new screenshots and completed Codex turns"
            if (before != null) {
                val changes = listOfNotNull(
                    "Codex finished a turn".takeIf { current[0] > before[0] },
                    "New screenshots in Results".takeIf { current[1] > before[1] },
                )
                if (changes.isNotEmpty()) {
                    val sent = notifications.projectActivity(changes.joinToString(". "))
                    if (!sent.accepted) hint = sent.message
                }
            }
            status(hint)
        } catch (e: CancellationException) { throw e } catch (_: Exception) {
            status("Alerts unavailable. Reopen the writable terminal on an updated computer.")
        }
        delay(10_000)
    }
}

internal fun publishInstructions(helper: String, sessionId: String): String {
    val directory = helper.substringBefore(' ')
    require(Regex("ultima-apps-[0-9]{1,20}").matches(directory))
    require(ProjectRequest.uuid.matches(sessionId) && helper == "$directory $sessionId")
    return "Publish only the files I requested to this Ultima session. Run /tmp/$directory/ultima " +
        "publish-session $sessionId followed by the exact quoted file paths. " +
        "Use this command even if ULTIMA_OUTPUT_DIR is missing. If it fails, stop and tell me."
}

@Composable
internal fun ResultsButton(
    close: (() -> Unit)?, watch: String?, toggleWatch: (() -> Unit)?, sessionId: String? = null,
    remote: Boolean = false, lastCount: Int? = null, onCount: (Int?) -> Unit = {},
    prepareHistory: suspend (String) -> String = { "" }, embedded: Boolean = false,
    fetch: suspend (String) -> String,
) {
    var open by remember { mutableStateOf(close != null) }
    var files by remember { mutableStateOf<List<PublishedFile>?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    var refresh by remember { mutableStateOf(0) }
    var showing by remember { mutableStateOf<List<PublishedFile>>(emptyList()) }
    var saving by remember { mutableStateOf(false) }
    var historyNotice by remember { mutableStateOf("") }
    var prepared by remember(open, refresh) { mutableStateOf(false) }
    LaunchedEffect(open, refresh, showing, saving) {
        if (open && !prepared && remote && sessionId != null) {
            historyNotice = prepareHistory(sessionId)
            prepared = true
        }
        if (showing.isNotEmpty() || saving) return@LaunchedEffect
        while (isActive) {
            try {
                val listed = PublishedFile.parse(fetch("list"))
                ensureActive()
                files = listed
                onCount(listed.size)
                failure = null
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                ensureActive()
                files = null
                onCount(null)
                failure = (e as? SyncFailure)?.message ?: "Reconnect to the computer and reopen Results."
            }
            delay(if (failure == null) 4500L else 20000L)
        }
    }
    if (close == null) TextButton({ open = true }) {
        val count = files?.size ?: lastCount ?: 0
        Text(if (count == 0) "Results" else "Results · $count")
    }
    if (!open) return
    fun dismiss() {
        if (close != null) close() else { open = false; showing = emptyList() }
    }
    val gallery: @Composable () -> Unit = {
        WorkspaceTheme {
            Surface(Modifier.fillMaxSize()) {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    var filter by remember { mutableStateOf(ResultFilter.ALL) }
                    val all = files.orEmpty()
                    val items = all.filter(filter::matches)
                    val images = items.filter { it.image }
                    val scope = rememberCoroutineScope()
                    var selected by remember { mutableStateOf(setOf<String>()) }
                    val chosen = items.filter { it.id in selected }
                    var job by remember { mutableStateOf<Job?>(null) }
                    var message by remember { mutableStateOf("") }
                    var progress by remember { mutableFloatStateOf(0f) }
                    fun download(batch: List<PublishedFile>, preview: Boolean = false) {
                        if (saving || batch.isEmpty()) return
                        saving = true
                        progress = 0f
                        job = scope.launch {
                            try { downloadBatch(batch, fetch, { message = it }, { progress = it }, preview) }
                            finally { saving = false }
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (showing.isNotEmpty()) TextButton({ showing = emptyList() }) { Text("‹ Results") }
                        Text(when (showing.size) { 0 -> "Results"; 1 -> showing.first().name; else -> "Compare" },
                            Modifier.weight(1f), style = MaterialTheme.typography.titleLarge,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (showing.isEmpty()) {
                            TextButton({ refresh++ }, enabled = !saving) { Text("Refresh") }
                            if (chosen.size == 2 && chosen.all { it.image })
                                TextButton({ showing = chosen }) { Text("Compare") }
                        } else if (showing.size == 1 && images.size > 1) {
                            for (step in listOf(-1, 1)) TextButton({
                                showing = listOf(images[(images.indexOf(showing.first()) + images.size + step) % images.size])
                            }) { Text(if (step < 0) "Previous" else "Next") }
                        }
                        val batch = showing.ifEmpty { chosen.ifEmpty { items } }
                        Button({ download(batch) }, enabled = batch.isNotEmpty() && !saving) {
                            Text(when {
                                showing.isNotEmpty() -> "Save"
                                chosen.isNotEmpty() -> "Save (${chosen.size})"
                                filter != ResultFilter.ALL -> "Save all (${items.size})"
                                else -> "Save all"
                            })
                        }
                    }
                    if (toggleWatch != null && showing.isEmpty()) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(watch != null, { toggleWatch() })
                            Text(watch ?: "Notify me about screenshots and completed Codex turns in this session",
                                modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                            if (sessionId != null) {
                                var copying by remember { mutableStateOf(false) }
                                TextButton({
                                    copying = true
                                    scope.launch {
                                        try {
                                            val text = publishInstructions(fetch("publish-helper"), sessionId)
                                            java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(
                                                java.awt.datatransfer.StringSelection(text), null)
                                            message = "Copied. Paste into this Codex chat and specify which files to publish."
                                        } catch (e: CancellationException) { throw e } catch (_: Exception) {
                                            message = "Couldn’t copy instructions. Check the host version and terminal access."
                                        } finally { copying = false }
                                    }
                                }, enabled = !copying) { Text("Copy for Codex") }
                            }
                        }
                    }
                    if (showing.isEmpty() && all.isNotEmpty()) {
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            for (type in ResultFilter.entries) {
                                FilterChip(selected = filter == type, enabled = !saving, onClick = {
                                    if (filter != type) {
                                        filter = type
                                        selected = emptySet()
                                        message = ""
                                    }
                                }, label = { Text("${type.title}  ${all.count(type::matches)}") })
                            }
                        }
                    }
                    if (historyNotice.isNotBlank()) Text(historyNotice, style = MaterialTheme.typography.bodySmall)
                    if (message.isNotBlank()) Text(message, style = MaterialTheme.typography.bodySmall)
                    if (saving) DownloadProgress(progress) { job?.cancel() }
                    when {
                        showing.isNotEmpty() -> {
                            Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                for (file in showing) key(file.id) {
                                    Column(Modifier.weight(1f)) {
                                        ResultPicture(file, false, fetch, Modifier.weight(1f).fillMaxWidth())
                                        Text(file.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            }
                            Text("Double-click to zoom or reset. Drag to pan.", style = MaterialTheme.typography.bodySmall)
                        }
                        failure != null -> Text(failure.orEmpty(), color = MaterialTheme.colorScheme.error)
                        files == null -> CircularProgressIndicator()
                        all.isEmpty() -> Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally) {
                            Text("No results yet", style = MaterialTheme.typography.titleLarge)
                            if (sessionId != null) {
                                if (remote) Text("For project files, open Projects → Results on this device, then return here.")
                                else Text("In a regular terminal, enter a registered project folder to see its files.")
                                Text("Use Copy for Codex if this chat can’t find ultima publish.")
                            } else Text("Ask Codex to run ultima publish screenshot.png in your Ultima terminal.")
                        }
                        items.isEmpty() -> Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally) {
                            Text("No files in ${filter.title}", style = MaterialTheme.typography.titleLarge)
                            TextButton({ filter = ResultFilter.ALL }) { Text("Show all results") }
                        }
                        else -> LazyVerticalGrid(GridCells.Adaptive(170.dp), horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            items(items, key = { it.id }) { file ->
                                val checked = file.id in selected
                                fun toggle() { selected = if (checked) selected - file.id else selected + file.id }
                                Card(onClick = {
                                    when {
                                        file.image -> showing = listOf(file)
                                        file.category == ResultFilter.PDF -> download(listOf(file), preview = true)
                                        else -> toggle()
                                    }
                                },
                                    colors = CardDefaults.cardColors(containerColor = if (checked)
                                        MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant)) {
                                    if (file.image) ResultPicture(file, true, fetch, Modifier.fillMaxWidth().height(192.dp).padding(8.dp))
                                    else Box(Modifier.fillMaxWidth().height(192.dp), contentAlignment = Alignment.Center) {
                                        if (file.category == ResultFilter.PDF) {
                                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                                Text("PDF", style = MaterialTheme.typography.titleLarge)
                                                Text("Open in viewer ↗", color = MaterialTheme.colorScheme.primary,
                                                    style = MaterialTheme.typography.labelMedium)
                                            }
                                        } else Text(file.name.substringAfterLast('.', "File").uppercase().take(10))
                                    }
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Checkbox(checked, { toggle() })
                                        Column(Modifier.weight(1f).padding(end = 8.dp, bottom = 8.dp)) {
                                            Text(file.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            Text(DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(file.time)),
                                                style = MaterialTheme.typography.labelSmall)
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
    if (embedded) gallery() else DialogWindow(onCloseRequest = ::dismiss, title = "Ultima · Results",
        state = rememberDialogState(width = 850.dp, height = 660.dp)) { gallery() }
}

@Composable
internal fun ResultPicture(file: PublishedFile, thumbnail: Boolean, fetch: suspend (String) -> String, modifier: Modifier) {
    var image by remember(file.id, thumbnail) { mutableStateOf<ImageBitmap?>(null) }
    var failed by remember(file.id, thumbnail) { mutableStateOf(false) }
    LaunchedEffect(file.id, thumbnail) {
        try {
            image = withContext(Dispatchers.IO) {
                val bytes = if (thumbnail) Base64.getDecoder().decode(fetch("thumb ${file.id} 0"))
                    else java.io.ByteArrayOutputStream(file.size).apply { file.read(fetch, ::write) }.toByteArray()
                decodePicture(bytes)
            }
        } catch (e: CancellationException) { throw e } catch (_: Exception) { failed = true }
    }
    Box(modifier.clipToBounds(), contentAlignment = Alignment.Center) {
        val picture = image
        if (failed) Text("Preview unavailable")
        else if (picture == null) CircularProgressIndicator()
        else {
            var zoom by remember { mutableStateOf(1f) }
            var pan by remember { mutableStateOf(Offset.Zero) }
            val gestures = if (thumbnail) Modifier else Modifier.pointerInput(Unit) {
                detectTapGestures(onDoubleTap = { zoom = if (zoom == 1f) 2.5f else 1f; pan = Offset.Zero })
            }.pointerInput(Unit) {
                detectTransformGestures { _, move, scale, _ ->
                    zoom = (zoom * scale).coerceIn(1f, 6f)
                    pan = if (zoom == 1f) Offset.Zero else pan + move
                }
            }
            Image(picture, file.name, Modifier.fillMaxSize().then(gestures).graphicsLayer {
                scaleX = zoom
                scaleY = zoom
                translationX = pan.x
                translationY = pan.y
            })
        }
    }
}

/** Codex sends a scaled PNG. A published original stays a separate, explicitly chosen file. */
@Composable
internal fun TerminalImageWindow(preview: TerminalPreview, close: () -> Unit) {
    Window(
        onCloseRequest = close, title = "Ultima · Image preview",
        state = rememberWindowState(placement = WindowPlacement.Fullscreen),
        onPreviewKeyEvent = {
            if (it.key == Key.Escape && it.type == KeyEventType.KeyDown) { close(); true } else false
        },
    ) {
        WorkspaceTheme {
            Surface(Modifier.fillMaxSize()) {
                val scope = rememberCoroutineScope()
                var zoom by remember { mutableStateOf(1f) }
                var pan by remember { mutableStateOf(Offset.Zero) }
                var status by remember { mutableStateOf("") }
                var saving by remember { mutableStateOf(false) }
                var originals by remember { mutableStateOf(false) }
                val image = remember(preview) { decodePicture(preview.bytes) }
                fun scale(value: Float) {
                    zoom = value.coerceIn(1f, 8f)
                    if (zoom == 1f) pan = Offset.Zero
                }
                fun save(publish: Boolean) {
                    saving = true
                    scope.launch {
                        try {
                            if (publish) {
                                preview.request("preview-save ${preview.id}")
                                status = "Preview saved to Results"
                            } else {
                                saveDownload(downloadsFolder(), "preview-${preview.id}.png") { it.write(preview.bytes) }
                                status = "Preview saved to Downloads"
                            }
                        } catch (e: CancellationException) { throw e } catch (_: Exception) {
                            status = if (publish) "Keep the image open and check typing permission."
                                else "Could not save to Downloads. Check disk space and permissions."
                        } finally { saving = false }
                    }
                }
                Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Image preview", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                        TextButton({ scale(zoom / 1.5f) }, enabled = zoom > 1f) { Text("−") }
                        TextButton({ scale(1f) }) { Text("${(zoom * 100).toInt()}%") }
                        TextButton({ scale(zoom * 1.5f) }, enabled = zoom < 8f) { Text("+") }
                        TextButton({ close() }) { Text("Close") }
                    }
                    Box(Modifier.weight(1f).fillMaxWidth().clipToBounds()) {
                        Image(image, "Terminal image", Modifier.fillMaxSize()
                            .pointerInput(Unit) { detectTapGestures(onDoubleTap = { scale(if (zoom == 1f) 2.5f else 1f) }) }
                            .pointerInput(Unit) {
                                detectTransformGestures { _, move, factor, _ ->
                                    scale(zoom * factor)
                                    val boundX = size.width * (zoom - 1) / 2
                                    val boundY = size.height * (zoom - 1) / 2
                                    pan = Offset((pan.x + move.x).coerceIn(-boundX, boundX), (pan.y + move.y).coerceIn(-boundY, boundY))
                                }
                            }.graphicsLayer {
                                scaleX = zoom
                                scaleY = zoom
                                translationX = pan.x
                                translationY = pan.y
                            })
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(status.ifEmpty { "Preview · ${image.width} × ${image.height} px" }, Modifier.weight(1f))
                        TextButton({ originals = true }) { Text("Published originals") }
                        OutlinedButton({ save(true) }, enabled = !saving) { Text("Add to Results") }
                        Button({ save(false) }, enabled = !saving) { Text("Save preview") }
                    }
                }
                if (originals) ResultsButton({ originals = false }, null, null, fetch = preview.request)
            }
        }
    }
}

/** The image stays in memory for the lifetime of this window. */
@Composable
internal fun ImageViewer(name: String, close: () -> Unit, load: suspend () -> ByteArray) {
    DialogWindow(onCloseRequest = close, title = "Ultima · $name",
        state = rememberDialogState(width = 840.dp, height = 680.dp),
        onPreviewKeyEvent = {
            if (it.key == Key.Escape && it.type == KeyEventType.KeyDown) { close(); true } else false
        }) {
        WorkspaceTheme {
            var image by remember { mutableStateOf<ImageBitmap?>(null) }
            var failure by remember { mutableStateOf<String?>(null) }
            var zoom by remember { mutableStateOf(1f) }
            var pan by remember { mutableStateOf(Offset.Zero) }
            fun scale(factor: Float) {
                zoom = factor.coerceIn(1f, 8f)
                if (zoom == 1f) pan = Offset.Zero
            }
            LaunchedEffect(Unit) {
                try { image = withContext(Dispatchers.IO) { decodePicture(load()) } }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    failure = (e as? SyncFailure)?.message ?: "Image unavailable. Check the file or try again."
                }
            }
            Surface(Modifier.fillMaxSize()) {
                Column {
                    Row(Modifier.fillMaxWidth().padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        TextButton({ scale(zoom / 1.5f) }, enabled = zoom > 1f) { Text("−") }
                        TextButton({ scale(1f) }) { Text("Fit") }
                        TextButton({ scale(zoom * 1.5f) }, enabled = image != null && zoom < 8f) { Text("+") }
                        TextButton(close) { Text("Close") }
                    }
                    Box(Modifier.fillMaxSize().clipToBounds(), contentAlignment = Alignment.Center) {
                        val picture = image
                        if (picture == null) failure?.let { Text(it) } ?: CircularProgressIndicator()
                        else Image(picture, name, Modifier.fillMaxSize().pointerInput(Unit) {
                            detectTapGestures(onDoubleTap = { scale(if (zoom == 1f) 2.5f else 1f) })
                        }.pointerInput(Unit) {
                            detectTransformGestures { _, move, factor, _ ->
                                scale(zoom * factor)
                                if (zoom > 1f) pan += move
                            }
                        }.graphicsLayer {
                            scaleX = zoom
                            scaleY = zoom
                            translationX = pan.x
                            translationY = pan.y
                        })
                    }
                }
            }
        }
    }
}
