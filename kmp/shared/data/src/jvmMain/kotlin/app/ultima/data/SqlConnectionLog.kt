package app.ultima.data

import app.cash.sqldelight.db.SqlDriver
import app.ultima.data.db.UltimaDatabase
import app.ultima.domain.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Workspace-local. Relay callbacks never wait for SQLite or the OS notification service. */
class SqlConnectionLog(
    driver: SqlDriver,
    private val dispatcher: CoroutineDispatcher,
    private val notifications: DesktopNotifications,
    private val now: () -> Long = System::currentTimeMillis,
) : ConnectionLog {
    private val queries = UltimaDatabase(driver).terminalAuditQueries
    private val current = mutableMapOf<Pair<String, String>, RemoteConnection>()
    private val viewers = MutableStateFlow<List<RemoteConnection>>(emptyList())
    private val recent = MutableStateFlow<List<RemoteConnection>>(emptyList())
    private val problem = MutableStateFlow<String?>(null)
    private val events = Channel<RemoteConnection>(TERMINAL_AUDIT_ROWS)
    private val alerts = Channel<String>(32)
    override val active = viewers.asStateFlow()
    override val history = recent.asStateFlow()
    override val warning = problem.asStateFlow()

    @Synchronized
    internal fun connected(stream: String, device: String, name: String, resource: String, address: String?) {
        val key = stream to device
        if (key in current) return
        val event = RemoteConnection(device, name, resource, address, now())
        current[key] = event
        publish(event)
        if (!alerts.trySend(name).isSuccess) problem.value = "Some connection notifications were missed."
    }

    @Synchronized
    internal fun disconnected(stream: String, device: String) {
        val previous = current.remove(stream to device) ?: return
        publish(previous.copy(at = now(), connected = false))
    }

    private fun publish(event: RemoteConnection) {
        viewers.value = current.values.toList()
        if (!events.trySend(event).isSuccess) problem.value = "Some connection events could not be saved."
    }

    override suspend fun run(): Unit = coroutineScope {
        launch {
            for (name in alerts) {
                try {
                    if (!notifications.connection(name).accepted) problem.value = "Check desktop notification settings."
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    problem.value = "Desktop notifications unavailable."
                }
            }
        }
        withContext(dispatcher) {
            val limit = TERMINAL_AUDIT_ROWS.toLong()
            try {
                recent.value = queries.connections(limit).executeAsList().map {
                    RemoteConnection(it.device_id, it.device_name, it.resource, it.address, it.event_at, it.connected == 1L)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                problem.value = "Connection history could not be loaded."
            }
            for (event in events) save(event)
        }
    }

    override suspend fun flush() = withContext(dispatcher) {
        while (true) save(events.tryReceive().getOrNull() ?: break)
    }

    private fun save(event: RemoteConnection) {
        recent.value = (listOf(event) + recent.value).take(TERMINAL_AUDIT_ROWS)
        try {
            queries.transaction {
                queries.connectionEvent(event.deviceId, event.name, event.resource, event.address, event.at, if (event.connected) 1L else 0L)
                queries.trimConnections(TERMINAL_AUDIT_ROWS.toLong())
            }
        } catch (_: Exception) {
            problem.value = "Connection history could not be saved."
        }
    }
}
