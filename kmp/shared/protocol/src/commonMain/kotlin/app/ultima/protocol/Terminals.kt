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

/** Protocol 2: typing into a shared session (ADR-033). */
const val TERMINAL_PROTOCOL_INPUT = 2

/**
 * Protocol 3 (ADR-039): the screen of an Android emulator on the same stream. The offer, the
 * watching and the input are JSON frames like the others; the video itself travels as binary
 * frames, see [ScreenVideoFrame]. A peer of an older protocol is never sent anything about screens.
 */
const val TERMINAL_PROTOCOL_SCREENS = 3

/** Protocol 4 (ADR-042): the public stream requires authenticated, encrypted payloads. */
const val TERMINAL_PROTOCOL_SECURE = 4
const val TERMINAL_TAG_BYTES = 16
const val SCREEN_VIDEO_OVERHEAD = 8 + TERMINAL_TAG_BYTES
const val SCREEN_INPUT_ENCODED_MAX_BYTES = 16 * 1024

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

/** Emulator screens one source device may offer at once, and viewers one screen may have. */
const val SCREEN_MAX_PUBLISHED = 2
const val SCREEN_MAX_VIEWERS = 4

/** Size limit of one video frame's data, and video bytes one screen may send per second. */
const val SCREEN_VIDEO_MAX_BYTES = 400 * 1024
const val SCREEN_VIDEO_BYTES_PER_SECOND = 2 * 1024 * 1024

/** Input events one viewer may send to one screen per second, and the size limit of typed text. */
const val SCREEN_INPUT_EVENTS_PER_SECOND = 120
const val SCREEN_TEXT_MAX_CHARS = 500
/** Most notches of the wheel one input event may carry in a direction. */
const val SCREEN_SCROLL_MAX = 10f
const val SCREEN_ID_MAX_CHARS = 64
const val SCREEN_MAX_SIDE = 8192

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

/** One emulator screen the receiving device is allowed to watch (protocol 3). */
@Serializable
data class ScreenSource(
    val sourceDeviceId: String,
    val sourceName: String,
    val screenId: String,
    val title: String,
    val width: Int,
    val height: Int,
    /** This device may tap, swipe and type while watching. */
    val control: Boolean = false,
)

/** A connected computer advertising remote starts (ADR-041). No password leaves the endpoints. */
@Serializable
data class TerminalStarter(val deviceId: String, val name: String, val password: Boolean)

@Serializable
sealed interface TerminalFrame {
    /** Protocol 4 only. This advertisement lasts for this connection. */
    @Serializable
    @SerialName("start_offer")
    data class StartOffer(val enabled: Boolean, val password: Boolean = false, val emulator: Boolean = false) : TerminalFrame

    /** A fresh pairwise handshake followed by one opaque request and its opaque result. */
    @Serializable
    @SerialName("start_exchange")
    data class StartExchange(
        val sourceDeviceId: String,
        val viewerDeviceId: String,
        val requestId: String,
        val kind: String,
        val data: String,
        val emulator: Boolean = false,
    ) : TerminalFrame


    /** Protocol 4. Pairwise handshake and wrapped stream keys for an attached viewer. */
    @Serializable
    @SerialName("exchange")
    data class Exchange(
        val sourceDeviceId: String,
        val viewerDeviceId: String,
        val id: String,
        val screen: Boolean,
        val kind: String,
        val data: String,
        /** Optional second authenticated proof on a screen ready message. Older relays omit it. */
        val qualityProof: String = "",
        /** Informational only. The relay overwrites this field using the viewer socket. */
        val viewerAddress: String? = null,
    ) : TerminalFrame

    /** Client to relay, always first. */
    @Serializable @SerialName("client_hello") data class ClientHello(val protocol: Int) : TerminalFrame

    /** Relay to client: accepted. */
    @Serializable
    @SerialName("hello")
    data class Hello(val protocol: Int, val limits: TerminalLimits = TerminalLimits(), val emulatorStarts: Boolean = false, val results: Boolean = false) :
        TerminalFrame

