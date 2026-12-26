package app.ultima.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.ultima.presentation.*

private enum class SettingsPane(val label: String, val icon: WorkspaceDestination, val tint: Color) {
    GENERAL("General", WorkspaceDestination.SETTINGS, Color(0xFF777E91)),
    FEATURES("Features", WorkspaceDestination.TASKS, Color(0xFF397EE6)),
    NOTIFICATIONS("Notifications", WorkspaceDestination.REMINDERS, Color(0xFFC2554D)),
    APPEARANCE("Appearance", WorkspaceDestination.TODAY, Color(0xFF8A62C2)),
    PRIVACY("Privacy", WorkspaceDestination.FOCUS, Color(0xFF47917C)),
}

private val featureNotes =
    mapOf(
        WorkspaceDestination.TODAY to "Daily overview and next tasks.",
        WorkspaceDestination.TIME to
            "Totals and session history. The timer bar stays while a session runs.",
        WorkspaceDestination.FOCUS to
            "Rule editor and protection status. An active rule keeps working while hidden.",
        WorkspaceDestination.INBOX to
            "Text and files between your devices. Deliveries continue while hidden.",
        WorkspaceDestination.TERMINALS to
            "Shell sessions on this computer and those shared with it. Hiding it stops sharing.",
        WorkspaceDestination.REMINDERS to
            "Scheduled reminders. They are still delivered while hidden.",
        WorkspaceDestination.SERVER to "Paired devices and the server connection.",
    )

/**
 * Settings in the layout of the approved design: a searchable section list beside grouped rows.
 * Every control here changes something real; nothing is a demonstration switch.
 */
@Composable
internal fun WorkspaceSettingsScreen(
    activity: ActivityState,
    server: ServerState,
    onActivity: (ActivityIntent) -> Unit,
    terminals: TerminalsState = TerminalsState(),
    onTerminals: (TerminalsIntent) -> Unit = {},
) {
    var pane by remember { mutableStateOf(SettingsPane.GENERAL) }
    var query by remember { mutableStateOf("") }
    val matching =
        SettingsPane.entries.filter { candidate ->
            val q = query.trim()
            q.isEmpty() ||
                candidate.label.contains(q, ignoreCase = true) ||
                (candidate == SettingsPane.APPEARANCE && "theme light dark system terminal".contains(q, ignoreCase = true)) ||
                (candidate == SettingsPane.FEATURES &&
                    featureNotes.keys.any { it.label().contains(q, ignoreCase = true) })
        }
    ScreenSurface {
        Column(
            Modifier.fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(32.dp)
                .testTag("settings-screen"),
            verticalArrangement = Arrangement.spacedBy(22.dp),
        ) {
            ScreenHeading("Settings", "Adapt the workspace to the way you work.")
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val sections: @Composable () -> Unit = {
                    SettingsSections(matching, pane, query, { query = it }) { pane = it }
                }
                val content: @Composable () -> Unit = {
                    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        when (pane) {
                            SettingsPane.GENERAL -> GeneralPane(activity, server, onActivity)
                            SettingsPane.FEATURES ->
                                FeaturesPane(activity, onActivity, terminals, onTerminals)
                            SettingsPane.NOTIFICATIONS -> NotificationsPane(activity, onActivity)
                            SettingsPane.APPEARANCE -> AppearancePane()
                            SettingsPane.PRIVACY -> PrivacyPane(activity, terminals, onTerminals)
                        }
                    }
                }
                if (maxWidth >= 760.dp)
                    Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                        Box(Modifier.width(240.dp)) { sections() }
                        Box(Modifier.weight(1f)) { content() }
                    }
                else
                    Column(verticalArrangement = Arrangement.spacedBy(20.dp)) {
                        sections()
                        content()
                    }
            }
        }
    }
}

