package app.ultima.desktop

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.key.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindow
import androidx.compose.ui.window.rememberDialogState
import app.ultima.domain.*
import app.ultima.presentation.FileIntent
import app.ultima.presentation.ServerIntent
import app.ultima.platform.desktop.chooseWorkspaceDirectory
import app.ultima.platform.desktop.pasteTransferImage
import app.ultima.platform.desktop.selectedFolder
import java.nio.file.Files
import java.nio.file.Path
import java.text.DateFormat
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Date
import kotlinx.coroutines.*

internal data class FileLocation(
    val peer: String? = null,
    val name: String = "This computer",
    val local: SharedFolder? = null,
    val trail: List<PublishedFile> = emptyList(),
) {
    val title get() = trail.lastOrNull()?.name ?: local?.name ?: name
    val root get() = local?.id ?: trail.firstOrNull()?.id ?: ProjectRequest.ROOT
    val directory get() = trail.lastOrNull()?.id ?: root
    // A fresh picker grant changes the directory tokens. Use the path only for local UI identity.
    val localPath = local?.let { folder -> trail.fold(Path.of(folder.path)) { path, child -> path.resolve(child.name) } }
    val locationKey = peer to (localPath?.toString() ?: directory)
    val home get() = directory == ProjectRequest.ROOT
    val breadcrumb get() = (listOfNotNull(name, local?.name) + trail.map { it.name }).joinToString("  /  ")
}

/** Navigation history is private to the unlocked workspace session. */
internal class FileLocations(private val store: FileFavorites? = null) {
    var ready by mutableStateOf(store == null)
    var warning by mutableStateOf("")
    suspend fun restore() {
        try {
            favorites = withContext(Dispatchers.IO) { store?.load().orEmpty() }
        } catch (e: CancellationException) { throw e } catch (_: Exception) {
            warning = "Couldn’t load favorites from this workspace."
        } finally { ready = true }
    }

    suspend fun toggle(place: FileLocation) {
        if (!ready) return
        ready = false
        try {
            val before = favorites
            val updated = withContext(Dispatchers.IO) {
                val next = if (before.any { it.locationKey == place.locationKey }) {
                    before.filterNot { it.locationKey == place.locationKey }
                } else {
                    // Local browser tokens are session-only. Pin the directory itself.
                    val item = if (place.local != null && place.trail.isNotEmpty())
                        FileLocation(local = selectedFolder(checkNotNull(place.localPath))) else place
                    listOf(item) + before
                }
                store?.save(next)
                next
            }
            favorites = updated
            warning = ""
        } catch (e: CancellationException) { throw e } catch (_: Exception) {
            warning = "Couldn’t update favorites. Check folder access and workspace storage."
        } finally { ready = true }
    }

    var current by mutableStateOf(FileLocation())
    var favorites by mutableStateOf(listOf<FileLocation>())
    var recent by mutableStateOf(listOf<FileLocation>())
    var grid by mutableStateOf(true)
    fun visit(place: FileLocation) {
        current = place
        if (place.home) return
        recent = (listOf(place) + recent).distinctBy { it.locationKey }.take(8)
        if (place.local != null && place.trail.isEmpty() && favorites.any { it.locationKey == place.locationKey }) {
            favorites = favorites.map { if (it.locationKey == place.locationKey) place else it }
        }
    }
}

/** The transfer repository makes its own private snapshot before Queue returns. */
internal suspend fun withTransferSource(name: String, prepare: suspend (Path) -> Unit, queue: suspend (Path) -> Unit) =
    withContext(Dispatchers.IO) {
        require(name.isNotBlank() && name !in listOf(".", "..") && Path.of(name).fileName.toString() == name)
        val directory = Files.createTempDirectory("ultima-drop-")
        val source = directory.resolve(name)
        try {
            prepare(directory)
            ensureActive()
            queue(source)
        } finally {
            Files.deleteIfExists(source)
            Files.deleteIfExists(directory)
        }
    }

private class PastedImage(val png: ByteArray, val preview: ImageBitmap, val initialPeer: String?) {
    val name = "Screenshot-${LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS"))}.png"
}

