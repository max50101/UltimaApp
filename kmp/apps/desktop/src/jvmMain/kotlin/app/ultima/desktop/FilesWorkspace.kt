package app.ultima.desktop

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindow
import androidx.compose.ui.window.rememberDialogState
import app.ultima.domain.*
import app.ultima.platform.desktop.chooseWorkspaceDirectory
import app.ultima.platform.desktop.selectedFolder
import java.nio.file.Files
import java.nio.file.Path
import java.text.DateFormat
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
    val home get() = directory == ProjectRequest.ROOT
    val breadcrumb get() = (listOfNotNull(name, local?.name) + trail.map { it.name }).joinToString("  /  ")
}

/** Navigation history is private to the unlocked workspace session. */
internal class FileLocations {
    var current by mutableStateOf(FileLocation())
    var favorites by mutableStateOf(listOf<FileLocation>())
    var recent by mutableStateOf(listOf<FileLocation>())
    var grid by mutableStateOf(true)
    fun visit(place: FileLocation) {
        current = place
        if (!place.home) recent = (listOf(place) + recent).distinctBy { it.directory }.take(8)
    }
}

@Composable
internal fun FilesWorkspace(
    session: WorkspaceSession, locations: FileLocations, sharing: TerminalSharingStatus,
    transfers: () -> Unit, projects: (() -> Unit)?,
) {
    val scope = rememberCoroutineScope()
    val peers = sharing.devices.filter { it.id in sharing.filePeers && !it.revoked }
    var choose by remember { mutableStateOf<SharedFolder?>(null) }
    var issue by remember { mutableStateOf("") }
    val place = locations.current
    LaunchedEffect(sharing.filePeers) {
        fun valid(p: FileLocation) = p.peer == null || p.peer in sharing.filePeers
        if (!valid(place)) locations.visit(FileLocation())
        locations.favorites = locations.favorites.filter(::valid)
        locations.recent = locations.recent.filter(::valid)
    }
    fun pick(share: Boolean) {
        scope.launch {
            issue = ""
            try {
                val path = chooseWorkspaceDirectory(if (share) "Share a folder" else "Open a folder", null) ?: return@launch
                val folder = withContext(Dispatchers.IO) { selectedFolder(path) }
                if (share) choose = folder else locations.visit(FileLocation(local = folder))
            } catch (e: CancellationException) { throw e } catch (_: Exception) {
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
                        catch (e: SyncFailure) { issue = e.message.orEmpty() }
                    }
                }, enabled = peers.any { it.id == recipient }) { Text("Share folder") }
            },
            dismissButton = { TextButton({ choose = null }) { Text("Cancel") } })
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val panelWidth = maxWidth
        val compact = panelWidth < 760.dp
        var sources by remember(compact) { mutableStateOf(false) }
        fun visit(p: FileLocation) { locations.visit(p); sources = false; issue = "" }
        Row(Modifier.fillMaxSize()) {
            if (!compact || sources) {
                Column(Modifier.width(if (compact) panelWidth else 222.dp).fillMaxHeight()
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = .37f))
                    .verticalScroll(rememberScrollState()).padding(12.dp)) {
                    if (compact) TextButton({ sources = false }) { Text("‹ Back to files") }
                    fun label(device: String) = peers.find { it.id == device }?.name ?: "Disconnected"
                    @Composable fun section(name: String) {
                        Text(name, Modifier.padding(start = 8.dp, top = 18.dp, bottom = 5.dp),
                            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    @Composable fun link(item: FileLocation) {
                        val active = item.directory == place.directory && item.peer == place.peer
                        Surface(onClick = { visit(item) }, shape = MaterialTheme.shapes.small,
                            color = if (active) MaterialTheme.colorScheme.primaryContainer else Color.Transparent) {
                            Column(Modifier.fillMaxWidth().padding(10.dp)) {
                                Text(item.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (!item.home) Text(item.name, style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                    section("Locations")
                    link(FileLocation())
                    for (device in peers) link(FileLocation(device.id, device.name + " · " + device.id.take(6)))
                    if (peers.isEmpty()) Text("Connect a verified device to browse its shared folders.",
                        Modifier.padding(8.dp), style = MaterialTheme.typography.bodySmall)
                    TextButton({ pick(false) }) { Text("Open local folder…") }
                    if (projects != null) TextButton(projects) { Text("Project results") }
                    TextButton(transfers) { Text("Transfers") }
                    if (locations.favorites.isNotEmpty()) {
                        section("Favorites")
                        for (item in locations.favorites) link(item)
                    }
                    if (locations.recent.isNotEmpty()) {
                        section("Recent folders")
                        for (item in locations.recent) link(item)
                    }
                    section("Sharing from here")
                    OutlinedButton({ pick(true) }, enabled = peers.isNotEmpty()) { Text("Share folder…") }
                    for (folder in sharing.folders) {
                        Text(folder.name, Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleSmall)
                        Text(label(folder.viewer) + " · " + folder.viewer.take(6), style = MaterialTheme.typography.bodySmall)
                        TextButton({ scope.launch { session.stopFolder(folder.id) } }) { Text("Stop sharing") }
                    }
                }
                VerticalDivider()
            }
            if (!compact || !sources) Column(Modifier.weight(1f).fillMaxHeight().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (compact) TextButton({ sources = true }) { Text("Locations and sharing") }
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
                    FolderContents(place, locations, ::visit) { query ->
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
    place: FileLocation, locations: FileLocations, visit: (FileLocation) -> Unit, fetch: suspend (String) -> String,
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
    fun save(items: List<PublishedFile>) {
        if (saving != null) return
        saving = scope.launch {
            var completed = 0
            try {
                val destination = withContext(Dispatchers.IO) {
                    Files.createDirectories(Path.of(System.getProperty("user.home"), "Downloads"))
                }
                for (file in items) {
                    status = "Saving ${completed + 1} of ${items.size} · ${file.name}"
                    file.save(destination, fetch)
                    completed++
                }
                status = "Saved $completed to Downloads"
            } catch (e: CancellationException) { status = "Cancelled"; throw e }
            catch (_: Exception) { status = "Saved $completed of ${items.size}. Check access and disk space." }
            finally { saving = null }
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (!place.home) TextButton({ visit(if (place.trail.isEmpty()) FileLocation() else place.copy(trail = place.trail.dropLast(1))) }) {
            Text("‹ Back")
        }
        Text(place.breadcrumb, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.titleMedium)
        if (!place.home) {
            val pinned = locations.favorites.any { it.directory == place.directory }
            TextButton({ locations.favorites = if (pinned) locations.favorites.filterNot { it.directory == place.directory }
                else listOf(place) + locations.favorites }) { Text(if (pinned) "Unfavorite" else "Favorite") }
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
        if (saving != null) TextButton({ saving?.cancel() }) { Text("Cancel download") }
        else if (visible.any { !it.folder }) Button({ save(chosen.ifEmpty { visible.filterNot { it.folder } }) }) {
            Text(if (chosen.isEmpty()) "Save all visible" else "Save (${chosen.size})")
        }
    }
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
                Card(onClick = {
                    if (file.folder) visit(place.copy(trail = place.trail + file))
                    else viewing = file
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
        DialogWindow({ viewing = null }, title = file.name, state = rememberDialogState(width = 820.dp, height = 650.dp)) {
            Surface(Modifier.fillMaxSize()) {
                Column(Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(file.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (file.image && images.size > 1) for (step in listOf(-1, 1)) TextButton({
                            viewing = images[(images.indexOf(file) + images.size + step) % images.size]
                        }) { Text(if (step < 0) "Previous" else "Next") }
                        Button({ save(listOf(file)) }, enabled = saving == null) { Text("Save") }
                    }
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
