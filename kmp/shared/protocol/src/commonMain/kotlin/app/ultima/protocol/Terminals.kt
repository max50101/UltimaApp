package app.ultima.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Terminal sharing (ADR-026) over `GET /v1/terminals/stream` (WebSocket, device bearer credential
 * on the handshake). Frames are JSON text; byte payloads are base64. The relay keeps everything in
 * memory only.
 *
 * Protocol 1 is view-only. Protocol 2 (ADR-033) adds typing from a viewer: the `input` flag on
 * [TerminalFrame.Publish] and [TerminalSource], and [TerminalFrame.Input]. A relay answers
 * [TerminalFrame.Hello] with the version the client asked for; a protocol 1 peer stays view-only.
 */
const val TERMINAL_PROTOCOL = 1

/** The newest protocol: typing into a shared session (ADR-033). */
const val TERMINAL_PROTOCOL_INPUT = 2

const val TERMINAL_STREAM_PATH = "/v1/terminals/stream"

/** Sessions one source device may publish at once. */
const val TERMINAL_MAX_PUBLISHED = 6

/** Viewers that may watch one session at once. */
const val TERMINAL_MAX_VIEWERS = 16

/** Decoded size limits of the `data` payloads. */
const val TERMINAL_OUTPUT_MAX_BYTES = 8 * 1024
const val TERMINAL_SNAPSHOT_MAX_BYTES = 256 * 1024

/** Decoded size limit of one [TerminalFrame.Input], and typed bytes one viewer may send per second and session. */
const val TERMINAL_INPUT_MAX_BYTES = 4 * 1024
const val TERMINAL_INPUT_BYTES_PER_SECOND = 64 * 1024

const val TERMINAL_FRAME_MAX_BYTES = 512 * 1024
const val TERMINAL_PING_SECONDS = 15
const val TERMINAL_TIMEOUT_SECONDS = 30

const val TERMINAL_TITLE_MAX_CHARS = 80
const val TERMINAL_MAX_COLUMNS = 1000
const val TERMINAL_MAX_ROWS = 500

@Serializable
data class TerminalLimits(
    val published: Int = TERMINAL_MAX_PUBLISHED,
    val viewers: Int = TERMINAL_MAX_VIEWERS,
    val outputBytes: Int = TERMINAL_OUTPUT_MAX_BYTES,
    val snapshotBytes: Int = TERMINAL_SNAPSHOT_MAX_BYTES,
)

/** One session the receiving device is allowed to view. */
@Serializable
data class TerminalSource(
    val sourceDeviceId: String,
    val sourceName: String,
    val sessionId: String,
    val title: String,
    val cols: Int,
    val rows: Int,
    /** Protocol 2: this device may type into the session while watching it. */
    val input: Boolean = false,
)

@Serializable
sealed interface TerminalFrame {
    /** Client to relay, always first. */
    @Serializable @SerialName("client_hello") data class ClientHello(val protocol: Int) : TerminalFrame

    /** Relay to client: accepted. */
    @Serializable
    @SerialName("hello")
    data class Hello(val protocol: Int, val limits: TerminalLimits = TerminalLimits()) :
        TerminalFrame

    /** Relay to client: every session this device may view; sent again on each change. */
    @Serializable
    @SerialName("directory")
    data class Directory(val sources: List<TerminalSource>) : TerminalFrame

    /** Source to relay: share or re-share a session with these devices of the same account. */
    @Serializable
    @SerialName("publish")
    data class Publish(
        val sessionId: String,
        val title: String,
        val cols: Int,
        val rows: Int,
        val recipients: List<String>,
        /** Protocol 2: recipients that are watching may type. Off unless the source allows it. */
        val input: Boolean = false,
    ) : TerminalFrame

    @Serializable @SerialName("unpublish") data class Unpublish(val sessionId: String) : TerminalFrame

    /**
     * Live bytes; [seq] is the byte offset of the first byte. The relay fills [sourceDeviceId] when
     * forwarding to viewers; a source leaves it empty.
     */
    @Serializable
    @SerialName("output")
    data class Output(
        val sessionId: String,
        val seq: Long,
        val data: String,
        val sourceDeviceId: String = "",
    ) : TerminalFrame

    /** Source to one newly attached viewer: recent output to start from. */
    @Serializable
    @SerialName("snapshot")
    data class Snapshot(
        val sessionId: String,
        val viewerDeviceId: String,
        val seq: Long,
        val cols: Int,
        val rows: Int,
        val data: String,
        val sourceDeviceId: String = "",
    ) : TerminalFrame

    @Serializable
    @SerialName("resized")
    data class Resized(
        val sessionId: String,
        val cols: Int,
        val rows: Int,
        val sourceDeviceId: String = "",
    ) : TerminalFrame

    /**
     * Protocol 2, viewer to relay to source: typed bytes, base64, at most [TERMINAL_INPUT_MAX_BYTES].
     * The relay forwards them only to the source of a session that allows typing, from a recipient
     * that is attached, and fills [viewerDeviceId]; a viewer leaves it empty.
     */
    @Serializable
    @SerialName("input")
    data class Input(
        val sourceDeviceId: String,
        val sessionId: String,
        val data: String,
        val viewerDeviceId: String = "",
    ) : TerminalFrame

    /** Viewer to relay. Start and stop watching. */
    @Serializable
    @SerialName("attach")
    data class Attach(val sourceDeviceId: String, val sessionId: String) : TerminalFrame

    @Serializable
    @SerialName("detach")
    data class Detach(val sourceDeviceId: String, val sessionId: String) : TerminalFrame

    /** Relay to source: send a [Snapshot], and start or stop sending [Output]. */
    @Serializable
    @SerialName("viewer_attached")
    data class ViewerAttached(val sessionId: String, val viewerDeviceId: String) : TerminalFrame

    @Serializable
    @SerialName("viewer_detached")
    data class ViewerDetached(val sessionId: String, val viewerDeviceId: String) : TerminalFrame

    /** Relay to viewer: it fell behind and was cut off; attach again to continue. */
    @Serializable
    @SerialName("resync")
    data class Resync(val sourceDeviceId: String, val sessionId: String) : TerminalFrame

    /** Relay to viewer. [reason]: `unpublished`, `source_offline` or `access_removed`. */
    @Serializable
    @SerialName("closed")
    data class Closed(val sourceDeviceId: String, val sessionId: String, val reason: String) :
        TerminalFrame

    /**
     * `unsupported_protocol`, `limit_exceeded`, `forbidden` or `invalid_frame`; protocol 2 adds
     * `input_refused` for typed bytes that were not passed on, so the stream stays open.
     */
    @Serializable @SerialName("failure") data class Failure(val code: String) : TerminalFrame
}

private val terminalJson = Json {
    encodeDefaults = true
    ignoreUnknownKeys = true
}

fun TerminalFrame.encode(): String = terminalJson.encodeToString(TerminalFrame.serializer(), this)

/** Throws `SerializationException` or `IllegalArgumentException` for anything malformed. */
fun decodeTerminalFrame(text: String): TerminalFrame =
    terminalJson.decodeFromString(TerminalFrame.serializer(), text)

/** Decoded length of a base64 payload without decoding it; -1 if it cannot be valid base64. */
fun terminalPayloadBytes(data: String): Int {
    if (data.length % 4 != 0) return -1
    val padding = data.takeLast(2).count { it == '=' }
    return data.length / 4 * 3 - padding
}