@Composable
private fun PasteImageDialog(
    image: PastedImage, peers: List<PairedDevice>, dismiss: () -> Unit, send: (String) -> Unit,
) {
    var selected by remember(image) { mutableStateOf(image.initialPeer) }
    val recipient = peers.firstOrNull { it.id == selected }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("Send image to Inbox") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Image(image.preview, "Clipboard preview", Modifier.fillMaxWidth().height(164.dp))
                Text("PNG · ${image.preview.width} × ${image.preview.height} px · ${(image.png.size + 1023) / 1024} KB")
                Text("Send to", style = MaterialTheme.typography.titleSmall)
                if (peers.isEmpty()) Text("Reconnect a verified device to send this image.")
                for (peer in peers) Row(Modifier.fillMaxWidth().clickable { selected = peer.id },
                    verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected == peer.id, { selected = peer.id })
                    Text("${peer.name} · ${peer.id.take(8)}")
                }
                Text("Inbox uploads are stored on the server and readable by it. Shared folders remain read-only.",
                    style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            Button({ recipient?.let { send(it.id) } }, enabled = recipient != null) { Text("Send image") }
        },
        dismissButton = { TextButton(dismiss) { Text("Cancel") } },
    )
}

private suspend fun WorkspaceSession.queueTransfer(recipient: String, name: String, prepare: suspend (Path) -> Unit) {
    withTransferSource(name, prepare) { source ->
        val current = terminalState.value.sharing
        check(recipient in current.filePeers && current.devices.any { it.id == recipient && !it.revoked })
        handleFiles(FileIntent.Queue(recipient, source.toString()))
    }
}

/** A window owns the preview. Only an explicit paste reads the clipboard. */
@Composable
internal fun rememberImagePaste(
    session: WorkspaceSession, sharing: TerminalSharingStatus,
    onQueued: (() -> Unit)? = null, readImage: suspend () -> ByteArray = { pasteTransferImage() },
): (String?) -> Unit {
    val scope = rememberCoroutineScope()
    val peers = sharing.devices.filter { it.id in sharing.filePeers && !it.revoked }
    var pasted by remember(session) { mutableStateOf<PastedImage?>(null) }
    var progress by remember(session) { mutableStateOf<String?>(null) }
    var message by remember(session) { mutableStateOf<String?>(null) }
    fun prepareImage(label: String, action: suspend () -> Unit) {
        progress = label
        scope.launch {
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (e: SyncFailure) {
                message = e.message ?: "Image unavailable."
            } catch (_: Exception) {
                message = "Couldn’t prepare this image. Check the clipboard and device connection."
            } finally { progress = null }
        }
    }
    progress?.let { label ->
        // Small screenshots usually finish before the spinner would become visible.
        var show by remember(label) { mutableStateOf(false) }
        LaunchedEffect(label) { delay(250); show = true }
        if (show) AlertDialog(onDismissRequest = {}, title = { Text(label) },
            text = { LinearProgressIndicator(Modifier.fillMaxWidth()) }, confirmButton = {})
    }
    message?.let { text ->
        AlertDialog(onDismissRequest = { message = null }, title = { Text("Shared inbox") },
            text = { Text(text) },
            confirmButton = { TextButton({ message = null }) { Text("OK") } })
    }
    pasted?.let { image ->
        PasteImageDialog(image, peers, { pasted = null }) { recipient ->
            pasted = null
            prepareImage("Preparing Inbox transfer…") {
                session.queueTransfer(recipient, image.name) { directory ->
                    Files.write(directory.resolve(image.name), image.png)
                }
                if (onQueued != null) onQueued() else {
                    message = session.fileState.value.error ?: "Image queued. Check the transfer in Shared inbox → Files."
                }
            }
        }
    }
    return { peer ->
        if (progress == null && pasted == null && message == null) {
            if (peers.isEmpty()) {
                message = "Connect a verified device to send an image."
            } else {
                val selected = peer ?: peers.singleOrNull()?.id
                prepareImage("Reading image…") {
                    pasted = withContext(Dispatchers.IO) {
                        val bytes = readImage()
                        PastedImage(bytes, decodePicture(bytes), selected)
                    }
                }
            }
        }
    }
}

