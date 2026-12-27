package app.ultima.data

import app.ultima.domain.LinkedAccount
import app.ultima.protocol.*
import app.ultima.protocol.TerminalFrame.*
import java.nio.ByteBuffer
import java.util.Base64

/**
 * One protocol-4 connection. Only routing and publication metadata cross this boundary in
 * cleartext. The socket writer, text reader and binary reader share this state. No socket I/O
 * under the monitor: replies go to the writer's control queue.
 */
internal class SecureRelay(private val account: LinkedAccount, private val identity: StreamIdentity) {
    private val self = account.deviceId
    private val crypto = identity.crypto
    private data class Stream(val source: String, val id: String, val screen: Boolean = false)
    private data class Link(val stream: Stream, val viewer: String) {
        fun message(kind: String, bytes: ByteArray) =
            Exchange(stream.source, viewer, stream.id, stream.screen, kind, bytes.base64())
    }

    private class CipherState(val key: ByteArray) {
        val epoch = Any()
        var next = 0L
        fun allocate(): Long {
            check(next < Long.MAX_VALUE)
            return next++
        }
    }

    private inner class PairKeys(handshake: SecureHandshake) {
        private val master = handshake.toSource
        val proof = CipherState(master)
        var resize: CipherState? = null
            private set
        var input: CipherState? = null
            private set

        // Binding input to the current group prevents delayed keystrokes crossing a
        // permission reset. The group secret alone never gives a viewer another's input key.
        fun install(group: ByteArray) {
            resize = CipherState(crypto.hkdf(group, master, "Ultima-v4-resize".encodeToByteArray(), 32))
            input = CipherState(crypto.hkdf(group, master, "Ultima-v4-input".encodeToByteArray(), 32))
        }

        val wrapping = CipherState(handshake.toViewer)
    }

    private val enabled = mutableSetOf<Stream>()
    private val recipients = mutableMapOf<Stream, Set<String>>()
    private val pendingQuality = mutableMapOf<Link, String>()
    private val pending = mutableMapOf<Link, SecureHandshake>()
    private val pairs = mutableMapOf<Link, PairKeys>()
    private val groups = mutableMapOf<Stream, CipherState>()

    private fun handshake(link: Link): SecureHandshake? {
        val peerId = if (link.viewer == self) link.stream.source else link.viewer
        if (peerId == self) return null
        val peer = identity.peers[peerId] ?: return null
        val source = if (link.viewer == self) peer else identity.own
        val viewer = if (link.viewer == self) identity.own else peer
        val context = ("Ultima/4/${account.accountId}/${source.deviceId}/${viewer.deviceId}/" +
            "${link.stream.screen}/${link.stream.id}").encodeToByteArray() +
            source.signingKey + source.agreementKey + viewer.signingKey + viewer.agreementKey
        return SecureHandshake(crypto, context, peer.signingKey) { checkNotNull(identity.sign(it)) }
    }

    private fun CipherState.seal(aad: String, bytes: ByteArray) =
        crypto.seal(key, allocate(), aad.encodeToByteArray(), bytes)

    // Video and broadcast frames can legitimately skip numbers (slow viewers, private
    // snapshots). Input is a contiguous byte/event stream. Never execute the tail after a gap.
    private fun CipherState.open(counter: Long, aad: String, bytes: ByteArray, gaps: Boolean = false): ByteArray? {
        if (counter < next || counter == Long.MAX_VALUE || (!gaps && counter != next)) return null
        val result = crypto.open(key, counter, aad.encodeToByteArray(), bytes) ?: return null
        next = counter + 1
        return result
    }

    private fun rotate(stream: Stream, reply: (TerminalFrame) -> Unit) {
        groups.remove(stream)
        val viewers = pairs.filterKeys { it.stream == stream && it.viewer != self }
        if (viewers.isEmpty()) return
        val group = CipherState(crypto.newPrivateKey())
        groups[stream] = group
        for ((link, pair) in viewers) {
            pair.install(group.key)
            val state = pair.wrapping
            val prefix = ByteBuffer.allocate(8).putLong(state.next).array()
            reply(link.message("key", prefix + state.seal("key", group.key)))
        }
    }

