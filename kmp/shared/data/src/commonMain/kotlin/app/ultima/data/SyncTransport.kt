package app.ultima.data

import app.ultima.domain.ServerConnection
import app.ultima.protocol.*
import kotlinx.coroutines.channels.ReceiveChannel

/** Implemented per platform; no credentials are written to SQLite or returned in UI state. */
interface SyncTransport {
    suspend fun receiveFileCode(connection: ServerConnection, token: String): ReceiveFileCode =
        throw TransportFailure(501, "sharing_unavailable")

    suspend fun beginSharedFileUpload(
        connection: ServerConnection,
        token: String,
        request: StartFileUpload,
    ): InboxFile = throw TransportFailure(501, "sharing_unavailable")

    suspend fun grantSharedFile(
        connection: ServerConnection,
        token: String,
        request: GrantSharedFile,
    ): SharedFileGrant = throw TransportFailure(501, "sharing_unavailable")

    suspend fun outgoingSharedFiles(connection: ServerConnection, token: String): SharedFileGrants =
        throw TransportFailure(501, "sharing_unavailable")

    suspend fun incomingSharedFiles(connection: ServerConnection, token: String): SharedFileGrants =
        throw TransportFailure(501, "sharing_unavailable")

    suspend fun revokeSharedFile(
        connection: ServerConnection,
        token: String,
        id: String,
    ): SharedFileGrant = throw TransportFailure(501, "sharing_unavailable")

    suspend fun reportSharedFileSaved(
        connection: ServerConnection,
        token: String,
        id: String,
        receipt: FileSavedReceipt,
    ): FileReceipt = throw TransportFailure(501, "sharing_unavailable")

    suspend fun downloadSharedFileChunk(
        connection: ServerConnection,
        token: String,
        id: String,
        offset: Long,
        count: Int,
    ): FileChunk = throw TransportFailure(501, "sharing_unavailable")

    suspend fun reportTextReceived(
        connection: ServerConnection,
        token: String,
        request: TextReceiptQuery,
    ): TextReceipts = throw TransportFailure(501, "sharing_unavailable")

    suspend fun textReceipts(
        connection: ServerConnection,
        token: String,
        request: TextReceiptQuery,
    ): TextReceipts = throw TransportFailure(501, "sharing_unavailable")

    suspend fun beginFileUpload(
        connection: ServerConnection,
        token: String,
        request: StartFileUpload,
    ): InboxFile = throw TransportFailure(501, "files_unavailable")

    suspend fun reportFileSaved(
        connection: ServerConnection,
        token: String,
        id: String,
        receipt: FileSavedReceipt,
    ): FileReceipt = throw TransportFailure(501, "file_receipts_unavailable")

    suspend fun fileReceipts(
        connection: ServerConnection,
        token: String,
        request: FileReceiptQuery,
    ): FileReceiptList = throw TransportFailure(501, "file_receipts_unavailable")

    suspend fun fileStatus(connection: ServerConnection, token: String, id: String): InboxFile =
        throw TransportFailure(501, "files_unavailable")

    suspend fun uploadFileChunk(
        connection: ServerConnection,
        token: String,
        id: String,
        chunk: FileChunk,
    ): InboxFile = throw TransportFailure(501, "files_unavailable")

    suspend fun finishFileUpload(
        connection: ServerConnection,
        token: String,
        id: String,
    ): InboxFile = throw TransportFailure(501, "files_unavailable")

    suspend fun cancelFileUpload(
        connection: ServerConnection,
        token: String,
        id: String,
    ): AcceptedFileCommand = throw TransportFailure(501, "files_unavailable")

    suspend fun inboxFiles(connection: ServerConnection, token: String): InboxFileList =
        throw TransportFailure(501, "files_unavailable")

    suspend fun downloadFileChunk(
        connection: ServerConnection,
        token: String,
        id: String,
        offset: Long,
        count: Int = FILE_CHUNK_BYTES,
    ): FileChunk = throw TransportFailure(501, "files_unavailable")

    suspend fun sendInboxText(
        connection: ServerConnection,
        token: String,
        request: SendInboxText,
    ): InboxText = throw TransportFailure(501, "inbox_unavailable")

    suspend fun pullInboxText(
        connection: ServerConnection,
        token: String,
        cursor: Long,
    ): InboxTextPage = throw TransportFailure(501, "inbox_unavailable")

    suspend fun snapshot(
        connection: ServerConnection,
        token: String,
        cursor: Long?,
        after: String?,
    ): SnapshotReply

    suspend fun pausedTimers(
        connection: ServerConnection,
        token: String,
        cursor: String?,
    ): PausedTimersReply

    suspend fun timeState(connection: ServerConnection, token: String): AccountTimeState

    suspend fun uploadTime(
        connection: ServerConnection,
        token: String,
        request: TimeUpload,
    ): TimeUploadReply

    suspend fun timerCommand(
        connection: ServerConnection,
        token: String,
        request: TimerCommand,
    ): TimerAuthority

    suspend fun resolveTime(connection: ServerConnection, token: String, request: ResolveTime)

    suspend fun join(connection: ServerConnection, request: JoinRequest): JoinReply