@Composable
private fun SettingsSections(
    panes: List<SettingsPane>,
    selected: SettingsPane,
    query: String,
    onQuery: (String) -> Unit,
    onSelect: (SettingsPane) -> Unit,
) {
    Surface(
        Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            OutlinedTextField(
                query,
                onQuery,
                Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text("Search settings") },
            )
            if (panes.isEmpty())
                Text(
                    "No matching settings.",
                    Modifier.padding(8.dp),
                    color = WorkspaceStyle.muted,
                    style = MaterialTheme.typography.bodySmall,
                )
            panes.forEach { pane ->
                val active = pane == selected
                Surface(
                    onClick = { onSelect(pane) },
                    modifier =
                        Modifier.fillMaxWidth().testTag("settings-${pane.name}").semantics {
                            this.selected = active
                            role = Role.Tab
                        },
                    shape = RoundedCornerShape(9.dp),
                    color = if (active) WorkspaceStyle.accent else Color.Transparent,
                ) {
                    Row(
                        Modifier.heightIn(min = 44.dp).padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        SettingsTile(pane.icon, pane.tint)
                        Text(
                            pane.label,
                            color = if (active) MaterialTheme.colorScheme.onPrimary else WorkspaceStyle.ink,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsTile(icon: WorkspaceDestination, tint: Color) {
    Box(
        Modifier.size(26.dp).background(tint, RoundedCornerShape(7.dp)),
        contentAlignment = Alignment.Center,
    ) {
        WorkspaceIcon(icon, Color.White, Modifier.size(17.dp))
    }
}

@Composable
private fun PaneHeading(title: String, subtitle: String) {
    Text(
        title,
        Modifier.semantics { heading() },
        style = MaterialTheme.typography.headlineSmall,
        fontWeight = FontWeight.SemiBold,
    )
    Text(subtitle, color = WorkspaceStyle.muted, style = MaterialTheme.typography.bodyMedium)
}

@Composable
private fun GroupLabel(text: String) {
    Text(
        text,
        Modifier.padding(start = 14.dp, top = 6.dp),
        style = MaterialTheme.typography.labelMedium,
        color = WorkspaceStyle.muted,
    )
}

@Composable
private fun GroupNote(text: String) {
    Text(
        text,
        Modifier.padding(horizontal = 14.dp),
        style = MaterialTheme.typography.bodySmall,
        color = WorkspaceStyle.muted,
    )
}

/** Rows that belong together, separated by hairlines, as in the design's grouped lists. */
@Composable
private fun SettingsGroup(rows: List<@Composable () -> Unit>) {
    Surface(
        Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column {
            rows.forEachIndexed { index, row ->
                if (index > 0) HorizontalDivider(color = WorkspaceStyle.line)
                row()
            }
        }
    }
}

@Composable
private fun SettingsRow(
    title: String,
    body: String?,
    lead: @Composable (() -> Unit)? = null,
    control: @Composable () -> Unit = {},
) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 62.dp).padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        lead?.invoke()
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            if (body != null)
                Text(body, style = MaterialTheme.typography.bodySmall, color = WorkspaceStyle.muted)
        }
        control()
    }
}

@Composable
private fun SettingsTag(text: String) {
    Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = RoundedCornerShape(7.dp)) {
        Text(
            text,
            Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
            style = MaterialTheme.typography.labelSmall,
            color = WorkspaceStyle.muted,
        )
    }
}

@Composable
private fun GeneralPane(
    activity: ActivityState,
    server: ServerState,
    onActivity: (ActivityIntent) -> Unit,
) {
    PaneHeading("General", "Basics for this device and workspace.")
    SettingsGroup(
        listOf(
            {
                SettingsRow("Open at login", activity.startup.message) {
                    Switch(
                        activity.startup.enabled,
                        { onActivity(ActivityIntent.OpenAtLogin(it)) },
                        enabled = activity.startup.available && !activity.busy,
                        modifier =
                            Modifier.semantics { contentDescription = "Open Ultima at login" },
                    )
                }
            },
            {
                SettingsRow(
                    "Workspace",
                    "Tasks and queued changes stay in the folder you opened. Use the workspace menu to open, create or leave one.",
                ) {
                    SettingsTag(server.status.account?.accountName ?: "Local")
                }
            },
            {
                SettingsRow(
                    "Server and devices",
                    if (server.status.account != null) "${server.connectionLabel} · ${server.lastSyncLabel}"
                    else "Local work is available while the server is offline.",
                ) {
                    if (WorkspaceDestination.SERVER !in activity.hidden)
                        AppOutlinedButton(
                            onClick = {
                                onActivity(ActivityIntent.Navigate(WorkspaceDestination.SERVER))
                            }
                        ) {
                            Text("Manage server and devices")
                        }
                }
            },
        )
    )
}

