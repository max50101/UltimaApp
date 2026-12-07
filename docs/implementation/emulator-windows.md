# Emulator windows (ADR-040)

Status: plan written 2026-12-05. Steps 1 and 2 are implemented (2026-12-07) and were merged into `main` on 2026-12-08 at the owner's word; nobody has seen a window on screen yet. Desktop application only.

## What the owner asked for

An emulator that is not fixed beside the terminal: it can be moved, made larger so that it is readable, and both emulators can be out and visible at the same time.

## What it becomes

- The pane's header gets a button "Open in a window" for the emulator it shows. The emulator leaves the pane and appears in a window of its own.
- The window is an ordinary window of the operating system: moved and resized as any other, also onto a second display. The picture keeps its shape and fills the window as far as the shape allows.
- The window has six keys (Back, Home, Recents, Power and both volume keys; the pane itself has only the first three), takes taps, drags, the wheel and typing, and has two buttons of its own: "Keep on top" and "Back to the pane". Closing the window is the same as "Back to the pane".
- Every emulator can have its window, of this computer or of another device, so two emulators of the PC are two windows on the Mac. The pane keeps showing whichever emulators are not in a window, and says so when all are.
- The title names the emulator and, for another device's, the device.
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
- First size: the screen's shape at 80 % of the display's usable height, placed beside the main window. The size and place are remembered per screen for as long as the application runs.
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

- **Two decoders and two recordings at once** were never measured: processor load on the source and on the viewer, and whether two videos of 4 Mbit/s each stay under the relay's limit per device (2 MiB a second is 16 Mbit/s, so it should).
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