@Composable
internal fun FilesWorkspace(
    session: WorkspaceSession, locations: FileLocations, sharing: TerminalSharingStatus, server: ServerStatus,
    transfers: () -> Unit, projects: (() -> Unit)?,
    readImage: suspend () -> ByteArray = { pasteTransferImage() },
) {
    val scope = rememberCoroutineScope()
    LaunchedEffect(session, server.connected, server.locked, server.reconnecting) {
        if (server.connected && !server.locked && !server.reconnecting) while (isActive) {
            session.handleServer(ServerIntent.PollDevices)
            delay(15_000)
        }
    }
    val peers = sharing.devices.filter { it.id in sharing.filePeers && !it.revoked }.map { peer ->
        val presence = server.devices.find { it.id == peer.id && !it.revoked }
        peer.copy(seenSecondsAgo = if (server.connected && !server.reconnecting) presence?.seenSecondsAgo else null)
    }
    var choose by remember { mutableStateOf<SharedFolder?>(null) }
    var issue by remember { mutableStateOf("") }
    val drops = remember(locations) { FileDrops() }
    var sending by remember { mutableStateOf(false) }
    val place = locations.current
    val pasteImage = rememberImagePaste(session, sharing, transfers, readImage)
    fun paste() {
        if (!sending && choose == null && drops.pending == null) pasteImage(place.peer)
    }
    fun send(recipient: String, name: String, prepare: suspend (Path) -> Unit) {
        if (sending) return
        sending = true
        issue = ""
        scope.launch {
            try {
                session.queueTransfer(recipient, name, prepare)
                transfers()
            } catch (e: CancellationException) { throw e } catch (_: Exception) {
                issue = "Couldn’t send the file. Check the device connection and available disk space."
            } finally { sending = false }
        }
    }
    drops.pending?.let { drop ->
        drop.recipient?.let { recipient ->
            val file = drop.drag.file
            val valid = drop.drag.from == place && peers.any { it.id == recipient.id }
            AlertDialog(onDismissRequest = { drops.pending = null }, title = { Text("Send to Inbox?") },
                text = {
                    Text("Send ${file.name} to ${recipient.name} · ${recipient.id.take(8)}? " +
                        "Inbox uploads are stored on the server and readable by it. Shared folders remain read-only.")
                },
                confirmButton = {
                    Button({
                        drops.pending = null
                        send(recipient.id, file.name) { directory ->
                            file.save(directory, { session.localFiles(checkNotNull(drop.drag.from.local), it) })
                        }
                    }, enabled = valid && !sending) { Text("Send file") }
                },
                dismissButton = { TextButton({ drops.pending = null }) { Text("Cancel") } })
        }
    }
    var sources by remember { mutableStateOf(false) }
    LaunchedEffect(sharing.filePeers) {
        fun valid(p: FileLocation) = p.peer == null || p.peer in sharing.filePeers
        if (!valid(place)) locations.visit(FileLocation())
        locations.recent = locations.recent.filter(::valid)
    }
    fun visit(p: FileLocation) {
        sources = false
        if (p.peer != null && peers.none { it.id == p.peer }) {
            issue = "Reconnect and verify this device to open its shared folders."
            return
        }
        locations.visit(p)
        issue = ""
    }
    fun pick(share: Boolean) {
        scope.launch {
            issue = ""
            try {
                val path = chooseWorkspaceDirectory(if (share) "Share a folder" else "Open a folder", null) ?: return@launch
                val folder = withContext(Dispatchers.IO) { selectedFolder(path) }
                if (share) choose = folder else visit(FileLocation(local = folder))
            } catch (e: CancellationException) { throw e } catch (_: Exception) {
                sources = false
                issue = "Choose a visible folder below the disk root."
            }
        }
    }
    choose?.let { folder ->
        var recipient by remember(folder) { mutableStateOf<String?>(null) }
        AlertDialog(onDismissRequest = { choose = null }, title = { Text("Share read-only access") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(folder.path, style = MaterialTheme.typography.titleSmall)
                    Text("The selected device can browse subfolders and download visible files until disconnected. Hidden files and links are excluded.")
                    Column(Modifier.heightIn(max = 220.dp).verticalScroll(rememberScrollState())) {
                        for (device in peers) Row(Modifier.fillMaxWidth().clickable { recipient = device.id },
                            verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(recipient == device.id, { recipient = device.id })
                            Text("${device.name} · ${device.id.take(8)}")
                        }
                    }
                }
            },
            confirmButton = {
                Button({
                    val grant = folder.copy(viewer = checkNotNull(recipient))
                    choose = null
                    scope.launch {
                        try { session.shareFolder(grant) }
                        catch (e: SyncFailure) { sources = false; issue = e.message.orEmpty() }
                    }
                }, enabled = peers.any { it.id == recipient }) { Text("Share folder") }
            },
            dismissButton = { TextButton({ choose = null }) { Text("Cancel") } })
    }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    BoxWithConstraints(Modifier.fillMaxSize().onKeyEvent {
        // Let the folder search field consume text paste before handling the shortcut here.
        if (it.key == Key.V && (it.isCtrlPressed || it.isMetaPressed) && !it.isAltPressed && !it.isShiftPressed) {
            if (it.type == KeyEventType.KeyDown) paste()
            true
        } else false
    }.focusRequester(focus).focusable()) {
        val panelWidth = maxWidth
        val compact = panelWidth < 760.dp
        LaunchedEffect(compact) { if (!compact) sources = false }
        Row(Modifier.fillMaxSize()) {
            if (!compact || sources) {
                FilesSidebar(
                    locations = locations, peers = peers, folders = sharing.folders, drops = drops,
                    visit = ::visit, openFolder = { pick(false) }, shareFolder = { pick(true) },
                    stopSharing = { id -> scope.launch { session.stopFolder(id) } },
                    transfers = transfers, projects = projects,
                    back = if (compact) ({ sources = false }) else null,
                    modifier = Modifier.width(if (compact) panelWidth else 252.dp).fillMaxHeight(),
                )
                if (!compact) VerticalDivider()
            }
            if (!compact || !sources) Column(Modifier.weight(1f).fillMaxHeight().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    if (compact) TextButton({ sources = true }) { Text("Locations and sharing") }
                    Spacer(Modifier.weight(1f))
                    val shortcut = if (System.getProperty("os.name").startsWith("Mac")) "⌘V" else "Ctrl+V"
                    OutlinedButton(::paste, enabled = !sending) {
                        Text("Paste image  $shortcut")
                    }
                }
                if (sending) Text("Preparing Inbox transfer…")
                if (locations.warning.isNotBlank()) Text(locations.warning, color = MaterialTheme.colorScheme.error)
                if (issue.isNotBlank()) Text(issue, color = MaterialTheme.colorScheme.error)
                if (place.home && place.peer == null) {
                    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("This computer", style = MaterialTheme.typography.headlineSmall)
                        Text("Choose a local folder or select a device in Locations.", Modifier.padding(12.dp))
                        Button({ pick(false) }) { Text("Open folder…") }
                        TextButton({ pick(true) }, enabled = peers.isNotEmpty()) { Text("Share a folder with a device…") }
                    }
                } else key(place) {
                    FolderContents(place, locations, drops, peers, compact, ::visit) { query ->
                        if (place.peer == null) session.localFiles(checkNotNull(place.local), query)
                        else session.results(place.peer, "F:${place.root}", query)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ColumnScope.FolderContents(
    place: FileLocation, locations: FileLocations, drops: FileDrops, peers: List<PairedDevice>,
    compact: Boolean, visit: (FileLocation) -> Unit, fetch: suspend (String) -> String,
) {
    var page by remember { mutableIntStateOf(0) }
    var revision by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(true) }
    var files by remember { mutableStateOf(listOf<PublishedFile>()) }
    var query by remember { mutableStateOf("") }
    var dateOrder by remember { mutableStateOf(false) }
    var selection by remember { mutableStateOf(setOf<String>()) }
    var viewing by remember { mutableStateOf<PublishedFile?>(null) }
    var error by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("") }
    var saving by remember { mutableStateOf<Job?>(null) }
    val scope = rememberCoroutineScope()
    val matching = files.take(200).filter { it.name.contains(query.trim(), ignoreCase = true) }
    val visible = if (dateOrder) matching.sortedByDescending { it.time } else matching
    val chosen = visible.filter { it.id in selection && !it.folder }
    LaunchedEffect(page, revision) {
        busy = true
        error = ""
        files = emptyList()
        selection = emptySet()
        try {
            val command = if (place.home) "list" else "list ${place.directory} ${page * 200}"
            files = PublishedFile.parse(fetch(command), browsing = true)
        } catch (e: CancellationException) { throw e } catch (_: Exception) {
            error = "Folder unavailable. Check the device connection and folder access."
        } finally { busy = false }
    }
    var progress by remember { mutableFloatStateOf(0f) }
    fun download(items: List<PublishedFile>, preview: Boolean = false) {
        if (saving != null) return
        progress = 0f
        saving = scope.launch {
            try { downloadBatch(items, fetch, { status = it }, { progress = it }, preview) }
            finally { saving = null }
        }
    }
    fun preview(file: PublishedFile) {
        if (file.category == ResultFilter.PDF) download(listOf(file), preview = true)
        else viewing = file
    }
    val drop = drops.pending
    LaunchedEffect(drop) {
        if (drop != null && drop.recipient == null) {
            drops.pending = null
            if (drop.drag.from == place && drop.drag.file in visible && saving == null) download(listOf(drop.drag.file))
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (!place.home) TextButton({ visit(if (place.trail.isEmpty()) FileLocation() else place.copy(trail = place.trail.dropLast(1))) }) {
            Text("‹ Back")
        }
        Text(place.breadcrumb, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.titleMedium)
        if (!place.home) {
            val pinned = locations.favorites.any { it.locationKey == place.locationKey }
            TextButton({ scope.launch { locations.toggle(place) } }, enabled = locations.ready) { Text(if (pinned) "Unfavorite" else "Favorite") }
        }
        TextButton({ revision++ }) { Text("Refresh") }
    }
    OutlinedTextField(query, { query = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
        placeholder = { Text(if (files.size > 200 || page != 0) "Search this page" else "Search this folder") })
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        TextButton({ locations.grid = !locations.grid }) { Text(if (locations.grid) "List view" else "Grid view") }
        TextButton({ dateOrder = !dateOrder }) { Text(if (dateOrder) "Newest first" else "By name") }
        if (page > 0) TextButton({ page-- }) { Text("Previous") }
        if (files.size > 200) TextButton({ page++ }) { Text("Next") }
        if (place.local != null && chosen.size == 1 && peers.isNotEmpty()) {
            var choosing by remember { mutableStateOf(false) }
            Box {
                TextButton({ choosing = true }) { Text("Send to device…") }
                DropdownMenu(choosing, { choosing = false }) {
                    for (peer in peers) DropdownMenuItem(
                        text = { Text("${peer.name} · ${peer.id.take(6)}") },
                        onClick = {
                            choosing = false
                            drops.pending = FileDrops.Drop(FileDrops.Drag(place, chosen.single()), peer)
                        })
                }
            }
        }
        if (saving == null && visible.any { !it.folder }) Button({ download(chosen.ifEmpty { visible.filterNot { it.folder } }) }) {
            Text(if (chosen.isEmpty()) "Save all visible" else "Save (${chosen.size})")
        }
    }
    if (saving != null) DownloadProgress(progress) { saving?.cancel() }
    if (!place.home && visible.any { !it.folder }) Text(
        when {
            compact || peers.isEmpty() -> "Space to preview"
            place.peer == null -> "Space to preview · Drag a file to a device to send via Inbox"
            else -> "Space to preview · Drag a file to This computer to download"
        },
        style = MaterialTheme.typography.bodySmall)
    if (status.isNotEmpty()) Text(status, style = MaterialTheme.typography.bodySmall)
    when {
        busy -> LinearProgressIndicator(Modifier.fillMaxWidth())
        error.isNotEmpty() -> Text(error, color = MaterialTheme.colorScheme.error)
        visible.isEmpty() -> Text(when {
            query.isNotBlank() -> "No matching files."
            place.home -> "No folders shared yet. Open Files on the other computer and choose Share folder."
            else -> "No visible files or subfolders. Files larger than 64 MiB and links are excluded."
        })
        else -> LazyVerticalGrid(if (locations.grid) GridCells.Adaptive(155.dp) else GridCells.Fixed(1),
            horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(visible, key = { it.id }) { file ->
                val marked = file.id in selection
                fun mark() { selection = if (marked) selection - file.id else selection + file.id }
                Card(modifier = Modifier.dragFile(drops, place, file).onPreviewKeyEvent {
                    if (!file.folder && it.key == Key.Spacebar) {
                        if (it.type == KeyEventType.KeyUp) preview(file)
                        true
                    } else false
                }, onClick = {
                    if (file.folder) visit(place.copy(trail = place.trail + file))
                    else preview(file)
                }, colors = CardDefaults.cardColors(containerColor = if (marked)
                    MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant)) {
                    val picture: @Composable (Modifier) -> Unit = { modifier ->
                        if (file.image) ResultPicture(file, true, fetch, modifier)
                        else Box(modifier, contentAlignment = Alignment.Center) {
                            if (file.folder) Canvas(Modifier.size(40.dp, 30.dp)) {
                                drawRoundRect(Color(0xff62a8ed), size = size.copy(width = size.width * .46f, height = size.height * .6f),
                                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(6f))
                                drawRoundRect(Color(0xff89c9ff), topLeft = androidx.compose.ui.geometry.Offset(0f, size.height * .17f),
                                    size = size.copy(height = size.height * .83f), cornerRadius = androidx.compose.ui.geometry.CornerRadius(6f))
                            } else Text(file.name.substringAfterLast('.', "File").uppercase().take(6),
                                style = MaterialTheme.typography.labelSmall)
                        }
                    }
                    if (locations.grid) picture(Modifier.fillMaxWidth().height(126.dp).padding(6.dp))
                    Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (!locations.grid) picture(Modifier.size(50.dp).padding(end = 8.dp))
                        Column(Modifier.weight(1f)) {
                            Text(file.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(if (file.folder) "Folder" else "${(file.size + 1023) / 1024} KB · " +
                                DateFormat.getDateInstance(DateFormat.SHORT).format(Date(file.time)),
                                style = MaterialTheme.typography.labelSmall)
                        }
                        if (!file.folder) Checkbox(marked, { mark() })
                    }
                }
            }
        }
    }
    viewing?.let { file ->
        val images = visible.filter { it.image }
        DialogWindow({ viewing = null }, onPreviewKeyEvent = {
            if (it.key == Key.Spacebar || it.key == Key.Escape) {
                if (it.type == KeyEventType.KeyUp) viewing = null
                true
            } else false
        }, title = file.name, state = rememberDialogState(width = 820.dp, height = 650.dp)) {
            Surface(Modifier.fillMaxSize()) {
                Column(Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(file.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (file.image && images.size > 1) for (step in listOf(-1, 1)) TextButton({
                            viewing = images[(images.indexOf(file) + images.size + step) % images.size]
                        }) { Text(if (step < 0) "Previous" else "Next") }
                        Button({ download(listOf(file)) }, enabled = saving == null) { Text("Save") }
                    }
                    if (saving != null) DownloadProgress(progress) { saving?.cancel() }
                    if (status.isNotBlank()) Text(status)
                    if (file.image) key(file.id) { ResultPicture(file, false, fetch, Modifier.fillMaxSize()) }
                    else FileExcerpt(file, fetch)
                }
            }
        }
    }
}

@Composable
private fun FileExcerpt(file: PublishedFile, fetch: suspend (String) -> String) {
    var text by remember(file.id) { mutableStateOf("Loading…") }
    LaunchedEffect(file.id) {
        text = try {
            val bytes = java.util.Base64.getDecoder().decode(fetch("read ${file.id} 0"))
            require(bytes.size == minOf(file.size, 196608))
            val preview = bytes.decodeToString(throwOnInvalidSequence = true)
            if ('\u0000' in preview) "Save this file to open it." else preview +
                if (bytes.size < file.size) "\n… Save to read the entire file." else ""
        } catch (e: CancellationException) { throw e } catch (_: Exception) { "Preview unavailable. Save this file to open it." }
    }
    androidx.compose.foundation.text.selection.SelectionContainer {
        Text(text, Modifier.verticalScroll(rememberScrollState()), fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)
    }
}
