package app.ultima.desktop

import androidx.compose.ui.graphics.luminance
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.ultima.domain.PairedDevice
import app.ultima.domain.SharedFolder
import kotlinx.coroutines.launch

@Composable
internal fun FilesSidebar(
    locations: FileLocations,
    peers: List<PairedDevice>,
    folders: List<SharedFolder>,
    visit: (FileLocation) -> Unit,
    openFolder: () -> Unit,
    shareFolder: () -> Unit,
    stopSharing: (String) -> Unit,
    transfers: () -> Unit,
    projects: (() -> Unit)?,
    back: (() -> Unit)?,
    modifier: Modifier = Modifier,
    drops: FileDrops = remember { FileDrops() },
) {
    val colors = MaterialTheme.colorScheme
    val current = locations.current.locationKey
    val pinned = locations.favorites.map { it.locationKey }.toSet()
    val recent = locations.recent.filterNot { it.locationKey in pinned }
    val titleCounts = (locations.favorites + recent).groupingBy { it.title }.eachCount()
    val deviceCounts = peers.groupingBy { it.name }.eachCount()
    val scroll = rememberScrollState()
    val scope = rememberCoroutineScope()

    Column(modifier.background(colors.surfaceVariant.copy(alpha = .55f))) {
        if (back != null) TextButton(back, Modifier.padding(start = 8.dp)) { Text("‹ Back to files") }
        Box(Modifier.weight(1f)) {
            Column(Modifier.fillMaxSize().verticalScroll(scroll).padding(horizontal = 10.dp, vertical = 12.dp)) {
                SidebarHeading("Locations")
                val computer = FileLocation()
                SidebarRow(computer.title, Symbol.COMPUTER, modifier = Modifier.fileTarget(drops, null), selected = current == computer.locationKey) {
                    visit(computer)
                }
                for (peer in peers) {
                    val id = peer.id.take(6)
                    val duplicate = deviceCounts.getValue(peer.name) > 1
                    val home = FileLocation(peer.id, "${peer.name} · $id")
                    SidebarRow(peer.name, Symbol.DEVICE, modifier = Modifier.fileTarget(drops, peer), selected = current == home.locationKey,
                        badge = if (duplicate) id else null,
                        detail = when (peer.seenSecondsAgo) {
                            null -> null
                            in 0L..44L -> "Online"
                            else -> "Offline"
                        }) { visit(home) }
                }
                if (peers.isEmpty()) Text("Connect a verified device to browse its shared folders.",
                    Modifier.padding(10.dp), style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                SidebarDivider()
                SidebarRow("Open local folder…", Symbol.OPEN, onClick = openFolder)
                if (projects != null) SidebarRow("Project results", Symbol.RESULTS, onClick = projects)
                SidebarRow("Transfers", Symbol.TRANSFERS, onClick = transfers)

                @Composable fun foldersSection(title: String, items: List<FileLocation>) {
                    if (items.isEmpty()) return
                    SidebarDivider()
                    SidebarHeading(title)
                    for (item in items) {
                        val detail = when {
                            titleCounts.getValue(item.title) > 1 ->
                                item.localPath?.parent?.toString() ?: item.breadcrumb.substringBeforeLast("  /  ")
                            item.peer != null -> item.name
                            else -> null
                        }
                        val pinnedHere = item.locationKey in pinned
                        ContextMenuArea(items = {
                            listOf(ContextMenuItem(if (pinnedHere) "Remove favorite" else "Add to favorites") {
                                scope.launch { locations.toggle(item) }
                            })
                        }) {
                            SidebarRow(item.title, Symbol.FOLDER, selected = current == item.locationKey,
                                detail = detail) { visit(item) }
                        }
                    }
                }
                foldersSection("Favorites", locations.favorites)
                foldersSection("Recent folders", recent)
            }
            VerticalScrollbar(rememberScrollbarAdapter(scroll), Modifier.align(Alignment.CenterEnd).fillMaxHeight())
        }
        HorizontalDivider(color = colors.outlineVariant)
        Column(Modifier.padding(horizontal = 14.dp, vertical = 8.dp)) {
            if (folders.isNotEmpty()) {
                var manage by remember { mutableStateOf(false) }
                SidebarRow("Sharing from here", Symbol.SHARE, badge = folders.size.toString()) { manage = true }
                if (manage) SharedFoldersDialog(folders, peers, stopSharing) { manage = false }
            }
            Button(shareFolder, Modifier.fillMaxWidth(), enabled = peers.isNotEmpty(), shape = MaterialTheme.shapes.small) {
                SidebarSymbol(Symbol.SHARE, LocalContentColor.current)
                Spacer(Modifier.width(8.dp))
                Text("Share folder…", style = MaterialTheme.typography.titleSmall)
            }
        }
    }
}

@Composable
private fun SharedFoldersDialog(
    folders: List<SharedFolder>, peers: List<PairedDevice>, stopSharing: (String) -> Unit, close: () -> Unit,
) {
    AlertDialog(onDismissRequest = close, title = { Text("Sharing from here") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                for (folder in folders) {
                    val viewer = peers.find { it.id == folder.viewer }?.name ?: "Disconnected"
                    Text(folder.path, style = MaterialTheme.typography.titleSmall)
                    Text("$viewer · ${folder.viewer.take(8)}", style = MaterialTheme.typography.bodyMedium)
                    TextButton({ stopSharing(folder.id) }) { Text("Stop sharing", color = MaterialTheme.colorScheme.error) }
                }
            }
        },
        confirmButton = { TextButton(close) { Text("Done") } })
}

