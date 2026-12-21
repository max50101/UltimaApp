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
import androidx.compose.ui.window.rememberDialogState
import app.ultima.domain.ProjectRequest
import app.ultima.domain.SyncFailure
import app.ultima.ui.WorkspaceTheme
import java.nio.file.*
import java.text.DateFormat
import java.util.Base64
import java.util.Date
import kotlinx.coroutines.*

internal data class PublishedFile(val id: String, val size: Int, val time: Long, val session: String, val name: String) {
    val folder get() = size == -1
    val image get() = !folder && name.substringAfterLast('.').lowercase() in listOf("png", "jpg", "jpeg")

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

    suspend fun save(folder: Path, fetch: suspend (String) -> String, progress: (Int) -> Unit) = withContext(Dispatchers.IO) {
        val context = currentCoroutineContext()
        val temp = Files.createTempFile(folder, ".ultima-", ".part")
        try {
            Files.newOutputStream(temp).use { out ->
                read(fetch) { block ->
                    out.write(block)
                    progress(block.size)
                    context.ensureActive()
                }
            }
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
}

internal suspend fun downloadBatch(
    files: List<PublishedFile>, fetch: suspend (String) -> String,
    status: (String) -> Unit, progress: (Float) -> Unit,
) {
    var completed = 0
    var bytes = 0L
    val total = files.sumOf { it.size.toLong() }
    try {
        val folder = withContext(Dispatchers.IO) {
            Files.createDirectories(Path.of(System.getProperty("user.home"), "Downloads"))
        }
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

private fun decodePicture(bytes: ByteArray): ImageBitmap = org.jetbrains.skia.Image.makeFromEncoded(bytes).use {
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

@Composable
internal fun ResultsButton(close: (() -> Unit)?, watch: String?, toggleWatch: (() -> Unit)?, fetch: suspend (String) -> String) {
    var open by remember { mutableStateOf(close != null) }
    var files by remember { mutableStateOf<List<PublishedFile>?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    var refresh by remember { mutableStateOf(0) }
    var showing by remember { mutableStateOf<List<PublishedFile>>(emptyList()) }
    var saving by remember { mutableStateOf(false) }
    LaunchedEffect(open, refresh, showing, saving) {
        if (showing.isNotEmpty() || saving) return@LaunchedEffect
        while (isActive) {
            try {
                files = PublishedFile.parse(fetch("list"))
                failure = null
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                files = null
                failure = (e as? SyncFailure)?.message ?: "Reconnect to the computer and reopen Results."
            }
            delay(if (failure == null) 4500L else 20000L)
        }
    }
    if (close == null) TextButton({ open = true }) {
        Text(if (files.isNullOrEmpty()) "Results" else "Results · ${files?.size}")
    }
    if (!open) return
    fun dismiss() {
        if (close != null) close() else { open = false; showing = emptyList() }
    }
    DialogWindow(onCloseRequest = ::dismiss, title = "Ultima · Results",
        state = rememberDialogState(width = 850.dp, height = 660.dp)) {
        WorkspaceTheme {
            Surface(Modifier.fillMaxSize()) {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    val items = files.orEmpty()
                    val images = items.filter { it.image }
                    val scope = rememberCoroutineScope()
                    var selected by remember { mutableStateOf(setOf<String>()) }
                    val chosen = items.filter { it.id in selected }
                    var job by remember { mutableStateOf<Job?>(null) }
                    var message by remember { mutableStateOf("") }
                    var progress by remember { mutableFloatStateOf(0f) }
                    fun save(batch: List<PublishedFile>) {
                        if (saving || batch.isEmpty()) return
                        saving = true
                        progress = 0f
                        job = scope.launch {
                            try { downloadBatch(batch, fetch, { message = it }, { progress = it }) }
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
                        Button({ save(batch) }, enabled = batch.isNotEmpty() && !saving) {
                            Text(if (showing.isNotEmpty()) "Save" else if (chosen.isEmpty()) "Save all" else "Save (${chosen.size})")
                        }
                    }
                    if (toggleWatch != null && showing.isEmpty()) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(watch != null, { toggleWatch() })
                            Text(watch ?: "Notify me about screenshots and completed Codex turns in this session",
                                style = MaterialTheme.typography.bodyMedium)
                        }
                    }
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
                        items.isEmpty() -> Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally) {
                            Text("No results yet", style = MaterialTheme.typography.titleLarge)
                            Text("Ask Codex to run ultima publish screenshot.png in your Ultima terminal.")
                        }
                        else -> LazyVerticalGrid(GridCells.Adaptive(170.dp), horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            items(items, key = { it.id }) { file ->
                                val checked = file.id in selected
                                fun toggle() { selected = if (checked) selected - file.id else selected + file.id }
                                Card(onClick = { if (file.image) showing = listOf(file) else toggle() },
                                    colors = CardDefaults.cardColors(containerColor = if (checked)
                                        MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant)) {
                                    if (file.image) ResultPicture(file, true, fetch, Modifier.fillMaxWidth().height(192.dp).padding(8.dp))
                                    else Box(Modifier.fillMaxWidth().height(192.dp), contentAlignment = Alignment.Center) {
                                        Text(file.name.substringAfterLast('.', "File").uppercase().take(10))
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
