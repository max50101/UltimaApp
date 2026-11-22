package app.ultima.server

import app.ultima.protocol.*
import app.ultima.protocol.TerminalFrame.*
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal fun interface TerminalAccess {
    /**
     * Active devices of the caller's account, id to name. Throws [ApiFailure] when the caller's own
     * credential is no longer valid, so every call is also a revalidation.
     */
    fun activeDevices(principal: Principal): Map<String, String>
}

/** One device's stream. The route writes [outbound] to the socket and ends when it is closed. */
internal class TerminalConnection(val principal: Principal) {
    val deviceId = principal.deviceId.toString()
    val outbound = Channel<TerminalFrame>(OUTBOUND_FRAMES)

    private companion object {
        const val OUTBOUND_FRAMES = 64
    }
}

/**
 * Forwards terminal frames between devices of one account (ADR-026). Everything lives in memory:
 * nothing is stored, and no frame content is ever logged. A source is never suspended by a slow
 * viewer; a viewer that falls behind is cut off and told to attach again.
 */
internal class TerminalRelay(private val access: TerminalAccess) {
    private data class Key(val sourceDeviceId: String, val sessionId: String)

    private class Shared(
        val accountId: UUID,
        val sourceName: String,
        var title: String,
        var cols: Int,
        var rows: Int,
        var recipients: Set<String>,
        val viewers: MutableSet<String> = mutableSetOf(),
    )

    private val gate = Mutex()
    private val connections = HashMap<String, TerminalConnection>()
    private val sessions = LinkedHashMap<Key, Shared>()

    private suspend fun devices(principal: Principal) =
        withContext(Dispatchers.IO) { access.activeDevices(principal) }

    /** A second stream from the same device replaces the first. */
    suspend fun connect(principal: Principal): TerminalConnection {
        devices(principal)
        val connection = TerminalConnection(principal)
        gate.withLock {
            connections[connection.deviceId]?.let { remove(it, "source_offline") }
            connections[connection.deviceId] = connection
            send(connection, Hello(TERMINAL_PROTOCOL))
            send(connection, directory(connection))
        }
        return connection
    }

    suspend fun disconnect(connection: TerminalConnection) =
        gate.withLock { remove(connection, "source_offline") }

    /** Called when a device is revoked: its stream ends and it can no longer be a recipient. */
    suspend fun drop(deviceId: String) =
        gate.withLock {
            connections[deviceId]?.let { remove(it, "source_offline") }
            val accounts = mutableSetOf<UUID>()
            sessions.values
                .filter { deviceId in it.recipients }
                .forEach {
                    it.recipients -= deviceId
                    accounts += it.accountId
                }
            accounts.forEach(::pushDirectories)
        }

    /** Safety net for a revocation the hook did not see; ends streams of invalid credentials. */
    suspend fun revalidate() {
        val open = gate.withLock { connections.values.toList() }
        for (connection in open) {
            try {
                devices(connection.principal)
            } catch (_: ApiFailure) {
                gate.withLock { remove(connection, "source_offline") }
            }
        }
    }

    suspend fun closeAll() =
        gate.withLock { connections.values.toList().forEach { remove(it, "source_offline") } }

    suspend fun handle(connection: TerminalConnection, frame: TerminalFrame) {
        when (frame) {
            is Publish -> publish(connection, frame)
            is Unpublish ->
                gate.withLock {
                    val key = Key(connection.deviceId, frame.sessionId)
                    sessions.remove(key)?.let {
                        closed(key, it, "unpublished")
                        pushDirectories(it.accountId)
                    }
                }
            is Output ->
                gate.withLock {
                    val bytes = terminalPayloadBytes(frame.data)
                    if (bytes !in 0..TERMINAL_OUTPUT_MAX_BYTES || frame.seq < 0)
                        return send(connection, Failure("limit_exceeded"))
                    val shared = sessions[Key(connection.deviceId, frame.sessionId)] ?: return
                    val forwarded = frame.copy(sourceDeviceId = connection.deviceId)
                    shared.viewers.toList().forEach { viewer ->
                        connections[viewer]?.let { send(it, forwarded) }
                    }
                }
            is Resized ->
                gate.withLock {
                    if (!validSize(frame.cols, frame.rows))
                        return send(connection, Failure("invalid_frame"))
                    val shared = sessions[Key(connection.deviceId, frame.sessionId)] ?: return
                    shared.cols = frame.cols
                    shared.rows = frame.rows
                    val forwarded = frame.copy(sourceDeviceId = connection.deviceId)
                    shared.viewers.toList().forEach { viewer ->
                        connections[viewer]?.let { send(it, forwarded) }
                    }
                }
            is Snapshot ->
                gate.withLock {
                    val bytes = terminalPayloadBytes(frame.data)
                    if (bytes !in 0..TERMINAL_SNAPSHOT_MAX_BYTES || frame.seq < 0)
                        return send(connection, Failure("limit_exceeded"))
                    val shared = sessions[Key(connection.deviceId, frame.sessionId)] ?: return
                    if (frame.viewerDeviceId !in shared.viewers) return
                    connections[frame.viewerDeviceId]?.let {
                        send(it, frame.copy(sourceDeviceId = connection.deviceId))
                    }
                }
            is Attach -> attach(connection, frame)
            is Detach ->
                gate.withLock {
                    val key = Key(frame.sourceDeviceId, frame.sessionId)
                    if (sessions[key]?.viewers?.remove(connection.deviceId) == true)
                        connections[key.sourceDeviceId]?.let {
                            send(it, ViewerDetached(key.sessionId, connection.deviceId))
                        }
                }
            else -> gate.withLock { send(connection, Failure("invalid_frame")) }
        }
    }

