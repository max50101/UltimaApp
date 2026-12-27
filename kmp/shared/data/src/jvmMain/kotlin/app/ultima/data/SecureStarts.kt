package app.ultima.data

import app.ultima.domain.ComputerCommand
import app.ultima.domain.LinkedAccount
import app.ultima.domain.ProjectRequest
import app.ultima.domain.ProjectOp
import app.ultima.domain.SyncFailure
import app.ultima.protocol.TerminalFrame.StartExchange
import java.nio.ByteBuffer
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull

/**
 * One connection, one fresh signed exchange per start. A terminal need not exist yet, so
 * this handshake has a separate purpose from the session or screen attachment handshake.
 * Each direction sends exactly one encrypted record. A relay cannot retry the operation.
 */
internal class SecureStarts(
    private val account: LinkedAccount,
    private val identity: StreamIdentity,
    private val emulator: Boolean = false,
    private val results: Boolean = false,
    private val send: (StartExchange) -> Unit,
) {
    private val self = account.deviceId
    private val crypto = identity.crypto
    /** Only thrown while waiting for an answer, before sending credentials or an operation. */
    class UnansweredProjectOffer(val busy: Boolean) : Exception()

    fun samePair(previous: SecureStarts, source: String): Boolean {
        val peer = identity.peers[source] ?: return false
        return account == previous.account && identity.active() &&
            identity.own.sameKeys(previous.identity.own) && previous.identity.peers[source]?.sameKeys(peer) == true
    }

    private class Pending(val source: String, val id: String) {
        @Volatile var busy = false
        val replies = Channel<StartExchange>(2)
    }
    private val pending = AtomicReference<Pending?>()
    private class Challenge(val id: String, val session: SecureHandshake, val created: Long, val management: Boolean)
    private val challenges = mutableMapOf<String, Challenge>()

    private fun session(source: String, viewer: String, id: String, management: Boolean): SecureHandshake? {
        val peer = identity.peers[if (source == self) viewer else source] ?: return null
        if (!identity.active() || source == viewer) return null
        val host = if (self == source) identity.own else peer
        val client = if (self == viewer) identity.own else peer
        val purpose = if (results) "results" else if (management) "manage" else if (emulator) "avd" else "start"
        val context = "Ultima/4/$purpose/${account.accountId}/$source/$viewer/$id".encodeToByteArray() +
            host.signingKey + host.agreementKey + client.signingKey + client.agreementKey
        return SecureHandshake(crypto, context, peer.signingKey) { checkNotNull(identity.sign(it)) }
    }

    private fun transmit(source: String, viewer: String, id: String, kind: String, bytes: ByteArray) {
        if (identity.active()) send(StartExchange(source, viewer, id, kind, Base64.getEncoder().encodeToString(bytes), emulator))
    }

    private fun StartExchange.bytes(): ByteArray? = try {
        if (data.length > (if (results && kind == "result") 360000 else 2048)) null else Base64.getDecoder().decode(data)
    } catch (_: IllegalArgumentException) {
        null
    }

    fun reply(frame: StartExchange) {
        if (frame.emulator != emulator) return
        val request = pending.get() ?: return
        if (frame.viewerDeviceId == self && frame.sourceDeviceId == request.source && frame.requestId == request.id)
            request.replies.trySend(frame)
    }

    fun interrupted(busy: Boolean = false) {
        val request = pending.get() ?: return
        if (busy) request.busy = true
        request.replies.close()
    }

    suspend fun request(
        source: String, password: String, edit: SessionEdit? = null,
        onRoundTrip: ((Long) -> Unit)? = null, onDenied: suspend () -> Unit = {},
    ): String {
        require(edit == null || !emulator)
        if (results && password.startsWith("C:")) require(password.encodeToByteArray().size <= 1024)
        else if (password.length > 256) throw SyncFailure("The password is too long.")
        val action = when {
            emulator -> "emulator request"
            edit?.computer != null -> "computer request"
            edit?.project != null -> "project request"
            else -> "terminal start"
        }
        val id = UUID.randomUUID().toString()
        val session = session(source, self, id, edit != null) ?: throw SyncFailure("Confirm this device before requesting access.")
        val request = Pending(source, id)
        if (!pending.compareAndSet(null, request)) throw SyncFailure("Another $action is already in progress.")
        try {
            val timeout = when {
                emulator && password != "list" -> 330_000L
                edit?.project != null -> 25_000L // Leave room for a slow reply inside the relay's 30 s limit.
                else -> 15_000L
            }
            return withTimeoutOrNull(timeout) {
                val offer = session.offer()
                val started = System.nanoTime()
                transmit(source, self, id, "offer", if (edit == null) offer else MANAGEMENT + offer)
                val answer = withTimeoutOrNull(10_000) { request.replies.receiveCatching().getOrNull() }
                val elapsed = System.nanoTime() - started
                if (answer == null) {
                    if (edit?.project != null) throw UnansweredProjectOffer(request.busy)
                    if (request.busy) throw SyncFailure("That computer is busy. Try again in five seconds.")
                    throw SyncFailure("Connection interrupted or timed out. The request was not sent.")
                }
                if (answer.kind != "answer" || !session.finish(answer.bytes() ?: byteArrayOf()))
                    throw SyncFailure("Could not verify the computer’s identity. Check the device in Settings before retrying.")
                // Time one authenticated offer/answer, excluding uploads and host command execution.
                onRoundTrip?.invoke((elapsed / 1_000_000L).coerceAtLeast(1))
                // Fixed length so the relay cannot infer the password length from the request.
                val secret = (edit?.encode(password) ?: password).encodeToByteArray(throwOnInvalidSequence = true)
                val block = ByteBuffer.allocate(if (edit == null) 1026 else MANAGEMENT_SIZE).putShort(secret.size.toShort()).put(secret).array()
                secret.fill(0)
                val encrypted = try {
                    crypto.seal(session.toSource, 0, REQUEST, block)
                } finally {
                    block.fill(0)
                }
                transmit(source, self, id, "request", encrypted)
                val result = request.replies.receiveCatching().getOrNull()
                val plain = if (result?.kind == "result")
                    result.bytes()?.let { crypto.open(session.toViewer, 0, RESULT, it) } else null
                val value = plain?.decodeToString()
                when {
                    results -> value?.takeIf { it.startsWith("ok/") }?.drop(3)
                        ?: throw SyncFailure("Results unavailable. Check access or reopen the gallery.", accessDenied = value == "denied")
                    emulator -> value ?: throw SyncFailure("Could not verify the emulator response.")
                    value == "project_error" && edit?.project?.op?.git == true ->
                        throw SyncFailure("Check Git and the registered folder on the host.")
                    value == "project_error" -> throw SyncFailure("Check the project folder, Codex installation and selected chat on the host.")
                    value == "project_active" -> throw SyncFailure("This chat is open in another terminal. Ask the host to share it.")
                    edit?.project?.launch == false && value?.startsWith("page/") == true -> value.drop(5)
                    edit?.computer != null && value?.startsWith("computer/") == true -> value.drop(9)
                    value == "computer_unavailable" -> throw SyncFailure("Computer control unavailable. Check host settings or refresh the status.")
                    value == "limit" -> throw SyncFailure("Close a terminal on that computer first. Six are already open.")
                    value == "not_allowed" || value == "start_locked" || value == "start_unavailable" -> {
                        onDenied()
                        throw SyncFailure(when (value) {
                            "start_locked" -> "Remote starts locked after five incorrect passwords. Re-enable them in Settings → Privacy on the other computer."
                            "start_unavailable" -> "The other computer could not read its password store. Try again in a few seconds. If this continues, unlock the store and check Settings → Privacy there."
                            else -> "Start refused. Check the password and the computer's settings."
                        })
                    }
                    value == "busy" -> throw SyncFailure("That computer is busy. Try again in five seconds.")
                    value != null && value.startsWith("ok/") && value.length in 4..67 -> value.drop(3)
                    edit?.project != null -> throw SyncFailure("Project request sent, but the result could not be verified. Check the project before retrying.")
                    else -> throw SyncFailure("Could not verify the result. Check the terminal list before trying again.")
                }
            } ?: throw SyncFailure("No answer to the $action. Check its status before trying again.")
        } finally {
            pending.compareAndSet(request, null)
            request.replies.close()
        }
    }

    /** Source methods run under the host's settings lock. Retire challenges on every policy change. */
    fun reset() = challenges.clear()

    suspend fun receive(frame: StartExchange, start: suspend (String, String, Long) -> String) =
        receiveTerminal(frame) { viewer, password, created, edit ->
            if (edit == null) start(viewer, password, created) else "not_allowed"
        }

    suspend fun receiveTerminal(frame: StartExchange, handle: suspend (String, String, Long, SessionEdit?) -> String) {
        if (frame.emulator != emulator) return
        val viewer = frame.viewerDeviceId
        val id = frame.requestId
        if (frame.sourceDeviceId != self || viewer !in identity.peers || !identity.active()) return
        if (id.length != 36 || runCatching { UUID.fromString(id).toString() }.getOrNull() != id) return
        val bytes = frame.bytes() ?: return
        when (frame.kind) {
            "offer" -> {
                // Legacy hosts require a 96-byte offer. The distinct signed purpose
                // also prevents a relay from stripping the marker to start a shell.
                val management = !emulator && !results && bytes.size == 97 && bytes.first() == MANAGEMENT[0]
                val session = session(self, viewer, id, management) ?: return
                val answer = session.answer(if (management) bytes.copyOfRange(1, bytes.size) else bytes) ?: return
                challenges[viewer] = Challenge(id, session, System.nanoTime(), management)
                transmit(self, viewer, id, "answer", answer)
            }
            "request" -> {
                val challenge = challenges[viewer]?.takeIf { it.id == id } ?: return
                challenges.remove(viewer)
                val size = if (challenge.management) MANAGEMENT_SIZE else 1026
                if (System.nanoTime() - challenge.created !in 0L..START_WINDOW_NANOS || bytes.size != size + 16) return
                val session = challenge.session
                val block = crypto.open(session.toSource, 0, REQUEST, bytes) ?: return
                val payload = try {
                    val length = ByteBuffer.wrap(block).short.toInt()
                    if (length !in 0..(size - 2)) return
                    block.decodeToString(2, 2 + length, throwOnInvalidSequence = true)
                } catch (_: CharacterCodingException) {
                    return
                } finally {
                    block.fill(0)
                }
                val (edit, password) = if (challenge.management) SessionEdit.decode(payload) ?: return else null to payload
                if (!identity.active() || (password.length > 256 && !(results && password.startsWith("C:")))) return
                val result = handle(viewer, password, challenge.created, edit)
                transmit(self, viewer, id, "result", crypto.seal(session.toViewer, 0, RESULT, result.encodeToByteArray()))
            }
        }
    }

    companion object {
        const val START_WINDOW_NANOS = 10_000_000_000L
        private val MANAGEMENT = byteArrayOf(1)
        private const val MANAGEMENT_SIZE = 1282
        private val REQUEST = "start-request".encodeToByteArray()
        private val RESULT = "start-result".encodeToByteArray()
    }
}

