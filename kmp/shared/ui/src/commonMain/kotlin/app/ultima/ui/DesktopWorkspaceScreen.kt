package app.ultima.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.ultima.domain.*
import app.ultima.presentation.*

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DesktopWorkspaceScreen(
    board: TaskBoardState,
    activity: ActivityState,
    onBoard: (BoardIntent) -> Unit,
    onActivity: (ActivityIntent) -> Unit,
    server: ServerState = ServerState(),
    onServer: (ServerIntent) -> Unit = {},
    locked: Boolean = false,
    focus: FocusState = FocusState(),
    onFocus: (FocusIntent) -> Unit = {},
    workspaceActions: @Composable () -> Unit = {},
    inbox: InboxState = InboxState(),
    onInbox: (InboxIntent) -> Unit = {},
    files: FileTransferView = FileTransferView(),
    onFiles: (FileIntent) -> Unit = {},
    filePickerBusy: Boolean = false,
    chooseFile: (String) -> Unit = {},
    saveFile: (String, String) -> Unit = { _, _ -> },
    attachFile: () -> Unit = {},
    terminals: TerminalsState = TerminalsState(),
    onTerminals: (TerminalsIntent) -> Unit = {},
    terminalSurface: @Composable (TerminalSession, Modifier) -> Unit = { _, _ -> },
    remoteTerminalSurface: @Composable (RemoteTerminal, Modifier) -> Unit = { _, _ -> },
    emulatorPicture: EmulatorPicture = { _, _, _ -> },
    showEmulatorWindow: (String) -> Unit = {},
    terminalFullscreen: Boolean = false,
    toggleTerminalFullscreen: () -> Unit = {},
    terminalClipboard: (paste: Boolean) -> Unit = {},
    allowHd: Boolean = false,
    onAllowHd: (Boolean) -> Unit = {},
    toggleTerminalWindow: (() -> Unit)? = null,
    showTerminalWindow: () -> Unit = {},
    fileBrowser: (@Composable (transfers: () -> Unit, projects: (() -> Unit)?) -> Unit)? = null,
    terminalWindow: (@Composable (@Composable () -> Unit) -> Unit)? = null,
) {
    var browsing by remember { mutableStateOf(false) }
    val browseFiles: (() -> Unit)? = if (fileBrowser == null || WorkspaceDestination.INBOX in activity.hidden) null else ({
        browsing = true
        onActivity(ActivityIntent.Navigate(WorkspaceDestination.INBOX))
    })
    var openFiles by remember { mutableStateOf(false) }
    LaunchedEffect(activity.destination) {
        if (activity.destination != WorkspaceDestination.INBOX) {
            openFiles = false
            browsing = false
        }
    }
    WorkspaceTheme {
        Surface(Modifier.fillMaxSize(), color = WorkspaceStyle.canvas) {
            if (locked)
                ServerScreen(
                    server.copy(
                        pairingLink = null,
                        status =
                            server.status.copy(
                                connected = false,
                                time = null,
                                conflicts = emptyList(),
                                reminderNotices = emptyList(),
                                devices = emptyList(),
                                requests = emptyList(),
                                pending = 0,
                            ),
                    ),
                    onServer,
                )
            else
                BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding()) {
                    val wide = maxWidth >= 1000.dp
                    val detached = terminalWindow != null
                    val immersive = !detached && terminalFullscreen && activity.destination == WorkspaceDestination.TERMINALS
                    val projectsOpen = !detached && terminals.projectsOpen && activity.destination == WorkspaceDestination.TERMINALS
                    var expandProjects by remember(projectsOpen) { mutableStateOf(false) }
                    val compactProjects = wide && projectsOpen && !expandProjects
                    val navigate: (ActivityIntent) -> Unit = { intent ->
                        if (intent is ActivityIntent.Navigate) {
                            browsing = false
                            openFiles = false
                        }
                        if (!detached && terminals.projectsOpen && intent == ActivityIntent.Navigate(WorkspaceDestination.TERMINALS))
                            onTerminals(TerminalsIntent.CloseProjects)
                        onActivity(intent)
                    }
                    val onProjects: (() -> Unit)? = if (detached) null else ({
                        if (projectsOpen) expandProjects = false
                        else if (!terminals.busy) {
                            onActivity(ActivityIntent.Navigate(WorkspaceDestination.TERMINALS))
                            if (!terminals.projectsOpen) onTerminals(openProjects())
                        }
                    })
                    val showNavigation = !immersive || projectsOpen
                    val terminalContent: @Composable () -> Unit = {
                        TerminalsScreen(
                            terminals, onTerminals, terminalSurface, remoteTerminalSurface,
                            emulatorPicture, showEmulatorWindow, terminalFullscreen, toggleTerminalFullscreen,
                            terminalClipboard, allowHd, onAllowHd,
                            embedded = !detached,
                            workspaceSidebarVisible = !detached && wide && !immersive,
                            toggleWindow = toggleTerminalWindow,
                            browseFiles = browseFiles,
                            openInboxFiles = if (WorkspaceDestination.INBOX in activity.hidden) null else ({
                                browsing = false
                                openFiles = true
                                onActivity(ActivityIntent.Navigate(WorkspaceDestination.INBOX))
                            }),
                        )
                    }
                    terminalWindow?.invoke(terminalContent)
                    Row(Modifier.fillMaxSize()) {
                        if (compactProjects)
                            ProjectRail(activity.hidden, navigate, browseFiles) { expandProjects = true }
                        else if (wide && showNavigation)
                            WorkspaceSidebar(
                                activity.destination,
                                navigate,
                                server,
                                board.tasks.count { !it.completed },
                                inbox.status.items.size +
                                    files.status.items.count {
                                        it.phase == TransferPhase.AVAILABLE
                                    },
                                workspaceActions,
                                activity.hidden,
                                filesOpen = browsing && activity.destination == WorkspaceDestination.INBOX,
                                onFiles = browseFiles,
                                projectsOpen = projectsOpen,
                                onProjects = onProjects,
                                sharedApps = {
                                    SharedAppsSection(terminals, onTerminals, showEmulatorWindow, workspace = true)
                                },
                            )
                        Column(Modifier.weight(1f).fillMaxHeight()) {
                            if (!immersive && !compactProjects) WorkspaceTopbar(
                                if (projectsOpen) "Projects" else if (browsing && activity.destination == WorkspaceDestination.INBOX) "Files" else activity.destination.label(),
                                server,
                                if (wide) ({}) else workspaceActions,
                            )
                            if (!wide && showNavigation)
                                WorkspaceNavigation(navigate, activity.destination, activity.hidden, browseFiles, onProjects, projectsOpen)
                            if (!immersive) WorkspaceStatus(activity, onActivity, server, onServer)
                            Box(Modifier.weight(1f)) {
                                when (activity.destination) {
                                    WorkspaceDestination.TODAY ->
                                        TodayScreen(board, activity, onBoard, onActivity)
                                    WorkspaceDestination.SETTINGS ->
                                        WorkspaceSettingsScreen(activity, server, onActivity, terminals, onTerminals)
                                    WorkspaceDestination.TASKS ->
                                        TaskBoardScreen(
                                            board,
                                            TaskBoardActions(
                                                startTimer = {
                                                    onActivity(
                                                        ActivityIntent.Start(it.id, it.draft.title)
                                                    )
                                                },
                                                reminder = {
                                                    onActivity(ActivityIntent.NewReminder(it))
                                                },
                                                ownsNavigation = true,
                                                enabled = !activity.loading && !activity.busy,
                                                runningTaskId = activity.time.running?.taskId,
                                            ),
                                            onBoard,
                                        )
                                    WorkspaceDestination.TIME ->
                                        TimeScreen(activity, onActivity, server, onServer)
                                    WorkspaceDestination.REMINDERS ->
                                        RemindersScreen(activity, onActivity)
                                    WorkspaceDestination.SERVER -> ServerScreen(server, onServer)
                                    WorkspaceDestination.FOCUS -> FocusScreen(focus, onFocus)
                                    WorkspaceDestination.INBOX -> if (browsing && fileBrowser != null) {
                                        fileBrowser({ openFiles = true; browsing = false },
                                            if (detached || WorkspaceDestination.TERMINALS in activity.hidden) null else ({
                                                onActivity(ActivityIntent.Navigate(WorkspaceDestination.TERMINALS))
                                                if (!terminals.projectsOpen) onTerminals(openProjects())
                                            }))
                                    } else InboxScreen(
                                            inbox,
                                            onInbox,
                                            files,
                                            onFiles,
                                            filePickerBusy,
                                            chooseFile,
                                            saveFile,
                                            attachFile,
                                            startWithFiles = openFiles,
                                        )
                                    WorkspaceDestination.TERMINALS ->
                                        if (!detached) terminalContent()
                                        else Column(
                                            Modifier.align(androidx.compose.ui.Alignment.Center),
                                            horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally,
                                        ) {
                                            Text("Terminals are open in a separate window")
                                            Row {
                                                TextButton(onClick = showTerminalWindow) { Text("Show window") }
                                                toggleTerminalWindow?.let { dock ->
                                                    TextButton(onClick = dock) { Text("Dock here") }
                                                }
                                            }
                                        }
                                }
                            }
                            if (compactProjects && !immersive && activity.time.current == null) {
                                Row(Modifier.fillMaxWidth().padding(horizontal = 24.dp),
                                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                                    Text(server.connectionLabel, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
                                        color = WorkspaceStyle.muted)
                                    TextButton({ onActivity(ActivityIntent.Navigate(WorkspaceDestination.TIME)) }) {
                                        Text("No active timer")
                                    }
                                }
                            } else if (!immersive) Box(
                                Modifier.fillMaxWidth()
                                    .padding(
                                        horizontal = if (wide) 36.dp else 12.dp,
                                        vertical = 18.dp,
                                    )
                            ) {
                                PersistentTimer(activity, onActivity)
                            }
                        }
                    }
                }
            if (!locked)
                server.joinApprovals.firstOrNull()?.let { JoinApprovalDialog(it, server, onServer) }
            if (!locked)
                activity.reminderEditor?.let {
                    ReminderDialog(it, activity, onActivity, server, onServer)
                }
            if (!locked)
                activity.completionPrompt?.let { running ->
                    AlertDialog(
                        onDismissRequest = { onActivity(ActivityIntent.KeepTimer) },
                        title = { Text("Task completed") },
                        text = {
                            Column {
                                Text(
                                    "The timer for ${running.activity} is still running. Stop it or keep tracking?"
                                )
                                activity.error?.let {
                                    Text(it, color = MaterialTheme.colorScheme.error)
                                }
                            }
                        },
                        confirmButton = {
                            AppButton(
                                onClick = { onActivity(ActivityIntent.StopCompletedTimer) },
                                enabled = !activity.busy,
                            ) {
                                Text("Stop timer")
                            }
                        },
                        dismissButton = {
                            TextButton(
                                onClick = { onActivity(ActivityIntent.KeepTimer) },
                                enabled = !activity.busy,
                            ) {
                                Text("Keep tracking")
                            }
                        },
                    )
                }
        }
    }
}