    private suspend fun publish(connection: TerminalConnection, frame: Publish) {
        val recipients = frame.recipients.toSet()
        if (
            frame.sessionId.length !in 1..64 ||
                frame.title.length !in 1..TERMINAL_TITLE_MAX_CHARS ||
                !validSize(frame.cols, frame.rows) ||
                recipients.isEmpty() ||
                recipients.size != frame.recipients.size ||
                recipients.size > 32
        )
            return gate.withLock { send(connection, Failure("invalid_frame")) }
        val active = devices(connection.principal)
        gate.withLock {
            if (connections[connection.deviceId] !== connection) return
            if (connection.deviceId in recipients || !active.keys.containsAll(recipients))
                return send(connection, Failure("forbidden"))
            val key = Key(connection.deviceId, frame.sessionId)
            val existing = sessions[key]
            if (
                existing == null &&
                    sessions.keys.count { it.sourceDeviceId == connection.deviceId } >=
                        TERMINAL_MAX_PUBLISHED
            )
                return send(connection, Failure("limit_exceeded"))
            val shared =
                existing
                    ?: Shared(
                            connection.principal.accountId,
                            active[connection.deviceId].orEmpty(),
                            frame.title,
                            frame.cols,
                            frame.rows,
                            recipients,
                        )
                        .also { sessions[key] = it }
            shared.title = frame.title
            shared.cols = frame.cols
            shared.rows = frame.rows
            shared.recipients = recipients
            shared.viewers
                .filter { it !in recipients }
                .forEach { viewer ->
                    shared.viewers -= viewer
                    connections[viewer]?.let {
                        send(it, Closed(key.sourceDeviceId, key.sessionId, "access_removed"))
                    }
                    send(connection, ViewerDetached(key.sessionId, viewer))
                }
            pushDirectories(shared.accountId)
        }
    }

    private suspend fun attach(connection: TerminalConnection, frame: Attach) {
        devices(connection.principal)
        gate.withLock {
            if (connections[connection.deviceId] !== connection) return
            val key = Key(frame.sourceDeviceId, frame.sessionId)
            val shared = sessions[key]
            if (
                shared == null ||
                    shared.accountId != connection.principal.accountId ||
                    connection.deviceId !in shared.recipients
            )
                return send(connection, Failure("forbidden"))
            if (
                connection.deviceId !in shared.viewers &&
                    shared.viewers.size >= TERMINAL_MAX_VIEWERS
            )
                return send(connection, Failure("limit_exceeded"))
            shared.viewers += connection.deviceId
            // Sent on a repeated attach too: that is how a viewer asks for a fresh snapshot.
            connections[key.sourceDeviceId]?.let {
                send(it, ViewerAttached(key.sessionId, connection.deviceId))
            }
        }
    }

    private fun validSize(cols: Int, rows: Int) =
        cols in 1..TERMINAL_MAX_COLUMNS && rows in 1..TERMINAL_MAX_ROWS

    private fun directory(connection: TerminalConnection) =
        Directory(
            sessions
                .filter { (_, shared) ->
                    shared.accountId == connection.principal.accountId &&
                        connection.deviceId in shared.recipients
                }
                .map { (key, shared) ->
                    TerminalSource(
                        key.sourceDeviceId,
                        shared.sourceName,
                        key.sessionId,
                        shared.title,
                        shared.cols,
                        shared.rows,
                    )
                }
        )

    private fun pushDirectories(accountId: UUID) =
        connections.values
            .filter { it.principal.accountId == accountId }
            .forEach { send(it, directory(it)) }

    private fun closed(key: Key, shared: Shared, reason: String) {
        shared.viewers.toList().forEach { viewer ->
            connections[viewer]?.let { send(it, Closed(key.sourceDeviceId, key.sessionId, reason)) }
        }
        shared.viewers.clear()
    }

    /** Ends one stream and everything that depended on it. A replaced stream only closes. */
    private fun remove(connection: TerminalConnection, reason: String) {
        connection.outbound.close()
        if (connections[connection.deviceId] !== connection) return
        connections.remove(connection.deviceId)
        val published = sessions.filterKeys { it.sourceDeviceId == connection.deviceId }
        published.keys.forEach(sessions::remove)
        published.forEach { (key, shared) -> closed(key, shared, reason) }
        if (published.isNotEmpty()) pushDirectories(connection.principal.accountId)
        stopViewing(connection)
    }

    private fun stopViewing(connection: TerminalConnection): List<Key> {
        val watched = sessions.filter { connection.deviceId in it.value.viewers }.keys.toList()
        watched.forEach { key ->
            sessions[key]?.viewers?.remove(connection.deviceId)
            connections[key.sourceDeviceId]?.let {
                send(it, ViewerDetached(key.sessionId, connection.deviceId))
            }
        }
        return watched
    }

    /** Never suspends. A full buffer cuts a viewer off for a resync, or ends any other stream. */
    private fun send(connection: TerminalConnection, frame: TerminalFrame) {
        if (connection.outbound.trySend(frame).isSuccess || connection.outbound.isClosedForSend)
            return
        val watched = stopViewing(connection)
        if (watched.isEmpty()) return remove(connection, "source_offline")
        while (connection.outbound.tryReceive().isSuccess) Unit
        watched.forEach {
            connection.outbound.trySend(Resync(it.sourceDeviceId, it.sessionId))
        }
    }
}
