# Android emulator pane in Terminals

2026-11-30. Architect design for ADR-039. The owner said on 2026-12-01 to implement it; the local part of stage 1 is done, see Done at the end: the pane shows and drives an emulator of the same computer and remembers its layout. Nothing of the network part is implemented; the owner chose FFmpeg after the decoder spike, and the pane now shows the emulator's video locally (see "Local video" at the end). The network part is implemented (see "Network part" at the end); the server has to be rebuilt before it can be used, and acceptance between two computers is open. It extends the terminal sharing of ADR-026 and the remote typing of ADR-033 and reuses their stream, relay, permission and audit patterns.

## Saved virtual devices (December 2026)

This extends the original ADR-039 scope to include starting existing Android virtual devices. The Android CLI lists profiles and launches normal or headless instances. ADB remains responsible for live screens and input. Only IDs validated against a fresh offline listing may start. The host supplies the CLI arguments directly and accepts no user-supplied launch flags.

Protocol 4 relays advertise `emulatorStarts` in Hello. Separate opt-in offers populate `emulatorHosts` for confirmed peers. The encrypted start exchange uses a distinct `avd` handshake context, a separate request slot and a longer boot timeout. Older relays receive no emulator start offers. The host authorizes discovery and launch for this session, independently of terminal start or screen control. Disabling emulator sharing removes the offer. No automatic retry of a launch occurs after a transport failure.

## What the user gets

In **Terminals** a button splits the screen. One side keeps the terminal, the other shows a running Android emulator of the chosen computer, and the user can tap, swipe and type into it.

```
┌ Terminals ───────────────────────────────────────────────────────────┐
│ [PC: build] [PC: logs] [+]                         [ Split ▾ ] [ ⚙ ] │
├──────────────────────────────────────┬───────────────────────────────┤
│                                      │ PC · Pixel_10_Pro ▾   2 fps   │
│  $ ./gradlew installDebug            │ ┌───────────────────────────┐ │
│  > Task :app:installDebug            │ │                           │ │
│  Installed on 1 device.              │ │      emulator screen      │ │
│  $ _                                 │ │                           │ │
│                                      │ └───────────────────────────┘ │
│                                      │  ◁ Back   ○ Home   □ Recents  │
└──────────────────────────────────────┴───────────────────────────────┘
```

- The divider can be dragged; the split can be side by side or stacked; the emulator pane can be closed. The choice is remembered per device.
- On a narrow window or a phone the two parts become two tabs instead of a split.
- The pane header names the computer and the emulator, and shows "view only" when control is not allowed there.
- The emulator pane is ordinary Compose content (a picture), so menus and dialogs draw over it normally. Only the terminal side keeps the native-widget rule from the spike. The two never overlap.

## Measurements on the development PC

Read-only, 2026-11-30, emulator `emulator-5554` (API 37, 1080×2400), adb 37.0.1:

| Check | Result |
|---|---|
| One screenshot through `adb exec-out screencap -p` | 0.39 to 0.42 s, about 770 KB PNG |
| Live video through `adb exec-out screenrecord --output-format=h264 -`, 3 s | 465 KB, about 1.2 Mbit/s |
| Tools present | `adb`, `emulator`, the `android` CLI; `ffmpeg` also happens to be installed |

Consequences: still pictures cannot exceed about 2.5 per second, and a PNG is larger than the relay's 512 KiB frame limit, so pictures must be scaled and re-encoded on the source. Smooth motion needs the video path.

## Permissions (source computer, Settings → Terminals on this device)

Per device, stored in the workspace's local database, never synchronized, all off by default:

| Setting | Effect |
|---|---|
| **Show this computer's Android emulators to my devices** | Running emulators appear on the account's other devices. Nothing is captured until one of them opens the pane. |
| **Let my devices control them** | Taps, swipes, keys and text are accepted. Needs the first setting. |
| **Android tools location** | Found automatically (`ANDROID_HOME`, `ANDROID_SDK_ROOT`, the default SDK folders on Linux and macOS, then `PATH`); can be set by hand. Shows the adb version found, or what is missing. |

No prompt per use, because the computer is unattended (same reasoning as ADR-033). While an emulator is watched or controlled, the source shows it in Terminals with the device name. A local log records each watching and control period (device, emulator name, start, end, number of input events), never pictures or typed text; it joins the existing terminal log and its bound.

Everything ends at once when a setting is switched off, the emulator stops, the workspace logs out, the app closes or the device is revoked.

## Scope

- Emulators only: adb serials of the form `emulator-<port>`. A physical phone attached to the computer is never listed. (This PC has one attached over wireless adb; it must stay invisible.)
- No starting or stopping of emulators. A shared terminal with typing already does that: `emulator -avd <name> -no-window`.
- No sound, no clipboard transfer, no file drop, no rotation control in stage 1.
- At most two emulators offered per computer and four watchers per emulator.

## Design

### Contracts (`:shared:domain`)

Parallel to the terminal contracts, so local and remote look the same to the screen:

- `DeviceScreen(id, title, width, height, running)`.
- `DeviceScreenIo`: `frames: Flow<ScreenPicture>` (encoded picture plus its size and a sequence number; a late collector gets the latest picture first) and `input(event: ScreenInput)`.
- `ScreenInput`: touch down, move, up with coordinates as fractions of the screen; a key from a fixed list (Back, Home, Recents, Power, volume, Enter, Delete, arrows); text.
- `DeviceScreenHost`: `screens: StateFlow<List<DeviceScreen>>`, `io(id)`, and tool status.
- Preferences and audit kinds added next to the terminal ones.

Flows and suspend functions throughout, no callbacks.

### Source adapter (`:platform:desktop`, Linux and macOS)

`AdbScreenHost`:

- Finds adb; lists emulators by following adb's device list; reads each emulator's name and screen size.
- **Capture runs only while someone collects `frames`.** Stage 1: screenshot, scale so the longer side is at most 1280, encode as JPEG with the JDK, target under 150 KB. Skip sending when the picture did not change.
- **Input** through one long-lived `adb shell` per emulator instead of a process per event. Fractions are converted to pixels on the source. Every value that reaches the shell is a number or an entry of the fixed key list. Text goes through one escaping function with its own tests; anything it cannot represent is dropped. This is the only place viewer data meets a shell.
- adb is called with an argument list, never through a host shell.

### Wire and relay (`:shared:protocol`, `:server`)

The existing stream (one per device) carries a new kind of shared item; a second stream is not possible because the relay replaces an older stream of the same device. Protocol version 3; older peers simply do not see screens.

