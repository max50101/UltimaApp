package app.ultima.domain

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** Most emulator screens one computer offers at once (ADR-039). */
const val DEVICE_SCREEN_LIMIT = 2

/** Safe command argument which also fits the ADB screen title used for display matching. */
val EMULATOR_SERIAL = Regex("emulator-[0-9]{4,5}")
val AVD_ID = Regex("[A-Za-z0-9_][A-Za-z0-9_.-]{0,59}")

/** How much of the split the terminal may take; the emulator pane gets the rest. */
const val SCREEN_PANE_SHARE_MIN = 0.25f
const val SCREEN_PANE_SHARE_MAX = 0.8f

/** Most notches of the wheel one input event may carry in a direction. */
const val SCREEN_SCROLL_LIMIT = 10f

/** Longest text one input event may carry. */
const val SCREEN_TEXT_LIMIT = 500

/** A running Android emulator of a computer: its screen can be shown and, when allowed, used. */
data class DeviceScreen(
    val id: String,
    val title: String,
    val width: Int,
    val height: Int,
    val running: Boolean,
)

enum class ScreenPictureFormat {
    JPEG
}

/**
 * One encoded picture of a screen. [sequence] grows with every picture of that screen, so a
 * receiver can tell a newer picture from an older one that arrived late.
 */
class ScreenPicture(
    val sequence: Long,
    val format: ScreenPictureFormat,
    val width: Int,
    val height: Int,
    val bytes: ByteArray,
)

/**
 * One frame of a screen's video: H.264 in the byte-stream form, with the stream's parameters in
 * front of the picture when it is a [keyFrame]. Every other frame builds on the frames before it,
 * so a receiver that missed one can only go on from the next key frame. [sequence] grows by one
 * with every frame of that screen.
 */
class ScreenVideoUnit(val sequence: Long, val keyFrame: Boolean, val bytes: ByteArray)

enum class TouchPhase {
    DOWN,
    MOVE,
    UP,
    /** The touch ended without counting as a tap or a swipe, for example when the viewer left. */
    CANCEL,
}

/** The only keys a viewer can send; anything else has no name here and cannot be asked for. */
enum class ScreenKey {
    BACK,
    HOME,
    RECENTS,
    POWER,
    VOLUME_UP,
    VOLUME_DOWN,
    ENTER,
    DELETE,
    UP,
    DOWN,
    LEFT,
    RIGHT,
}

/** What a viewer does to a screen. Positions are fractions of the screen, not pixels. */
sealed interface ScreenInput {
    /**
     * [x] and [y] run from 0 at the left and top edge to 1 at the right and bottom edge; the
     * screen's owner turns them into pixels and keeps the result inside the screen.
     */
    data class Touch(val phase: TouchPhase, val x: Float, val y: Float) : ScreenInput

    data class Key(val key: ScreenKey) : ScreenInput

    data class Text(val text: String) : ScreenInput

    /**
     * The wheel turned with the pointer at [x], [y]: [right] and [down] in notches, as a mouse
     * reports them; down scrolls on to what is further down.
     */
    data class RightClick(val x: Float, val y: Float) : ScreenInput
    data class Scroll(val x: Float, val y: Float, val right: Float, val down: Float) : ScreenInput

    /**
     * False for an event no screen can carry out: a position outside the screen or not a number,
     * an empty or oversized text. Checked wherever an event arrives from another device.
     */
    val acceptable: Boolean
        get() =
            when (this) {
                is RightClick -> x in 0f..1f && y in 0f..1f
                is Touch -> x in 0f..1f && y in 0f..1f
                is Key -> true
                is Text -> text.isNotEmpty() && text.length <= SCREEN_TEXT_LIMIT
                is Scroll ->
                    x in 0f..1f && y in 0f..1f && right in -SCREEN_SCROLL_LIMIT..SCREEN_SCROLL_LIMIT &&
                        down in -SCREEN_SCROLL_LIMIT..SCREEN_SCROLL_LIMIT && (right != 0f || down != 0f)
            }
}

/** Highest preference among viewers wins. Congestion may still reduce the source rate. */
enum class ScreenQuality { PERFORMANCE, BALANCED, QUALITY }

/** Pictures of and input to one screen, the same for a screen of this computer and of another. */
interface DeviceScreenIo {
    /**
     * Each collection first receives the latest picture, then every new one. The screen is read
     * only while someone collects; a slow collector misses pictures instead of delaying them.
     */
    val frames: Flow<ScreenPicture>

    /**
     * The screen as video, recorded only while someone collects. Each collection starts with a key
     * frame: a collector that joins makes the recording start again, which gives every collector a
     * new key frame at that moment. A collector that falls behind is given nothing more until the
     * next key frame, which is then made for it. Nothing arrives while the screen does not change.
     * Empty where a screen has no video.
     */
    val video: Flow<ScreenVideoUnit>
        get() = kotlinx.coroutines.flow.emptyFlow()

    /** The largest requested quality is shared by all viewers of a single recording. */
    fun videoAt(hd: Boolean): Flow<ScreenVideoUnit> = video
    fun videoAt(quality: ScreenQuality): Flow<ScreenVideoUnit> = videoAt(quality == ScreenQuality.QUALITY)

    /** A slow delivery path or oversized frame can require a smaller recording. */
    fun videoCongested() = requestKeyFrame()

    /**
     * Asks for a new key frame, for a receiver that could not use a frame. Granted at most about
     * once a second; more requests in that time count as one.
     */
    fun requestKeyFrame() {}

    /**
     * Queues the event and returns; it does not wait for the screen to react. An event that is not
     * [ScreenInput.acceptable] is ignored. A screen of this computer always takes input: whether
     * another device may control it is decided by the sharing side before it calls this. A touch
     * left down when its sender goes away is ended by whoever forwarded it, with
     * [TouchPhase.CANCEL].
     */
    suspend fun input(event: ScreenInput)
}