    private fun exchange(frame: Exchange, reply: (TerminalFrame) -> Unit): TerminalFrame? {
        val stream = Stream(frame.sourceDeviceId, frame.id, frame.screen)
        val link = Link(stream, frame.viewerDeviceId)
        if (frame.data.length > 256) return null
        val bytes = frame.data.decoded() ?: return null
        if (stream.source == self) {
            if (link.viewer !in recipients[stream].orEmpty()) return null
            when (frame.kind) {
                "offer" -> {
                    val session = handshake(link) ?: return null
                    val answer = session.answer(bytes) ?: return null
                    pending[link] = session
                    reply(link.message("answer", answer))
                }
                "ready" -> {
                    val session = pending[link] ?: return null
                    val pair = PairKeys(session)
                    if (pair.proof.open(0, "ready", bytes)?.isEmpty() != true) return null
                    pending.remove(link)
                    pairs[link] = pair
                    rotate(stream, reply)
                    // A relay may drop the optional proof (standard quality), but it cannot
                    // increase capture cost or replay a request from a previous attachment.
                    val proof = if (stream.screen && frame.qualityProof.length == 24) frame.qualityProof.decoded() else null
                    val hd = proof != null && pair.proof.open(1, HD, proof)?.isEmpty() == true
                    val performance = !hd && proof != null && stream.id.startsWith("app-") &&
                        pair.proof.open(1, PERFORMANCE, proof)?.isEmpty() == true
                    val address = frame.viewerAddress?.takeIf { it.length in 2..45 && it.all { c -> c in "0123456789abcdefABCDEF:." } }
                    return if (stream.screen) ScreenViewerAttached(stream.id, link.viewer, hd, address, performance)
                        else ViewerAttached(stream.id, link.viewer, address)
                }
            }
        } else if (link.viewer == self) {
            when (frame.kind) {
                "answer" -> {
                    val session = pending.remove(link) ?: return null
                    val quality = pendingQuality.remove(link)
                    if (!session.finish(bytes)) return null
                    val pair = PairKeys(session)
                    pairs[link] = pair
                    val ready = link.message("ready", pair.proof.seal("ready", byteArrayOf()))
                    reply(if (quality != null) ready.copy(qualityProof = pair.proof.seal(quality, byteArrayOf()).base64()) else ready)
                }
                "key" -> {
                    val pair = pairs[link] ?: return null
                    if (bytes.size != 56) return null
                    val key = pair.wrapping.open(ByteBuffer.wrap(bytes).long, "key", bytes.copyOfRange(8, 56))
                        ?: return null
                    pair.install(key)
                    groups[stream] = CipherState(key)
                    if (stream.screen) reply(ScreenKeyRequest(stream.id, stream.source))
                }
            }
        }
        return null
    }

    private fun leave(link: Link, reply: (TerminalFrame) -> Unit) {
        pending.remove(link)
        pendingQuality.remove(link)
        if (pairs.remove(link) != null) {
            if (link.viewer == self) groups.remove(link.stream) else rotate(link.stream, reply)
        }
    }

    private fun publish(stream: Stream, ids: List<String>, control: Boolean, reply: (TerminalFrame) -> Unit) {
        val allowed = ids.filter { it in identity.peers }.toSet()
        if (allowed.isEmpty()) recipients.remove(stream) else recipients[stream] = allowed
        pending.keys.removeAll { it.stream == stream && it.viewer !in allowed }
        val permissionChanged = if (control) enabled.add(stream) else enabled.remove(stream)
        if (pairs.keys.removeAll { it.stream == stream && it.viewer !in allowed } || permissionChanged) rotate(stream, reply)
    }

    private fun attach(stream: Stream, frame: TerminalFrame): List<TerminalFrame> {
        val link = Link(stream, self)
        if (link in pending) return emptyList()
        val session = handshake(link) ?: return emptyList()
        leave(link) {}
        pending[link] = session
        if (frame is ScreenAttach) {
            if (frame.hd) pendingQuality[link] = HD
            else if (frame.performance && stream.id.startsWith("app-")) pendingQuality[link] = PERFORMANCE
        }
        return listOf(frame, link.message("offer", session.offer()))
    }

    /** Capture authorization at enqueue time. A backlog must never be sealed with a
     * replacement key after a permission change, reattachment or reconnection. */
    class Queued(val frame: TerminalFrame, val epoch: Any?, val viewport: Size? = null)

    @Synchronized
    fun inputEpoch(source: String, id: String, screen: Boolean = false): Any? =
        pairs[Link(Stream(source, id, screen), self)]?.input?.epoch

    fun queue(frame: TerminalFrame): Queued = Queued(frame, when (frame) {
        is Input -> inputEpoch(frame.sourceDeviceId, frame.sessionId)
        is ScreenInput -> inputEpoch(frame.sourceDeviceId, frame.screenId, true)
        else -> null
    })

    @Synchronized
    fun outgoing(queued: Queued): List<TerminalFrame> {
        if (queued.frame is Input || queued.frame is ScreenInput) {
            if (queued.epoch == null || queued.epoch !== queue(queued.frame).epoch) return emptyList()
        }
        queued.viewport?.let { size ->
            val input = queued.frame as Input
            return listOfNotNull(resize(input.sourceDeviceId, input.sessionId, size))
        }
        return outgoing(queued.frame)
    }

