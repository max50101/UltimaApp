package app.ultima.data

import app.ultima.data.SecureRelay.Queued
import app.ultima.domain.*
import app.ultima.protocol.*
import app.ultima.protocol.TerminalFrame.*
import java.util.Base64
import kotlin.random.Random
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Source side of terminal sharing. Keeps one stream to the server while the workspace is connected,
 * publishes the shared sessions again after every reconnect, and sends a session's output only
 * while a viewer is attached. Shares live in memory and end with the application.
 *
 * A viewer starts from a clean copy of the current screen. When the connection cannot keep up with
 * fast output, sending stops and, once the line is clear, continues from a new screen copy: the
 * viewer skips ahead once instead of receiving a backlog.
 *
 * Typing from a viewer (ADR-033) is off for every share. While it is on, typed bytes reach the
 * local session only from a recipient that is watching now; the relay checks the same, and this
 * side checks again, so a faulty relay cannot type into a terminal that does not allow it. Turning
 * typing on and off and every device's typing period go to the local [audit] log, never the keys.
 */
class DesktopTerminalSharing(
    private val host: TerminalHost,
    private val sync: SqlServerSync,
    private val transport: SyncTransport,
    private val audit: TerminalAudit? = null,
    /** Other features that take part in the one stream this class keeps (ADR-039). */
    private val parts: List<RelayPart> = emptyList(),
    private val now: () -> Long = System::currentTimeMillis,
    /** How long sessions listed before a reconnect are kept while their source may still return. */
    private val graceMillis: Long = 10_000,
    private val startAccess: RemoteStartAccess? = null,
    private val emulatorHost: DeviceScreenHost? = null,
    private val connections: SqlConnectionLog? = null,
    private val hostControl: (suspend (ServerConnection, ComputerCommand) -> String?)? = null,
    private val retryMillis: (attempt: Int) -> Long = { attempt ->
        // 1, 2, 5, then 10 s, with a little jitter so several devices do not reconnect in step.
        listOf(1000L, 2000L, 5000L).getOrElse(attempt) { 10_000L }.let { it + Random.nextLong(it / 5) }
    },
) : TerminalSharing {
    private class Share(var recipients: List<String>, val all: Boolean, val creator: String? = null) {
        // Only a password-checked project launch can create this grant for its creator.
        var launchHistory: HistoryGrant? = null
        var fitViewer: String? = null
        var originalSize: Pair<Int, Int>? = null
        fun fitCandidate() = viewers.singleOrNull()?.takeIf { creator == null && typing && it in recipients }
        fun controlsSize(viewer: String) = typing && viewers.singleOrNull() == viewer &&
            (if (creator == null) fitViewer == viewer && viewer in recipients
             else creator == viewer && recipients.singleOrNull() == viewer)
        var lastResize: Long? = null
        val viewers = mutableSetOf<String>()
        // A writable viewer can opt into counter-only checks after detaching, for up to one day.
        val activityWatches = mutableMapOf<String, Long>()
        /** Recipients may type. Cleared when the stream ends; a new stream starts view-only. */
        var typing = false
        /** Devices that have typed since attaching, with the start of their period. */
        val typists = HashMap<String, Typing>()
        /** Writes accepted keys to the session while typing is allowed; null otherwise. */
        var keys: Keys? = null
        var pump: Job? = null
        var published: TerminalSession? = null
        /** A viewer attached or asked again: start over from a new screen copy. */
        val refresh = Channel<Unit>(Channel.CONFLATED)
        /**
         * Position in the output stream, used by viewers to notice missing frames. It starts
         * above the largest snapshot, so the position before a snapshot is never negative.
         */
        var total = TERMINAL_SNAPSHOT_MAX_BYTES.toLong()
    }

    /**
     * Accepted keys on their way to the local session. A shell that does not read its input
     * blocks the write; it happens here, outside the lock, so switching typing off never waits.
     */
    private class Keys {
        val queue = Channel<ByteArray>(KEY_FRAMES)
        @Volatile var open = true
        var job: Job? = null

        fun stop() {
            open = false
            queue.close()
            job?.cancel()
        }
    }

    private class Typing(val since: Long) {
        var bytes = 0L
        var last = since
        /** Shown as typing just now until [TYPING_NOW_MILLIS] pass without a keystroke. */
        var now = false
    }

    /**
     * The frames waiting for the socket of the current connection, and how many they are. A share's
     * publish and withdrawal go ahead of everything else and are never dropped, so turning typing
     * off or stopping a share always reaches the server.
     */
    private class Line(val frames: Channel<Queued>, val secure: SecureRelay) : RelayLine {
        val waiting = java.util.concurrent.atomic.AtomicInteger()
        val control = Channel<Queued>(Channel.UNLIMITED)
        /** Video of the other features; sent only when no text frame waits. */
        val binary = Channel<ByteArray>(BINARY_FRAMES)

        override fun offerBinary(bytes: ByteArray): Boolean = binary.trySend(bytes).isSuccess

        override fun control(frame: TerminalFrame) {
            control.trySend(secure.queue(frame))
        }

        override fun offer(frame: TerminalFrame): Boolean =
            frames.trySend(secure.queue(frame)).isSuccess.also { if (it) waiting.incrementAndGet() }

        suspend fun send(frame: TerminalFrame) = send(secure.queue(frame))

        suspend fun send(frame: Queued) {
            frames.send(frame)
            waiting.incrementAndGet()
        }
    }

    private data class RemoteKey(val sourceDeviceId: String, val sessionId: String)

    /** One collector of a remote session. Frames it cannot take are dropped and flagged. */
    private class Watch {
        var canClose = false
        val frames = Channel<TerminalFrame>(WATCH_FRAMES)
        @Volatile var lost = false

        fun offer(frame: TerminalFrame) {
            if (!frames.trySend(frame).isSuccess) lost = true
        }
    }

    private val gate = Mutex()
    private val shares = LinkedHashMap<String, Share>()
    private val watches = HashMap<RemoteKey, MutableSet<Watch>>()
    // Everything below is changed only while holding the gate, followed by announce().
    private var remote = emptyList<RemoteTerminal>()
    /** What the current connection listed; [remote] may also hold sessions from before it. */
    private var fresh = emptySet<RemoteKey>()
    /** Sessions listed before this connection that it has not listed yet. */
    private var stale = emptySet<RemoteKey>()
    @Volatile private var outbound: Line? = null
    private var streamIdentity: StreamIdentity? = null
    private val startGate = Mutex()
    private class Approval(val identity: StreamIdentity, val at: Long, val report: ComputerReport)
    private val approvals = mutableMapOf<String, Approval>() // guarded by startGate
    // A settings change cancels pending authorization before waiting for a slow key store.
    @Volatile private var startPolicy: Any? = null
    private var startUnavailable = false
    private var starts: SecureStarts? = null
    private var resultChannel: SecureStarts? = null
    private val resultGate = Mutex()
    private val folders = mutableMapOf<String, SharedFolder>()

    override suspend fun shareFolder(folder: SharedFolder) = change {
        val viewer = folder.viewer
        if (viewer !in state.value.filePeers || streamIdentity?.active() != true ||
            devices.none { it.id == viewer && !it.revoked }) throw SyncFailure("Reconnect and confirm this device first.")
        if (folders.size >= 32) throw SyncFailure("Stop sharing a folder before adding another.")
        require(ProjectRequest.uuid.matches(folder.id) && folder.id != ProjectRequest.ROOT)
        folders.entries.removeAll { it.value.viewer == viewer && it.value.path == folder.path }
        folders[folder.id] = folder
    }

    override suspend fun stopFolder(id: String?) = change {
        if (id == null) folders.clear() else folders.remove(id)
    }

    private suspend fun folderReply(viewer: String, identity: StreamIdentity, id: String, query: String): String {
        suspend fun granted() = gate.withLock {
            if (streamIdentity !== identity || !identity.active() || viewer !in identity.peers ||
                devices.none { it.id == viewer && !it.revoked }) null
            else folders.values.filter { it.viewer == viewer }
        }
        val allowed = granted() ?: return "denied"
        if (id == ProjectRequest.ROOT && query == "list") {
            return "ok/" + allowed.joinToString("\n") { "${it.id}\t-1\t0\t$id\t${it.name}" }
        }
        val folder = allowed.singleOrNull { it.id == id } ?: return "denied"
        return try {
            val result = host.folderFiles(folder, query)
            if (granted()?.any { it === folder } == true) "ok/$result" else "denied"
        } catch (e: CancellationException) { throw e } catch (_: Exception) { "unavailable" }
    }

    private class HistoryGrant(val project: String, val token: String?, val policy: Any, val created: Long)
    private fun HistoryGrant.active() = policy === startPolicy && startAccess?.enabled == true &&
        System.nanoTime() - created in 0L..900_000_000_000L

    private data class ResultTarget(val project: Boolean, val id: String, val history: Set<String> = emptySet())
    // Independent, expiring grants per viewer and project. Access is serialized by gate.
    // A native chat capability is bound to the authenticated device, policy, and one live chat.
    // It never authorizes project galleries, terminal input or a different chat.
    private val chatGrants = mutableMapOf<String, MutableMap<String, HistoryGrant>>()
    // A separate project capability is required for builds, even if a chat is open.
    private val androidGrants = mutableMapOf<String, MutableMap<String, HistoryGrant>>()
    // A catalog grants only activity and Android detection, never execution.
    private val activityGrants = mutableMapOf<String, MutableMap<String, HistoryGrant>>()
    private val historyGrants = mutableMapOf<String, MutableMap<String, HistoryGrant>>()

    // The encrypted request has room for 1 KiB, its reply for 260 KiB. For a large
    // chat fragment let only the selected host pull it during this exact exchange.
    private class ChatFragment(val channel: SecureStarts, val peer: String, val ticket: String, val value: String)
    @Volatile private var fragment: ChatFragment? = null

    override suspend fun results(source: String, scope: String, query: String): String = resultGate.withLock {
        val channel = gate.withLock { resultChannel } ?: throw SyncFailure("Connect to a server with Results support.")
        if (scope.startsWith("C:") && query.length > 960 && query.substringBefore(' ') in setOf("part", "last")) {
            require(query.length <= 241_000 && query.all { it.code in 32..126 })
            val ticket = java.util.UUID.randomUUID().toString()
            fragment = ChatFragment(channel, source, ticket, query)
            try {
                channel.request(source, "$scope fragment $ticket")
            } finally { fragment = null }
        } else if (scope.startsWith("C:") && query.substringBefore(' ') == "state") {
            var millis = 0L
            val reply = channel.request(source, "$scope $query", onRoundTrip = { millis = it })
            gate.withLock {
                if (resultChannel === channel && millis > 0) {
                    // Smooth occasional spikes without sending any extra traffic.
                    val previous = chatPing?.takeIf { it.device == source }?.millis
                    chatPing = ChatPing(source, if (previous == null) millis else (previous * 2 + millis + 1) / 3)
                    announce()
                }
            }
            reply
        } else channel.request(source, "$scope $query")
    }

    private suspend fun resultReply(viewer: String, command: String, identity: StreamIdentity): String {
        if (command.startsWith("chat-fragment ")) return gate.withLock {
            val item = fragment ?: return@withLock "denied"
            if (streamIdentity !== identity || !identity.active() || resultChannel !== item.channel ||
                viewer != item.peer || devices.none { it.id == viewer && !it.revoked } ||
                command != "chat-fragment " + item.ticket) return@withLock "denied"
            fragment = null
            "ok/" + item.value
        }
        val scope = command.substringBefore(' ')
        val project = scope.startsWith("P:")
        val id = scope.drop(2)
        if (scope == ProjectChatActivity.SCOPE && command.substringAfter(' ') in listOf("activity", "overview")) return gate.withLock {
            if (streamIdentity !== identity || !identity.active() || viewer !in identity.peers ||
                devices.none { it.id == viewer && !it.revoked }) return@withLock "denied"
            val grants = activityGrants[viewer] ?: return@withLock "denied"
            grants.values.removeAll { !it.active() }
            if (grants.isEmpty()) return@withLock "denied"
            val rows = host.projectActivity().filter { it.project in grants }
            "ok/" + rows.joinToString("\n") {
                if (command.endsWith(" activity") && it.phase == ChatPhase.FAILED)
                    it.copy(phase = ChatPhase.OPEN).encode() else it.encode()
            }
        }
        if (scope.startsWith("D:") && ProjectRequest.uuid.matches(id)) {
            val query = command.substringAfter(' ', "")
            val detection = query == "detect"
            val starts = avdPolicy
            suspend fun granted() = gate.withLock {
                if (streamIdentity !== identity || !identity.active() || viewer !in identity.peers ||
                    devices.none { it.id == viewer && !it.revoked }) null
                else (if (detection) activityGrants else androidGrants)[viewer]?.get(id)?.takeIf { it.active() }
            }
            val access = granted() ?: return "denied"
            val screens = parts.filterIsInstance<DesktopScreenSharing>().singleOrNull()
            return try {
                val value = host.android(access.project, if (detection) "info" else query) { serial, name ->
                    granted() === access && when {
                        name == null -> true
                        serial == null -> starts != null && avdPolicy === starts
                        else -> screens?.canStopEmulator(viewer, serial, name) == true
                    }
                }
                if (granted() !== access) "denied"
                else if (detection) "ok/" + if (value == "[]") "no" else "yes"
                else "ok/$value"
            } catch (e: CancellationException) { throw e } catch (_: Exception) { "unavailable" }
        }
        if (scope.startsWith("C:") && ProjectRequest.uuid.matches(id)) {
            suspend fun granted(queued: HistoryGrant? = null) = gate.withLock {
                if (streamIdentity !== identity || !identity.active() || viewer !in identity.peers ||
                    devices.none { it.id == viewer && !it.revoked }) null
                // Reopening rotates the RPC token. Only work already accepted by this live chat
                // can follow a replacement, and only until the original permission expires.
                else if (queued != null) queued.takeIf {
                    it.active() && chatGrants[viewer]?.values?.any { grant ->
                        grant.project == queued.project && grant.active()
                    } == true
                }
                else chatGrants[viewer]?.get(id)?.takeIf { it.active() }
            }
            val access = granted() ?: return "denied"
            return try {
                val query = command.substringAfter(' ')
                val payload = if (query.startsWith("fragment ")) {
                    val ticket = query.substringAfter(' ')
                    // Never wait on two simultaneous uploads in opposite directions.
                    if (!ProjectRequest.uuid.matches(ticket) || !resultGate.tryLock()) return "unavailable"
                    try {
                        val channel = gate.withLock { resultChannel.takeIf { streamIdentity === identity } } ?: return "denied"
                        val chunk = channel.request(viewer, "chat-fragment $ticket")
                        require(chunk.length <= 241_000 && chunk.substringBefore(' ') in setOf("part", "last"))
                        chunk
                    } finally { resultGate.unlock() }
                } else query
                if (granted() !== access) return "denied"
                val value = host.codex(access.project, id, payload, viewer,
                    queuedAllowed = { granted(access) === access }) { granted() === access }
                if (granted() === access) "ok/$value" else "denied"
            } catch (e: CancellationException) { throw e } catch (_: Exception) { "unavailable" }
        }
        if (scope.startsWith("F:")) return folderReply(viewer, identity, id, command.substringAfter(' '))
        if ((!project && !scope.startsWith("S:")) || !ProjectRequest.uuid.matches(id)) return "denied"
        val query = command.substringAfter(' ')
        val activity = !project && query == "activity"
        val historyCheck = !project && query.startsWith("history ") && ProjectRequest.uuid.matches(query.drop(8))
        suspend fun authorized(): ResultTarget? = gate.withLock {
            if (streamIdentity !== identity || !identity.active() || viewer !in identity.peers ||
                devices.none { it.id == viewer && !it.revoked }) return@withLock null
            val grants = historyGrants[viewer]
            if (project) {
                grants?.values?.singleOrNull { it.token == id && it.active() }?.let { ResultTarget(true, it.project) }
            } else {
                val share = shares[id] ?: return@withLock null
                if (!share.typing || viewer !in share.recipients ||
                    host.sessions.value.none { it.id == id && it.running }) return@withLock null
                if (viewer in share.viewers) {
                    if (activity) share.activityWatches[viewer] = System.nanoTime()
                    // A shared terminal alone never grants project history. A viewer who has
                    // already opened Projects → Results can use that grant in this terminal.
                    val history = if (!historyCheck && !isGalleryQuery(query)) emptySet() else buildSet {
                        if (share.creator == viewer) share.launchHistory?.takeIf { it.active() }?.let { add(it.project) }
                        grants?.values?.forEach { if (it.active()) add(it.project) }
                    }
                    ResultTarget(false, id, history)
                } else if (activity && share.activityWatches[viewer]?.let {
                    System.nanoTime() - it in 0L..86_400_000_000_000L
                } == true) ResultTarget(false, id) else null
            }
        }
        val target = authorized() ?: return "denied"
        var usedHistory: String? = null
        return try {
            val value = if (!project && query == "can-close") {
                gate.withLock { if (shares[id]?.creator == viewer) "yes" else "no" }
            } else if (historyCheck) {
                // Check only this viewer's existing grants. Never disclose a shell's working directory.
                if (query.drop(8) in target.history) "active" else "renew"
            } else if (activity) {
                val (turns, screenshots) = host.activity(target.id)
                "$turns $screenshots"
            } else if (target.history.isNotEmpty()) {
                host.terminalResults(id, query) { owner ->
                    (owner in target.history).also { granted -> if (granted) usedHistory = owner }
                }
            } else host.results(target.project, target.id, query)
            // A different tab can gain or lose its own grant during this read.
            val current = authorized() ?: return "denied"
            if (usedHistory?.let { it !in current.history } == true) return "denied"
            "ok/$value"
        } catch (e: CancellationException) { throw e } catch (_: Exception) { "unavailable" }
    }

    private var avdClient: SecureStarts? = null
    private var emulatorHosts = emptyMap<String, String>()
    @Volatile private var avdPolicy: Any? = null
    private val avdGate = Mutex()
    private val startedFrom = mutableMapOf<String, String>()
    private var starters = emptyList<RemoteStarter>()
    // Owned by this signed-in viewer, never published through StateFlow or persisted.
    private class StartPassword(val own: DeviceKeySet, val peer: DeviceKeySet, val chars: CharArray)
    private val passwords = mutableMapOf<String, StartPassword>()

    private fun forgetPasswordsIf(remove: (String, StartPassword) -> Boolean) {
        passwords.entries.removeIf { (id, password) ->
            remove(id, password).also { if (it) password.chars.fill('\u0000') }
        }
    }

    private val lastStart = mutableMapOf<String, Long>()
    /** Protocol of the current stream; 0 while there is none. */
    @Volatile private var protocol = 0
    private var relay = RelayState.OFFLINE
    private var streamRoute = ""
    private var chatPing: ChatPing? = null
    private var linked = false
    private var notice: String? = null
    private var typingNotice: String? = null
    /** Keys typed here into remote terminals, waiting to be sent at a pace the server accepts. */
    private val keysOut = Channel<Queued>(Channel.UNLIMITED)
    /** Bytes in [keysOut]. */
    private val queued = java.util.concurrent.atomic.AtomicLong()
    private val pasteRefused = Channel<Unit>(Channel.CONFLATED)
    private var devices = emptyList<PairedDevice>()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val state = MutableStateFlow(TerminalSharingStatus())
    override val status: StateFlow<TerminalSharingStatus> = state.asStateFlow()

    private fun announce() {
        state.value =
            TerminalSharingStatus(
                linked,
                relay,
                shares.mapValues { (_, share) ->
                    TerminalShare(
                        share.recipients,
                        share.viewers.size,
                        share.typing,
                        share.typists.filterValues { it.now }.keys.toSet(),
                        viewerControlsSize = share.viewers.singleOrNull()?.let(share::controlsSize) == true,
                        fitCandidate = share.fitCandidate(),
                    )
                },
                devices,
                notice,
                remote.map { item ->
                    val watching = watches[RemoteKey(item.sourceDeviceId, item.id)]
                    if (item.input && watching?.any { it.canClose } == true) item.copy(canClose = true) else item
                },
                protocol >= TERMINAL_PROTOCOL_INPUT,
                typingNotice,
                starters = starters.map { it.copy(remembered = it.password && it.deviceId in passwords) },
                emulatorHosts = emulatorHosts,
                emulatorRelay = avdClient != null,
                startedFrom = startedFrom.toMap(),
                startLocked = startAccess?.locked == true,
                startUnavailable = startUnavailable,
                filePeers = if (resultChannel == null) emptySet() else streamIdentity?.peers?.keys.orEmpty().toSet(),
                folders = folders.values.toList(),
                routeLabel = (transport as? DesktopSyncTransport)?.routeLabel.orEmpty(),
                streamRoute = streamRoute,
                chatPing = chatPing,
            )
    }

    private suspend fun change(block: () -> Unit) =
        gate.withLock {
            block()
            announce()
        }

    override suspend fun configureStarts(preferences: TerminalPreferences, password: String?, reenable: Boolean) {
        val access = startAccess ?: return
        startPolicy = null
        startGate.withLock {
            try {
                approvals.clear()
                access.configure(preferences, password, reenable)
                if (access.acceptingRequests) startPolicy = Any()
            } finally {
                gate.withLock {
                    startUnavailable = preferences.startNew && !access.acceptingRequests && !access.locked
                    starts?.reset()
                    historyGrants.clear()
                    chatGrants.clear()
                    androidGrants.clear()
                    activityGrants.clear()
                    outbound?.control(StartOffer(access.acceptingRequests, access.acceptingRequests && access.passwordRequired))
                    announce()
                }
            }
        }
    }

    override suspend fun computer(deviceId: String, password: String, command: ComputerCommand, token: String): String {
        if (command != ComputerCommand.STATUS && password.isBlank()) throw SyncFailure("Enter the Remote Start password.")
        return startRequest(deviceId, password, SessionEdit(token, null, computer = command))
    }

    private suspend fun startRequest(
        deviceId: String, entered: String, edit: SessionEdit? = null, previousOffer: SecureStarts? = null,
    ): String {
        val (channel, password) = gate.withLock {
            val target = starters.singleOrNull { it.deviceId == deviceId }
            val channel = starts
            if (channel == null || target == null) throw SyncFailure("This computer is no longer offering remote starts.")
            if (previousOffer != null && !channel.samePair(previousOffer, deviceId))
                throw SyncFailure("The connection changed. Confirm this computer again before continuing.")
            val value = if (target.password && entered.isEmpty()) passwords[deviceId]?.chars?.concatToString() else entered
            if (value == null || target.password != value.isNotEmpty()) throw SyncFailure("Check the remote start password.")
            channel to value
        }
        val offeredAt = System.nanoTime()
        val result = try {
            channel.request(deviceId, password, edit) {
                change {
                    if (starts === channel) forgetPasswordsIf { id, _ -> id == deviceId }
                }
            }
        } catch (lost: SecureStarts.UnansweredProjectOffer) {
            // No password or action has left the viewer. Only the initial offer may be retried.
            if (previousOffer != null) throw SyncFailure(
                if (lost.busy) "The computer is still busy. The project request was not sent."
                else "The computer did not answer after reconnecting. The project request was not sent."
            )
            if (status.value.relay != RelayState.ONLINE) reconnectNow()
            val elapsed = (System.nanoTime() - offeredAt) / 1_000_000L
            delay(if (lost.busy) OFFER_INTERVAL_MILLIS else (OFFER_INTERVAL_MILLIS - elapsed).coerceAtLeast(0))
            val ready = withTimeoutOrNull(15_000L) {
                status.first { state ->
                    !state.linked || state.relay == RelayState.UNSUPPORTED ||
                        (state.relay == RelayState.ONLINE && state.starters.any { it.deviceId == deviceId })
                }
            }
            if (ready?.relay != RelayState.ONLINE || !ready.linked)
                throw SyncFailure("The computer is unavailable. The project request was not sent.")
            // Re-read the live offer and password policy under the gate, including any revocation.
            return startRequest(deviceId, entered, edit, previousOffer = channel)
        }
        if (entered.isNotEmpty()) change {
            val identity = streamIdentity
            val peer = identity?.peers?.get(deviceId)
            if (starts === channel && identity != null && identity.active() && peer != null &&
                starters.any { it.deviceId == deviceId && it.password } && devices.any { it.id == deviceId && !it.revoked }) {
                forgetPasswordsIf { id, _ -> id == deviceId }
                passwords[deviceId] = StartPassword(identity.own, peer, entered.toCharArray())
            }
        }
        return result
    }

    override suspend fun projects(deviceId: String, password: String, request: ProjectRequest): ProjectPage {
        require(!request.launch)
        return ProjectPage.decode(startRequest(deviceId, password, SessionEdit(request.id, null, request)))
    }

    override suspend fun startProject(deviceId: String, password: String, request: ProjectRequest): RemoteTerminal {
        require(request.launch)
        return awaitSession(deviceId, startRequest(deviceId, password, SessionEdit(request.id, null, request)))
    }

    override suspend fun startRemote(deviceId: String, password: String): RemoteTerminal =
        awaitSession(deviceId, startRequest(deviceId, password))

    override suspend fun closeRemote(deviceId: String, sessionId: String, password: String) {
        if (!ProjectRequest.uuid.matches(sessionId) || state.value.remote.none {
                it.sourceDeviceId == deviceId && it.id == sessionId && it.canClose
            }) throw SyncFailure("You can only close a terminal started by this device.")
        if (startRequest(deviceId, password, SessionEdit(sessionId, null)) != sessionId)
            throw SyncFailure("Could not confirm terminal closure. Check the terminal list.")
    }

    private suspend fun awaitSession(deviceId: String, session: String): RemoteTerminal {
        // The relay can deliver the directory before or after the authenticated result.
        return withTimeoutOrNull(5_000) {
            fun TerminalSharingStatus.findSession() = remote.find {
                it.sourceDeviceId == deviceId && it.id == session && it.input
            }
            status.first { it.relay != RelayState.ONLINE || it.findSession() != null }.findSession()
        } ?: throw SyncFailure("The terminal started but is not available yet. Check the terminal list.")
    }

    override suspend fun allowEmulatorStarts(enabled: Boolean) {
        gate.withLock {
            avdPolicy = if (enabled && emulatorHost != null) Any() else null
            if (avdClient != null) outbound?.control(StartOffer(avdPolicy != null, emulator = true))
        }
    }

    private suspend fun avdRequest(deviceId: String, request: String): String {
        val client = gate.withLock { avdClient?.takeIf { deviceId in emulatorHosts } }
            ?: throw SyncFailure("This computer is no longer offering emulator starts.")
        val result = client.request(deviceId, request)
        if (!result.startsWith("ok/")) throw SyncFailure(
            if (request == "list") "Could not list devices. Check Android CLI and emulator sharing on the host."
            else if (request.startsWith("stop/")) "Could not stop the emulator. Check host permissions and Android CLI."
            else "Check Android CLI, emulator access and available slots on the host. Refresh before retrying."
        )
        return result.drop(3)
    }

    override suspend fun remoteAvds(deviceId: String): List<String> =
        avdRequest(deviceId, "list").lines().filter { it.isNotBlank() }.also { ids ->
            if (ids.any { !AVD_ID.matches(it) }) throw SyncFailure("Invalid emulator list.")
        }

    override suspend fun stopAvd(deviceId: String, serial: String, name: String) {
        if (!EMULATOR_SERIAL.matches(serial) || !AVD_ID.matches(name)) throw SyncFailure("Invalid emulator.")
        avdRequest(deviceId, "stop/$serial/$name")
    }

    override suspend fun startAvd(deviceId: String, id: String, headless: Boolean) {
        if (!AVD_ID.matches(id)) throw SyncFailure("Invalid emulator name.")
        avdRequest(deviceId, (if (headless) "headless/" else "start/") + id)
    }

    private suspend fun receiveAvd(channel: SecureStarts, frame: StartExchange, identity: StreamIdentity, policy: Any) {
        val host = emulatorHost ?: return
        if (!avdGate.tryLock()) return
        try {
            if (avdPolicy !== policy || gate.withLock { devices.none { it.id == frame.viewerDeviceId && !it.revoked } }) return
            channel.receive(frame) { _, request, _ ->
                val allowed = { avdPolicy === policy && identity.active() }
                if (!allowed()) return@receive "denied"
                try {
                    when {
                        request == "list" -> {
                            val ids = host.savedAvds().joinToString("\n")
                            if (allowed() && ids.length <= 1450) "ok/$ids" else "unavailable"
                        }
                        request.startsWith("stop/") -> {
                            val fields = request.split('/')
                            if (fields.size != 3 || !EMULATOR_SERIAL.matches(fields[1]) ||
                                !AVD_ID.matches(fields[2])) return@receive "denied"
                            val (_, serial, name) = fields
                            val screens = parts.filterIsInstance<DesktopScreenSharing>().singleOrNull() ?: return@receive "denied"
                            suspend fun permitted() = screens.canStopEmulator(frame.viewerDeviceId, serial, name) && allowed()
                            if (!permitted()) return@receive "denied"
                            host.stopAvd(serial, name) { permitted() }
                            "ok/stopped"
                        }
                        request.startsWith("start/") || request.startsWith("headless/") -> {
                            host.startAvd(request.substringAfter('/'), request.startsWith("headless/"), allowed)
                            "ok/ready"
                        }
                        else -> "denied"
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    "unavailable"
                }
            }
        } finally {
            avdGate.unlock()
        }
    }

    // One authenticated read, with the same recipient checks as SESSIONS. Pack active sessions
    // before chat previews so a long title cannot hide a shared terminal.
    private suspend fun projectOverview(
        id: String, allowed: suspend () -> Boolean, visible: suspend (String) -> Boolean,
    ): ProjectPage {
        suspend fun read(op: ProjectOp): ProjectPage {
            if (!allowed()) throw SyncFailure("Project access changed.")
            return host.projects(ProjectRequest(op, id), remote = true, allowed = allowed)
        }
        val git = read(ProjectOp.GIT_STATUS).rows.single()
        val chats = try {
            read(ProjectOp.CHATS)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null // A missing Codex CLI must not prevent opening a terminal or reviewing Git.
        }
        val rows = mutableListOf(git)
        for (session in read(ProjectOp.SESSIONS).rows) {
            if (visible(session.id)) rows += session.copy(name = if (session.detail == "shell") "Shell" else "Codex")
        }
        rows += ProjectRow(ProjectRequest.ROOT, "CHATS", if (chats == null) "unavailable" else "available")
        if (chats == null) return ProjectPage(rows)
        var count = 0
        for (chat in chats.rows.take(3)) {
            if (ProjectPage(rows + chat).encode().encodeToByteArray().size > 1480) break
            rows += chat
            count++
        }
        return ProjectPage(rows, chats.more || count < chats.rows.size)
    }

    private suspend fun receiveStart(channel: SecureStarts, frame: StartExchange, identity: StreamIdentity, connection: ServerConnection) {
        val access = startAccess ?: return
        startGate.withLock {
            val policy = startPolicy ?: return
            if (!access.acceptingRequests) return
            if (gate.withLock { devices.none { it.id == frame.viewerDeviceId && !it.revoked } }) return
            channel.receiveTerminal(frame) { viewer, password, created, edit ->
                val at = System.nanoTime()
                val previous = lastStart[viewer]
                if (previous != null && at - previous < 5_000_000_000L) return@receiveTerminal "busy"
                lastStart[viewer] = at
                try {
                    fun current() = startPolicy === policy && System.nanoTime() - created in 0L..SecureStarts.START_WINDOW_NANOS
                    if (!access.verify(password)) {
                        when {
                            access.locked -> "start_locked"
                            access.waitingForStore -> {
                                // Expire old grants and pending computer commands without
                                // withdrawing the password-protected offer from Projects.
                                approvals.clear()
                                if (startPolicy === policy) startPolicy = Any()
                                "start_unavailable"
                            }
                            else -> "not_allowed"
                        }
                    } else if (edit == null) startHere(viewer, identity, ::current)
                    else if (edit.computer != null) {
                        val command = edit.computer
                        val grant = approvals.remove(viewer)
                        val permitted = command == ComputerCommand.STATUS || (grant != null &&
                            grant.identity === identity && at - grant.at in 0..60_000_000_000L &&
                            grant.report.token == edit.id && command in grant.report.actions)
                        if (!permitted || !access.passwordRequired || !gate.withLock {
                                current() && identity.active() && streamIdentity === identity &&
                                    viewer in identity.peers && devices.any { it.id == viewer && !it.revoked }
                            }) return@receiveTerminal "computer_unavailable"
                        val result = hostControl?.invoke(connection, command) ?: return@receiveTerminal "computer_unavailable"
                        if (command == ComputerCommand.STATUS) {
                            val wire = "${java.util.UUID.randomUUID()}|$result"
                            val report = ComputerReport.parse(wire) ?: return@receiveTerminal "computer_unavailable"
                            approvals[viewer] = Approval(identity, at, report)
                            "computer/$wire"
                        } else "computer/scheduled"
                    }
                    else if (edit.project != null) {
                        val project = edit.project
                        suspend fun visible(session: String) = gate.withLock {
                            shares[session]?.recipients?.contains(viewer) == true &&
                                host.sessions.value.any { it.id == session && it.running }
                        }
                        suspend fun permitted() = current() && identity.active() && viewer in identity.peers &&
                            gate.withLock { streamIdentity === identity && devices.any { it.id == viewer && !it.revoked } } &&
                            (project.op != ProjectOp.GIT_SESSION || visible(project.argument.substringBefore(':')))
                        if (!permitted()) "not_allowed"
                        else if (project.launch) startHere(viewer, identity, ::current, project)
                        else {
                            val result = when (project.op) {
                                ProjectOp.CODEX -> {
                                    val chat = host.projects(project, remote = true, allowed = ::permitted).rows.single()
                                    if (!permitted()) return@receiveTerminal "not_allowed"
                                    val token = java.util.UUID.randomUUID().toString()
                                    gate.withLock {
                                        val grants = chatGrants.getOrPut(viewer) { linkedMapOf() }
                                        grants.values.removeAll { !it.active() || it.project == chat.id }
                                        if (grants.size >= TERMINAL_SESSION_LIMIT) grants.remove(grants.keys.first())
                                        grants[token] = HistoryGrant(chat.id, token, policy, System.nanoTime())
                                    }
                                    ProjectPage(listOf(ProjectRow(token, chat.name, "")))
                                }
                                ProjectOp.ANDROID -> {
                                    val modules = host.android(project.id, "info") { _, _ -> permitted() }
                                    if (modules == "[]" || !permitted()) return@receiveTerminal "project_error"
                                    val token = java.util.UUID.randomUUID().toString()
                                    gate.withLock {
                                        val grants = androidGrants.getOrPut(viewer) { linkedMapOf() }
                                        grants.values.removeAll { !it.active() || it.project == project.id }
                                        if (grants.size >= TERMINAL_SESSION_LIMIT) grants.remove(grants.keys.first())
                                        grants[token] = HistoryGrant(project.id, token, policy, System.nanoTime())
                                    }
                                    ProjectPage(listOf(ProjectRow(token, "Android", "")))
                                }
                                ProjectOp.RESULTS -> {
                                    val token = java.util.UUID.randomUUID().toString()
                                    gate.withLock {
                                        val grants = historyGrants.getOrPut(viewer) { mutableMapOf() }
                                        grants.values.removeAll { !it.active() }
                                        grants[project.id] = HistoryGrant(project.id, token, policy, System.nanoTime())
                                    }
                                    ProjectPage(listOf(ProjectRow(token, "Results", "")))
                                }
                                ProjectOp.OVERVIEW -> projectOverview(project.id, ::permitted, ::visible)
                                ProjectOp.SESSIONS -> {
                                    val page = host.projects(project, remote = true) { permitted() }
                                    page.copy(rows = page.rows.filter { visible(it.id) })
                                }
                                ProjectOp.LIST, ProjectOp.IMPORT, ProjectOp.CREATE -> {
                                    val page = host.projects(project, remote = true) { permitted() }
                                    if (!permitted()) return@receiveTerminal "not_allowed"
                                    gate.withLock {
                                        val grants = activityGrants.getOrPut(viewer) { mutableMapOf() }
                                        if (project.op == ProjectOp.LIST && project.offset == 0) grants.clear()
                                        grants.values.removeAll { !it.active() }
                                        for (row in page.rows) {
                                            grants[row.id] = HistoryGrant(row.id, null, policy, System.nanoTime())
                                        }
                                    }
                                    page
                                }
                                else -> host.projects(project, remote = true) { permitted() }
                            }
                            if (permitted()) "page/" + result.encode() else "not_allowed"
                        }
                    }
                    else gate.withLock editLock@{
                        val share = shares[edit.id]
                        if (!current() || !identity.active() || streamIdentity !== identity || viewer !in identity.peers ||
                            devices.none { it.id == viewer && !it.revoked } || share == null || !share.typing ||
                            (edit.title == null && share.creator != viewer) ||
                            viewer !in share.recipients || viewer !in share.viewers ||
                            host.sessions.value.none { it.id == edit.id && it.running }
                        ) return@editLock "not_allowed"
                        currentCoroutineContext().ensureActive()
                        if (edit.title == null) host.close(edit.id) else host.rename(edit.id, edit.title)
                        "ok/${edit.id}"
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    if (edit?.project != null) "project_error" else "busy"
                }
            }
            if (!access.acceptingRequests) {
                startPolicy = null
                channel.reset()
                change {
                    startUnavailable = !access.locked
                    outbound?.control(StartOffer(false))
                }
            }
        }
    }

    /** The requester supplies neither a command nor a directory. Only that device gets the share. */
    private suspend fun startHere(viewer: String, identity: StreamIdentity, current: () -> Boolean, project: ProjectRequest? = null): String {
        currentCoroutineContext().ensureActive()
        if (host.sessions.value.size >= TERMINAL_SESSION_LIMIT) return "limit"
        if (!current() || !identity.active() || viewer !in identity.peers || startAccess?.enabled != true) return "not_allowed"
        val name = sync.pairedDevices().find { it.id == viewer && !it.revoked }?.name ?: return "not_allowed"
        // Finish bookkeeping even if the socket closes while the process is being created.
        val job = currentCoroutineContext().job
        return withContext(NonCancellable) {
            if (!current() || !job.isActive || !identity.active()) return@withContext "not_allowed"
            val launched = project?.let {
                host.startProject(it) { current() && job.isActive && identity.active() }
            }
            val id = launched?.id ?: host.start()
            val history = project?.let { request ->
                startPolicy?.let { policy -> HistoryGrant(request.id, null, policy, System.nanoTime()) }
            }
            if (launched?.reused == true) return@withContext gate.withLock {
                val share = shares[id]
                if (current() && identity.active() && job.isActive && streamIdentity === identity &&
                    share != null && share.typing && viewer in share.recipients &&
                    devices.any { it.id == viewer && !it.revoked }) {
                    if (share.creator == viewer) share.launchHistory = history
                    "ok/$id"
                } else "project_active"
            }
            var published = false
            try {
                gate.withLock {
                    val session = host.sessions.value.find { it.id == id && it.running } ?: return@withLock "busy"
                    if (!current() || !job.isActive || !identity.active() || streamIdentity !== identity) return@withLock "not_allowed"
                    if (devices.none { it.id == viewer && !it.revoked }) return@withLock "not_allowed"
                    val at = now()
                    audit?.record(TerminalAuditEntry(TerminalAuditKind.STARTED_REMOTELY, at, at, session.label, viewer, name))
                    if (!current() || !job.isActive || !identity.active()) return@withLock "not_allowed"
                    val share = Share(listOf(viewer), false, creator = viewer)
                    share.launchHistory = history
                    share.typing = true
                    startedFrom[id] = name
                    shares[id] = share
                    publish(session, share)
                    published = true
                    announce()
                    "ok/$id"
                }
            } finally {
                if (!published) host.close(id)
            }
        }
    }

    override fun reconnectNow() {
        wake.trySend(Unit)
    }

    /** A wait between attempts that [reconnectNow] cuts short. */
    private suspend fun pause(millis: Long) {
        withTimeoutOrNull(millis) { wake.receive() }
    }

    private suspend fun refreshDevices() {
        val now = sync.pairedDevices()
        gate.withLock {
            if (state.value.routeLabel != (transport as? DesktopSyncTransport)?.routeLabel.orEmpty()) announce()
            if (now != devices) {
                devices = now
                // A share with all devices follows the list: a device paired later is included,
                // a revoked one left out. A share with chosen devices loses a revoked one and ends
                // when none is left; kept, it would make the server refuse every later change of
                // the share, typing included. The list holds active devices only. An empty list
                // may not be loaded yet, so then the shares stay: the server refuses a change that
                // names a revoked device and withdraws that share by itself.
                val active = now.filterNot { it.revoked }.map { it.id }
                folders.entries.removeAll { it.value.viewer !in active }
                historyGrants.keys.retainAll(active.toSet())
                chatGrants.keys.retainAll(active.toSet())
                androidGrants.keys.retainAll(active.toSet())
                activityGrants.keys.retainAll(active.toSet())
                forgetPasswordsIf { id, _ -> id !in active }
                val running = host.sessions.value.associateBy { it.id }
                if (active.isNotEmpty()) shares.entries.toList().forEach { (id, share) ->
                    val kept = if (share.all) active else share.recipients.filter { it in active }
                    if (kept == share.recipients) return@forEach
                    if (kept.isEmpty()) {
                        endViewers(id, share)
                        endTyping(id, share)
                        shares.remove(id)
                        share.pump?.cancel()
                        outbound?.control(Unpublish(id))
                        return@forEach
                    }
                    share.activityWatches.keys.retainAll(kept.toSet())
                    share.recipients = kept
                    share.viewers.filter { it !in kept }.forEach { leave(id, share, it) }
                    share.typists.keys.filter { it !in kept }.forEach { endTypist(id, share, it) }
                    running[id]?.let { publish(it, share) }
                }
                announce()
            }
        }
    }

    override suspend fun shareWithAll(id: String) {
        if (state.value.linked) refreshDevices()
        start(id, state.value.devices.filterNot { it.revoked }.map { it.id }, all = true)
    }

    override suspend fun share(id: String, recipientDeviceIds: List<String>) =
        start(id, recipientDeviceIds, all = false)

    private suspend fun start(id: String, recipientDeviceIds: List<String>, all: Boolean) {
        val session = host.sessions.value.find { it.id == id && it.running }
        val linked = state.value.linked
        if (!linked) throw SyncFailure("Pair this workspace with a server to share a terminal.")
        if (session == null) throw SyncFailure("This terminal is no longer running.")
        if (recipientDeviceIds.isEmpty()) throw SyncFailure("Pair another device first.")
        gate.withLock {
            shares.remove(id)?.let {
                endViewers(id, it)
                endTyping(id, it)
                it.pump?.cancel()
            }
            val share = Share(recipientDeviceIds.distinct(), all)
            shares[id] = share
            notice = null
            publish(session, share)
            announce()
        }
    }

    override suspend fun stopSharing(id: String): Unit =
        gate.withLock {
            val share = shares[id] ?: return
            endViewers(id, share)
            endTyping(id, share)
            shares.remove(id)
            share.pump?.cancel()
            outbound?.control(Unpublish(id))
            announce()
        }

    /** Never guess the destination from the most recent tab or from a supplied device name. */
    suspend fun fileRecipient(id: String): String? = gate.withLock {
        val share = shares[id] ?: return@withLock null
        val peer = share.recipients.singleOrNull() ?: return@withLock null
        val identity = streamIdentity ?: return@withLock null
        peer.takeIf {
            share.typing && share.viewers.singleOrNull() == peer && peer in share.typists &&
                identity.active() && peer in identity.peers
        }
    }

    override suspend fun allowTyping(id: String, allowed: Boolean): Unit =
        gate.withLock {
            val share = shares[id] ?: throw SyncFailure("This terminal is not shared.")
            val identity = streamIdentity
            if (allowed && (identity == null || !identity.active() || share.recipients.none { it in identity.peers }))
                throw SyncFailure("Connect a confirmed device before allowing typing.")
            if (share.typing == allowed) return
            if (allowed) {
                share.typing = true
                val at = now()
                log(TerminalAuditEntry(TerminalAuditKind.ALLOWED, at, at, title(id, share)))
            } else endTyping(id, share)
            host.sessions.value.find { it.id == id && it.running }?.let { publish(it, share) }
            announce()
        }

    override suspend fun fitToViewer(id: String, viewer: String, enabled: Boolean): Unit = gate.withLock {
        val share = shares[id] ?: throw SyncFailure("This terminal is no longer shared.")
        if (enabled) {
            val identity = streamIdentity
            val session = host.sessions.value.singleOrNull { it.id == id && it.running }
            if (session == null || viewer != share.fitCandidate() || identity == null || !identity.active() ||
                viewer !in identity.peers || devices.none { it.id == viewer && !it.revoked })
                throw SyncFailure("Connect one verified viewer with typing allowed.")
            if (share.fitViewer == viewer) return@withLock
            share.originalSize = session.cols to session.rows
            share.fitViewer = viewer
            share.lastResize = null
            // The viewer may already have sent its first size before the host opted in.
            share.refresh.trySend(Unit)
        } else if (share.fitViewer == viewer) restoreHostSize(id, share)
        announce()
    }

    private fun restoreHostSize(id: String, share: Share) {
        val original = share.originalSize ?: return
        share.originalSize = null
        share.fitViewer = null
        share.lastResize = null
        if (host.sessions.value.any { it.id == id && it.running })
            host.io(id)?.resize(original.first, original.second)
    }

    override fun view(remote: RemoteTerminal): TerminalIo =
        object : TerminalIo {
            private val key = RemoteKey(remote.sourceDeviceId, remote.id)
            /** Collectors of [output]; typing is sent only while someone watches. */
            private val watching = java.util.concurrent.atomic.AtomicInteger()
            @Volatile private var viewport: SecureRelay.Size? = null

            private fun requestSize() {
                val size = viewport ?: return
                val line = outbound ?: return
                if (watching.get() == 0) return
                val listed = state.value.remote.find { it.sourceDeviceId == key.sourceDeviceId && it.id == key.sessionId }
                if (listed?.input != true || (size.cols == listed.cols && size.rows == listed.rows)) return
                val epoch = line.secure.inputEpoch(key.sourceDeviceId, key.sessionId) ?: return
                line.control.trySend(Queued(Input(key.sourceDeviceId, key.sessionId, ""), epoch, size))
            }

            override val output: Flow<ByteArray> = flow {
                val watch = Watch()
                val scope = CoroutineScope(currentCoroutineContext())
                var checking: Job? = null
                suspend fun attach() =
                    gate.withLock {
                        outbound?.offer(Attach(key.sourceDeviceId, key.sessionId))
                        Unit
                    }
                gate.withLock { watches.getOrPut(key) { mutableSetOf() } += watch }
                watching.incrementAndGet()
                try {
                    attach()
                    // Offset of the next expected byte; negative while waiting for a snapshot.
                    var expected = -1L
                    for (frame in watch.frames) {
                        if (watch.lost) {
                            watch.lost = false
                            expected = -1
                            attach()
                            continue
                        }
                        when (frame) {
                            is Snapshot -> {
                                val data = Base64.getDecoder().decode(frame.data)
                                emit(RESET + data)
                                // Layout may have finished before the viewer handshake or reconnect.
                                requestSize()
                                // Ask the owner over the existing authenticated live-session channel.
                                // Do not block output or infer ownership from a reused chat.
                                if (checking?.isActive != true && !watch.canClose &&
                                    state.value.remote.any { it.sourceDeviceId == key.sourceDeviceId && it.id == key.sessionId && it.input }) {
                                    checking = scope.launch {
                                        val permitted = try {
                                            results(key.sourceDeviceId, "S:${key.sessionId}", "can-close") == "yes"
                                        } catch (e: CancellationException) { throw e } catch (_: Exception) { false }
                                        if (permitted) gate.withLock {
                                            if (watches[key]?.contains(watch) == true) {
                                                watch.canClose = true
                                                announce()
                                            }
                                        }
                                    }
                                }
                                expected = frame.seq + data.size
                            }
                            is Output -> {
                                if (expected < 0) continue
                                val data = Base64.getDecoder().decode(frame.data)
                                val skip = expected - frame.seq
                                if (skip < 0) {
                                    // Bytes are missing: start again from a fresh snapshot.
                                    expected = -1
                                    attach()
                                } else if (skip < data.size) {
                                    emit(data.copyOfRange(skip.toInt(), data.size))
                                    expected = frame.seq + data.size
                                }
                            }
                            is Resync -> {
                                expected = -1
                                attach()
                            }
                            is Closed -> {
                                expected = -1
                                emit(ENDED)
                            }
                            else -> Unit
                        }
                    }
                } finally {
                    checking?.cancel()
                    watching.decrementAndGet()
                    withContext(NonCancellable) {
                        gate.withLock {
                            watches[key]?.let {
                                it -= watch
                                if (watch.canClose) announce()
                                if (it.isEmpty()) {
                                    watches -= key
                                    outbound?.offer(Detach(key.sourceDeviceId, key.sessionId))
                                }
                            }
                        }
                    }
                }
            }

            override fun screenThenOutput(maxBytes: Int): Flow<ByteArray> = output

            override fun input(bytes: ByteArray) {
                val line = outbound
                if (bytes.isEmpty() || line == null || watching.get() == 0) return
                if (protocol < TERMINAL_PROTOCOL_INPUT) return
                val listed = state.value.remote.find { it.sourceDeviceId == key.sourceDeviceId && it.id == key.sessionId }
                if (listed?.input != true) return
                val epoch = line.secure.inputEpoch(key.sourceDeviceId, key.sessionId) ?: return
                // A paste is sent whole or not at all: a part of a script must not run.
                if (queued.addAndGet(bytes.size.toLong()) > PASTE_MAX_BYTES) {
                    queued.addAndGet(-bytes.size.toLong())
                    pasteRefused.trySend(Unit)
                    return
                }
                var offset = 0
                while (offset < bytes.size) {
                    val count = minOf(TERMINAL_INPUT_MAX_BYTES, bytes.size - offset)
                    val data = Base64.getEncoder().encodeToString(bytes.copyOfRange(offset, offset + count))
                    keysOut.trySend(Queued(Input(key.sourceDeviceId, key.sessionId, data), epoch))
                    offset += count
                }
            }

            override fun resize(cols: Int, rows: Int) {
                if (cols <= 0 || rows <= 0) return
                viewport = SecureRelay.Size(cols.coerceAtMost(TERMINAL_MAX_COLUMNS), rows.coerceAtMost(TERMINAL_MAX_ROWS))
                requestSize()
            }
        }

    private fun publish(session: TerminalSession, share: Share) {
        share.published = session
        outbound?.control(
            Publish(session.id, session.label, session.cols, session.rows, share.recipients, share.typing)
        )
    }

    override suspend fun run() {
        try {
            sync.terminalAccess.collectLatest { access ->
                change { forgetPasswordsIf { _, _ -> true } }
                if (access == null) {
                    change {
                        linked = false
                        relay = RelayState.OFFLINE
                        devices = emptyList()
                        remote = emptyList()
                    }
                    return@collectLatest
                }
                change { linked = true }
                coroutineScope {
                    // The device list is local data; reading it again notices a device paired later.
                    launch {
                        while (true) {
                            refreshDevices()
                            delay(DEVICES_MILLIS)
                        }
                    }
                    connect(access.first, access.second)
                }
            }
        } finally {
            withContext(NonCancellable) {
                change {
                    forgetPasswordsIf { _, _ -> true }
                    relay = RelayState.OFFLINE
                }
            }
        }
    }

    private suspend fun connect(account: LinkedAccount, token: String) {
        var attempt = 0
        val wanted = TERMINAL_PROTOCOL_SECURE
        while (true) {
            wake.tryReceive()
            change { relay = RelayState.CONNECTING }
            try {
                transport.terminalStream(account.connection, token, wanted) { stream ->
                    serve(stream, account)
                    attempt = 0
                }
            } catch (_: CancellationException) {
                // A cancelled socket or request can leave the workspace alive. Retry only
                // in that case. Logout, credential changes and shutdown cancel this job.
                currentCoroutineContext().ensureActive()
            } catch (failure: TransportFailure) {
                if (failure.status == 404) {
                    change {
                        relay = RelayState.UNSUPPORTED
                        notice = "This server does not support terminal sharing. Update it."
                    }
                    pause(60_000)
                    continue
                }
                // A refused credential is not retried; a new one restarts this block.
                if (failure.status == 401) {
                    change { relay = RelayState.OFFLINE }
                    awaitCancellation()
                }
            } catch (_: Exception) {
                // Network trouble: retry below.
            }
            change { relay = RelayState.OFFLINE }
            pause(retryMillis(attempt++))
        }
    }

    private suspend fun serve(stream: TerminalStream, account: LinkedAccount) {
        val wanted = TERMINAL_PROTOCOL_SECURE
        val self = account.deviceId
        val hello = withTimeoutOrNull(TERMINAL_TIMEOUT_SECONDS * 1000L) {
            stream.incoming.receiveCatching().getOrNull()
        }
        if (hello is Failure && hello.code == "unsupported_protocol" || hello is Hello && hello.protocol != wanted)
            throw TransportFailure(404, "terminals_unsupported")
        if (hello !is Hello) throw java.io.IOException("Terminal stream refused")
        val identity = checkNotNull(sync.streamIdentity(account, refresh = true))
        val secure = SecureRelay(account, identity)
        suspend fun send(frame: Queued) {
            for (wire in secure.outgoing(frame)) stream.send(wire)
        }
        // Bounded: if the socket cannot keep up, output frames are dropped and the viewer, seeing
        // a gap, asks for a fresh snapshot. Local terminals are never slowed by the network.
        val frames = Channel<Queued>(OUTBOUND_FRAMES)
        val line = Line(frames, secure)
        val startChannel = SecureStarts(account, identity, send = line::control)
        val results = if (hello.results) SecureStarts(account, identity, results = true) {
            line.control(it.copy(kind = "files_" + it.kind))
        } else null
        val fileRequests = Channel<StartExchange>(8)
        val avds = if (hello.emulatorStarts) SecureStarts(account, identity, true, send = line::control) else null
        var lastPolicy: Any? = null
        var avdServer: SecureStarts? = null
        try {
            coroutineScope {
                gate.withLock {
                    forgetPasswordsIf { id, saved ->
                        !identity.own.sameKeys(saved.own) || identity.peers[id]?.sameKeys(saved.peer) != true
                    }
                    streamIdentity = identity
                    protocol = wanted
                    outbound = line
                    starts = startChannel
                    resultChannel = results
                    streamRoute = stream.routeName
                    avdClient = avds
                    if (avds != null && avdPolicy != null) line.control(StartOffer(true, emulator = true))
                    if (startAccess?.acceptingRequests == true) line.control(StartOffer(true, startAccess.passwordRequired))
                    val running = host.sessions.value.associateBy { it.id }
                    shares.forEach { (id, share) -> running[id]?.let { publish(it, share) } }
                    if (notice?.startsWith("This server") == true) notice = null
                    relay = RelayState.ONLINE
                    fresh = emptySet()
                    stale = remote.map { RemoteKey(it.sourceDeviceId, it.id) }.toSet()
                    announce()
                    // listed() reattaches once each source is available on this connection.
                }
                launch {
                    while (true) {
                        val control = line.control.tryReceive().getOrNull()
                        if (control != null) {
                            send(control)
                            continue
                        }
                        val text = frames.tryReceive().getOrNull()
                        if (text != null) {
                            send(text)
                            line.waiting.decrementAndGet()
                            continue
                        }
                        // Nothing waits: whichever comes first, text before video.
                        select<Unit> {
                            line.control.onReceive { send(it) }
                            frames.onReceive {
                                send(it)
                                line.waiting.decrementAndGet()
                            }
                            line.binary.onReceive { bytes -> secure.encryptVideo(bytes)?.let { stream.sendBinary(it) } }
                        }
                    }
                }
                // Keys typed here into remote terminals, below the server's rate so none is refused.
                launch {
                    for (frame in keysOut) {
                        val size = terminalPayloadBytes((frame.frame as Input).data)
                        line.send(frame)
                        queued.addAndGet(-size.toLong())
                        if (state.value.typingNotice != null) change { typingNotice = null }
                        delay(size * 1000L / PACE_BYTES_PER_SECOND)
                    }
                }
                launch {
                    for (refused in pasteRefused)
                        change { typingNotice = "That paste is over 256 KB, so none of it was typed." }
                }
                // Size, title and ended shells are passed on when they happen.
                launch { host.sessions.collect { follow(it) } }
                launch {
                    for (wire in stream.binary) {
                        val bytes = secure.decryptVideo(wire) ?: continue
                        for (part in parts)
                            try {
                                part.receivedBinary(bytes)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                // A fault in another feature must not end the stream.
                            }
                    }
                }
                // The other features on this stream; each ends with it.
                val agreed = wanted
                parts.forEach { part ->
                    launch {
                        // A fault in another feature must not end the stream terminals depend on.
                        try {
                            part.serve(agreed, line)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            // That feature is out for this stream; the next stream serves it again.
                        }
                    }
                }
                // Sources may reconnect a little later than this device; then the list settles.
                launch {
                    delay(graceMillis)
                    change {
                        stale = emptySet()
                        remote = remote.filter { RemoteKey(it.sourceDeviceId, it.id) in fresh }
                    }
                }
                launch {
                    while (true) {
                        delay(DEVICES_MILLIS)
                        val current = checkNotNull(sync.streamIdentity(account, refresh = true))
                        check(identity.active() && identity.own.sameKeys(current.own) && identity.peers.keys == current.peers.keys &&
                            identity.peers.all { (id, keys) -> keys.sameKeys(current.peers.getValue(id)) })
                    }
                }
                if (results != null) launch {
                    for (request in fileRequests) results.receive(request) { viewer, command, _ ->
                        resultReply(viewer, command, identity)
                    }
                }
                for (wire in stream.incoming) {
                    if (wire is StartExchange && wire.kind.startsWith("files_")) {
                        val record = wire.copy(kind = wire.kind.removePrefix("files_"))
                        if (record.kind == "answer" || record.kind == "result") results?.reply(record)
                        else if (results != null && !record.emulator) fileRequests.trySend(record)
                        continue
                    }
                    if (wire is Failure && wire.code == "files_unavailable") {
                        results?.interrupted()
                        continue
                    }
                    // A refused event creates a counter gap. Never resume mid-paste.
                    if (wire is Failure && wire.code == "input_refused") throw java.io.IOException("Input interrupted")
                    if (wire is StartExchange && wire.emulator) {
                        if (avds == null) continue
                        if (wire.kind == "answer" || wire.kind == "result") avds.reply(wire)
                        else {
                            val policy = avdPolicy ?: continue
                            if (lastPolicy !== policy) {
                                lastPolicy = policy
                                avdServer = SecureStarts(account, identity, true, send = line::control)
                            }
                            val channel = checkNotNull(avdServer)
                            launch(start = CoroutineStart.UNDISPATCHED) { receiveAvd(channel, wire, identity, policy) }
                        }
                        continue
                    }
                    if (wire is Failure && wire.code in setOf("avd_busy", "avd_unavailable")) avds?.interrupted()
                    if (wire is StartExchange) {
                        if (wire.kind == "answer" || wire.kind == "result") startChannel.reply(wire)
                        else receiveStart(startChannel, wire, identity, account.connection)
                        continue
                    }
                    if (wire is Failure && wire.code in setOf("start_busy", "start_unavailable"))
                        startChannel.interrupted(busy = wire.code == "start_busy")
                    if (wire is Input) {
                        val size = secure.incomingResize(wire)
                        if (size != null) {
                            resize(wire, size)
                            continue
                        }
                    }
                    val frame = secure.incoming(wire, line::control) ?: continue
                    when (frame) {
                        is ViewerAttached -> attached(this, frame)
                        is ViewerDetached ->
                            gate.withLock {
                                val share = shares[frame.sessionId] ?: return@withLock
                                leave(frame.sessionId, share, frame.viewerDeviceId)
                                endTypist(frame.sessionId, share, frame.viewerDeviceId)
                                if (share.viewers.isEmpty()) stopPump(share)
                                announce()
                            }
                        is Failure ->
                            change {
                                notice =
                                    when (frame.code) {
                                        "forbidden" ->
                                            "A device this terminal was shared with is no longer available. Share it again."
                                        "limit_exceeded" ->
                                            "The server's terminal sharing limit was reached."
                                        else -> notice
                                    }
                            }
                        is Input -> typed(this, frame, self)
                        is Directory -> listed(frame)
                        is Snapshot -> watching(frame.sourceDeviceId, frame.sessionId, frame)
                        is Output -> watching(frame.sourceDeviceId, frame.sessionId, frame)
                        is Resync -> watching(frame.sourceDeviceId, frame.sessionId, frame)
                        is Closed -> watching(frame.sourceDeviceId, frame.sessionId, frame)
                        is Resized ->
                            change {
                                remote =
                                    remote.map {
                                        if (it.sourceDeviceId == frame.sourceDeviceId && it.id == frame.sessionId)
                                            it.copy(cols = frame.cols, rows = frame.rows)
                                        else it
                                    }
                            }
                        else -> Unit
                    }
                    // After terminal sharing, so the other features see the same order of frames.
                    for (part in parts)
                        try {
                            part.received(frame)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            // See above: the stream goes on.
                        }
                }
                // The server closed the stream: stop the writer, the watcher and every pump.
                coroutineContext.cancelChildren()
            }
        } finally {
            withContext(NonCancellable) {
                gate.withLock {
                    startChannel.interrupted()
                    avds?.interrupted()
                    avdClient = null
                    emulatorHosts = emptyMap()
                    starters = emptyList()
                    starts = null
                    resultChannel = null
                    chatPing = null
                    streamRoute = ""
                    historyGrants.clear()
                    chatGrants.clear()
                    androidGrants.clear()
                    activityGrants.clear()
                    folders.clear()
                    results?.interrupted()
                    fileRequests.close()
                    outbound = null
                    streamIdentity = null
                    protocol = 0
                    // The listed sessions stay: a watched terminal must not vanish on a lost
                    // connection. The next connection replaces them (see the grace job above).
                    fresh = emptySet()
                    shares.forEach { (id, share) ->
                        endViewers(id, share)
                        endTyping(id, share)
                        stopPump(share)
                    }
                    announce()
                }
            }
            frames.close()
            line.control.close()
            line.binary.close()
            // Keys not sent on this connection are not sent on the next one.
            while (keysOut.tryReceive().isSuccess) Unit
            queued.set(0)
        }
    }

    private suspend fun resize(frame: Input, size: SecureRelay.Size) = gate.withLock {
        val share = shares[frame.sessionId] ?: return@withLock
        val viewer = frame.viewerDeviceId
        if (!share.controlsSize(viewer) || devices.none { it.id == viewer && !it.revoked } ||
            host.sessions.value.none { it.id == frame.sessionId && it.running }
        ) return@withLock
        val now = System.nanoTime()
        if (share.lastResize?.let { now - it < 200_000_000L } == true) return@withLock
        share.lastResize = now
        host.io(frame.sessionId)?.resize(size.cols, size.rows)
    }

    /**
     * Writes typed bytes to the local session, exactly like local keys, only if this share allows
     * typing and the typing device is a recipient watching now. Anything else is dropped silently.
     */
    private suspend fun typed(scope: CoroutineScope, frame: Input, self: String) =
        gate.withLock {
            val share = shares[frame.sessionId] ?: return@withLock
            val viewer = frame.viewerDeviceId
            if (!share.typing || frame.sourceDeviceId != self || viewer !in share.recipients || viewer !in share.viewers)
                return@withLock
            val bytes = runCatching { Base64.getDecoder().decode(frame.data) }.getOrNull() ?: return@withLock
            if (bytes.size !in 1..TERMINAL_INPUT_MAX_BYTES) return@withLock
            val io = host.io(frame.sessionId) ?: return@withLock
            val keys =
                share.keys
                    ?: Keys().also { keys ->
                        share.keys = keys
                        keys.job =
                            scope.launch(Dispatchers.IO) {
                                for (piece in keys.queue) if (keys.open) io.input(piece) else break
                            }
                    }
            // Full only while the program does not read its input; then the keys are dropped.
            if (!keys.queue.trySend(bytes).isSuccess) return@withLock
            val typing = share.typists.getOrPut(viewer) { Typing(now()) }
            typing.bytes += bytes.size
            typing.last = now()
            if (!typing.now) {
                typing.now = true
                announce()
                scope.launch { quiet(share, viewer, typing) }
            }
        }

    /** Clears "typing just now" once the device has been quiet for a while. */
    private suspend fun quiet(share: Share, viewer: String, typing: Typing) {
        while (true) {
            delay(TYPING_NOW_MILLIS / 5)
            gate.withLock {
                if (share.typists[viewer] !== typing) return
                if (now() - typing.last >= TYPING_NOW_MILLIS) {
                    typing.now = false
                    announce()
                    return
                }
            }
        }
    }

    /** The user's name for the session or its number, never the title the shell sets. */
    private fun title(id: String, share: Share): String =
        share.published?.label ?: host.sessions.value.find { it.id == id }?.label.orEmpty()

    /** Called with the gate held. The log is a record, not a gate: a failed write never stops sharing. */
    private suspend fun log(entry: TerminalAuditEntry) {
        val audit = audit ?: return
        try {
            audit.record(entry)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Nothing to do: the local database is unavailable.
        }
    }

    /** Ends one device's typing period and logs it. Called with the gate held. */
    private suspend fun endTypist(id: String, share: Share, viewer: String) {
        val typing = share.typists.remove(viewer) ?: return
        val name = devices.find { it.id == viewer }?.name
        log(TerminalAuditEntry(TerminalAuditKind.TYPING, typing.since, now(), title(id, share), viewer, name, typing.bytes))
    }

    /** Turns typing off, ending every open period first. Called with the gate held. */
    private suspend fun endTyping(id: String, share: Share) {
        if (!share.typing) return
        restoreHostSize(id, share)
        share.keys?.stop()
        share.keys = null
        share.typists.keys.toList().forEach { endTypist(id, share, it) }
        share.activityWatches.clear()
        share.launchHistory = null
        share.typing = false
        val at = now()
        log(TerminalAuditEntry(TerminalAuditKind.STOPPED, at, at, title(id, share)))
    }

    private suspend fun watching(source: String, session: String, frame: TerminalFrame) =
        gate.withLock {
            val active = watches[RemoteKey(source, session)] ?: return@withLock
            // The reconnect snapshot is authoritative even when no Resized event was received.
            if (frame is Snapshot && remote.any { it.sourceDeviceId == source && it.id == session &&
                    (it.cols != frame.cols || it.rows != frame.rows) }) {
                remote = remote.map {
                    if (it.sourceDeviceId == source && it.id == session) it.copy(cols = frame.cols, rows = frame.rows)
                    else it
                }
                announce()
            }
            active.forEach { it.offer(frame) }
        }

    private suspend fun listed(frame: Directory) =
        gate.withLock {
            emulatorHosts = frame.emulatorHosts.associate { it.deviceId to it.name }
            val previous = starters
            starters = frame.starters.map { RemoteStarter(it.deviceId, it.name, it.password) }
            forgetPasswordsIf { id, _ ->
                starters.any { it.deviceId == id && !it.password } ||
                    (previous.any { it.deviceId == id } && starters.none { it.deviceId == id })
            }
            val before = fresh
            val now =
                frame.sources.map {
                    RemoteTerminal(it.sourceDeviceId, it.sourceName, it.sessionId, it.title, it.cols, it.rows, it.input)
                }
            fresh = now.map { RemoteKey(it.sourceDeviceId, it.id) }.toSet()
            // Once this connection has listed a session, its later withdrawal counts at once.
            stale = stale - fresh
            remote = now + remote.filter { RemoteKey(it.sourceDeviceId, it.id) in stale }
            // A session that has just become available again: waiting viewers attach now.
            fresh
                .filter { it !in before }
                .forEach { key ->
                    watches[key]?.forEach { it.offer(Resync(key.sourceDeviceId, key.sessionId)) }
                }
            announce()
        }

    /** Keeps published size and title current and withdraws sessions that ended. */
    private suspend fun follow(sessions: List<TerminalSession>) =
        gate.withLock {
            val running = sessions.filter { it.running }.associateBy { it.id }
            startedFrom.keys.retainAll(sessions.map { it.id }.toSet())
            shares.keys
                .filter { it !in running }
                .forEach { id ->
                    shares.getValue(id).let { endViewers(id, it); endTyping(id, it) }
                    shares.remove(id)?.pump?.cancel()
                    outbound?.control(Unpublish(id))
                }
            shares.forEach { (id, share) ->
                val now = running.getValue(id)
                val before = share.published
                if (before == null || before.label != now.label) publish(now, share)
                else if (before.cols != now.cols || before.rows != now.rows) {
                    share.published = now
                    outbound?.offer(Resized(id, now.cols, now.rows))
                    share.refresh.trySend(Unit)
                }
            }
            announce()
        }

    private suspend fun attached(scope: CoroutineScope, frame: ViewerAttached): Unit =
        gate.withLock {
            val share = shares[frame.sessionId] ?: return
            val out = outbound ?: return
            val viewer = frame.viewerDeviceId
            if (viewer !in share.recipients) return
            if (share.viewers.add(viewer)) {
                if (share.viewers.size > 1) restoreHostSize(frame.sessionId, share)
                connections?.connected("terminal:${frame.sessionId}", viewer,
                    devices.find { it.id == viewer }?.name ?: "Paired device", "Terminal · ${title(frame.sessionId, share)}", frame.address)
            }
            announce()
            if (share.pump == null) {
                val io = host.io(frame.sessionId) ?: return
                share.pump = scope.launch { pump(frame.sessionId, share, io, out) }
            } else share.refresh.trySend(Unit)
        }

    private fun leave(id: String, share: Share, viewer: String) {
        if (share.fitViewer == viewer) restoreHostSize(id, share)
        if (share.viewers.remove(viewer)) connections?.disconnected("terminal:$id", viewer)
    }

    private fun endViewers(id: String, share: Share) {
        share.viewers.toList().forEach { leave(id, share, it) }
    }

    private fun stopPump(share: Share) {
        share.pump?.cancel()
        share.pump = null
    }

    /**
     * Runs while someone watches. Each round sends every viewer a copy of the current screen and
     * then the output that follows, in frames of at most 8 KiB and at most one burst every 30 ms.
     * A round ends when a viewer attaches or asks again, or when the socket falls behind; the
     * next one starts only when the waiting frames have gone out.
     */
    private suspend fun pump(id: String, share: Share, io: TerminalIo, out: Line) {
        while (true) {
            while (out.waiting.get() > CLEAR_FRAMES) delay(20)
            coroutineScope {
                val chunks = Channel<ByteArray>(Channel.UNLIMITED)
                val reader = launch {
                    io.screenThenOutput(TERMINAL_SNAPSHOT_MAX_BYTES).collect { chunks.send(it) }
                }
                try {
                    val screen = Base64.getEncoder().encodeToString(chunks.receive())
                    share.refresh.tryReceive()
                    val (viewers, session) = gate.withLock { share.viewers.toList() to share.published }
                    if (session != null)
                        viewers.forEach {
                            val start = share.total - terminalPayloadBytes(screen)
                            out.send(Snapshot(id, it, start, session.cols, session.rows, screen))
                        }
                    var behind = false
                    while (!behind) {
                        val first =
                            select<ByteArray?> {
                                share.refresh.onReceive { null }
                                chunks.onReceive { it }
                            } ?: break
                        val pending = java.io.ByteArrayOutputStream()
                        pending.write(first)
                        while (true) pending.write(chunks.tryReceive().getOrNull() ?: break)
                        val bytes = pending.toByteArray()
                        var offset = 0
                        while (offset < bytes.size && !behind) {
                            val count = minOf(TERMINAL_OUTPUT_MAX_BYTES, bytes.size - offset)
                            val piece = bytes.copyOfRange(offset, offset + count)
                            out.offer(Output(id, share.total, Base64.getEncoder().encodeToString(piece)))
                            share.total += count
                            offset += count
                            // Too much is waiting: stop here and continue from a new screen copy.
                            behind = out.waiting.get() > BEHIND_FRAMES
                        }
                        delay(COALESCE_MILLIS)
                    }
                } finally {
                    reader.cancel()
                }
            }
            // Several viewers asking at once, or a line that stays slow, get one copy per pause.
            delay(ROUND_PAUSE_MILLIS)
        }
    }

    private companion object {
        // The relay requires five seconds between start offers, even across a reconnect.
        const val OFFER_INTERVAL_MILLIS = 5_200L
        const val OUTBOUND_FRAMES = 256
        /** About a second of video; more than that is dropped rather than sent late. */
        const val BINARY_FRAMES = 30
        /** About 0.5 MiB of output waiting for the socket counts as falling behind. */
        const val BEHIND_FRAMES = 64
        const val CLEAR_FRAMES = 2
        const val ROUND_PAUSE_MILLIS = 150L
        const val COALESCE_MILLIS = 30L
        const val WATCH_FRAMES = 512
        const val DEVICES_MILLIS = 3_000L
        const val TYPING_NOW_MILLIS = 5_000L
        /** Accepted keys waiting for a shell that is slow to read them: 256 KiB. */
        const val KEY_FRAMES = 64
        /** Largest paste sent from this device; a longer one is refused whole. */
        const val PASTE_MAX_BYTES = 256L * 1024
        /** Below the server's typing limit, so a long paste is never cut. */
        const val PACE_BYTES_PER_SECOND = TERMINAL_INPUT_BYTES_PER_SECOND * 3L / 4

        /** Full terminal reset, so a snapshot always starts from a clean screen. */
        val RESET = byteArrayOf(0x1b, 'c'.code.toByte())
        val ENDED = "\r\n[Sharing of this terminal has ended]\r\n".toByteArray()
    }
}
