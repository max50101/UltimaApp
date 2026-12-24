package app.ultima.desktop

import app.ultima.data.*
import app.ultima.domain.CredentialStore
import app.ultima.domain.DesktopNotifications
import app.ultima.domain.NotificationSubmission
import app.ultima.platform.desktop.*
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess
import kotlinx.coroutines.*

private fun bootMarker(): Path? {
    if (System.getProperty("os.name") != "Linux") return null
    val uid = System.getenv("XDG_RUNTIME_DIR")?.substringAfterLast('/')?.toIntOrNull() ?: return null
    return Path.of("/run/ultima-terminal-$uid")
}

/** Give the headless host time to close PTYs and release the exclusive workspace lock on login. */
internal suspend fun openAfterBootTerminal(directory: Path, marker: Path? = bootMarker()): DesktopResources {
    var retries = 60
    while (true) {
        try {
            return DesktopResources.open(directory)
        } catch (busy: WorkspaceAlreadyOpen) {
            if (marker == null || !Files.exists(marker) || retries-- <= 0) throw busy
            delay(200)
        }
    }
}

private fun beforeLogin(): Boolean {
    val process = ProcessBuilder("/usr/bin/systemctl", "--user", "is-active", "graphical-session.target").start()
    try {
        check(process.waitFor(3, TimeUnit.SECONDS))
        return when (process.inputStream.bufferedReader().use { it.readLine() }) {
            "inactive" -> process.exitValue() == 3
            "active", "activating", "deactivating" -> false
            else -> error("Cannot check graphical login")
        }
    } finally {
        if (process.isAlive) process.destroyForcibly()
    }
}

internal fun runBootTerminal(enroll: Boolean) {
    try {
        check(System.getProperty("os.name") == "Linux")
        if (!enroll) {
            check(!System.getenv("CREDENTIALS_DIRECTORY").isNullOrBlank())
            if (!beforeLogin()) return
        }
        val directory = desktopWorkspaces().initial().toRealPath()
        check(Files.isRegularFile(directory.resolve("ultima.db")))
        val resources = DesktopResources.open(directory)
        try {
            runBlocking(Dispatchers.IO) {
                val dispatcher = Dispatchers.IO.limitedParallelism(1)
                val grant = BootTerminalGrant(resources.database, dispatcher, directory.toString())
                if (enroll) {
                    grant.enroll(LinuxCredentials())
                } else {
                    val store = grant.open()
                    if (store == null) {
                        System.err.println("Boot terminal authorization unavailable. Re-enroll locally.")
                        return@runBlocking
                    }
                    val host = launch { serveTerminals(resources, dispatcher, store) }
                    while (host.isActive && beforeLogin()) delay(2_000)
                    host.cancelAndJoin()
                }
            }
        } finally {
            resources.close()
        }
    } catch (_: WorkspaceAlreadyOpen) {
        if (!enroll) return
        System.err.println("Quit Ultima before enabling boot terminals.")
        exitProcess(1)
    } catch (_: Exception) {
        System.err.println(
            if (enroll) "Enrollment failed. Check the linked workspace, Remote Start password, keyring and TPM."
            else "Boot terminal unavailable. Check the service credentials, workspace and user manager."
        )
        exitProcess(1)
    }
}

private suspend fun serveTerminals(
    resources: DesktopResources,
    dispatcher: CoroutineDispatcher,
    store: CredentialStore,
) {
    val database = resources.database
    resources.restoreRoutes()
    val sync = SqlServerSync(
        database, dispatcher, resources.transport, store, System::currentTimeMillis, deviceCrypto = JdkDeviceCrypto(),
    )
    // At boot the backend or VPN may take longer than the user manager to come up.
    while (true) {
        try {
            if (!sync.reconnectForTerminals()) return
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (sync.status().authorizationRequired) return
            delay(15_000)
            continue
        }
        break
    }
    val host = PtyTerminalHost(projects = DesktopProjects(resources.directory))
    val history = SqlConnectionLog(database, dispatcher, object : DesktopNotifications by LinuxNotifications() {
        override suspend fun connection(device: String) = NotificationSubmission(false, "No graphical session")
    })
    val access = RemoteStartAccess(database, dispatcher, store, resources.directory.toString())
    val sharing = DesktopTerminalSharing(
        host, sync, resources.transport, SqlTerminalAudit(database, dispatcher),
        hostControl = LinuxHost::command,
        startAccess = access, connections = history,
    )
    try {
        val preferences = SqlTerminalSettings(database, dispatcher).load()
        if (!preferences.startNew || !preferences.startPassword) return
        sharing.configureStarts(preferences, null, reenable = false)
        coroutineScope {
            launch { history.run() }
            sharing.run()
        }
    } finally {
        withContext(NonCancellable) {
            host.closeAll()
            history.flush()
        }
    }
}