    suspend fun identity(connection: ServerConnection, token: String): DeviceIdentity

    suspend fun push(connection: ServerConnection, token: String, request: PushRequest): PushReply

    suspend fun pull(connection: ServerConnection, token: String, cursor: Long): PullReply

    suspend fun devices(connection: ServerConnection, token: String): List<DeviceInfo>

    suspend fun pending(connection: ServerConnection, token: String): List<PendingPairing>

    suspend fun ticket(connection: ServerConnection, token: String): PairingTicket

    suspend fun confirm(connection: ServerConnection, token: String, id: String)

    suspend fun revokeSigned(connection: ServerConnection, token: String, removal: DeviceRemoval): Unit =
        throw TransportFailure(501, "signed_removal_unavailable")

    suspend fun revoke(connection: ServerConnection, token: String, id: String)

    /**
     * Gives the server's directory this device's own public keys (ADR-042). A server from before
     * the directory answers 404.
     */
    suspend fun publishDeviceKeys(
        connection: ServerConnection,
        token: String,
        deviceId: String,
        keys: DevicePublicKeys,
    ): Unit = throw TransportFailure(501, "device_keys_unavailable")

    /** The directory of the account's public keys, with proofs and signatures. Nothing in it is trusted as it comes. */
    suspend fun deviceKeys(connection: ServerConnection, token: String): List<DeviceKeyEntry> =
        throw TransportFailure(501, "device_keys_unavailable")

    /** Stores this device's signature on the keys of [deviceId]. */
    suspend fun signDeviceKeys(
        connection: ServerConnection,
        token: String,
        deviceId: String,
        request: SignDeviceKeys,
    ): Unit = throw TransportFailure(501, "device_keys_unavailable")

    /**
     * Account join (ADR-032), new device. The one call that accepts a certificate it does not trust
     * yet: it records the SHA-256 of the leaf certificate it was shown and returns it with the
     * ticket. Every later call of the request pins that fingerprint. HTTPS only.
     */
    suspend fun requestAccountJoin(endpoint: String, request: AccountJoinRequest): RecordedJoin =
        throw TransportFailure(501, "join_unavailable")

    /**
     * Starts a number comparison (ADR-042) from a connected device that pins no certificate, over
     * the connection it already uses for everything else. No credential is sent.
     */
    suspend fun requestAccountJoinTrusted(connection: ServerConnection, request: AccountJoinRequest): AccountJoinTicket =
        throw TransportFailure(501, "join_unavailable")

    suspend fun accountJoinStatus(connection: ServerConnection, poll: AccountJoinPoll): AccountJoinStatus =
        throw TransportFailure(501, "join_unavailable")

    suspend fun revealAccountJoin(connection: ServerConnection, reveal: AccountJoinReveal): AccountJoinStatus =
        throw TransportFailure(501, "join_unavailable")

    suspend fun accountJoinPending(connection: ServerConnection, token: String): List<AccountJoinPending> =
        throw TransportFailure(501, "join_unavailable")

    suspend fun challengeAccountJoin(
        connection: ServerConnection,
        token: String,
        id: String,
        challenge: AccountJoinChallenge,
    ): Unit = throw TransportFailure(501, "join_unavailable")

    suspend fun allowAccountJoin(connection: ServerConnection, token: String, id: String): Unit =
        throw TransportFailure(501, "join_unavailable")

    suspend fun declineAccountJoin(connection: ServerConnection, token: String, id: String): Unit =
        throw TransportFailure(501, "join_unavailable")

    /**
     * Opens the terminal stream, sends the protocol hello with [protocol] and runs [session] on
     * it. Returns when either side closes. Throws [TransportFailure] 404 when the server has no
     * such endpoint and 401 when it refuses the credential.
     */
    suspend fun terminalStream(
        connection: ServerConnection,
        token: String,
        protocol: Int = TERMINAL_PROTOCOL,
        session: suspend (TerminalStream) -> Unit,
    ): Unit = throw TransportFailure(404, "terminals_unavailable")
}

interface TerminalStream {
    /** Route used by this socket. A later HTTP probe may have chosen another route. */
    val routeName: String get() = ""


    /** Closed when the stream ends for any reason. */
    val incoming: ReceiveChannel<TerminalFrame>

    suspend fun send(frame: TerminalFrame)

    /**
     * Binary frames that arrived (protocol 3: video, ADR-039). A frame that finds the queue full
     * is dropped, so a reader must go by the frames' own numbers and ask for a key frame after a
     * gap. Closed at once where a stream carries none.
     */
    val binary: ReceiveChannel<ByteArray>
        get() = NO_BINARY

    suspend fun sendBinary(bytes: ByteArray) {}
}

private val NO_BINARY: ReceiveChannel<ByteArray> = kotlinx.coroutines.channels.Channel<ByteArray>().also { it.close() }

/** The certificate fingerprint the join request was sent over, as 64 lowercase hexadecimal digits. */
data class RecordedJoin(val certificateFingerprint: String, val ticket: AccountJoinTicket)

class TransportFailure(val status: Int, val code: String) :
    Exception("Server request failed ($status, $code).")