// Fields stay inside the encrypted record. A password may contain newlines.
internal class SessionEdit(val id: String, val title: String?, val project: ProjectRequest? = null,
                           val computer: ComputerCommand? = null) {
    fun encode(password: String): String = if (computer != null) {
        require((id == ProjectRequest.ROOT) == (computer == ComputerCommand.STATUS))
        "computer\n$id\n${computer.name}\n$password"
    } else if (project != null) {
        require(project.valid() && project.id == id)
        "project\n$id\n${project.op.name}\t${project.argument}\n$password"
    } else (if (title == null) "close" else "rename") + "\n$id\n${title.orEmpty()}\n$password"

    companion object {
        fun decode(payload: String): Pair<SessionEdit, String>? {
            val fields = payload.split('\n', limit = 4)
            if (fields.size != 4) return null
            val (operation, id, title, password) = fields
            if (id.length != 36 || runCatching { UUID.fromString(id).toString() }.getOrNull() != id) return null
            when (operation) {
                "computer" -> {
                    val command = ComputerCommand.entries.find { it.name == title } ?: return null
                    if ((id == ProjectRequest.ROOT) != (command == ComputerCommand.STATUS)) return null
                    return SessionEdit(id, null, computer = command) to password
                }
                "project" -> {
                    val parts = title.split('\t', limit = 2)
                    if (parts.size != 2) return null
                    val op = ProjectOp.entries.find { it.name == parts[0] } ?: return null
                    val request = ProjectRequest(op, id, parts[1])
                    if (!request.valid()) return null
                    return SessionEdit(id, null, request) to password
                }
                "close" -> if (title.isNotEmpty()) return null
                "rename" -> if (title.length !in 1..app.ultima.domain.TERMINAL_TITLE_LIMIT || title.isBlank() ||
                    title != title.trim() || title.any { it.isISOControl() || it == '\u2028' || it == '\u2029' }) return null
                else -> return null
            }
            return SessionEdit(id, title.ifEmpty { null }) to password
        }
    }
}