/** Whether the tools that read an emulator's screen were found, and what is missing if not. */
data class ScreenToolStatus(val available: Boolean, val message: String)

/** Emulator screens of the computer this application runs on; nothing here uses the network. */
interface DeviceScreenHost {
    /** Saved Android virtual devices, never physical devices or arbitrary command strings. */
    suspend fun stopAvd(serial: String, name: String, allowed: suspend () -> Boolean = { true }): Unit =
        throw SyncFailure("Stopping emulators is unavailable.")
    suspend fun savedAvds(): List<String> = throw SyncFailure("Android CLI is unavailable.")
    suspend fun startAvd(id: String, headless: Boolean, allowed: () -> Boolean = { true }): Unit = throw SyncFailure("Android CLI is unavailable.")

    /** A new value whenever an emulator starts, stops or changes its screen size. */
    val screens: StateFlow<List<DeviceScreen>>

    /** Completed listings only. A host whose initial state is a placeholder overrides this. */
    val listings: Flow<List<DeviceScreen>> get() = screens

    /** Null once the emulator is gone. */
    fun io(id: String): DeviceScreenIo?

    /** Starts the tools once to see that they answer. */
    suspend fun tools(): ScreenToolStatus

    /**
     * Uses the Android tools in [toolsPath], or finds them in the usual places when it is null.
     * Answers from what is on disk, without starting anything. Emulators listed with the tools
     * used before are forgotten.
     */
    suspend fun locate(toolsPath: String?): ScreenToolStatus
}

/** Floating window bounds in desktop logical pixels. A monitor left of the primary has negative x. */
data class EmulatorWindowBounds(val x: Int, val y: Int, val width: Int, val height: Int, val onTop: Boolean)

/** Emulator choices of this device (ADR-039). Everything is off unless chosen. */
data class DeviceScreenPreferences(
    /** This computer's running emulators are offered to the account's other devices. */
    val offer: Boolean = false,
    /** Those devices may tap, swipe and type. Needs [offer]. */
    val control: Boolean = false,
    /** Folder of the Android tools when the user set it by hand; null to find it automatically. */
    val toolsPath: String? = null,
    /** The emulator pane below the terminal instead of beside it. */
    val paneStacked: Boolean = false,
    /** The terminal's part of the split, from [SCREEN_PANE_SHARE_MIN] to [SCREEN_PANE_SHARE_MAX]. */
    val paneShare: Float = 0.6f,
    val windows: List<String> = emptyList(),
    val windowBounds: Map<String, EmulatorWindowBounds> = emptyMap(),
    val allowStarts: Boolean = false,
    val appAccess: Map<DesktopApp, AppAccess> = emptyMap(),
)

/** Kept in the workspace's local database only: never synchronized, never in the outbox. */
interface DeviceScreenSettings {
    suspend fun load(): DeviceScreenPreferences

    suspend fun save(preferences: DeviceScreenPreferences)
}

/** An emulator screen another device of the account offers to this one (ADR-039). */
data class RemoteScreen(
    val sourceDeviceId: String,
    val sourceName: String,
    val id: String,
    val title: String,
    val width: Int,
    val height: Int,
    /** This device may tap, swipe and type while watching. */
    val control: Boolean,
)

data class ScreenSharingStatus(
    /** Screens other devices offer to this one. */
    val remote: List<RemoteScreen> = emptyList(),
    /** This device's own screens that are watched now: screen id to the names of the devices watching. */
    val watched: Map<String, List<String>> = emptyMap(),
    /** False while the server is too old for screens or there is no connection. */
    val available: Boolean = false,
    /**
     * True once the list for [remote] has arrived on the connection that is open now. Until then
     * an empty [remote] says nothing about what other devices offer: the connection may be down
     * or only just open.
     */
    val listed: Boolean = false,
)

/**
 * Showing this computer's emulators to the account's other devices and watching theirs. Takes
 * part in the stream terminal sharing keeps; nothing is stored, and nothing is captured until a
 * device watches.
 */
interface ScreenSharing {
    val status: StateFlow<ScreenSharingStatus>

    /**
     * The choices of this device: whether its running emulators are offered, and whether the
     * devices they are offered to may control them. Both off stops everything at once.
     */
    suspend fun allow(offer: Boolean, control: Boolean)

    suspend fun disconnectAll() = allow(false, false)

    /**
     * Access to a remote screen. Collecting [DeviceScreenIo.video] starts watching and cancelling
     * it stops; the flow ends when the screen is withdrawn. Input reaches the source only while
     * watching and while the screen allows control. A remote screen has no still pictures.
     */
    fun view(remote: RemoteScreen): DeviceScreenIo
}


/** A single PC-approved window for this session. Its opaque ID is never reused. */
data class WindowOffer(val screen: DeviceScreen, val control: Boolean, val io: DeviceScreenIo)

enum class DesktopApp(val label: String) {
    TELEGRAM("Telegram"), CHROME("Chrome"), CHROMIUM("Chromium"), STUDIO("Android Studio")
}

enum class AppAccess { OFF, VIEW, CONTROL }

data class TerminalFolder(val path: String = "", val writable: Boolean = false)

interface TerminalCommands {
    suspend fun serve(folder: () -> TerminalFolder, handle: suspend (String) -> String)
}

interface ApplicationWindows {
    suspend fun open(app: DesktopApp, control: Boolean) { error("Unavailable") }
    val active: StateFlow<WindowOffer?>
    /** Returns when the picker or its sharing session closes. */
    suspend fun choose()
    fun stop()
}