@Composable
private fun SidebarHeading(title: String) {
    Text(title, Modifier.padding(horizontal = 10.dp, vertical = 5.dp).semantics { heading() },
        style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun SidebarDivider() {
    HorizontalDivider(Modifier.padding(horizontal = 10.dp, vertical = 9.dp), color = MaterialTheme.colorScheme.outlineVariant)
}

@Composable
private fun SidebarRow(
    title: String, symbol: Symbol, selected: Boolean? = null, badge: String? = null, detail: String? = null,
    modifier: Modifier = Modifier, onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val active = selected == true
    val action = if (selected == null) Modifier.clickable(role = Role.Button, onClick = onClick)
        else Modifier.selectable(selected, onClick = onClick)
    Row(modifier.fillMaxWidth().clip(MaterialTheme.shapes.small)
        .background(if (active) colors.primary.copy(alpha = .12f) else Color.Transparent)
        .then(action).heightIn(min = 37.dp).padding(horizontal = 10.dp, vertical = 5.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        SidebarSymbol(symbol, colors.primary)
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge,
                color = if (active) colors.onPrimaryContainer else colors.onSurface,
                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal)
            if (detail != null) Text(detail, style = MaterialTheme.typography.bodySmall,
                color = when {
                    symbol != Symbol.DEVICE || detail != "Online" -> colors.onSurfaceVariant
                    colors.surface.luminance() < .5f -> Color(0xFF70D3A6)
                    else -> Color(0xFF23724D)
                },
                maxLines = 1, overflow = TextOverflow.StartEllipsis)
        }
        if (badge != null) Text(badge, Modifier.background(colors.onSurface.copy(alpha = .06f),
            MaterialTheme.shapes.extraSmall).padding(horizontal = 6.dp, vertical = 2.dp),
            color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelMedium, fontFamily = FontFamily.Monospace)
    }
}

private enum class Symbol { COMPUTER, DEVICE, OPEN, RESULTS, TRANSFERS, FOLDER, SHARE }

@Composable
private fun SidebarSymbol(symbol: Symbol, tint: Color) {
    Canvas(Modifier.size(19.dp)) {
        scale(size.width / 24f, size.height / 24f, Offset.Zero) {
            fun line(x: Int, y: Int, endX: Int, endY: Int) = drawLine(tint,
                Offset(x.toFloat(), y.toFloat()), Offset(endX.toFloat(), endY.toFloat()), 1.8f, StrokeCap.Round)
            fun box(x: Float, y: Float, w: Float, h: Float) =
                drawRoundRect(tint, Offset(x, y), Size(w, h), CornerRadius(2f), style = Stroke(1.8f))
            when (symbol) {
                Symbol.COMPUTER -> {
                    box(2f, 4f, 20f, 13f)
                    line(12, 17, 12, 21); line(8, 21, 16, 21)
                }
                Symbol.DEVICE -> {
                    box(3f, 9f, 8f, 13f)
                    line(7, 19, 7, 19)
                    line(7, 5, 7, 3); line(7, 3, 21, 3); line(21, 3, 21, 17); line(21, 17, 15, 17)
                }
                Symbol.OPEN, Symbol.FOLDER -> {
                    drawRoundRect(tint, Offset(1f, 4f), Size(10f, 9f), CornerRadius(2f))
                    drawRoundRect(tint, Offset(1f, 6f), Size(22f, 14f), CornerRadius(2f))
                    if (symbol == Symbol.FOLDER)
                        drawRoundRect(Color(0xff4199eb), Offset(1f, 8f), Size(22f, 12f), CornerRadius(2f))
                    else {
                        drawLine(Color.White, Offset(9f, 13f), Offset(15f, 13f), 1.8f, StrokeCap.Round)
                        drawLine(Color.White, Offset(12f, 10f), Offset(12f, 16f), 1.8f, StrokeCap.Round)
                    }
                }
                Symbol.RESULTS -> {
                    box(2f, 4f, 20f, 16f)
                    drawCircle(tint, 2f, Offset(8f, 9f))
                    line(5, 20, 15, 10); line(15, 10, 22, 17)
                }
                Symbol.TRANSFERS -> {
                    line(7, 20, 7, 4); line(3, 8, 7, 4); line(7, 4, 11, 8)
                    line(17, 4, 17, 20); line(13, 16, 17, 20); line(17, 20, 21, 16)
                }
                Symbol.SHARE -> {
                    line(12, 14, 12, 2); line(7, 7, 12, 2); line(12, 2, 17, 7)
                    line(6, 10, 3, 10); line(3, 10, 3, 21); line(3, 21, 21, 21)
                    line(21, 21, 21, 10); line(21, 10, 18, 10)
                }
            }
        }
    }
}
