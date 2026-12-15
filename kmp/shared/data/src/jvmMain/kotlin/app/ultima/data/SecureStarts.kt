package app.ultima.data

import app.ultima.domain.LinkedAccount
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
    private val send: (StartExchange) -> Unit,
) {
    private val self = account.deviceId
    private val crypto = identity.crypto
    private class Pending(val source: String, val id: String) {
        val replies = Channel<StartExchange>(2)
    }
    private val pending = AtomicReference<Pending?>()
    private class Challenge(val id: String, val session: SecureHandshake, val created: Long)
    private val challenges = mutableMapOf<String, Challenge>()

    private fun session(source: String, viewer: String, id: String): SecureHandshake? {
        val peer = identity.peers[if (source == self) viewer else source] ?: return null
        if (!identity.active() || source == viewer) return null
        val host = if (self == source) identity.own else peer
        val client = if (self == viewer) identity.own else peer
        val purpose = if (emulator) "avd" else "start"
        val context = "Ultima/4/$purpose/${account.accountId}/$source/$viewer/$id".encodeToByteArray() +
            host.signingKey + host.agreementKey + client.signingKey + client.agreementKey
        return SecureHandshake(crypto, context, peer.signingKey) { checkNotNull(identity.sign(it)) }
    }

    private fun transmit(source: String, viewer: String, id: String, kind: String, bytes: ByteArray) {
        if (identity.active()) send(StartExchange(source, viewer, id, kind, Base64.getEncoder().encodeToString(bytes), emulator))
    }

    private fun StartExchange.bytes(): ByteArray? = try {
        if (data.length > 2048) null else Base64.getDecoder().decode(data)
    } catch (_: IllegalArgumentException) {
        null
    }

    fun reply(frame: StartExchange) {
        if (frame.emulator != emulator) return
        val request = pending.get() ?: return
        if (frame.viewerDeviceId == self && frame.sourceDeviceId == request.source && frame.requestId == request.id)
            request.replies.trySend(frame)
    }

    fun interrupted() {
        pending.get()?.replies?.close()
    }

    suspend fun request(source: String, password: String): String {
        if (password.length > 256) throw SyncFailure("The password is too long.")
        val action = if (emulator) "emulator request" else "terminal start"
        val id = UUID.randomUUID().toString()
        val session = session(source, self, id) ?: throw SyncFailure("Confirm this device before requesting access.")
        val request = Pending(source, id)
        if (!pending.compareAndSet(null, request)) throw SyncFailure("Another $action is already in progress.")
        try {
            return withTimeoutOrNull(if (emulator && password != "list") 330_000L else 15_000L) {
                transmit(source, self, id, "offer", session.offer())
                val answer = withTimeoutOrNull(10_000) { request.replies.receiveCatching().getOrNull() }
                if (answer?.kind != "answer" || !session.finish(answer.bytes() ?: byteArrayOf()))
                    throw SyncFailure("Could not verify the computer. Check the connection and try again in five seconds.")
                // Fixed length so the relay cannot infer the password length from the request.
                val secret = password.encodeToByteArray(throwOnInvalidSequence = true)
                val block = ByteBuffer.allocate(1026).putShort(secret.size.toShort()).put(secret).array()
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
                    emulator -> value ?: throw SyncFailure("Could not verify the emulator response.")
                    value == "limit" -> throw SyncFailure("Close a terminal on that computer first. Six are already open.")
                    value == "not_allowed" -> throw SyncFailure("Start refused. Check the password and the computer's settings.")
                    value == "busy" -> throw SyncFailure("That computer is busy. Try again in five seconds.")
                    value != null && value.startsWith("ok/") && value.length in 4..67 -> value.drop(3)
                    else -> throw SyncFailure("Could not verify the result. Check the terminal list before trying again.")
                }
            } ?: throw SyncFailure("No answer to the $action. Refresh before trying again.")
        } finally {
            pending.compareAndSet(request, null)
            request.replies.close()
        }
    }

    /** Source methods run under the host's settings lock. Retire challenges on every policy change. */
    fun reset() = challenges.clear()

    suspend fun receive(frame: StartExchange, start: suspend (String, String, Long) -> String) {
        if (frame.emulator != emulator) return
        val viewer = frame.viewerDeviceId
        val id = frame.requestId
        if (frame.sourceDeviceId != self || viewer !in identity.peers || !identity.active()) return
        if (id.length != 36 || runCatching { UUID.fromString(id).toString() }.getOrNull() != id) return
        val bytes = frame.bytes() ?: return
        when (frame.kind) {
            "offer" -> {
                val session = session(self, viewer, id) ?: return
                val answer = session.answer(bytes) ?: return
                challenges[viewer] = Challenge(id, session, System.nanoTime())
                transmit(self, viewer, id, "answer", answer)
            }
            "request" -> {
                val challenge = challenges[viewer]?.takeIf { it.id == id } ?: return
                challenges.remove(viewer)
                if (System.nanoTime() - challenge.created !in 0L..START_WINDOW_NANOS || bytes.size != 1042) return
                val session = challenge.session
                val block = crypto.open(session.toSource, 0, REQUEST, bytes) ?: return
                val password = try {
                    val length = ByteBuffer.wrap(block).short.toInt()
                    if (length !in 0..1024) return
                    block.decodeToString(2, 2 + length, throwOnInvalidSequence = true)
                } catch (_: CharacterCodingException) {
                    return
                } finally {
                    block.fill(0)
                }
                if (!identity.active() || password.length > 256) return
                val result = start(viewer, password, challenge.created)
                transmit(self, viewer, id, "result", crypto.seal(session.toViewer, 0, RESULT, result.encodeToByteArray()))
            }
        }
    }

    companion object {
        const val START_WINDOW_NANOS = 10_000_000_000L
        private val REQUEST = "start-request".encodeToByteArray()
        private val RESULT = "start-result".encodeToByteArray()
    }
}