internal fun WorkspaceDestination.label() =
    when (this) {
        WorkspaceDestination.TODAY -> "Today"
        WorkspaceDestination.SETTINGS -> "Settings"
        WorkspaceDestination.TASKS -> "Tasks"
        WorkspaceDestination.TIME -> "Time"
        WorkspaceDestination.REMINDERS -> "Reminders"
        WorkspaceDestination.SERVER -> "Devices"
        WorkspaceDestination.FOCUS -> "Focus"
        WorkspaceDestination.INBOX -> "Shared inbox"
        WorkspaceDestination.TERMINALS -> "Terminals"
    }

@Composable
private fun WorkspaceTopbar(
    title: String,
    server: ServerState,
    actions: @Composable () -> Unit,
) {
    BoxWithConstraints {
        val showStatus = maxWidth >= 650.dp
        Surface(color = MaterialTheme.colorScheme.surface.copy(alpha = .8f)) {
            Column {
                Row(
                    Modifier.fillMaxWidth()
                        .heightIn(min = 66.dp)
                        .padding(horizontal = 28.dp, vertical = 8.dp),
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(
                            "Workspace",
                            style = MaterialTheme.typography.bodySmall,
                            color = WorkspaceStyle.muted,
                        )
                        Text(
                            "/",
                            style = MaterialTheme.typography.bodySmall,
                            color = WorkspaceStyle.muted,
                        )
                        Text(title, style = MaterialTheme.typography.labelMedium)
                    }
                    if (showStatus)
                        Text(
                            server.connectionLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = WorkspaceStyle.muted,
                        )
                    actions()
                }
                HorizontalDivider(color = WorkspaceStyle.line)
            }
        }
    }
}