    @Synchronized
    fun outgoing(frame: TerminalFrame): List<TerminalFrame> {
        check(identity.active())
        val replies = mutableListOf<TerminalFrame>()
        val wire = when (frame) {
            is Attach -> return attach(Stream(frame.sourceDeviceId, frame.sessionId), frame)
            is ScreenAttach -> return attach(Stream(frame.sourceDeviceId, frame.screenId, true), frame)
            is Detach -> frame.also { leave(Link(Stream(frame.sourceDeviceId, frame.sessionId), self)) {} }
            is ScreenDetach -> frame.also { leave(Link(Stream(frame.sourceDeviceId, frame.screenId, true), self)) {} }
            is Publish -> frame.also { publish(Stream(self, frame.sessionId), frame.recipients, frame.input, replies::add) }
            is ScreenPublish -> frame.also { publish(Stream(self, frame.screenId, true), frame.recipients, frame.control, replies::add) }
            is Unpublish -> frame.also { publish(Stream(self, frame.sessionId), emptyList(), false, replies::add) }
            is ScreenUnpublish -> frame.also { publish(Stream(self, frame.screenId, true), emptyList(), false, replies::add) }
            is Output -> {
                val state = groups[Stream(self, frame.sessionId)] ?: return emptyList()
                frame.copy(counter = state.next, data = state.seal("output/${frame.seq}", frame.data.raw()).base64())
            }
            is Snapshot -> {
                val stream = Stream(self, frame.sessionId)
                if (Link(stream, frame.viewerDeviceId) !in pairs) return emptyList()
                val state = groups[stream] ?: return emptyList()
                val aad = "snapshot/${frame.viewerDeviceId}/${frame.seq}/${frame.cols}/${frame.rows}"
                frame.copy(counter = state.next, data = state.seal(aad, frame.data.raw()).base64())
            }
            is Resized -> {
                val state = groups[Stream(self, frame.sessionId)] ?: return emptyList()
                frame.copy(counter = state.next, data = state.seal("size/${frame.cols}/${frame.rows}", byteArrayOf()).base64())
            }
            is Input -> {
                val state = pairs[Link(Stream(frame.sourceDeviceId, frame.sessionId), self)]?.input ?: return emptyList()
                frame.copy(counter = state.next, data = state.seal("input", frame.data.raw()).base64())
            }
            is ScreenInput -> {
                val state = pairs[Link(Stream(frame.sourceDeviceId, frame.screenId, true), self)]?.input ?: return emptyList()
                ScreenInput(frame.sourceDeviceId, frame.screenId, "sealed", counter = state.next,
                    data = state.seal("event", frame.encode().encodeToByteArray()).base64())
            }
            is ScreenKeyRequest, is Exchange, is StartExchange, is StartOffer -> frame
            else -> return emptyList()
        }
        // Deliver replacement keys before advertising control so the first input uses the new epoch.
        return replies + wire
    }

    data class Size(val cols: Int, val rows: Int) {
        init { require(cols in 1..TERMINAL_MAX_COLUMNS && rows in 1..TERMINAL_MAX_ROWS) }
    }

    // Reuse the relay's permission-checked input envelope. Independent keys and counters
    // ensure legacy hosts discard these records without losing the next keystroke.
    @Synchronized
    fun resize(source: String, id: String, size: Size): Input? {
        check(identity.active())
        val state = pairs[Link(Stream(source, id), self)]?.resize ?: return null
        val data = ByteBuffer.allocate(4).putShort(size.cols.toShort()).putShort(size.rows.toShort()).array()
        return Input(source, id, counter = state.next, data = state.seal("resize", data).base64())
    }

    @Synchronized
    fun incomingResize(frame: Input): Size? {
        check(identity.active())
        val stream = Stream(self, frame.sessionId)
        if (frame.sourceDeviceId != self || stream !in enabled || frame.data.length != 28) return null
        val state = pairs[Link(stream, frame.viewerDeviceId)]?.resize ?: return null
        val bytes = frame.data.decoded()?.takeIf { it.size == 20 } ?: return null
        val raw = state.open(frame.counter, "resize", bytes, gaps = true) ?: return null
        val buffer = ByteBuffer.wrap(raw)
        val cols = buffer.short.toInt()
        val rows = buffer.short.toInt()
        return if (cols in 1..TERMINAL_MAX_COLUMNS && rows in 1..TERMINAL_MAX_ROWS) Size(cols, rows) else null
    }