@Composable
private fun FeaturesPane(
    activity: ActivityState,
    onActivity: (ActivityIntent) -> Unit,
    terminals: TerminalsState,
    onTerminals: (TerminalsIntent) -> Unit,
) {
    PaneHeading(
        "Features",
        "Choose what appears in the menu on this device. Hiding a feature never deletes its data.",
    )
    GroupLabel("Always shown")
    SettingsGroup(
        listOf {
            SettingsRow(
                "Tasks",
                "The status board is the home of the workspace.",
                lead = { SettingsTile(WorkspaceDestination.TASKS, Color(0xFF397EEB)) },
            ) {
                SettingsTag("Always on")
            }
        }
    )
    GroupLabel("Show in menu")
    SettingsGroup(
        featureNotes.map { (destination, note) ->
            {
                SettingsRow(
                    destination.label(),
                    note,
                    lead = { SettingsTile(destination, Color(0xFF71829D)) },
                ) {
                    Switch(
                        destination !in activity.hidden,
                        { onActivity(ActivityIntent.ShowFeature(destination, it)) },
                        enabled = !activity.busy,
                        modifier =
                            Modifier.testTag("feature-${destination.name}").semantics {
                                contentDescription = "Show ${destination.label()}"
                            },
                    )
                }
            }
        }
    )
    GroupNote(
        "Each device keeps its own menu; this is not synchronized. Settings always stays in the menu."
    )
    Box(Modifier.padding(start = 14.dp)) {
        AppOutlinedButton(
            onClick = { onActivity(ActivityIntent.ShowAllFeatures) },
            enabled = activity.hidden.isNotEmpty() && !activity.busy,
        ) {
            Text("Show all")
        }
    }
    if (WorkspaceDestination.TERMINALS !in activity.hidden) {
        TerminalPermissions(terminals, onTerminals)
        if (terminals.pane.offered) {
            GroupLabel("Android emulator beside the terminal")
            var folder by remember(terminals.pane.toolsPath) { mutableStateOf(terminals.pane.toolsPath) }
            SettingsGroup(
                listOf {
                    SettingsRow(
                        "Android tools location",
                        terminals.pane.tools?.message ?: "Found by themselves when the field is empty.",
                        lead = { SettingsTile(WorkspaceDestination.TERMINALS, Color(0xFF71829D)) },
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedTextField(
                                folder,
                                { folder = it },
                                Modifier.width(260.dp).testTag("emulator-tools-path").semantics {
                                    contentDescription = "Folder of the Android SDK or its platform-tools"
                                },
                                singleLine = true,
                                placeholder = { Text("Found automatically") },
                                textStyle = MaterialTheme.typography.bodySmall,
                            )
                            AppOutlinedButton(
                                onClick = { onTerminals(TerminalsIntent.ToolsPath(folder)) },
                                enabled = folder.trim() != terminals.pane.toolsPath,
                            ) {
                                Text("Use")
                            }
                        }
                    }
                }
            )
            GroupNote(
                "Used to show a running Android emulator of this computer in Terminals. Leave the field empty to look in ANDROID_HOME, the default SDK folder and PATH. Nothing is started until you open the emulator pane or show emulators to your devices."
            )
        }
        EmulatorPermissions(terminals, onTerminals)
        TerminalAudit(terminals)
    }
}

