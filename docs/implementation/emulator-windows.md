# Emulator windows (ADR-040)

Desktop only. Steps 1 and 2 merged on 2026-12-08. Step 3 is implemented locally. Step 4 is available locally as an opt-in after measurements on 2026-12-14.

## What the owner asked for

An emulator that is not fixed beside the terminal: it can be moved, made larger so that it is readable, and both emulators can be out and visible at the same time.

## What it becomes

- The pane's header gets a button "Open in a window" for the emulator it shows. The emulator leaves the pane and appears in a window of its own.
- The window is an ordinary window of the operating system: moved and resized as any other, also onto a second display. The picture keeps its shape and fills the window as far as the shape allows.
- The window has six keys (Back, Home, Recents, Power and both volume keys; the pane itself has only the first three), takes taps, drags, the wheel and typing, and has two buttons of its own: "Keep on top" and "Back to the pane". Closing the window returns the emulator to the list without opening a closed pane. "Back to the pane" opens the pane and selects the emulator.
- Every emulator can have its window, of this computer or of another device, so two emulators of the PC are two windows on the Mac. Detaching the last emulator collapses the pane. Manually opening it again shows where the windows went.
- The title names the emulator and, for another device's, the device.
- Terminals keeps an “Open windows” row outside the split. “Show” restores and raises the selected window, and “Back to pane” returns its emulator directly. Opening a second window brings the other visible emulator windows forward too. The user's “Keep on top” choices are unchanged.
- All windows close with the main window, when the workspace is locked or left, and when the emulator stops or is withdrawn.

## What does not change

The wire, the server, the two permissions of ADR-039 and the limits (two screens a device, four viewers a screen). A window watches a screen exactly as the pane does. Several screens watched at once are already separate in `DesktopScreenSharing` (one set of watchers per screen) and in `AdbScreenHost` (one recording per emulator).

## Design

### Presentation (`TerminalsPresenter.kt`)

- `EmulatorPaneState` gains `windows: List<String>`, the keys of the screens that are in a window, in the order they were opened. `items` stays every screen; a new `inPane` is `items` without `windows`; `shown` is looked up in `inPane`.
- New intents: `DetachScreen(key)`, `AttachScreen(key)`.
- `ScreenEvent` gains `key: String? = null`. Null means the pane's shown screen, as now. With a key the event goes to that screen when it is in `windows` and allows control. This is the only way input reaches a windowed screen; the pane rule (open pane, shown screen) is untouched.
- A key leaves `windows` when its screen disappears from `items`. When the selected screen is detached the pane selects the next one in `inPane`.
- A window does not need the pane to be open, but it does need the screens to be listed: the host is collected while the pane is open **or** `windows` is not empty.
- The hidden-Terminals rule of the session (the feature switched off in Settings) empties `windows` as it closes the pane.

### UI (`kmp/shared/ui`, `EmulatorPane.kt`)

- `EmulatorScreen` (picture, pointer, wheel, keys) is already separate from the pane's frame; it takes its event callback as a parameter, so the window passes one that adds its key.
- New composable `EmulatorWindowContent(screen, picture, onEvent, onTop, onAttach)`: the key row, the picture, the two buttons. No window code here, so it is testable like the pane.
- The pane's header gets the "Open in a window" button; the pane's empty state gets the line "Every emulator is in its own window".

### Application (`kmp/apps/desktop`)

- `DesktopApplication.kt`: inside the same `application` scope, after the main `Window`, one `Window` per key in `windows`, keyed by the screen key. `onCloseRequest` sends `AttachScreen`. `alwaysOnTop` from the window's own state.
- First size: the screen's shape at 80 % of the display's usable height, placed beside the main window. Size and position persist in local workspace settings. On opening a window, placement considers already visible siblings and minimizes overlap if space is tight.
- Each window gets its picture from `session.emulatorSource(key)`, as the pane does, so a window has its own decoder.

### Storage

Step 3 below: sizes, places, "on top" and which screens were in a window are kept per device in `device_setting` (keys `emulator.window.*`), through `DeviceScreenSettings`. No migration: the table exists.

## Steps

1. **Presentation and UI.** State, intents, input by key, the window's content, tests in `TerminalsPresenterTest` and `TerminalsScreenTest`. No window yet.
2. **Windows in the application.** The `Window` per key, first size, on top, closing. Tried by hand with one and with two emulators, local first.
3. **Memory.** Sizes, places and open windows across restarts.
4. **Sharpness (separate decision inside ADR-040).** Measure a recording with the shorter side at 1080: bit rate, frame size against the relay's 400 KiB a frame and 2 MiB a second, the emulator's load, the decoder's time. If it fits: the watching device says which size it wants (a protocol addition, protocol 4 together with ADR-041 if that is accepted), the source records at the largest size anyone watching asks for. Until then a large window shows the 720 recording enlarged.

Steps 1 and 2 are what "unstick" means; they can go in one branch. Step 3 is small. Step 4 is decided after its measurement.

## Risks and open points

- **Two simultaneous live decoders** still need an end-to-end check: processor load on the source and on the viewer, and whether two videos of 4 Mbit/s each stay under the relay's limit per device (2 MiB a second is 16 Mbit/s, so it should).
- **Wayland** does not let an application place its windows; the remembered place may be ignored there, the size is kept. "Keep on top" may also be ignored by some window managers.
- **A window that is larger than the recording** is soft until step 4.
- **Focus.** A window has its own keyboard focus, which removes the open question of focus between the native terminal and the pane for windowed emulators; the pane's question stays.
- **The Mac** was not looked at: window placement and "on top" are assumed to work as Compose documents them.

## Done: steps 1 and 2 (2026-12-07)