    @Synchronized
    fun incoming(frame: TerminalFrame, reply: (TerminalFrame) -> Unit): TerminalFrame? {
        check(identity.active())
        when (frame) {
            is Exchange -> return exchange(frame, reply)
            is ViewerAttached, is ScreenViewerAttached -> return null
            is ViewerDetached -> leave(Link(Stream(self, frame.sessionId), frame.viewerDeviceId), reply)
            is ScreenViewerDetached -> leave(Link(Stream(self, frame.screenId, true), frame.viewerDeviceId), reply)
            is Closed -> leave(Link(Stream(frame.sourceDeviceId, frame.sessionId), self), reply)
            is ScreenClosed -> leave(Link(Stream(frame.sourceDeviceId, frame.screenId, true), self), reply)
            is Directory -> return frame.copy(
                sources = frame.sources.filter { it.sourceDeviceId in identity.peers },
                screens = frame.screens.filter { it.sourceDeviceId in identity.peers },
                emulatorHosts = frame.emulatorHosts.filter { it.deviceId in identity.peers },
                starters = frame.starters.filter { it.deviceId in identity.peers },
            )
            is Input -> {
                if (frame.sourceDeviceId != self || Stream(self, frame.sessionId) !in enabled) return null
                val state = pairs[Link(Stream(self, frame.sessionId), frame.viewerDeviceId)]?.input ?: return null
                val raw = state.open(frame.counter, "input", frame.data.decoded() ?: return null) ?: return null
                if (raw.size !in 1..TERMINAL_INPUT_MAX_BYTES) return null
                return frame.copy(data = raw.base64())
            }
            is ScreenInput -> {
                if (Stream(self, frame.screenId, true) !in enabled) return null
                if (frame.sourceDeviceId != self || frame.kind != "sealed" || frame.data.length > 24 * 1024) return null
                val state = pairs[Link(Stream(self, frame.screenId, true), frame.viewerDeviceId)]?.input ?: return null
                val raw = state.open(frame.counter, "event", frame.data.decoded() ?: return null) ?: return null
                val event = try {
                    decodeTerminalFrame(raw.decodeToString()) as? ScreenInput
                } catch (_: IllegalArgumentException) {
                    null
                } ?: return null
                if (event.sourceDeviceId != self || event.screenId != frame.screenId || !event.wellFormed()) return null
                return event.copy(viewerDeviceId = frame.viewerDeviceId)
            }
            is Output -> {
                val state = groups[Stream(frame.sourceDeviceId, frame.sessionId)] ?: return null
                val raw = state.open(frame.counter, "output/${frame.seq}", frame.data.decoded() ?: return null, true)
                    ?: return null
                if (raw.size > TERMINAL_OUTPUT_MAX_BYTES) return null
                return frame.copy(data = raw.base64())
            }
            is Snapshot -> {
                if (frame.viewerDeviceId != self) return null
                val state = groups[Stream(frame.sourceDeviceId, frame.sessionId)] ?: return null
                val aad = "snapshot/$self/${frame.seq}/${frame.cols}/${frame.rows}"
                val raw = state.open(frame.counter, aad, frame.data.decoded() ?: return null, true) ?: return null
                if (raw.size > TERMINAL_SNAPSHOT_MAX_BYTES) return null
                return frame.copy(data = raw.base64())
            }
            is Resized -> {
                val state = groups[Stream(frame.sourceDeviceId, frame.sessionId)] ?: return null
                val aad = "size/${frame.cols}/${frame.rows}"
                if (state.open(frame.counter, aad, frame.data.decoded() ?: return null, true)?.isEmpty() != true) return null
            }
            is Failure, is Resync, is ScreenKeyRequest -> Unit
            else -> return null
        }
        return frame
    }

    @Synchronized
    fun encryptVideo(bytes: ByteArray): ByteArray? {
        check(identity.active())
        val frame = decodeScreenVideoFrame(bytes) ?: return null
        val state = groups[Stream(self, frame.screenId, true)] ?: return null
        val prefix = ByteBuffer.allocate(8).putLong(state.next).array()
        val sealed = state.seal("video/${frame.sequence}/${frame.keyFrame}", frame.data)
        return ScreenVideoFrame("", frame.screenId, frame.sequence, frame.keyFrame, prefix + sealed).encode()
    }

    @Synchronized
    fun decryptVideo(bytes: ByteArray): ByteArray? {
        check(identity.active())
        val frame = decodeScreenVideoFrame(bytes, encrypted = true) ?: return null
        val state = groups[Stream(frame.sourceDeviceId, frame.screenId, true)] ?: return null
        if (frame.data.size <= 24) return null
        val data = state.open(ByteBuffer.wrap(frame.data).long, "video/${frame.sequence}/${frame.keyFrame}",
            frame.data.copyOfRange(8, frame.data.size), true) ?: return null
        return ScreenVideoFrame(frame.sourceDeviceId, frame.screenId, frame.sequence, frame.keyFrame, data).encode()
    }

    private companion object {
        const val HD = "screen/1080"
        const val PERFORMANCE = "screen/app/performance"
        fun ByteArray.base64(): String = Base64.getEncoder().encodeToString(this)
        fun String.raw(): ByteArray = Base64.getDecoder().decode(this)
        fun String.decoded(): ByteArray? = try {
            raw()
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}