@Composable
private fun TerminalPermissions(terminals: TerminalsState, onTerminals: (TerminalsIntent) -> Unit) {
    GroupLabel("Terminals on this device")
    var setPassword by remember { mutableStateOf(false) }
    if (setPassword) {
        StartPasswordDialog(null, onDismiss = { setPassword = false }) { password ->
            setPassword = false
            onTerminals(TerminalsIntent.StartPassword(password))
        }
    }
    SettingsGroup(
        listOf(
            {
                SettingsRow(
                    "Share new terminals with my devices",
                    "New terminals are private when sharing is off. When enabled, confirmed devices can read them. Allow typing separately. Output is encrypted between devices. The server sees terminal labels.",
                    lead = { SettingsTile(WorkspaceDestination.TERMINALS, Color(0xFF71829D)) },
                ) {
                    Switch(
                        terminals.preferences.shareNew,
                        { onTerminals(TerminalsIntent.ShareNew(it)) },
                        modifier =
                            Modifier.testTag("terminals-share-new").semantics {
                                contentDescription = "Share new terminals with my devices"
                            },
                    )
                }
            },
            {
                SettingsRow(
                    "Also allow typing from my devices",
                    "Only with sharing of new terminals. On: those devices can type into each new terminal, as if at this keyboard, until you switch it off there. Typing is encrypted between devices.",
                    lead = { SettingsTile(WorkspaceDestination.TERMINALS, Color(0xFF71829D)) },
                ) {
                    Switch(
                        terminals.preferences.typeNew,
                        { onTerminals(TerminalsIntent.TypeNew(it)) },
                        enabled = terminals.preferences.shareNew,
                        modifier =
                            Modifier.testTag("terminals-type-new").semantics {
                                contentDescription = "Allow typing into new terminals from my devices"
                            },
                    )
                }
            },
            {
                SettingsRow(
                    "Let my devices start terminals on this computer",
                    "Confirmed devices can run commands, list registered projects and Codex chat titles, create or import folders in ~/Projects and launch Codex. They can view file diffs, stage files, commit, push, manage branches, fetch and fast-forward projects, and rename or end terminals they control. Requires both switches above.",
                    lead = { SettingsTile(WorkspaceDestination.TERMINALS, Color(0xFF71829D)) },
                ) {
                    Switch(
                        terminals.preferences.startNew && !terminals.sharing.startLocked,
                        { onTerminals(TerminalsIntent.StartNew(it)) },
                        enabled = terminals.preferences.shareNew && terminals.preferences.typeNew,
                        modifier = Modifier.testTag("terminals-start-new").semantics {
                            contentDescription = "Let my devices start terminals on this computer"
                        },
                    )
                }
            },
            {
                SettingsRow(
                    "Require a password for remote starts",
                    "Set it here before enabling remote starts. Five wrong attempts turn remote starts off.",
                    lead = { SettingsTile(WorkspaceDestination.TERMINALS, Color(0xFF71829D)) },
                ) {
                    Switch(
                        terminals.preferences.startPassword,
                        { if (it) setPassword = true else onTerminals(TerminalsIntent.StartPassword(null)) },
                        modifier = Modifier.testTag("terminals-start-password").semantics {
                            contentDescription = "Require a password for remote starts"
                        },
                    )
                }
            },
        )
    )
    if (terminals.sharing.startUnavailable)
        GroupNote("Remote starts are off. Check the system key store and local storage, then switch them on again.")
    if (terminals.sharing.startLocked)
        GroupNote("Remote starts were turned off after five wrong passwords. Switch them on here to try again.")
    terminals.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    GroupNote("Terminals that are already open keep their current sharing.")
}

@Composable
private fun EmulatorPermissions(terminals: TerminalsState, onTerminals: (TerminalsIntent) -> Unit) {
    if (terminals.pane.offered && terminals.pane.sharing) {
        GroupLabel("Emulator access")
        SettingsGroup(
            listOf(
                {
                    SettingsRow(
                        "Show this computer's Android emulators to my devices",
                        "Off: an emulator is seen on this computer only. On: running emulators are listed on the other devices paired to your account, and one is recorded while a device watches it. Confirmed devices see everything on screen, including messages and signed-in accounts. Video is encrypted between devices.",
                        lead = { SettingsTile(WorkspaceDestination.TERMINALS, Color(0xFF71829D)) },
                    ) {
                        Switch(
                            terminals.pane.offer,
                            { onTerminals(TerminalsIntent.OfferScreens(it)) },
                            modifier =
                                Modifier.testTag("emulator-offer").semantics {
                                    contentDescription = "Show this computer's Android emulators to my devices"
                                },
                        )
                    }
                },
                {
                    SettingsRow(
                        "Let my devices control them",
                        "Only while emulators are shown. On: a device that is watching can tap, swipe and type in the emulator, as if at this computer. Control events are encrypted between devices.",
                        lead = { SettingsTile(WorkspaceDestination.TERMINALS, Color(0xFF71829D)) },
                    ) {
                        Switch(
                            terminals.pane.control,
                            { onTerminals(TerminalsIntent.ControlScreens(it)) },
                            enabled = terminals.pane.offer,
                            modifier =
                                Modifier.testTag("emulator-control").semantics {
                                    contentDescription = "Let my devices control this computer's Android emulators"
                                },
                        )
                    }
                },
                {
                    SettingsRow(
                        "Allow remote emulator starts",
                        "This setting stays on after restart. Confirmed devices can list saved Android virtual devices and start them, including without a host window. Viewers with control can also stop the emulator they are watching. Requires Android CLI and an updated server.",
                        lead = { SettingsTile(WorkspaceDestination.TERMINALS, Color(0xFF71829D)) },
                    ) {
                        Switch(
                            terminals.pane.allowStarts,
                            { onTerminals(TerminalsIntent.AllowEmulatorStarts(it)) },
                            enabled = terminals.pane.offer && (terminals.sharing.emulatorRelay || terminals.pane.allowStarts),
                            modifier = Modifier.semantics { contentDescription = "Allow remote emulator starts" },
                        )
                    }
                },
            )
        )
        GroupNote(
            "A phone attached to this computer is never shown. Terminals shows who is watching, and the log below keeps who watched and who controlled, never a picture and never what was typed."
        )
    }
}