Branch `feature/emulator-windows`, commits `1ce0d7e` and `519d07b`, from `c62ec66`. Not merged, not pushed.

- Presenter: `windows`, `inPane`, `DetachScreen`, `AttachScreen`, `ScreenEvent(event, key)`. The pane's own rule for input is unchanged.
- Shared UI: "Open in a window" in the pane, the note when every emulator is in a window, `EmulatorWindowContent`.
- Application: `EmulatorWindow.kt`, one window per key, shown only while a workspace is open and unlocked.
- Tests: `TerminalsPresenterTest` (1 new), `TerminalsScreenTest` (2 new), `EmulatorWindowTest` (new file). `./release-checks.sh clients` passes on the branch.

Choices made while building, where the plan was silent:

- "Keep on top" is remembered with size and place for as long as the application runs.
- The window's two buttons are above the picture, the keys below it.
- A first window is placed beside the main window, inside the display the main window is on; each further one is shifted a little.

Known and accepted for now:

- A window of another device's emulator, with the pane closed, keeps this computer's own emulator listing running.
- While a window keeps the listing alive, opening the pane again does not repeat the tools check.

Not covered by a test: the rule that hiding Terminals in Settings closes the windows; the window wiring in `DesktopApplication.kt`.

To check by hand: a window for one and for two emulators; the picture's shape on resizing; taps, drags, the wheel, typing and the six keys; "Keep on top"; closing by the window's own button and by "Back to the pane"; the last size and place on reopening; windows closing on lock, on leaving the workspace, on hiding Terminals, when the emulator stops and with the main window; another device's emulator in a window. Wayland and the Mac were not looked at; two recordings at once were not measured.

## Independent review and fixes (2026-12-08)

Commit `e8727f0` on the same branch. The review found nothing high; fixed:

- **A lost connection closed the windows of another device's emulators for good.** Now a window of another device's emulator closes only when that device really withdraws the screen. `ScreenSharingStatus.listed` says that the list has arrived on the connection that is open now; while it is false the window is hidden, keeps its place and takes no input, and it returns by itself.
- **Opening the pane again beside a window** could say that no emulator is running while it had one to show. The pane now picks what it has.
- **Bringing an emulator back while the pane is closed** looked like losing it. A user's "Back to the pane", or closing the window, now opens the pane and shows that emulator. Hiding Terminals in Settings brings the emulators back without opening the pane.
- **A window that was minimised when it closed** opened minimised again.

Left as it is: a window kept on top can cover the "Close Ultima?" dialog of the main window (a small fix exists: drop "on top" while such a dialog is open). A narrow ordering problem when the listing stops matters only once step 3 restores windows at start; step 3 must not drop windows while the first list is still being read.

Tests after the fixes: `TerminalsPresenterTest` 18 of 18, `./release-checks.sh clients` passes.

## Split and window placement update (2026-12-14)

The native terminal stays in the same Compose slot across side, stacked and closed layouts. The remote terminal refits the existing grid when space returns. Moving the last emulator out releases the split. The native close button leaves a closed pane closed, superseding the earlier close behavior. On a maximized desktop, the first new window favors the left edge while another emulator is still in the side pane. New and restored windows consider other visible emulators before choosing a position.

## Window restoration and recording measurements (2026-12-14)

Each workspace keeps open screen keys in order, normal window positions and sizes, and the user's “Keep on top” choice in local `device_setting` rows under `emulator.window.*`. No migration or sync change is required. A missing monitor moves the window onto a usable display. While the main close confirmation or a workspace picker is up, open windows temporarily give up their topmost status.

Restoration waits for the first successful ADB list or the current remote listing. A remote window alone no longer starts local discovery. Hiding Terminals clears the open list and keeps the geometry. Local keys follow the ADB serial, so a different emulator reusing that port can inherit the placement.

### Recording trial

One Linux host with 12 logical CPUs, software rendering, a 1080 × 2400 QA emulator and about eight seconds of scrolling through Settings per run. H.264 was configured for 4 Mbit/s. The rolling one-second estimate includes 24 bytes per frame. Decoder timings include the BGRA copy during a separate replay through Ultima's FFmpeg decoder after warm-up.

| Recording | Mean Mbit/s | Largest frame (B) | Peak B/s | FPS | Emulator CPU cores | Mean / p95 decode (ms) |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 720 × 1600 | 1.84 | 52,700 | 505,453 | 20.17 | 6.70 | 3.47 / 4.66 |
| 1080 × 2400 | 2.49 | 86,439 | 957,038 | 15.52 | 6.86 | 7.90 / 11.59 |

Both samples fit the 400 KiB frame and 2 MiB/s relay limits. With two emulators running, the host ran short of memory and one emulator hung during the 1080 trial. This trial cannot isolate resolution as the cause.

The repeat used two different API 37 profiles, KVM, SwiftShader, Vulkan disabled, two virtual CPUs and 4 GiB each. Both finished. At 720 the two recordings ran at 5.59 and 4.74 fps, dropping to 4.41 and 4.07 at 1080. At 1080 the sum of the individual peak rates was 716,563 B/s. Parallel offline decoding delivered every frame, averaging 3.38 and 3.42 ms at 720 versus 8.32 and 8.36 ms at 1080.

Keep 720 as the default. Adaptive 1080p is opt-in per session. A large viewer waits 600 ms before requesting higher resolution. The source maintains a single recording shared by all viewers. A missing first frame after four seconds, encoder failure or queue congestion triggers a 30-second fallback. Remote viewers send an optional authenticated quality proof with screen readiness. A missing or invalid proof gives standard quality.

Before changing the default, repeat on a GPU-backed host with two live Ultima windows and measure interactive latency. Native dialog stacking and monitor placement still need manual verification on the target window managers.
