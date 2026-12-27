package app.ultima.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.ultima.presentation.*

private val primaryDestinations =
    listOf(
        WorkspaceDestination.TODAY,
        WorkspaceDestination.TASKS,
        WorkspaceDestination.TIME,
        WorkspaceDestination.FOCUS,
        WorkspaceDestination.INBOX,
        WorkspaceDestination.TERMINALS,
        WorkspaceDestination.REMINDERS,
    )

@Composable
internal fun ProjectRail(
    hidden: Set<WorkspaceDestination>, navigate: (ActivityIntent) -> Unit, files: (() -> Unit)?, expand: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.width(68.dp).fillMaxHeight().background(colors.surface)
        .padding(vertical = 14.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        IconButton(expand, Modifier.semantics { contentDescription = "Show workspace sidebar" }) {
            Box(Modifier.size(36.dp).background(Color(0xFF5276ED), RoundedCornerShape(11.dp)), Alignment.Center) {
                Text("u", color = Color.White, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            }
        }
        Spacer(Modifier.height(18.dp))
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            for (dest in primaryDestinations.filterNot { it in hidden }) {
                if (dest == WorkspaceDestination.INBOX && files != null) {
                    IconButton(files, Modifier.testTag("navigation-FILES").semantics { contentDescription = "Files" }) {
                        FolderMark(Modifier.size(21.dp), small = true)
                    }
                }
                if (dest == WorkspaceDestination.TERMINALS) {
                    IconButton(expand, Modifier.testTag("navigation-PROJECTS").semantics {
                        contentDescription = "Projects"; selected = true
                    }, colors = IconButtonDefaults.iconButtonColors(containerColor = colors.primary.copy(alpha = .11f))) {
                        ProjectMark(colors.primary)
                    }
                }
                IconButton({ navigate(ActivityIntent.Navigate(dest)) },
                    Modifier.testTag("navigation-" + dest.name).semantics { contentDescription = dest.label() }) {
                    WorkspaceIcon(dest, colors.onSurfaceVariant, Modifier.size(21.dp))
                }
            }
        }
        for (dest in listOf(WorkspaceDestination.SERVER, WorkspaceDestination.SETTINGS).filterNot { it in hidden }) {
            IconButton({ navigate(ActivityIntent.Navigate(dest)) },
                Modifier.testTag("navigation-" + dest.name).semantics { contentDescription = dest.label() }) {
                WorkspaceIcon(dest, colors.onSurfaceVariant, Modifier.size(21.dp))
            }
        }
    }
    VerticalDivider()
}

@Composable
internal fun WorkspaceSidebar(
    selectedDestination: WorkspaceDestination,
    onActivity: (ActivityIntent) -> Unit,
    server: ServerState = ServerState(),
    taskCount: Int = 0,
    inboxCount: Int = 0,
    workspaceActions: @Composable () -> Unit = {},
    hidden: Set<WorkspaceDestination> = emptySet(),
    filesOpen: Boolean = false,
    onFiles: (() -> Unit)? = null,
    projectsOpen: Boolean = false,
    onProjects: (() -> Unit)? = null,
    sharedApps: @Composable () -> Unit = {},
) {
    Column(
        Modifier.width(232.dp)
            .fillMaxHeight()
            .background(
                Brush.verticalGradient(
                    if (darkSurface) listOf(Color(0xFF202A3A), Color(0xFF1A2330))
                    else listOf(Color(0xFFF1F1FA), Color(0xFFEEF3F7))
                )
            )
            .padding(horizontal = 16.dp, vertical = 28.dp)
    ) {
        Row(
            Modifier.padding(horizontal = 12.dp).padding(bottom = 28.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Surface(
                color = Color(0xFF5276ED),
                shape = RoundedCornerShape(11.dp),
                shadowElevation = 3.dp,
            ) {
                Box(Modifier.size(34.dp), contentAlignment = Alignment.Center) {
                    Text("u", color = Color.White, style = MaterialTheme.typography.headlineSmall)
                }
            }
            Text(
                "ultima",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
            )
        }
        workspaceActions()
        Text(
            "Make space for what matters.",
            style = MaterialTheme.typography.bodySmall,
            color = WorkspaceStyle.muted,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 12.dp),
        )
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            if (WorkspaceDestination.TERMINALS !in hidden) sharedApps()
            NavigationSectionLabel("WORKSPACE")
            primaryDestinations.filterNot { it in hidden }.forEach { destination ->
                if (destination == WorkspaceDestination.INBOX && onFiles != null) {
                    SidebarRow("Files", "navigation-FILES", filesOpen, null, onFiles) {
                        FolderMark(Modifier.size(26.dp), small = true)
                    }
                }
                if (destination == WorkspaceDestination.TERMINALS && onProjects != null) {
                    SidebarRow("Projects", "navigation-PROJECTS", projectsOpen, null, onProjects) {
                        FolderMark(Modifier.size(26.dp), small = true)
                    }
                }
                NavigationItem(
                    destination,
                    selectedDestination.takeUnless { projectsOpen || filesOpen },
                    onActivity,
                    when (destination) {
                        WorkspaceDestination.TASKS -> taskCount
                        WorkspaceDestination.INBOX -> inboxCount
                        else -> null
                    },
                )
            }
            Spacer(Modifier.height(22.dp))
            NavigationSectionLabel("WORKSPACE SETTINGS")
            listOf(WorkspaceDestination.SERVER, WorkspaceDestination.SETTINGS)
                .filterNot { it in hidden }
                .forEach {
                NavigationItem(it, selectedDestination, onActivity, null)
            }
        }
        Surface(
            color = if (darkSurface) MaterialTheme.colorScheme.surfaceVariant else Color.White.copy(alpha = .55f),
            shape = RoundedCornerShape(12.dp),
            border = BorderStroke(1.dp, if (darkSurface) WorkspaceStyle.line else Color.White.copy(alpha = .8f)),
        ) {
            Column(
                Modifier.fillMaxWidth().padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(
                        Modifier.size(6.dp)
                            .background(
                                if (server.status.connected && !server.status.reconnecting) WorkspaceStyle.green
                                else WorkspaceStyle.muted,
                                CircleShape,
                            )
                    )
                    Text(
                        server.connectionLabel,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Text(
                    if (server.status.account == null) "Saved on this device"
                    else server.lastSyncLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = WorkspaceStyle.muted,
                )
            }
        }
        val name = server.status.account?.accountName ?: "Local"
        Row(
            Modifier.padding(top = 18.dp, start = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Surface(
                shape = CircleShape,
                color = if (darkSurface) Color(0xFF413855) else Color(0xFFE6DFEB),
                border = BorderStroke(2.dp, MaterialTheme.colorScheme.surface),
            ) {
                Box(Modifier.size(34.dp), contentAlignment = Alignment.Center) {
                    Text(name.take(2).uppercase(), style = MaterialTheme.typography.labelMedium)
                }
            }
            Column {
                Text(name, style = MaterialTheme.typography.bodyMedium)
                Text(
                    if (server.status.account == null) "On this device" else "Paired account",
                    style = MaterialTheme.typography.labelSmall,
                    color = WorkspaceStyle.muted,
                )
            }
        }
    }
}

@Composable
internal fun NavigationSectionLabel(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelSmall,
        color = WorkspaceStyle.muted,
        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
    )
}