@Composable
private fun TerminalAudit(terminals: TerminalsState) {
    GroupLabel("Typing from other devices")
    if (terminals.audit.isEmpty())
        GroupNote("Nothing yet. When and how much was typed is kept on this device; never what was typed.")
    else {
        SettingsGroup(
            terminals.audit.take(AUDIT_SHOWN).map { line ->
                {
                    Text(
                        line,
                        Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        )
        GroupNote(
            "The last ${terminals.audit.size.coerceAtMost(AUDIT_SHOWN)} of ${terminals.audit.size} entries. Kept on this device only; never what was typed."
        )
    }
}

@Composable
private fun NotificationsPane(activity: ActivityState, onActivity: (ActivityIntent) -> Unit) {
    PaneHeading("Notifications", "Reminders are scheduled on the device that shows them.")
    SettingsGroup(
        listOf(
            {
                SettingsRow("Task reminders", activity.notifications.message) {
                    SettingsTag(
                        if (activity.notifications.available) "Available" else "Unavailable"
                    )
                }
            },
            {
                SettingsRow("Delivery", "Each reminder is shown once, on its chosen device.") {
                    if (WorkspaceDestination.REMINDERS !in activity.hidden)
                        AppOutlinedButton(
                            onClick = {
                                onActivity(ActivityIntent.Navigate(WorkspaceDestination.REMINDERS))
                            }
                        ) {
                            Text("Manage reminders")
                        }
                }
            },
        )
    )
}

@Composable
private fun ThemeChoices(title: String, detail: String, selected: ThemeMode, change: (ThemeMode) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Text(detail, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
        Row(Modifier.padding(top = 6.dp).widthIn(max = 430.dp).fillMaxWidth().selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            ThemeMode.entries.forEach { mode ->
                val active = mode == selected
                val shape = RoundedCornerShape(12.dp)
                Surface(
                    modifier = Modifier.weight(1f).testTag("appearance-$title-${mode.label}")
                        .semantics { contentDescription = "$title theme, ${mode.label}" }
                        .selectable(active, role = Role.RadioButton, onClick = { change(mode) }),
                    shape = shape,
                    color = if (active) colors.primaryContainer else colors.surface,
                    border = BorderStroke(if (active) 2.dp else 1.dp, if (active) colors.primary else colors.outlineVariant),
                ) {
                    Column(Modifier.padding(9.dp), horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(7.dp)) {
                        Row(Modifier.fillMaxWidth().height(46.dp).background(Color(0xFF8496AD), RoundedCornerShape(6.dp))
                            .padding(1.dp).clip(RoundedCornerShape(5.dp))) {
                            if (mode != ThemeMode.DARK) ThemeSample(false, Modifier.weight(1f))
                            if (mode != ThemeMode.LIGHT) ThemeSample(true, Modifier.weight(1f))
                        }
                        Text(mode.label, style = MaterialTheme.typography.labelLarge,
                            color = if (active) colors.onPrimaryContainer else colors.onSurface)
                    }
                }
            }
        }
    }
}

@Composable
private fun ThemeSample(dark: Boolean, modifier: Modifier) {
    val ink = if (dark) Color(0xFFE2EDFF) else Color(0xFF334764)
    Column(modifier.fillMaxHeight().background(if (dark) Color(0xFF1E2634) else Color.White)
        .padding(7.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Box(Modifier.fillMaxWidth(.42f).height(5.dp).background(if (dark) Color(0xFF92BBFF) else Color(0xFF0068DC)))
        Box(Modifier.fillMaxWidth(.86f).height(3.dp).background(ink.copy(alpha = .7f)))
        Box(Modifier.fillMaxWidth(.65f).height(3.dp).background(ink.copy(alpha = .45f)))
    }
}

@Composable
private fun AppearancePane() {
    val appearance = LocalAppearance.current
    val change = LocalChangeAppearance.current
    PaneHeading("Appearance", "Choose how Ultima looks on this computer.")
    if (LocalAppearanceError.current) {
        Text("Couldn’t save your theme. Select it again to retry.", color = MaterialTheme.colorScheme.error)
    }
    SettingsGroup(
        listOf(
            {
                ThemeChoices("Workspace", "Includes Projects, Codex chats and Files.", appearance.workspace) {
                    change?.invoke(appearance.copy(workspace = it))
                }
            },
            {
                ThemeChoices("Terminal", "Applies to local and remote terminals on this computer.", appearance.terminal) {
                    change?.invoke(appearance.copy(terminal = it))
                }
            },
            {
                SettingsRow(
                    "Text size",
                    "The interface follows the system text scaling and supports keyboard navigation.",
                ) {
                    SettingsTag("System")
                }
            },
        )
    )
}

@Composable
private fun ConnectionPrivacy(state: TerminalsState, send: (TerminalsIntent) -> Unit) {
    var confirm by remember { mutableStateOf(false) }
    var history by remember { mutableStateOf(false) }
    GroupLabel("Active connections · ${state.activeConnections.size}")
    SettingsGroup(listOf({
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (state.activeConnections.isEmpty()) Text("No one is viewing a terminal or screen on this computer.")
            state.activeConnections.forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
            Text("Ultima sends a desktop notification when a device connects to a terminal, app or emulator.",
                style = MaterialTheme.typography.bodySmall)
            state.connectionWarning?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            state.disconnectNotice?.let { Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { history = !history }, modifier = Modifier.weight(1f)) {
                    Text(if (history) "Hide history" else "Connection history")
                }
                TextButton(onClick = { confirm = true }, enabled = !state.busy) {
                    Text("Disconnect all", color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }))
    if (history) {
        GroupNote("Last 200 events on this computer. IP addresses are reported by the server and may belong to a proxy.")
        if (state.connectionHistory.isEmpty()) GroupNote("No connections recorded yet.")
        else SettingsGroup(state.connectionHistory.map { line ->
            { Text(line, Modifier.fillMaxWidth().padding(12.dp), style = MaterialTheme.typography.bodySmall) }
        })
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text("Disconnect all viewers?") },
        text = { Text("End incoming terminal and screen access. Auto-sharing, remote starts, app permissions and terminal folder access will turn off until you enable them again. Local programs keep running. Pairing and sync stay active.") },
        confirmButton = {
            TextButton(onClick = { confirm = false; send(TerminalsIntent.DisconnectAll) }) {
                Text("Disconnect and turn off sharing", color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } },
    )
}

@Composable
private fun PrivacyPane(
    activity: ActivityState,
    terminals: TerminalsState,
    onTerminals: (TerminalsIntent) -> Unit,
) {
    PaneHeading("Privacy", "Choose what confirmed devices can see and control on this computer.")
    if (WorkspaceDestination.TERMINALS in activity.hidden) {
        GroupNote("Show Terminals in Features to manage terminal and emulator access.")
    } else {
        ConnectionPrivacy(terminals, onTerminals)
        TerminalPermissions(terminals, onTerminals)
        EmulatorPermissions(terminals, onTerminals)
        TerminalAudit(terminals)
    }
    GroupLabel("How data is handled")
    SettingsGroup(
        listOf(
            {
                SettingsRow("Clipboard", "Incoming text waits in the inbox until you copy it.") {
                    SettingsTag("Manual")
                }
            },
            {
                SettingsRow("Files", "Recipients are selected explicitly for every send.") {
                    SettingsTag("Explicit")
                }
            },
            {
                SettingsRow(
                    "Credentials",
                    "Kept in the system keyring when one is available, otherwise only until the app closes. Never in the workspace database.",
                ) {
                    SettingsTag("Not in files")
                }
            },
        )
    )
}

/** Log lines shown in settings; the rest stay stored. */
private const val AUDIT_SHOWN = 20