| Frame | Direction | Content |
|---|---|---|
| `ScreenPublish` / `ScreenUnpublish` | source → relay | id, title, size, control allowed, recipients |
| `ScreenPicture` | source → relay → viewer | sequence number, format, picture |
| `ScreenInput` | viewer → relay → source | one input event |
| `Directory` | relay → device | gains the list of screens |
| attach, detach, viewer attached/detached, closed | as for terminals | gain the item kind |

Relay rules:

- Same account and recipient checks as terminals; `ScreenInput` is forwarded only from an attached recipient while the source published the screen with control allowed. The source checks its own setting again.
- **Latest picture wins.** For each viewer the relay holds at most one waiting picture per screen and replaces it when a newer one arrives. A slow viewer sees fewer pictures, never a growing delay, and terminal frames are not pushed out by pictures.
- Limits: picture at most 256 KiB, input events rate limited per viewer, nothing logged, nothing stored.

Stage 1 keeps the existing text frames with base64. A binary frame format is decided in stage 2, where the data rate makes it matter.

### Client relay component (`:shared:data`)

The stream is owned by `DesktopTerminalSharing` today. Screens need the same stream, so the stream ownership is separated from the terminal logic first, as a refactoring step with no behaviour change, and a sibling component handles screens. Reconnect, republish and "keep watching through a reconnect" behave as for terminals.

### Presentation and UI

- `TerminalsPresenter` state gains the screens list, the pane's selection and the split layout; intents for open, close, choose, layout and input.
- `TerminalsScreen`: split container with divider and the tab fallback; the pane is a Compose image with pointer and key handling that produces `ScreenInput`. Keys go to the pane only while it has focus, shown by a visible focus ring, so typing never lands in the wrong side.
- Accessibility: the pane has a name and state ("Pixel_10_Pro on PC, view only"); Back, Home and Recents are real buttons reachable by keyboard; the picture itself cannot be described to a screen reader, which is stated in the design notes.
- Settings group as described above.
- Design the split, the pane and the settings in `docs/design/prototype.html` first.

## Stages

**Stage 1 — pictures, no new dependency**

1. Domain contracts and the text-escaping function with tests.
2. `AdbScreenHost` with a fake adb for tests; a manual run against a real emulator.
3. Local pane: split view showing an emulator of the same computer. Useful by itself and proves capture and input before any network work.
4. Stream ownership refactoring.
5. Protocol 3, relay rules and tests: not a recipient, control not allowed, latest-picture-wins with a stalled viewer, terminal frames unaffected, revocation.
6. Sharing component, settings, source indicator and log.
7. Remote pane, acceptance PC → Mac: pictures per second, tap-to-picture delay, a reconnect, both settings switched off mid-use.

Expected result: about two pictures per second. Enough to see an install, read a screen and tap through an app; not enough for scrolling or animation.

**Stage 2 — smooth**

Starts with a spike, outside the repository, that measures three candidates on the PC and the Mac:

| Candidate | For | Against |
|---|---|---|
| Emulator video (H.264) sent as is, decoded on the viewer | Lowest data rate, smooth | Needs a decoder on every viewer: system ones on iOS and Android, but a new heavy dependency or an external tool on the desktop app |
| Same video turned into pictures on the source by a system `ffmpeg` when present | Viewers stay as in stage 1; no bundled dependency | Needs `ffmpeg` on the source, higher data rate, added delay |
| The emulator's own control interface | Fast pictures and proper touch input, what the IDE uses | New dependencies; details must be confirmed in the spike, not assumed here |

The spike reports pictures per second, delay from tap to change, data rate and CPU load, and whether the recording time limit of `screenrecord` can be lifted on current emulators. The choice, any dependency and the binary frame format are then recorded as an amendment to ADR-039.

## Stage 2 spike results

2026-11-30, development PC (elementary OS, X11, 12 CPU threads), adb 37.0.1, emulator 37.2.12, system `ffmpeg` 6.1.1. Throwaway scripts outside the repository; no project file other than this one changed. Screen changes were produced with the notification shade, which leaves the emulator as it was. **The Mac was not measured.**

| Check | Result |
|---|---|
| `screenrecord --time-limit 0` | Accepted; the three-minute limit can be lifted on this emulator. |
| Raw H.264 from the emulator: delay from a screen change to the first bytes on the PC | 68 to 179 ms over 8 changes. |
| Raw H.264 data rate during animation, 720×1600 at a 4 Mbit/s setting | 2.3 to 3.2 Mbit/s (one run reached 6 Mbit/s for a second). |
| Video turned into JPEG pictures by `ffmpeg` on the source: delay from a screen change to a finished picture | 79 to 139 ms once running. |
| Pictures per second during a continuous 4 s movement | 14 to 16. |
| Picture size and data rate, 720×1600 | 36 KB and 4.4 Mbit/s at higher quality; 26 KB and 3.4 Mbit/s at lower quality. |
| Picture size and data rate, 1080×2400 | 59 KB and 6.7 Mbit/s. |
| CPU for `adb` plus `ffmpeg` | About 8 ms per picture at 720×1600, 17 ms at 1080×2400. |
| An emulator started with `-no-window -read-only` | Booted in 16 s and delivered video and screenshots normally. |
| The emulator's own control interface | Not measured. It listens on a local port and requires a signed token; a client needs new libraries on the source. |
| Decoding H.264 on the viewer | Not measured; it needs a decoder library in the desktop application. |

Two findings that shape the design:

- **Nothing is sent while the screen is still, and the converter needs data before its first picture.** With a still screen the first picture took about 7 s. The first and any still picture must therefore come from a screenshot (stage 1 path), with video taking over when the screen moves. Tuning the converter's start is implementer work; two attempts with low-delay options made it worse, not better.
- **Pictures cost little more than video here.** At these settings the JPEG stream is about 3.4 to 4.4 Mbit/s against 2.3 to 3.2 Mbit/s for the video itself. That difference does not justify a decoder in every viewer on a home network.

One unexplained event: the owner's running emulator disappeared during the first raw-video test, with no crash record. A second emulator went through the same tests five times without a problem. Whether the test caused it is not known; the acceptance run must watch for it.

### Recommendation

Use the video turned into pictures on the source, with the screenshot path for the first and still pictures:

- Viewers stay exactly as in stage 1 (they show JPEG pictures), so the desktop, iOS and Android clients need nothing new and no library is bundled.
- The source needs a system `ffmpeg`. Settings show whether it was found; without it the pane works at the stage 1 speed of about two pictures per second.
- Default 720 pixels wide at the lower quality: about 15 pictures per second, 3 to 4 Mbit/s, roughly a tenth of a second behind the emulator before the network.
- Pictures at this rate must not travel as base64 text. Stage 2 adds binary frames for pictures to the stream; this is the protocol change to design next.
- Sending the video itself stays possible later for the public server (ADR-031), where data rate costs money.

