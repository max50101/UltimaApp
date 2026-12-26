package app.ultima.desktop

import app.ultima.data.*
import app.ultima.data.db.UltimaDatabase
import app.ultima.domain.*
import app.ultima.platform.desktop.*
import app.ultima.presentation.*
import java.nio.file.Path
import kotlinx.coroutines.*

internal class WorkspaceAlreadyOpen : IllegalStateException("Workspace is already open")

/** Composes the graphical workspace, including native adapters and presenters. */
internal class DesktopSessionFactory : WorkspaceSessionFactory {
    override suspend fun open(directory: Path): WorkspaceSession {
        var resources: DesktopResources? = null
        try {
            return withContext(Dispatchers.IO) {
                val opened = openAfterBootTerminal(directory)
                resources = opened
                createSession(opened)
            }
        } catch (failure: Throwable) {
            withContext(NonCancellable + Dispatchers.IO) {
                try {
                    resources?.close()
                } catch (cleanup: Exception) {
                    failure.addSuppressed(cleanup)
                }
            }
            throw failure
        }
    }

    private fun createSession(resources: DesktopResources): WorkspaceSession {
        val dispatcher = Dispatchers.IO.limitedParallelism(1)
        val database = resources.database
        val queries = UltimaDatabase(database).recoveryQueries
        val clock = desktopTimerClock()
        val calendar = DesktopReminderCalendar()
        val tasks = SqlTaskRepository(database, dispatcher)
        val board = TaskBoardPresenter(TaskBoard(tasks))
        val focus =
            FocusPresenter(
                SqlFocusRepository(database, dispatcher),
                tasks,
                DesktopFocusCalendar(),
                DesktopFocusEnforcer(resources.directory),
                sharing = SqlFocusSharing(database, dispatcher),
                now = System::currentTimeMillis,
            )
        val activity =
            ActivityPresenter(
                TrackTime(SqlTimerRepository(database, dispatcher), clock),
                SqlReminderRepository(database, dispatcher),
                clock,
                calendar,
                desktopNotifications(),
                desktopLoginStartup(),
                SqlFeatureVisibility(database, dispatcher),
            )
        val credentials = desktopCredentials()
        val sync =
            SqlServerSync(
                database,
                dispatcher,
                resources.transport,
                credentials,
                System::currentTimeMillis,
                clock,
                joinRandom = { size -> ByteArray(size).also(java.security.SecureRandom()::nextBytes) },
                deviceCrypto = JdkDeviceCrypto(),
            )
        val settings = UltimaDatabase(database).deviceSettingsQueries
        resources.restoreRoutes()
        val discovery = LanServerDiscovery()
        val server =
            ServerPresenter(
                sync,
                {
                    val accessible =
                        withContext(dispatcher) { queries.locked().executeAsOne() == 0L }
                    if (accessible) board.handle(BoardIntent.Reload)
                },
                System::currentTimeMillis,
                calendar::display,
                hostName(),
                joining = sync,
                discovery = discovery,
                confirming = sync,
                manageHost = LocalDockerServer()::manage,
                vpnAddress = resources.transport::vpnAddress,
                setVpnRoute = { connection, address ->
                    resources.transport.configureVpn(connection, address) { pin, ip ->
                        withContext(dispatcher) { settings.put(DesktopResources.VPN_PREFIX + pin, ip) }
                    }
                },
            )
        val locked = queries.locked().executeAsOne() != 0L
        val applications = DesktopApplications.available()
        val transfers =
            DesktopFileTransfers(database, dispatcher, sync, resources.transport, resources.directory)
        val commands = TerminalAppCommands()
        val screenHost = AdbScreenHost()
        val terminalHost = PtyTerminalHost(projects = DesktopProjects(resources.directory, androidHost = screenHost), appCommands = { commands.directory })
        commands.resultDirectory = terminalHost::resultDirectory
        val terminalAudit = SqlTerminalAudit(database, dispatcher)
        val connections = SqlConnectionLog(database, dispatcher, desktopNotifications())
        val screenSharing = DesktopScreenSharing(screenHost, sync, terminalAudit, applications, connections)
        val terminalSharing =
            DesktopTerminalSharing(
                terminalHost,
                sync,
                resources.transport,
                terminalAudit,
                listOf(screenSharing),
                emulatorHost = screenHost,
                connections = connections,
                hostControl = LinuxHost::command,
                startAccess = RemoteStartAccess(database, dispatcher, credentials, resources.directory.toString()),
            )
        commands.files = TerminalFiles(transfers, terminalSharing::fileRecipient)
        return DesktopSession(
            resources,
            board,
            activity,
            server,
            sync,
            focus,
            InboxPresenter(sync, transfers),
            FileTransferPresenter(transfers),
            TerminalsPresenter(
                terminalHost,
                terminalSharing,
                SqlTerminalSettings(database, dispatcher),
                terminalAudit,
                screenHost,
                SqlDeviceScreenSettings(database, dispatcher),
                screenSharing,
                applications,
                commands,
                connections,
                calendar::display,
            ),
            terminalHost,
            terminalSharing,
            screenHost,
            locked,
            { sync.announce(discovery) },
        )
    }
}

/** Default name for this device when pairing; the user can change it before connecting. */
private fun hostName(): String =
    try {
        java.net.InetAddress.getLocalHost().hostName.substringBefore('.').take(40).ifBlank { null }
    } catch (_: java.io.IOException) {
        null
    } ?: "Desktop"