    /** Relay to client: every session this device may view; sent again on each change. */
    @Serializable
    @SerialName("directory")
    data class Directory(
        val sources: List<TerminalSource>,
        /** Protocol 3: the emulator screens this device may watch. */
        val screens: List<ScreenSource> = emptyList(),
        val starters: List<TerminalStarter> = emptyList(),
        val emulatorHosts: List<TerminalStarter> = emptyList(),
    ) : TerminalFrame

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
        val counter: Long = -1,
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
        val counter: Long = -1,
    ) : TerminalFrame

    @Serializable
    @SerialName("resized")
    data class Resized(
        val sessionId: String,
        val cols: Int,
        val rows: Int,
        val sourceDeviceId: String = "",
        val counter: Long = -1,
        val data: String = "",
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
        val counter: Long = -1,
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
    data class ViewerAttached(
        val sessionId: String, val viewerDeviceId: String,
        @kotlinx.serialization.Transient val address: String? = null,
    ) : TerminalFrame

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

    /** Protocol 3, source to relay: offer or re-offer an emulator screen to these devices of the same account. */
    @Serializable
    @SerialName("screen_publish")
    data class ScreenPublish(
        val screenId: String,
        val title: String,
        val width: Int,
        val height: Int,
        val recipients: List<String>,
        /** Recipients that are watching may control the emulator. Off unless the source allows it. */
        val control: Boolean = false,
    ) : TerminalFrame

    @Serializable @SerialName("screen_unpublish") data class ScreenUnpublish(val screenId: String) : TerminalFrame

    /** Protocol 3, viewer to relay. Start and stop watching a screen. */
    @Serializable
    @SerialName("screen_attach")
    data class ScreenAttach(
        val sourceDeviceId: String, val screenId: String,
        @kotlinx.serialization.Transient val hd: Boolean = false,
        @kotlinx.serialization.Transient val performance: Boolean = false,
    ) : TerminalFrame

    @Serializable
    @SerialName("screen_detach")
    data class ScreenDetach(val sourceDeviceId: String, val screenId: String) : TerminalFrame

    /** Relay to source: record while somebody watches; a newcomer needs a key frame. */
    @Serializable
    @SerialName("screen_viewer_attached")
    data class ScreenViewerAttached(
        val screenId: String, val viewerDeviceId: String,
        @kotlinx.serialization.Transient val hd: Boolean = false,
        @kotlinx.serialization.Transient val address: String? = null,
        @kotlinx.serialization.Transient val performance: Boolean = false,
    ) : TerminalFrame

    @Serializable
    @SerialName("screen_viewer_detached")
    data class ScreenViewerDetached(val screenId: String, val viewerDeviceId: String) : TerminalFrame

    /**
     * A new key frame is needed. A viewer sends it, with [sourceDeviceId], when it could not use a
     * frame; the relay passes it to the source and sends it by itself when a viewer fell behind.
     * The source leaves [sourceDeviceId] aside.
     */
    @Serializable
    @SerialName("screen_key_request")
    data class ScreenKeyRequest(val screenId: String, val sourceDeviceId: String = "") : TerminalFrame

    /**
     * Protocol 3, viewer to relay to source: one touch, key or piece of text. [kind] is `touch`
     * (with [phase] `down`, `move`, `up` or `cancel` and [x], [y] as fractions of the screen),
     * `key` (with [key] from the fixed list), `text` (with [text]) or `scroll` (the wheel at [x],
     * [y], turned [dx] notches right and [dy] down). The relay passes it on only
     * from an attached recipient of a screen whose source allows control, and fills
     * [viewerDeviceId]; a viewer leaves it empty.
     */
    @Serializable
    @SerialName("screen_input")
    data class ScreenInput(
        val sourceDeviceId: String,
        val screenId: String,
        val kind: String,
        val phase: String = "",
        val x: Float = 0f,
        val y: Float = 0f,
        val key: String = "",
        val text: String = "",
        val viewerDeviceId: String = "",
        val dx: Float = 0f,
        val dy: Float = 0f,
        val counter: Long = -1,
        val data: String = "",
    ) : TerminalFrame

    /**
     * Relay to viewer. [reason]: `unpublished`, `source_offline`, `access_removed`, or
     * `viewer_slow` for a viewer that kept falling behind and may attach again.
     */
    @Serializable
    @SerialName("screen_closed")
    data class ScreenClosed(val sourceDeviceId: String, val screenId: String, val reason: String) :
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

/** The phases and keys a [TerminalFrame.ScreenInput] may name; anything else is refused. */
val SCREEN_TOUCH_PHASES = setOf("down", "move", "up", "cancel")
val SCREEN_KEYS =
    setOf("back", "home", "recents", "power", "volume_up", "volume_down", "enter", "delete", "up", "down", "left", "right")

/** True for an input event a screen could carry out; checked by the source after decryption. */
fun TerminalFrame.ScreenInput.wellFormed(): Boolean =
    when (kind) {
        "touch" -> phase in SCREEN_TOUCH_PHASES && x in 0f..1f && y in 0f..1f
        "key" -> key in SCREEN_KEYS
        "text" -> text.isNotEmpty() && text.length <= SCREEN_TEXT_MAX_CHARS
        "right_click" -> screenId.startsWith("app-") && x in 0f..1f && y in 0f..1f
        "scroll" ->
            x in 0f..1f && y in 0f..1f && dx in -SCREEN_SCROLL_MAX..SCREEN_SCROLL_MAX &&
                dy in -SCREEN_SCROLL_MAX..SCREEN_SCROLL_MAX && (dx != 0f || dy != 0f)
        else -> false
    }

/**
 * One frame of a screen's video as a binary frame of the stream (protocol 3). The video is not
 * text, and at this rate packing it into JSON would cost a third more data and the work of
 * encoding it twice.
 *
 * Layout: one byte with the value 1 (the kind of binary frame), one byte of flags (bit 0: key
 * frame), eight bytes of [sequence] with the highest byte first, one byte with the length of
 * [sourceDeviceId] and its bytes, one byte with the length of [screenId] and its bytes, then the
 * frame's [data] to the end. A source leaves [sourceDeviceId] empty; the relay fills it in.
 */
class ScreenVideoFrame(
    val sourceDeviceId: String,
    val screenId: String,
    val sequence: Long,
    val keyFrame: Boolean,
    val data: ByteArray,
) {
    fun encode(): ByteArray {
        val source = sourceDeviceId.encodeToByteArray()
        val screen = screenId.encodeToByteArray()
        require(source.size <= 255 && screen.size <= 255)
        val out = ByteArray(12 + source.size + screen.size + data.size)
        out[0] = SCREEN_VIDEO_KIND
        out[1] = if (keyFrame) 1 else 0
        for (index in 0 until 8) out[2 + index] = (sequence ushr (56 - 8 * index)).toByte()
        out[10] = source.size.toByte()
        source.copyInto(out, 11)
        out[11 + source.size] = screen.size.toByte()
        screen.copyInto(out, 12 + source.size)
        data.copyInto(out, 12 + source.size + screen.size)
        return out
    }
}

private const val SCREEN_VIDEO_KIND: Byte = 1

/** Null for anything that is not a well-formed video frame within the limits. */
fun decodeScreenVideoFrame(bytes: ByteArray, encrypted: Boolean = false): ScreenVideoFrame? {
    if (bytes.size < 12 || bytes[0] != SCREEN_VIDEO_KIND || bytes[1].toInt() !in 0..1) return null
    var sequence = 0L
    for (index in 0 until 8) sequence = (sequence shl 8) or (bytes[2 + index].toLong() and 0xff)
    val sourceLength = bytes[10].toInt() and 0xff
    if (sourceLength > SCREEN_ID_MAX_CHARS || bytes.size < 12 + sourceLength) return null
    val screenLength = bytes[11 + sourceLength].toInt() and 0xff
    val start = 12 + sourceLength + screenLength
    if (screenLength !in 1..SCREEN_ID_MAX_CHARS || bytes.size <= start) return null
    val overhead = if (encrypted) SCREEN_VIDEO_OVERHEAD else 0
    if (sequence < 0 || bytes.size - start - overhead !in 1..SCREEN_VIDEO_MAX_BYTES) return null
    return try {
        ScreenVideoFrame(
            bytes.decodeToString(11, 11 + sourceLength, throwOnInvalidSequence = true),
            bytes.decodeToString(12 + sourceLength, start, throwOnInvalidSequence = true),
            sequence,
            bytes[1].toInt() == 1,
            bytes.copyOfRange(start, bytes.size),
        )
    } catch (_: CharacterCodingException) {
        null
    }
}