Because stage 1 is the fallback of this design and not a throwaway step, both stages are built; the order becomes: stage 1 local pane, then the video path locally, then the network part once with binary picture frames.

## Owner decision, 2026-11-30: send the video itself

The owner chose real video over pictures made on the source. This replaces the recommendation above. The spike numbers stay valid: the emulator's H.264 arrives 68 to 179 ms after a screen change at 2.3 to 3.2 Mbit/s for 720×1600.

What it gains: the lowest data rate (it can be set lower than measured), a higher frame rate than the 15 pictures per second of the converted path, no `ffmpeg` needed on the source, and a stream that is already right for a public server (ADR-031).

What it changes in this design:

- **Every viewer needs an H.264 decoder.** iOS and Android have one in the system. The desktop application (Linux and macOS, both on the JVM) has none; this is the open point below.
- **Frames are no longer independent.** "Latest picture wins" cannot be used: dropping a frame damages every following one until the next key frame. The relay rule becomes: when a viewer falls behind, drop everything for that viewer up to the next key frame and tell the source; the source restarts the recording for a fresh key frame when asked, at most once per second.
- **Joining late.** A viewer that opens the pane needs the stream parameters and a key frame first. The source keeps the parameters and restarts the recording when a new viewer attaches. `screenrecord` cannot be asked for a key frame while running; the cost of a restart must be measured.
- **Still screen.** No frames arrive while nothing moves. The viewer keeps the last decoded frame. Whether the recording sends a first frame immediately on start was not isolated in the spike and must be checked; if not, the first picture comes from a screenshot.
- **Wire.** Binary frames on the stream carrying H.264 access units with a key-frame flag and a sequence number; protocol version 3 as planned. Limits per unit and per second replace the picture limits.
- **Stage 1 (screenshots) stays** as the first step and as what is shown before the first key frame; it is no longer a long-term mode.

### Open point: the decoder in the desktop application

| Option | For | Against |
|---|---|---|
| A decoding library bundled with the application | Nothing to install on the viewing computer | New dependency with native parts for each platform, larger package, licence to check before it is accepted (as was done for the terminal library) |
| A system `ffmpeg` on the viewing computer, run as a separate program | No bundled dependency; same pattern as other system tools the app uses | The user must install it on every viewing desktop, including the Mac; the start delay seen in the spike (about 7 s on a still screen) must be solved |
| The operating system's own decoder, called directly | No bundle, hardware decoding | Two separate native integrations (Linux, macOS) to write and maintain; the most work |

Architect's preference: the bundled library, because the owner's goal throughout has been that nothing needs setting up on the device that connects. It needs a second short spike before it is accepted: decode the recorded emulator stream inside a Compose window on Linux and on the Mac, and report frames per second, delay, package size and the licence of the exact artifacts.

### Revised order

1. Stage 1 as written (contracts, adb host, local pane with screenshots, permissions).
2. Decoder spike on Linux and macOS; owner accepts the dependency or picks another option.
3. Local video: recording, decoder, pane; measure restart cost and first-frame behaviour.
4. Stream refactoring, protocol 3 with binary video frames, relay key-frame rule, tests with a stalled viewer and a late joiner.
5. Remote pane and acceptance PC → Mac.

## Risks and assumptions

- **Remote control of the emulator is a new way into the computer.** The escaping function, the fixed key list and the double enforcement are the protection; they need the reviewer role and tests that try shell characters in text.
- **Private content.** An emulator can show signed-in accounts and messages. The settings text must say that everything visible in the emulator is sent to the user's other devices through the server.
- **Speed of stage 1 may disappoint.** Two pictures per second is the measured ceiling of the screenshot path on this PC. If that is not acceptable even as a first step, start with the stage 2 spike instead.
- **Tap delay** in stage 1 is at least one capture interval (about half a second).
- **Assumed, not verified:** the same capture speed on the Mac; adb behaviour with several emulators; that a long-lived `adb shell` accepts input commands fast enough; emulator behaviour with `-no-window` for capture.
- **iOS and Android viewers** show pictures with no extra work in stage 1; they come with those clients.
- **Public server (ADR-031):** pictures and control passing through an internet-facing server must be reviewed again before the feature is offered there.

## New and changed files (expected)

| Module | Files |
|---|---|
| `:shared:domain` | new `DeviceScreens.kt` |
| `:platform:desktop` | new `AdbScreenHost.kt`, `AdbTools.kt` |
| `:shared:protocol` | `Terminals.kt` extended |
| `:server` | `TerminalRelay.kt` and routes extended; no migration |
| `:shared:data` | stream ownership split out; new screen sharing component; local settings and log storage (SQLite migration) |
| `:shared:presentation`, `:shared:ui` | presenter, `TerminalsScreen`, new pane composable, settings group |
| `:apps:desktop` | wiring |

## Done

### Stage 1, step 1: contracts and text escaping (2026-12-01)

- `:shared:domain`, new `DeviceScreens.kt`: `DeviceScreen`, `ScreenPicture`, `ScreenInput` (touch with a phase and fractions, a key from the fixed list `ScreenKey`, text), `DeviceScreenIo` (`frames` as a flow, `input` as a suspend function), `DeviceScreenHost`, `ScreenToolStatus`, `DeviceScreenPreferences` and `DeviceScreenSettings`. `ScreenInput.acceptable` rejects a position outside the screen or not a number and an empty or oversized text.
- `:platform:desktop`, new `AdbTools.kt`: `adbTextArguments(text)` turns typed text into single-quoted shell words for `input text`. Only printable ASCII is kept; a quote is written as `'\''`; a percent sign is never followed by "s" in one piece, because `input text` reads "%s" as a space; pieces hold at most 200 characters.
- Differences from the design above: the touch phases gained `CANCEL` (review). The log kinds are not added yet: they come with the log in step 6, so that no stored value or screen has to know them before they are used.
- Tests: `DeviceScreensTest` (3), `AdbToolsTest` (6). The words are handed to a real `/bin/sh` on the build machine, as a command line and as lines on standard input; shell syntax in the text runs nothing. `./release-checks.sh clients` passes.
- Not checked: Android's own shell (`mksh`) and the real `input text`; both come with the manual run of step 2.

Independent review of this step: no break-out found. Fixed: who decides about control (a screen of this computer always takes input; the sharing side checks the setting), the missing `CANCEL` phase, `input` documented as queueing, tests for words written as lines of a shell and for the piece boundary.