@Composable
private fun NavigationItem(
    destination: WorkspaceDestination,
    current: WorkspaceDestination?,
    onActivity: (ActivityIntent) -> Unit,
    count: Int?,
) {
    val selected = current == destination
    val iconColor =
        when (destination) {
            WorkspaceDestination.TODAY -> Color(0xFFC88426)
            WorkspaceDestination.TASKS -> Color(0xFF397EEB)
            WorkspaceDestination.TIME -> Color(0xFFBD6E45)
            WorkspaceDestination.FOCUS -> Color(0xFF8F64C9)
            WorkspaceDestination.INBOX -> Color(0xFF45967F)
            WorkspaceDestination.REMINDERS -> Color(0xFFB98A45)
            WorkspaceDestination.TERMINALS -> Color(0xFF3F4A5C)
            else -> Color(0xFF71829D)
        }
    SidebarRow(destination.label(), "navigation-${destination.name}", selected, count,
        { onActivity(ActivityIntent.Navigate(destination)) }) {
        Box(
            Modifier.size(26.dp).background(iconColor, RoundedCornerShape(7.dp)),
            contentAlignment = Alignment.Center,
        ) {
            WorkspaceIcon(destination, Color.White, Modifier.size(17.dp))
        }
    }
}

@Composable
private fun SidebarRow(
    label: String, tag: String, selected: Boolean, count: Int?, click: () -> Unit, icon: @Composable () -> Unit,
) {
    Surface(
        onClick = click,
        modifier =
            Modifier.fillMaxWidth()
                .then(if (selected) Modifier.softShadow(RoundedCornerShape(10.dp), 6) else Modifier)
                .testTag(tag)
                .semantics { this.selected = selected },
        shape = RoundedCornerShape(10.dp),
        color = when {
            !selected -> Color.Transparent
            darkSurface -> WorkspaceStyle.soft
            else -> Color.White.copy(alpha = .9f)
        },
        border = if (selected) BorderStroke(1.dp, if (darkSurface) WorkspaceStyle.line else Color.White) else null,
    ) {
        Row(
            Modifier.heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(11.dp),
        ) {
            icon()
            Text(
                label,
                modifier = Modifier.weight(1f),
                color = when {
                    selected -> MaterialTheme.colorScheme.onPrimaryContainer
                    darkSurface -> WorkspaceStyle.muted
                    else -> Color(0xFF505260)
                },
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                style = MaterialTheme.typography.bodyMedium,
            )
            count?.let {
                Surface(color = if (darkSurface) MaterialTheme.colorScheme.surface else Color(0xFFE6EAF4), shape = RoundedCornerShape(6.dp)) {
                    Text(
                        it.toString(),
                        Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                        style = MaterialTheme.typography.labelSmall,
                        color = if (darkSurface) WorkspaceStyle.muted else Color(0xFF44516D),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun WorkspaceNavigation(
    onActivity: (ActivityIntent) -> Unit,
    selectedDestination: WorkspaceDestination = WorkspaceDestination.TASKS,
    hidden: Set<WorkspaceDestination> = emptySet(),
    browseFiles: (() -> Unit)? = null,
    onProjects: (() -> Unit)? = null,
    projectsOpen: Boolean = false,
) {
    FlowRow(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp)) {
        if (browseFiles != null && WorkspaceDestination.INBOX !in hidden)
            TextButton(onClick = browseFiles) { Text("Files") }
        WorkspaceDestination.entries.filterNot { it in hidden }.forEach { destination ->
            if (destination == WorkspaceDestination.TERMINALS && onProjects != null)
                TextButton(onProjects, Modifier.testTag("navigation-PROJECTS").semantics { selected = projectsOpen }) {
                    Text("Projects")
                }
            TextButton(
                onClick = { onActivity(ActivityIntent.Navigate(destination)) },
                modifier =
                    Modifier.testTag("navigation-${destination.name}").semantics {
                        selected = selectedDestination == destination && !projectsOpen
                    },
            ) {
                Text(destination.label())
            }
        }
    }
}
