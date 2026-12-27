package app.ultima.data

import app.ultima.domain.*
import app.ultima.protocol.*
import io.ktor.client.*
import io.ktor.client.engine.java.*
import io.ktor.client.plugins.*
import io.ktor.client.plugins.websocket.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.utils.io.*
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** SHA-256 of a certificate as 64 lowercase hexadecimal digits, the form pins are kept in. */
private fun fingerprint(certificate: X509Certificate) =
    MessageDigest.getInstance("SHA-256").digest(certificate.encoded).joinToString("") { "%02x".format(it) }

/** Pinning is explicit trust of the leaf certificate, with expiry and hostname checks retained. */
class DesktopSyncTransport(
    /** Terminal stream keep-alive; a peer silent for twice this long counts as lost. */
    private val pingMillis: Long = TERMINAL_PING_SECONDS * 1000L,
) : SyncTransport, AutoCloseable {
    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }
    private val clients = mutableMapOf<Pair<ServerConnection, String>, HttpClient>()
    private val selection = Mutex()
    private class Route(val connection: ServerConnection, val bridge: String, val client: HttpClient,
                        val measured: Long, val name: String, val millis: Long)
    @Volatile private var route: Route? = null
    internal val routeLabel get() = route?.let { "${it.name} · ${it.millis} ms" }.orEmpty()
    private val routes = mutableMapOf<String, String>()

    /** Only paired LAN origins can use a bridge. CONNECT preserves the TLS name and pin. */
    @Synchronized
    fun vpnAddress(connection: ServerConnection): String? {
        if (ServerAnnouncement.accept(connection.endpoint) == null ||
            !Regex("[0-9a-f]{64}").matches(pin(connection))) return null
        return routes[pin(connection)].orEmpty()
    }

    private fun validBridge(address: String) = !address.startsWith("169.254.") &&
        ':' !in address && ServerAnnouncement.accept("https://$address:8443") != null

    /** Called once on the workspace IO dispatcher, before the first sync. */
    fun restoreVpn(pin: String, address: String) {
        if (validBridge(address)) routes[pin] = address
    }

    suspend fun configureVpn(connection: ServerConnection, address: String, save: suspend (String, String) -> Unit) {
        val origin = origin(connection)
        if (vpnAddress(connection) == null || (address.isNotEmpty() && !validBridge(address)))
            throw SyncFailure("Enter the server’s private VPN IPv4 address.")
        val fingerprint = pin(connection)
        if (address.isNotEmpty()) {
            val probe = newClient(pinnedTrust(fingerprint), InetSocketAddress(address, URI(origin).port))
            try {
                val health = send<Health>(probe, "$origin/health", null, null)
                check(health.status == "ok" && health.protocolVersion == PROTOCOL_VERSION)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                throw SyncFailure("Couldn’t verify this VPN route. Check the VPN and bridge address.")
            } finally {
                probe.close()
            }
        }
        save(fingerprint, address)
        synchronized(this) {
            if (address.isEmpty()) routes.remove(fingerprint) else routes[fingerprint] = address
            route = null
            clients.keys.filter { pin(it.first) == fingerprint }.forEach { clients.remove(it)?.close() }
        }
    }

    /** Checks [connection] and returns its origin without a trailing slash. */
    private fun origin(connection: ServerConnection): String {
        val uri =
            try {
                URI(connection.endpoint)
            } catch (_: Exception) {
                throw SyncFailure("Enter a valid server URL.")
            }
        if (
            uri.host == null ||
                uri.userInfo != null ||
                uri.query != null ||
                uri.fragment != null ||
                uri.path.orEmpty() !in listOf("", "/")
        )
            throw SyncFailure("Use a server origin without a path or credentials.")
        val loopback = uri.host in setOf("127.0.0.1", "[::1]", "::1")
        if (
            uri.scheme != "https" &&
                !(uri.scheme == "http" && loopback && connection.allowLoopbackHttp)
        )
            throw SyncFailure(
                "HTTPS is required. HTTP development mode permits only literal loopback addresses."
            )
        val pin = pin(connection)
        if (pin.isNotEmpty() && !Regex("[0-9a-f]{64}").matches(pin))
            throw SyncFailure("Certificate fingerprint must be 64 hexadecimal SHA-256 characters.")
        return connection.endpoint.trimEnd('/')
    }

    private fun pin(connection: ServerConnection) =
        connection.certificatePin.replace(":", "").lowercase()

    @Synchronized
    private fun endpoint(connection: ServerConnection, origin: String, address: String) =
        clients.getOrPut(connection to address) {
            val pin = pin(connection)
            newClient(if (pin.isEmpty()) null else pinnedTrust(pin),
                address.takeIf { it.isNotEmpty() }?.let { InetSocketAddress(it, URI(origin).port) })
        }

    // Only probe unauthenticated health. Never replay a mutation on another route.
    private suspend fun client(connection: ServerConnection): Triple<String, HttpClient, String> {
        val origin = origin(connection)
        val bridge = vpnAddress(connection).orEmpty()
        if (bridge.isEmpty()) return Triple(origin, endpoint(connection, origin, ""), "Direct")
        return selection.withLock {
            route?.takeIf { it.connection == connection && it.bridge == bridge &&
                System.nanoTime() - it.measured < 10_000_000_000L }?.let { return@withLock Triple(origin, it.client, it.name) }
            var start = 0L
            val address = verifiedRoute(bridge) { candidate ->
                val target = endpoint(connection, origin, candidate)
                start = System.nanoTime()
                val health = send<Health>(target, "$origin/health", null, null)
                health.status == "ok" && health.protocolVersion == PROTOCOL_VERSION
            }
            if (bridge != vpnAddress(connection)) throw SyncFailure("Network settings changed.")
            if (address == null) {
                route = null
                throw SyncFailure("Server unavailable over LAN and VPN. Check the network and server certificate.")
            }
            val end = System.nanoTime()
            val label = if (address.isEmpty()) "LAN" else "VPN"
            val target = endpoint(connection, origin, address)
            route = Route(connection, bridge, target, end, label, (end - start) / 1_000_000)
            Triple(origin, target, label)
        }
    }

    internal suspend fun verifiedRoute(bridge: String, healthy: suspend (String) -> Boolean): String? {
        for (address in listOf("", bridge)) {
            try {
                val timeout = if (address.isEmpty()) 1200L else 3500L
                if (withTimeoutOrNull(timeout) { healthy(address) } == true) return address
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Reachability and certificate failures permit only another pinned probe.
            }
        }
        return null
    }

    private fun newClient(trust: X509TrustManager?, bridge: InetSocketAddress? = null): HttpClient =
        HttpClient(Java) {
            followRedirects = false
            install(HttpTimeout) {
                requestTimeoutMillis = 15_000
                connectTimeoutMillis = 5_000
            }
            // Terminal stream only; measured not to be cut by the request timeout.
            // The ping lets this side notice a dead network (sleep, Wi-Fi drop) by itself.
            install(WebSockets) { pingIntervalMillis = pingMillis }
            engine {
                if (bridge != null) proxy = Proxy(Proxy.Type.HTTP, bridge)
                config {
                    sslParameters(
                        SSLParameters().apply { endpointIdentificationAlgorithm = "HTTPS" }
                    )
                    if (trust != null)
                        sslContext(
                            SSLContext.getInstance("TLS").apply {
                                init(null, arrayOf(trust), null)
                            }
                        )
                }
            }
        }

    private fun pinnedTrust(pin: String): X509TrustManager =
        object : X509TrustManager {
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()

            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {
                throw CertificateException("Client certificates unsupported")
            }

            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                val leaf = chain.firstOrNull() ?: throw CertificateException("Missing certificate")
                leaf.checkValidity()
                if (fingerprint(leaf) != pin) throw CertificateException("Certificate fingerprint mismatch")
            }
        }

    /**
     * Accepts any unexpired leaf certificate and remembers its fingerprint (ADR-032). Hostname
     * checks stay on, as with pinning. Used only for the one join request, on its own client.
     */
    private class RecordingTrust : X509TrustManager {
        @Volatile var fingerprint: String? = null

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()

        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {
            throw CertificateException("Client certificates unsupported")
        }

        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
            val leaf = chain.firstOrNull() ?: throw CertificateException("Missing certificate")
            leaf.checkValidity()
            val seen = fingerprint(leaf)
            val earlier = fingerprint
            if (earlier != null && earlier != seen)
                throw CertificateException("Certificate changed during the join request")
            fingerprint = seen
        }
    }

    private suspend inline fun <reified T> request(
        c: ServerConnection,
        token: String?,
        path: String,
        body: String? = null,
    ): T {
        val (origin, client) = client(c)
        try {
            return send(client, origin + path, token, body)
        } catch (failure: java.io.IOException) {
            if (route?.client === client) route = null
            throw failure
        }
    }

    private suspend inline fun <reified T> send(
        client: HttpClient,
        url: String,
        token: String?,
        body: String?,
    ): T {
        return client
            .prepareRequest(url) {
                method = if (body == null) HttpMethod.Get else HttpMethod.Post
                if (token != null) bearerAuth(token)
                if (body != null) {
                    contentType(ContentType.Application.Json)
                    setBody(body)
                }
            }
            .execute { response ->
                val bytes = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                val channel = response.bodyAsChannel()
                while (true) {
                    val count = channel.readAvailable(buffer, 0, buffer.size)
                    if (count == -1) break
                    if (bytes.size() + count > 16_777_216)
                        throw SyncFailure("Server response exceeds the supported size.")
                    bytes.write(buffer, 0, count)
                }
                val content = bytes.toString(Charsets.UTF_8)
                if (response.status.value !in 200..299) {
                    val code = runCatching {
                        json.decodeFromString<ApiError>(content).code
                    }
                        .getOrDefault("request_failed")
                    throw TransportFailure(response.status.value, code)
                }
                if (T::class == Unit::class) Unit as T else json.decodeFromString<T>(content)
            }
    }

    private fun filePath(id: String): String {
        val canonical = java.util.UUID.fromString(id).toString()
        return "/v1/inbox/files/$canonical"
    }

    override suspend fun receiveFileCode(connection: ServerConnection, token: String) =
        request<ReceiveFileCode>(connection, token, "/v1/inbox/shares/code", "{}")

    override suspend fun beginSharedFileUpload(
        connection: ServerConnection,
        token: String,
        request: StartFileUpload,
    ) =
        request<InboxFile>(
            connection,
            token,
            "/v1/inbox/shares/uploads",
            json.encodeToString(request),
        )

    override suspend fun grantSharedFile(
        connection: ServerConnection,
        token: String,
        request: GrantSharedFile,
    ) =
        request<SharedFileGrant>(
            connection,
            token,
            "/v1/inbox/shares",
            json.encodeToString(request),
        )

    override suspend fun outgoingSharedFiles(connection: ServerConnection, token: String) =
        request<SharedFileGrants>(connection, token, "/v1/inbox/shares/outgoing")

    override suspend fun incomingSharedFiles(connection: ServerConnection, token: String) =
        request<SharedFileGrants>(connection, token, "/v1/inbox/shares")

    override suspend fun revokeSharedFile(connection: ServerConnection, token: String, id: String) =
        request<SharedFileGrant>(connection, token, sharedPath(id) + "/revoke", "{}")

    override suspend fun reportSharedFileSaved(
        connection: ServerConnection,
        token: String,
        id: String,
        receipt: FileSavedReceipt,
    ) =
        request<FileReceipt>(
            connection,
            token,
            sharedPath(id) + "/saved",
            json.encodeToString(receipt),
        )

    override suspend fun downloadSharedFileChunk(
        connection: ServerConnection,
        token: String,
        id: String,
        offset: Long,
        count: Int,
    ) =
        request<FileChunk>(
            connection,
            token,
            sharedPath(id) + "/chunks?offset=$offset&count=$count",
        )

    override suspend fun reportTextReceived(
        connection: ServerConnection,
        token: String,
        request: TextReceiptQuery,
    ) =
        request<TextReceipts>(
            connection,
            token,
            "/v1/inbox/text/received",
            json.encodeToString(request),
        )

    override suspend fun textReceipts(
        connection: ServerConnection,
        token: String,
        request: TextReceiptQuery,
    ) =
        request<TextReceipts>(
            connection,
            token,
            "/v1/inbox/text/receipts/query",
            json.encodeToString(request),
        )

    private fun sharedPath(id: String): String {
        java.util.UUID.fromString(id)
        return "/v1/inbox/shares/$id"
    }

    override suspend fun beginFileUpload(
        connection: ServerConnection,
        token: String,
        request: StartFileUpload,
    ) = request<InboxFile>(connection, token, "/v1/inbox/files", json.encodeToString(request))

    override suspend fun reportFileSaved(
        connection: ServerConnection,
        token: String,
        id: String,
        receipt: FileSavedReceipt,
    ) =
        request<FileReceipt>(
            connection,
            token,
            filePath(id) + "/saved",
            json.encodeToString(receipt),
        )

    override suspend fun fileReceipts(
        connection: ServerConnection,
        token: String,
        request: FileReceiptQuery,
    ) =
        request<FileReceiptList>(
            connection,
            token,
            "/v1/inbox/files/receipts/query",
            json.encodeToString(request),
        )

    override suspend fun fileStatus(connection: ServerConnection, token: String, id: String) =
        request<InboxFile>(connection, token, filePath(id))

    override suspend fun uploadFileChunk(
        connection: ServerConnection,
        token: String,
        id: String,
        chunk: FileChunk,
    ) = request<InboxFile>(connection, token, filePath(id) + "/chunks", json.encodeToString(chunk))

    override suspend fun finishFileUpload(connection: ServerConnection, token: String, id: String) =
        request<InboxFile>(connection, token, filePath(id) + "/finish", "{}")

    override suspend fun cancelFileUpload(connection: ServerConnection, token: String, id: String) =
        request<AcceptedFileCommand>(connection, token, filePath(id) + "/cancel", "{}")

    override suspend fun inboxFiles(connection: ServerConnection, token: String) =
        request<InboxFileList>(connection, token, "/v1/inbox/files")

    override suspend fun downloadFileChunk(
        connection: ServerConnection,
        token: String,
        id: String,
        offset: Long,
        count: Int,
    ) = request<FileChunk>(connection, token, filePath(id) + "/chunks?offset=$offset&count=$count")

    override suspend fun sendInboxText(
        connection: ServerConnection,
        token: String,
        request: SendInboxText,
    ) = request<InboxText>(connection, token, "/v1/inbox/text", json.encodeToString(request))

    override suspend fun pullInboxText(connection: ServerConnection, token: String, cursor: Long) =
        request<InboxTextPage>(connection, token, "/v1/inbox/text?cursor=$cursor")

    override suspend fun snapshot(
        connection: ServerConnection,
        token: String,
        cursor: Long?,
        after: String?,
    ) =
        request<SnapshotReply>(
            connection,
            token,
            "/v1/sync/snapshot" +
                listOfNotNull(
                        cursor?.let { "cursor=$it" },
                        after?.let { "after=${it.encodeURLParameter()}" },
                    )
                    .joinToString("&")
                    .let { if (it.isBlank()) "" else "?$it" },
        )

    override suspend fun pausedTimers(
        connection: ServerConnection,
        token: String,
        cursor: String?,
    ) =
        request<PausedTimersReply>(
            connection,
            token,
            "/v1/time/paused" + (cursor?.let { "?cursor=${it.encodeURLParameter()}" } ?: ""),
        )

    override suspend fun timeState(connection: ServerConnection, token: String) =
        request<AccountTimeState>(connection, token, "/v1/time/state")

    override suspend fun uploadTime(
        connection: ServerConnection,
        token: String,
        request: TimeUpload,
    ) = request<TimeUploadReply>(connection, token, "/v1/time/upload", json.encodeToString(request))

    override suspend fun timerCommand(
        connection: ServerConnection,
        token: String,
        request: TimerCommand,
    ) = request<TimerAuthority>(connection, token, "/v1/time/command", json.encodeToString(request))

    override suspend fun resolveTime(
        connection: ServerConnection,
        token: String,
        request: ResolveTime,
    ) = request<Unit>(connection, token, "/v1/time/resolve", json.encodeToString(request))

    override suspend fun join(connection: ServerConnection, request: JoinRequest) =
        request<JoinReply>(connection, null, "/v1/pair/join", json.encodeToString(request))

    override suspend fun identity(connection: ServerConnection, token: String) =
        request<DeviceIdentity>(connection, token, "/v1/me")

    override suspend fun push(connection: ServerConnection, token: String, request: PushRequest) =
        request<PushReply>(connection, token, "/v1/sync/push", json.encodeToString(request))

    override suspend fun pull(connection: ServerConnection, token: String, cursor: Long) =
        request<PullReply>(connection, token, "/v1/sync/pull?cursor=$cursor")

    override suspend fun devices(connection: ServerConnection, token: String) =
        request<List<DeviceInfo>>(connection, token, "/v1/devices")

    override suspend fun pending(connection: ServerConnection, token: String) =
        request<List<PendingPairing>>(connection, token, "/v1/pair/pending")

    override suspend fun ticket(connection: ServerConnection, token: String) =
        request<PairingTicket>(connection, token, "/v1/pair/create", "{}")

    override suspend fun confirm(connection: ServerConnection, token: String, id: String) =
        request<Unit>(connection, token, "/v1/pair/${safeId(id)}/confirm", "{}")

    override suspend fun revokeSigned(connection: ServerConnection, token: String, removal: DeviceRemoval) =
        request<Unit>(connection, token, "/v1/devices/revoke-signed", json.encodeToString(removal))

    override suspend fun revoke(connection: ServerConnection, token: String, id: String) =
        request<Unit>(connection, token, "/v1/devices/${safeId(id)}/revoke", "{}")

    override suspend fun publishDeviceKeys(
        connection: ServerConnection,
        token: String,
        deviceId: String,
        keys: DevicePublicKeys,
    ) = request<Unit>(connection, token, "/v1/devices/${safeId(deviceId)}/keys", json.encodeToString(keys))

    override suspend fun deviceKeys(connection: ServerConnection, token: String) =
        request<List<DeviceKeyEntry>>(connection, token, "/v1/devices/keys")

    override suspend fun signDeviceKeys(
        connection: ServerConnection,
        token: String,
        deviceId: String,
        request: SignDeviceKeys,
    ) = request<Unit>(connection, token, "/v1/devices/${safeId(deviceId)}/signature", json.encodeToString(request))

    override suspend fun requestAccountJoin(endpoint: String, request: AccountJoinRequest): RecordedJoin {
        val connection = ServerConnection(endpoint)
        val origin = origin(connection)
        if (!origin.startsWith("https://"))
            throw SyncFailure("Joining by account ID needs an HTTPS server address.")
        val trust = RecordingTrust()
        val client = newClient(trust)
        try {
            val ticket =
                send<AccountJoinTicket>(client, "$origin/v1/join/request", null, json.encodeToString(request))
            val seen = trust.fingerprint ?: throw SyncFailure("The server presented no certificate.")
            return RecordedJoin(seen, ticket)
        } finally {
            client.close()
        }
    }

    override suspend fun requestAccountJoinTrusted(connection: ServerConnection, request: AccountJoinRequest) =
        request<AccountJoinTicket>(connection, null, "/v1/join/request", json.encodeToString(request))

    override suspend fun accountJoinStatus(connection: ServerConnection, poll: AccountJoinPoll) =
        request<AccountJoinStatus>(connection, null, "/v1/join/status", json.encodeToString(poll))

    override suspend fun revealAccountJoin(connection: ServerConnection, reveal: AccountJoinReveal) =
        request<AccountJoinStatus>(connection, null, "/v1/join/reveal", json.encodeToString(reveal))

    override suspend fun accountJoinPending(connection: ServerConnection, token: String) =
        request<List<AccountJoinPending>>(connection, token, "/v1/join/pending")

    override suspend fun challengeAccountJoin(
        connection: ServerConnection,
        token: String,
        id: String,
        challenge: AccountJoinChallenge,
    ) = request<Unit>(connection, token, "/v1/join/${safeId(id)}/challenge", json.encodeToString(challenge))

    override suspend fun allowAccountJoin(connection: ServerConnection, token: String, id: String) =
        request<Unit>(connection, token, "/v1/join/${safeId(id)}/allow", "{}")

    override suspend fun declineAccountJoin(connection: ServerConnection, token: String, id: String) =
        request<Unit>(connection, token, "/v1/join/${safeId(id)}/decline", "{}")

    private fun safeId(value: String): String = java.util.UUID.fromString(value).toString()

    override suspend fun terminalStream(
        connection: ServerConnection,
        token: String,
        protocol: Int,
        session: suspend (TerminalStream) -> Unit,
    ) {
        val (origin, client, routeName) = client(connection)
        var opened = false
        try {
            client.webSocket(
                origin.replaceFirst("http", "ws") + TERMINAL_STREAM_PATH,
                { bearerAuth(token) },
            ) {
                opened = true
                send(Frame.Text(TerminalFrame.ClientHello(protocol).encode()))
                val socket = this
                coroutineScope {
                    val frames = Channel<TerminalFrame>(Channel.BUFFERED)
                    // Video never holds terminal frames up: when nobody takes it fast enough the
                    // frame is dropped, and the viewer, unable to decode on, asks for a key frame.
                    val video = Channel<ByteArray>(VIDEO_FRAMES)
                    val monitor = launch {
                        while (true) {
                            delay(12_000)
                            val next = try {
                                this@DesktopSyncTransport.client(connection).second
                            } catch (_: SyncFailure) {
                                // A transient probe failure should not tear down a working socket.
                                continue
                            }
                            if (next !== client)
                                throw java.io.IOException("Server route changed")
                        }
                    }
                    val reader = launch {
                        try {
                            for (frame in socket.incoming)
                                when (frame) {
                                    is Frame.Text -> frames.send(decodeTerminalFrame(frame.readText()))
                                    is Frame.Binary -> video.trySend(frame.data)
                                    else -> Unit
                                }
                        } finally {
                            frames.close()
                            video.close()
                        }
                    }
                    session(
                        object : TerminalStream {
                            override val routeName = routeName
                            override val incoming: ReceiveChannel<TerminalFrame> = frames

                            override suspend fun send(frame: TerminalFrame) =
                                socket.send(Frame.Text(frame.encode()))

                            override val binary: ReceiveChannel<ByteArray> = video

                            override suspend fun sendBinary(bytes: ByteArray) =
                                socket.send(Frame.Binary(true, bytes))
                        }
                    )
                    reader.cancel()
                    monitor.cancel()
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: TransportFailure) {
            throw failure
        } catch (failure: Exception) {
            if (opened) throw failure
            // The engine reports a refused handshake without a usable status for 404, so an
            // ordinary request to the same path tells an older server apart from an outage.
            if ("401" in failure.message.orEmpty()) throw TransportFailure(401, "unauthorized")
            try {
                request<Unit>(connection, token, TERMINAL_STREAM_PATH)
            } catch (probe: TransportFailure) {
                if (probe.status == 404 || probe.status == 401) throw probe
            }
            throw failure
        }
    }

    @Synchronized
    override fun close() {
        route = null
        clients.values.forEach { it.close() }
        clients.clear()
    }
}

/** About a second of video waiting to be decoded. */
private const val VIDEO_FRAMES = 30