For step 2, from the review:

- Start the shell with `adb shell -T`, so no terminal line handling applies.
- Never write `input text` without a word (a text with nothing typeable gives no piece); keep all pieces of one text together so touches do not land between them.
- Give each `input` line its own empty standard input, so it cannot read lines meant for the shell.
- Never pass an id from a viewer to `adb -s`; look it up in `screens`. A reused emulator port can be another emulator.
- A position of exactly 1 must become the last pixel, not one past it.
- The relay limits text by bytes, not characters.
- The picture type has no key-frame flag; the video stage will extend it.

### Stage 1, step 2: the adb host (2026-12-01)

- `:platform:desktop`, new `AdbScreenHost.kt`: finds adb, lists the running emulators, reads a screen while it is watched and sends input through one shell per emulator.
- **Only emulators.** A serial is taken only when it is exactly `emulator-<port>` in state `device`. `io(id)` is a lookup in what the host listed itself; no id from outside reaches adb. adb is always called with an argument list.
- **Nothing runs unasked.** Emulators are looked for every 3 seconds while the list is collected; when nobody collects it, everything is forgotten. A screen is captured only while its pictures are collected.
- **Pictures.** Screenshot, scaled to at most 1280 on the longer side, JPEG, at most 150 KB (smaller and coarser until it fits). An unchanged screen is not sent again. The sequence number keeps counting across a pause.
- **Input.** A touch becomes one command when the finger lifts: a tap, or a swipe that lasts as long as the touch did (which also gives a long press). Keys are the fixed list. Text goes through `adbTextArguments`. A full queue drops the event.
- Tests: `AdbScreenHostTest` (9 with a script standing in for adb, 1 opt-in against a real emulator with `ULTIMA_EMULATOR_TEST=true`). `./release-checks.sh clients` passes.

Manual run, 2026-12-01, development PC, emulator `Medium_Phone_API_37.0` (API 37, 1080×2400) started with `-no-window -read-only` and stopped afterwards; the phone attached to the PC was never addressed:

| Check | Result |
|---|---|
| The quoted words written as lines into `adb shell -T` (Android's `mksh`) | Each arrived as itself, including a quote, a trailing backslash, `$(id)`, backticks and a leading dash |
| `input text` in a real text field | `'it'\''s 100%'` then `'sure a b'` typed `it's 100%sure a b`; `%s` typed a space; a leading dash was typed |
| One screenshot | 0.5 to 0.6 s, about 1 MB as PNG |
| The host's first picture | 576×1280 JPEG, 48 KB, 0.7 s after asking |
| Pictures after a swipe | 3 within about 2 s |
| `input keyevent`, `input tap` through the open shell | 0.01 to 0.03 s |
| `input swipe` of 300 ms | 0.9 s |
| `input motionevent DOWN` / `UP` | about 0.1 s each |

`input motionevent` is fast enough to follow a finger; stage 1 keeps the simpler tap and swipe, and live dragging can use it later.

Independent review of this step: no way to another device or into a shell found. Fixed: a failed `adb devices` no longer forgets every emulator; the pictures of a forgotten emulator end instead of waiting for ever; a picture that cannot be read no longer stops the pictures; the sequence number no longer restarts; emulators are forgotten when the list is not watched, and an emulator whose name or size changed on the same port is treated as a new one; the size limit is enforced; a tap allows the finger a fiftieth of the screen; adb is only taken from an absolute folder; no temporary files per picture.

For the later steps, from the review:

- Two viewers share one touch state per emulator; the relay must let one device control at a time, or a touch needs an id.
- Before the first picture the size comes from `wm size`, which does not follow rotation.

### Stage 1, step 3: the local pane (2026-12-01)

- **Terminals** has a chip **Emulator**. It opens a pane beside the terminal that shows a running emulator of this computer; a click or drag on the picture, the keyboard while the picture has the focus, and the buttons **Back**, **Home** and **Recents** go to the emulator.
- The pane can be side by side or stacked (**Stack** / **Side by side**), and the border can be dragged. In a window narrower than 620 dp the terminal and the emulator take turns behind two tabs.
- Emulators are looked for only while the pane is open, and a screen is read only while it is shown. Closing the pane stops both.
- The pane says what is missing: Android tools not found, or no emulator running (with the command to start one, and that a phone is never shown).
- `:shared:presentation`: `TerminalsPresenter` takes an optional `DeviceScreenHost`; state `EmulatorPaneState`; intents `Pane`, `ArrangePane`, `ChooseScreen`, `ScreenEvent`; `frames(id)` for the picture.
- `:shared:ui`: new `EmulatorPane.kt`; `TerminalsScreen.kt` gains the chip, the split and the divider. The picture itself is drawn by the application through a slot, as the terminal is, so this module stays free of picture decoding.
- `:apps:desktop`: new `EmulatorPicture.kt` (decodes off the UI thread); the session creates one `AdbScreenHost` and closes it with the workspace.
- Tests: `TerminalsPresenterTest` (4 new), `TerminalsScreenTest` (3 new), `EmulatorPictureTest`. `./release-checks.sh clients` passes.

Not done in this step, against the design above:

- The split, its layout and the chosen emulator are not remembered after the application closes. They come with the settings storage in step 6.
- No prototype update: the design was made in code and is shown in the test screenshot `kmp/shared/ui/build/reports/screens-terminals-emulator.png`.
- Typing is Latin letters, digits and signs only (what `input text` can type); the pane says so.

Not checked: the pane in the running application. The tests draw the pane with a stand-in picture; the adb host was checked against a real emulator in step 2; the two together were not run.

**To check by hand before relying on it** (review finding, could not be settled by reading): keyboard focus between the native terminal and the pane. Type in the terminal, click the emulator picture and type, then click the terminal and type. Each time the keys must go where the focus ring is.

Independent review of this step: no high finding. Fixed: a rotated emulator was drawn squashed (the box now takes its shape from the picture); switching emulators kept the previous picture; reopening the pane lost the choice and said "no emulator" before the first look had answered; the border position and the chosen tab reset on a layout change.

Left as is:

- A change of layout puts the terminal widget into a new place in the window; its content is kept by the application's widget cache, and it takes the focus again.
- The border is moved with the pointer only.
- Any mouse button taps; the wheel does nothing.
- Each decoded picture is freed by the garbage collector, not at once.

### Stage 1: the pane's memory and the tools folder (2026-12-01)

The part of "permissions" in the revised order that has a use before anything is shared.

- **Remembered on this device:** side by side or stacked, and where the border is. Not remembered: that the pane was open. It starts closed, so the application starts no adb process by itself.
- **Settings → Features → Android emulator beside the terminal:** the row **Android tools location** shows what was found, takes a folder (the SDK or its `platform-tools`) and applies it at once; an empty field means "find them". Shown only where emulators can be shown and Terminals is not hidden.
- Stored in the existing local table `device_setting` (keys `emulator.*`), so no migration was needed. Never synchronized.
- `:shared:data`, new `SqlDeviceScreenSettings.kt`. `DeviceScreenHost.locate(toolsPath)` looks for the tools on disk without starting them; `AdbScreenHost` can change its adb while running and forgets what the previous one listed.
- **Not built yet, on purpose:** the two switches "Show this computer's Android emulators to my devices" and "Let my devices control them". Their values have a place in the store and read as off; the switches come with the step that makes them do something, so no switch is shown that changes nothing.
- Tests: `DeviceScreenSettingsTest`, one more case each in `TerminalsPresenterTest`, `AdbScreenHostTest` and `SettingsScreenTest`. `./release-checks.sh clients` passes.

Independent review: no high finding. Fixed: after a wrong folder an emulator stayed listed without a picture (the list now empties when there is no adb); the store was written from a copy read at start, which would later have written old sharing choices back (each change now starts from what is stored, and writes nothing when that cannot be read); two changes at once could end on different folders (one at a time now); a folder slow to look at held the terminals back at start. A defect found by the new test while fixing: inside the host a constructor parameter hid the field of the same name, so a changed tools folder went unnoticed by the list.

Left as is: `~` in the folder is not expanded; the status line names the full path, which stays on this device.

## Decoder spike results

2026-12-01, development PC (elementary OS, 12 CPU threads, Java 21). Throwaway programs outside the repository; no project file other than this one changed. Libraries were fetched from Maven Central into a temporary folder with the owner's word. Input: two 10-second recordings of the test emulator (`Medium_Phone_API_37.0`, started with `-no-window -read-only`) while its notification shade was opened and closed. **The Mac was not measured.**

The emulator's stream: H.264 Constrained Baseline, one key frame at the start and none after it (83 frames at 720×1600, 111 at 1080×2400 in 10 seconds, sent only while the screen changes).

| | JCodec 0.2.5 | FFmpeg 6.1.1 through bytedeco 1.5.10 |
|---|---|---|
| Kind | Pure Java, no native part | Native libraries, one set per platform |
| Size added to the package | 2.1 MB, the same for every platform | 24 MB Linux x86-64; 18.5 MB macOS arm64; 21.6 MB macOS x86-64 (the Mac bundle carries both) |
| Decode, 720×1600, per frame | median 14 ms, 95th percentile 18 ms | median 1.0 ms, 95th percentile 1.8 ms |
| To RGB, 720×1600, per frame | 3.2 ms | 0.3 ms |
| Decode, 1080×2400, per frame | median 28 ms, 95th percentile 43 ms | median 2.4 ms, 95th percentile 5.3 ms |
| To RGB, 1080×2400, per frame | 7.5 ms | 0.7 ms |
| Frames per second it can keep up with, one thread | about 58 at 720×1600, about 27 at 1080×2400 | several hundred |
| First use | No start cost measured beyond the first frames (first run up to 95 ms for one frame) | 0.24 s to load the native libraries |
| Licence | FreeBSD (two-clause BSD), from its published project file | The library reports "LGPL version 3 or later" |
| Maintenance | Last release June 2019 | Current |
| A broken stream | A Java exception (seen once in the spike, from the harness reusing a buffer) | A native decoder: a fault there can take the application down |

Correctness of JCodec: frames 0, 40 and 82 of the 720×1600 recording were compared with the same frames from FFmpeg. They agree to 46.5 to 49.8 dB (PSNR) after conversion to RGB, which is no visible difference. The two convert colours slightly differently, so the comparison cannot show whether the small drop at the last frame is drift; a longer recording should be compared in the acceptance run.

Restart and first frame, which the design had left open:

| Check | Result |
|---|---|
| A recording started on a **still** screen | First bytes and the key frame after 0.10 s, three times in a row; the key frame is about 40 KB at 720×1600 |
| A recording started, then movement after 1.5 s | Frames follow 0.10 to 0.18 s after the input command was sent |
| Key frames while recording | Only the first one |

Consequences for the design:

- **A restart is cheap.** Giving a late viewer a key frame, or recovering a viewer that fell behind, costs about a tenth of a second. The rule "restart at most once per second" stands.
- **No screenshot is needed for the first picture.** The recording itself delivers a full picture at once, also when nothing moves. Screenshots stay only as what a viewer without a decoder would use; with a decoder in every client they are not needed for video at all.
- **A viewer that joins late cannot use the running stream**, because there is no second key frame; the restart is the only way, as assumed.

### Recommendation

JCodec for the desktop application, at 720 pixels wide.

- Nothing native: the same 2 MB for Linux and macOS, no per-platform packaging, and a broken stream ends in an exception instead of a fault in native code. The stream comes through the server, so this matters.
- Fast enough: 17 ms a frame at 720×1600 leaves room for 30 frames a second on one thread. At the emulator's full 1080×2400 it would not, so the source records at 720 wide, which is also what the data-rate measurements used.
- The stream is Constrained Baseline, the simplest profile, which is what an old decoder handles best. If a future emulator sends another profile, the pane must say so and fall back to still pictures; the stage 1 path stays for that.
- Risks to accept: the library has had no release since 2019, so defects in it are ours to work around; not measured on the Mac (pure Java, so it is expected to work, at unknown speed); correctness checked on three frames only.

FFmpeg remains the alternative when speed at full resolution matters more than package size and the licence terms of LGPL 3 are acceptable for distribution.

To run the same measurement on the Mac: copy the two recordings and the two small programs from the spike folder, and run `java -cp "lib/*" JcodecSpike.java rec720.h264 rec1080.h264`. The owner's word on the dependency is needed before any of it enters the project.

## Owner decision, 2026-12-01: FFmpeg

The owner chose FFmpeg over the proposed JCodec. Recorded in ADR-039 with what it brings: a native part per platform (24 MB in the Linux package, 40 MB in the Mac bundle), LGPL version 3 or later, and two points left for the release check: the further libraries the Bytedeco build links into FFmpeg are pointed to in the notices but not listed one by one, and H.264 patents are the owner's to assess before distributing outside personal use.

## Local video (2026-12-01)

Step 3 of the revised order. The pane beside the terminal shows the emulator's video; still pictures remain as the fallback.

- **Dependency:** `org.bytedeco:ffmpeg` 6.1.1-1.5.10 and `org.bytedeco:javacpp` 1.5.10 in `:platform:desktop`. The Linux native part comes with the module; the Mac bundle leaves it out and takes the two macOS ones. Licence notices added next to the existing LGPL and GPL texts.
- **Domain:** `ScreenVideoUnit` (sequence number, key-frame mark, the frame's bytes), `DeviceScreenIo.video` and `requestKeyFrame()`.
- **Recording** (`AdbScreenHost`): one `screenrecord` for everybody who watches, at 720 pixels on the shorter side and 4 Mbit/s, only while somebody watches. Whoever joins, falls more than about a second behind, or could not decode a frame gets a key frame by a restart of the recording, at most once a second. `H264Units` cuts the stream into frames; because the end of the last frame is only known when the next begins, it is handed on after 25 ms of silence, or a still screen would never show its last picture.
- **Decoder** (`H264Decoder`): FFmpeg through the bindings, one stream, to four bytes a pixel. A damaged frame is refused instead of painted over, so the caller asks for a key frame. Picture size is limited before memory is reserved.
- **Pane** (`EmulatorPicture.kt`): video when the decoder loads and frames come; still pictures fill in after 3 seconds without a video picture and stop at the first one; after five frames in a row that cannot be decoded video is given up for still pictures.
- Tests: `EmulatorVideoTest` (7: cutting into frames however the bytes arrive, the last frame held back, decoding a real recording, refusing damaged frames, the recording's life with one and two watchers), `EmulatorPictureTest` (3 new), the opt-in real-emulator check extended with video. `./release-checks.sh clients` passes.

Manual run on the development PC, emulator `Medium_Phone_API_37.0` started with `-no-window -read-only`, twice:

| Check | Result |
|---|---|
| First video picture after asking | 0.16 s |
| Frames on a still screen | 1 (the key frame); nothing after it |
| Frames while the notification shade moved for 8.2 s | 132 and 137, about 16 to 17 a second on average over movement and pauses |
| Decoding | 3.7 to 3.8 ms a frame, every frame decoded |
| Data | about 1.9 MB for the 10 seconds |
| Recordings left running on the emulator after their adb was ended | One or two for a moment, none 3 seconds later |

Against 2 pictures a second with screenshots. Not explained: both runs counted two key frames where one was expected, so one restart happened that nothing visible asked for; a restart costs a tenth of a second and one key frame.

Not checked: the pane with video in the running application (the tests decode the real stream, but nobody has looked at it in the window); the Mac, where the native part has never been loaded; processor load and memory while video plays.

Independent review: no high finding for the local step. Fixed: a frame cut in two by a pause in the stream was painted over by the decoder and stayed wrong until the next restart (now refused, and a key frame is asked for); the colour converter could be used after it was freed, and did not follow a change of pixel format; no limit on the memory a stream could make the decoder reserve; falling back to still pictures was for good even when video was merely late, and video that never decoded restarted the recording for ever; a watcher that left caused a needless restart.

Known and left:

- **Rotation while video plays** keeps the size the recording started with.
- **Each picture is copied three times** on its way to the screen (about 4.6 MB each at 720×1600). Most are skipped when the screen is slower than the stream; to measure in the running application.
- **Touches are still sent when the finger lifts** (tap or swipe). The emulator takes single touch events in about 0.1 s, so following the finger live is possible and not done yet.
- **For streams from other devices** (next step): FFmpeg 6.1.1 is from 2023 and will read data that came through the server; the size limit and the refusal of damaged frames are in place, an upgrade should be considered before the network part is offered.

## Network part

### Step 1: a second feature on the one stream (2026-12-01)

Step 4 of the revised order begins with what the design called the stream ownership refactoring. No behaviour of terminal sharing changes.

- The server keeps one stream per device and replaces an older one, so screens cannot have a stream of their own. `DesktopTerminalSharing` keeps owning the stream, its reconnects and its queue, and takes a list of `RelayPart`s (new, `RelayPart.kt`): each is served when a stream opens, with the protocol agreed for it and a `RelayLine` to send on, is cancelled when the stream ends, and is handed every frame that arrives after terminal sharing has dealt with it.
- This is smaller than moving the stream out of the class, which the design proposed: the 800 lines of reconnect, grace period and typing logic stay where their tests are. What the design wanted from the move, that a sibling component handles screens on the same stream, is what the hook gives.
- A fault in a part does not end the stream.
- Test: `TerminalSharingTest.anotherFeatureTakesPartInTheOneStreamAndIsServedAgainAfterAReconnect`, against the real relay with PostgreSQL: what a part sends reaches the server, arriving frames reach the part in order, a part that throws leaves the stream up, and after a broken connection the part is served again. `python3 backend/scripts/test-postgres.py --clients` and `./release-checks.sh clients` pass.

Asked of the owner before the next step: binary frames as the design says, or base64 inside text frames, which would have needed no second frame path and cost a third more data. **Owner decision, 2026-12-01: binary frames.**

### Step 2: protocol 3, binary video frames and the relay (2026-12-01)

Nothing offers or shows a remote screen yet; this step is the wire and the server. Terminal sharing behaves as before.

- **Protocol 3** (`TERMINAL_PROTOCOL_SCREENS`). New text frames: `ScreenPublish` and `ScreenUnpublish`, `ScreenAttach` and `ScreenDetach`, `ScreenViewerAttached` and `ScreenViewerDetached`, `ScreenKeyRequest`, `ScreenInput`, `ScreenClosed`; `Directory` gains the screens a device may watch. A peer of protocol 1 or 2 is never told of screens. A client asks for the newest protocol its features need and steps down one at a time when the server refuses, so an older server keeps terminals and typing.
- **Video as binary frames** (`ScreenVideoFrame`): a kind byte, a flag for a key frame, the frame's number, the source device, the screen and the data. The relay fills in the source device; a source cannot name another.
- **Relay rules** (`TerminalRelay`), per screen:
  - Offering, watching and input follow the terminal rules: same account, named recipients only, input only from a recipient that is watching and only while the source allows control. Input is checked for shape and passed on with only the fields of its kind.
  - **Key frames.** A viewer that joins gets nothing before a key frame. A viewer whose queue is full loses what waited and gets nothing until the next key frame; the source is asked for one, at most once a second, and asked again as long as somebody waits. A viewer that asks itself (it could not decode) is treated the same. A viewer that overflows five times in twenty seconds is told to leave, so one slow device cannot make the source start over for everybody.
  - **Video has its own queue per device,** behind text on the way out. Video cannot push out a terminal frame, and a terminal flood cannot grow a video backlog.
  - Limits: two screens a device, four viewers a screen, 400 KiB a frame, 2 MiB of video a second and screen, 120 input events a second and viewer.
  - Nothing is stored or logged.
- **Client plumbing:** the stream, the transport and the sending line carry binary frames; a `RelayPart` names the protocol it needs and receives binary frames.
- Tests: `ScreenRelayTest` (8, no database), one more in `TerminalStreamTest` (the real route with binary frames, nothing logged), `TerminalFrameTest` (3 new: the frames, the binary form, input shapes), `TerminalSharingTest` (video from one part to another through the real relay, and an older server leaving screens off). `python3 backend/scripts/test-postgres.py --clients` passes with 68 server tests and none skipped; `./release-checks.sh clients` passes.

Independent review: no way around the account, recipient or control rules found. Fixed before the commit:

| # | Finding | Fix |
|---|---|---|
| 1 | A key-frame request that came within a second of the last one was dropped for good, leaving a viewer with a frozen picture | The relay asks again with every frame somebody cannot use, so a request is made later instead of never |
| 2 | Telling a source could end its stream while the relay walked its list of screens, which broke off the handling of another device's frame and could leave a revocation half done | The lists are copied before they are walked |
| 3 | One slow viewer made the source restart its recording every second for all | A viewer that keeps overflowing is told to leave |
| 4 | A device that also watches a terminal and stops reading had its queue emptied for a terminal resync, losing screen frames it cannot ask for again | With a screen involved the stream ends and the device connects anew |
| 5 | Attaching again while watching went around the limit on key-frame requests | It counts as a request |
| 6 | Unused fields of an input event were passed on | Only the fields of its kind are |

Left as is: a client's reader drops a video frame when nobody takes it fast enough, so the viewing side (next step) must go by the frames' numbers and ask for a key frame after a gap. The protocol's `ScreenInput` frame and the domain's `ScreenInput` share a name; where both are used one is imported under another.

Next: the sharing component on both sides (a `RelayPart` that offers this computer's emulators and shows another computer's), the two switches in Settings, the source's indicator and log, the remote pane, then acceptance PC to Mac. The server must be rebuilt before any client offers a screen.

### Step 3: the sharing component on both sides (2026-12-01)

Not wired into the application yet: there is no switch and no remote pane. This step is the component and its proof against the real server.

- `:shared:domain`: `RemoteScreen`, `ScreenSharingStatus`, `ScreenSharing` (`allow(offer, control)`, `view(remote)`); the log kinds `SCREEN_WATCHED` and `SCREEN_CONTROLLED`.
- `:shared:data`, new `DesktopScreenSharing.kt`, a `RelayPart`:
  - **As a source.** Offers this computer's running emulators to the account's other devices only while the user allows it; while it is not allowed the emulators are not even looked for. A screen is recorded only while a device watches, and recording stops when the last one leaves, the offer is withdrawn or the stream ends. Input is carried out only while this device allows control, from a device that is watching now and is a recipient, whatever the server sends; a movement or a lift without a touch of that device's own is nothing; a finger left down is lifted off when its device leaves or control is switched off. A frame that cannot be sent means nothing more is sent until a new key frame.
  - **As a viewer.** Lists what others offer. A screen's video ends whenever the screen is not offered to this device (withdrawn, connection lost, too slow) and can be collected again. A jump in the frame numbers or a full queue means nothing is taken until the next key frame, which is asked for at most once a second.
  - **Log.** Who watched and who controlled, from when to when, and how many touches, keys and texts; a swipe counts once. Never a picture, never what was typed. Written after the state change, so the database never holds the stream up.
- **Local migration `21.sqm`:** the log table allowed three kinds by a check; it is made anew with five and its rows copied. Schema version 22. As with every schema change, an older build refuses a workspace a newer one has opened.
- Tests: `TerminalSharingTest.anEmulatorIsOfferedWatchedAndControlledOnlyAsTheSourceAllows`, two devices through the real relay with PostgreSQL: nothing offered by default; offered view-only; recording only while watched; a lost frame; input refused without control, carried out with it, and never in another device's name; the touch cancelled when the viewer leaves and when control is switched off; the log; withdrawal ending the video; a broken stream and watching again; an older server. `TerminalAuditTest` covers the two kinds. `python3 backend/scripts/test-postgres.py --clients` and `./release-checks.sh clients` pass.

Independent review: every guarantee above was checked against the code and found present. Fixed before the commit:

| # | Finding | Fix |
|---|---|---|
| 1 | A change of the switches could cancel a step half done, leaving a recording running or an offer the server never heard withdrawn | State changes are finished even when their caller is cancelled; an offer that ends always stops its recording |
| 2 | Input was checked in one step and carried out in the next, so it could arrive just after control was switched off | Checked and carried out in one step |
| 3 | After a reconnect a viewer's video could hang without frames | Video ends when the screen is not offered; it is collected again when it is |
| 4 | An offer the server took back (a device revoked since the list was read) was never made again | On the server's refusal all offers are forgotten and made again with the next look at the devices |
| 5 | The log was written while the state was locked, so a slow database could hold up the stream | Written afterwards |
| 6 | Movements were counted as touches; a lift without a touch was passed on | A swipe counts once; only a touch that device began is continued |

Left as is: a refusal by the server shows in Terminals with the wording for terminals ("A device this terminal was shared with…"), also when it was about a screen. After a reconnect the list of offered screens is empty for a moment, where terminals keep theirs for ten seconds. On a screen that does not change, a key-frame request that came too soon is made only when the next frame arrives.

Next: the two switches in Settings, the remote screens in the pane (presenter and screen), the source's indicator, wiring into the desktop application; then the server rebuild and acceptance PC to Mac.

### Step 4: in the application (2026-12-01)

Everything is wired. Nothing of it was run in the application or between two computers.

- **Settings → Features → Android emulator beside the terminal** has the two switches of the design, both off: **Show this computer's Android emulators to my devices** and **Let my devices control them**, the second usable only with the first. The text says that everything visible in the emulator then passes through the server, and that whoever runs the server could control it too. Stored on this device only; applied when the workspace opens; switching off is applied before it is stored.
- **The pane** lists this computer's emulators and those other devices offer. One of another device is named by that device ("Mac · Pixel_10_Pro"), marked **View only** when it is, and then takes neither pointer nor keys nor the three buttons, in the screen and again in the presenter. A local emulator and one of another device with the same id are different screens with different keys. A pane that is closed chooses nothing by itself; an open pane with nothing to show takes what another device offers.
- **Who is watching.** While another device watches this computer's emulator, Terminals says so with the device's name and whether it can control, whichever terminal is open and whether or not the pane is; the pane says it too.
- **No picture is explained.** "Waiting for the picture…", "Video cannot be shown on this computer: its video decoder did not load." (an emulator of another device has no still pictures to fall back on), and "The video could not be read. Trying again…", after which video starts over with a new decoder.
- **Hiding Terminals** switches the offer off and closes the pane, as it stops shared terminals. It is watched as state, so it also holds for a choice stored earlier.
- `:apps:desktop`: one `AdbScreenHost` and one `DesktopScreenSharing` per workspace session; the latter is a part of the terminal stream.
- Tests: `TerminalsPresenterTest` (2 new), `TerminalsScreenTest` (2 new), `SettingsScreenTest` (extended), `EmulatorPictureTest` (1 new). `./release-checks.sh clients` and `python3 backend/scripts/test-postgres.py --clients` pass.

Independent review: no high finding. Fixed: an emulator of another device could stay blank or frozen without a word; hiding Terminals did not reliably stop the offer (it was checked only on certain actions and not for a stored choice); a closed pane could change the user's choice to another device's emulator, where a click would then land; a switch could wait behind a slow look at the tools folder; a Settings sentence that had become untrue; the chooser not naming this computer next to other devices.

Left as is:

- No test covers the rule for a hidden Terminals feature; it sits in the session, which the tests replace.
- When storing "off" fails, the offer returns at the next start without a message.
- A device id with a colon would make a pane key ambiguous; ids are UUIDs.
- Touches are still sent when the finger lifts, also to another device's emulator.

### What is open

1. **Server rebuild.** Done on 2026-12-01 for protocol 3 and again on 2026-12-05 for the wheel event (see "Comfort" below). The server's containers do not start by themselves after the PC restarts; they were found stopped on 2026-12-05.
2. **Acceptance PC to Mac** (step 5 of the revised order), with new builds on both: switch the offer on at the PC; the Mac lists the emulator and shows its video; frames per second and the delay from a tap to the picture; view-only, then control; switch control and the offer off while the Mac watches; a reconnect; the log on the PC; Terminals on the PC naming the Mac while it watches. On the Mac: whether the FFmpeg native part loads at all.
3. **By hand on one computer:** keyboard focus between the native terminal and the pane; processor load and memory while video plays.

## Comfort (2026-12-04)

Chosen by the owner as the next part. Three things the first version left for later. Not merged; the owner has not tried the pane in the application yet.

- **The finger is followed.** On an emulator with Android 11 or newer a touch is sent as it happens: down, the positions on the way, up (`input motionevent`). Dragging, pulling a panel and a long press behave as on a phone. The emulator takes 0.01 to 0.3 seconds for one event, so positions that arrive faster replace each other; where a touch begins and ends is never dropped, and the finger lifts where it is, also after a flick so short that every position in between was replaced. Older emulators keep the tap or swipe sent when the finger lifts.
- **Input waits for the emulator.** Each command is acknowledged before the next is written, so nothing piles up inside the emulator's shell. A command that never returns ends that shell after 8 seconds per command, and the next event starts a new one; a touch that was open is cancelled first.
- **The wheel.** A new input event, `ScreenInput.Scroll` (protocol kind `scroll`), carries where the pointer is and how many notches. On Android 14 or newer it is the emulator's own mouse wheel (`input mouse scroll`), exact and without run-on; older emulators get a slow drag. The pane gathers turns and sends them about eight times a second.
- **A turned screen.** The size is read from the window manager's display state, which follows a rotation (`wm size` does not). A changed size makes a new screen of the emulator: the recording starts again at the new shape, and a device that watches is sent the new one without attaching again.
- Changed: `AdbScreenHost.kt`, `EmulatorPane.kt`, `DeviceScreens.kt`, the protocol's `ScreenInput` frame, the relay's pass-on of input, `DesktopScreenSharing.kt`.
- Tests: `AdbScreenHostTest` (4 new), `TerminalsScreenTest`, `DeviceScreensTest`, `TerminalFrameTest`, `ScreenRelayTest`, `TerminalSharingTest` extended. `./release-checks.sh clients` and `python3 backend/scripts/test-postgres.py --clients` pass.

Checked on a real emulator (`TenForks_QA_2`, API 37, started with `-no-window -read-only` and stopped afterwards; the image used before, `Medium_Phone`, is on a disk that was not attached):

| Check | Result |
|---|---|
| A drag sent as down, ten positions, up | The notification shade followed and opened; 0.01 to 0.31 s an event |
| Video while dragging live | 138 to 156 frames in 8.2 s, the first 0.25 to 0.30 s after the touch began, none refused |
| `input mouse scroll … --axis VSCROLL,-1` in a list | The list moved by 292 pixels a notch, in 0.02 s, both ways |
| Down, one jump, up at once (what a wheel notch as a drag would be) | Flung the list to its end |
| The same with the finger held still before lifting | The list did not move at all |
| `dumpsys window displays` on a turned screen | `cur=2400x1080`; `wm size` stayed `1080x2400` |

The two middle rows are why the wheel became an event of its own instead of a simulated drag.

Independent review of the first version of these changes: one high finding, that a wheel notch and a quick flick reached the emulator as a touch that went nowhere, because the only position was replaced by the lift; fixed (the lift carries the way there), and the wheel then changed to its own event. Also fixed: a full queue threw out whatever was oldest, a text or the start of the same touch, to make room for the end of a touch (nothing is thrown out now); a wheel flood; the wheel during a pressed drag; one failed read of the size replacing the emulator twice; a touch left down when the input shell died; the Android version read before the old screen is forgotten; a recording that ended by itself not being sent again to a device still watching.

Not checked: the pane in the application; a turned screen end to end (the adapter's reading of it was checked, the pane was not looked at); emulators older than API 37, so the thresholds 30 and 34 are from the Android documentation of when the commands appeared, not from a run; a second review of the wheel event as it is now. One run of the real-emulator check timed out once and passed when repeated on a freshly started emulator.

## Owner's report, 2026-12-05

The owner reported that the emulator works, after trying it between the PC and the Mac with the builds of `c62ec66`. No list of what was tried was given, so the points of "What is open" above stay open one by one: view-only against control, switching the offer off while the Mac watches, a reconnect, the log, processor load, two emulators at once.

Asked for next, in the same message: the emulator out of the pane in a window of its own that can be moved and made larger, both emulators visible at once (ADR-040, plan in `emulator-windows.md`), and a terminal on the PC opened from the Mac without going to the PC (ADR-041, proposed, plan in `terminal-remote-start.md`).
