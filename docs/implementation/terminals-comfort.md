# Terminals — comfort and connection plan

2026-11-21. Architect review of the implemented terminal feature (steps 2 to 6 of [terminals-architecture.md](terminals-architecture.md)) after the owner reported that it works but is uncomfortable and that the connection is bad. All three stages are implemented; see "Implementation status". The acceptance run is open.

**Basis.** Findings come from reading the code and the implementer's reports. Nothing was measured with two running applications: step 7 (acceptance with two applications, then two PCs) was never done, so the feature was only exercised by automated tests and one local-terminal check. Each finding names the code that causes it.

## Findings: connection and viewing

| # | What the user sees | Cause |
|---|---|---|
| C1 | After any reconnect the viewer is thrown out of the shared terminal and has to find and click its tab again. | `DesktopTerminalSharing.serve` clears `remote` when the stream ends; `TerminalsPresenter.refresh` then sets `viewing` to null because the session is no longer listed. |
| C2 | A lost network (sleep, Wi-Fi drop, server machine gone) is not noticed. The viewer shows a frozen terminal with no message. | The client installs `WebSockets` without a ping interval (`DesktopSyncTransport`), so only the server detects silence. The client waits for a TCP error. |
| C3 | Reconnecting is slow and cannot be hurried. | Backoff doubles to 30 s (`retryMillis`); there is no "reconnect now". |
| C4 | The connection state is almost invisible. | Only the source shows it, as small text under the switch of the selected shared terminal. The viewer side shows nothing. |
| C5 | During fast output (a build, `cat` of a large file) the viewer's screen is wiped and redrawn again and again. | There is no flow control. Frames that do not fit are dropped (source queue 256 frames, relay queue 64 per device). The viewer sees a gap, attaches again, receives `ESC c` plus up to 256 KiB of history, and falls behind again while output continues. |
| C6 | Lines wrap differently from the source; editors, `top` and similar look broken. | The viewer widget uses its own size, not the source's columns and rows (recorded as open in step 6). |
| C7 | The first screen after attaching can be garbage for a full-screen program. | The snapshot is raw recent bytes, which can start inside an escape sequence and does not carry screen modes. |
| C8 | Everything reacts about a second late: a shared tab appearing, "1 watching", a resize. | `TerminalsPresenter.run` polls every second and `DesktopTerminalSharing.follow` checks size and title every second. |
| C9 | Sharing has to be switched on again for every terminal after every start, and a device paired later is not included. | Shares live in memory only; the switch shares with the devices active at that moment. |

## Findings: local terminal

| # | What the user sees | Cause |
|---|---|---|
| L1 | Switching tabs or leaving the screen redraws the terminal from raw history: scrollback beyond 256 KiB is gone and full-screen programs look wrong. | `TerminalSurface` creates a new `TerminalComponent` per composition key and disposes the old one. |
| L2 | The terminal is small. The live check reported 141×22. | Above it sit 28 dp padding, the heading with a description, the tab row, a title row and a two-line sharing row. |
| L3 | After "New terminal" or a tab switch you must click into the terminal before typing. | Nothing moves keyboard focus to the widget. |
| L4 | No keyboard shortcuts for new, close, next and previous terminal. | Not implemented. |
| L5 | Tabs are called "Terminal 1", "Terminal 2". | Fixed titles; no rename and the shell's own title is ignored. |
| L6 | Default font and size, no zoom. | `DarkSettings` overrides colours only. |
| L7 | The terminal is replaced by a notice whenever a menu or dialog is open. | Limit of the native widget on Linux (spike result). It stays; L2 reduces how often menus are needed. |

Not yet checked by hand at all: copy and paste, scrollback, non-Latin input, Wayland, the installed deb.

## Plan

Three stages. Stage 1 needs no protocol or server change. No stage needs a new dependency.

### Stage 1 — remove the daily irritations

1. **Keep widgets alive (L1).** `:apps:desktop` owns one `TerminalComponent` per local session and per watched remote session, created on first show and disposed when the session closes or the workspace ends. `TerminalSurface` only places the existing component. Tab switches then keep scrollback and screen state.
2. **Compact screen (L2).** One row: tabs, new-terminal button, and for the selected terminal a share control and a close control as icon buttons with accessible names. Status text moves into a single line that appears only when there is something to say. Reduce padding around the terminal. Target: at least 35 rows in a 1080p window. Design it in `docs/design/prototype.html` first, in the existing style.
3. **Focus and shortcuts (L3, L4).** Focus goes to the terminal after start, tab switch and when the screen opens. Shortcuts handled by the widget so they do not reach the shell: new, close, next, previous terminal. Pick combinations that shells do not use (Ctrl+Shift based, as desktop terminals do).
4. **Stay on the shared terminal through reconnects (C1).** `viewing` is kept while the relay is not `ONLINE` and for a grace period (proposed 10 s) after it returns. It is dropped only when a directory received after reconnect does not list the session. The existing resync path already refreshes the content.
5. **Notice loss and recover quickly (C2, C3).** Set a client ping interval of 15 s with the same 30 s timeout as the server. Backoff 1, 2, 5, then 10 s. Add `reconnectNow()` to `TerminalSharing`, used by a "Reconnect" control.
6. **Show the state (C4).** One banner on the Terminals screen for both roles: connecting, reconnecting with the control from item 5, server too old. A watched terminal keeps its last content under the banner instead of disappearing.
7. **Push instead of poll (C8).** `TerminalHost` exposes sessions and `TerminalSharing` exposes its status as `StateFlow`; the presenter combines them. Size and title changes are sent when they happen. This follows the project rule of coroutines and flows.

### Stage 2 — make the stream good

8. **Viewer shows the source's grid (C6).** The remote widget is fixed to the source's columns and rows and the font is scaled to fit the available area, within a minimum readable size; below that it scrolls. No protocol change: size already arrives in `Directory` and `Resized`.
9. **Screen snapshot instead of raw history (C7).** The source keeps a headless emulator per shared session (the already bundled `jediterm-core`, in `:platform:desktop`) and `TerminalIo` gains a way to get the current screen plus a bounded scrollback as a clean byte sequence. The `Snapshot` frame keeps its shape; only its content changes, and it becomes much smaller. To confirm first in a short check: that `jediterm-core` can run without the Swing widget and its buffer can be serialised with colours and cursor position.
10. **Flow control without thrash (C5).** The source tracks its backlog per share. When the outbound queue passes a threshold it stops sending `Output` for that share, and when the queue has drained it sends one snapshot from item 9 and continues. The viewer then skips ahead once instead of being reset in a loop. The viewer stops sending `ESC c` plus history on every gap. The relay's drop rule stays as the safety net.
11. **Measure before touching the encoding.** JSON with base64 costs about a third more bytes. On a LAN this is probably not what the owner feels. Change to binary frames only if the step 7 measurements show it matters; that would be a protocol version 2.

### Stage 3 — less set-up each time

12. **Remembered sharing (C9).** Owner decision needed, because ADR-026 says a new terminal is private. Proposed: keep "private by default", add a per-device setting "share new terminals with my devices" that is off by default, and make an existing share include devices paired later. The setting belongs with the per-device feature settings already designed.
13. **Titles (L5).** Follow the title the shell sets, with double-click rename; the shared title follows.
14. **Font size (L6).** Zoom in and out with shortcuts, remembered per device.

### Acceptance (the missing step 7)

Run after stage 1 and again after stage 2, with two applications and then two PCs, and record the numbers in this file:

- typing echo delay seen on the viewer;
- a fast build log and `cat` of a large file: no repeated wipes, viewer ends on the same screen as the source;
- an editor and `top` at different window sizes on both sides;
- server stopped and started, Wi-Fi off and on, laptop suspended and resumed: time until the viewer shows live content again, without any click;
- copy and paste, scrollback, non-Latin input;
- Wayland and the installed deb.

## Implementation status

2026-11-22. Stages 1 to 3 (items 1 to 14) are implemented. The acceptance run is not done.

### Stage 1

| Item | What was built |
|---|---|
| 1 Keep widgets alive | `TerminalWidgets` in `:apps:desktop` holds one `TerminalComponent` per local session and per watched remote session for the open workspace. It is made on first show and disposed when the session is no longer listed or the workspace ends. `TerminalSurface` only places it. Scrollback is bounded by the widget's own limit of 5000 lines. |
| 2 Compact screen | One row: tabs, **New terminal**, and for the selected local terminal a share toggle and a close button as icon buttons with accessible names. The heading, description, title row and two-line sharing row are gone. Padding went from 28 dp to 12/10 dp. |
| 3 Focus and shortcuts | The widget takes the keyboard whenever it is placed (new terminal, tab switch, screen opened, menu closed). Ctrl+Shift+T new, Ctrl+Shift+W close, Ctrl+Shift+Right and Left next and previous tab; they are terminal actions of the widget, so they never reach the shell, and they also appear in its right-click menu. |
| 4 Stay through reconnects | `DesktopTerminalSharing` keeps the listed remote sessions when its stream ends. After reconnecting, a session the new connection has not listed yet is kept for 10 s, then dropped; a session the connection did list and then withdrew is dropped at once. The presenter needed no special case. |
| 5 Notice loss, recover quickly | Client ping every 15 s; the stream ends after 30 s of silence. Backoff 1, 2, 5, then 10 s with up to 20 % jitter. `TerminalSharing.reconnectNow()` ends the current wait; the 60 s wait for an old server too. |
| 6 Show the state | One status line for both roles: connecting, not connected with **Reconnect**, server too old. A watched terminal stays on screen under it. The same line otherwise shows, only when it applies: view-only details, who a terminal is shared with, the six-terminal limit, an ended shell. |
| 7 Push instead of poll | `TerminalHost.sessions` and `TerminalSharing.status` are `StateFlow`; the presenter combines them. Size, title and ended shells are sent to the server when the host reports them. |

Deviations and things to know:

- **Not designed in `docs/design/prototype.html` first** (item 2). Built directly in the current style; the prototype still shows the older card layout.
- **The share button is always enabled.** With no server or no other device, pressing it shows the reason in the error line. The permanent explanation line was removed to save the row.
- **The list of paired devices is still read on a timer** (every 3 s, local database only), because the sync module has no change signal for it. Everything visible (tabs, watching count, sizes) is pushed.
- **A watched remote terminal keeps being watched** while its tab exists, also when another tab or screen is shown. That is what item 1 asks for, and it means the sharing device shows "1 watching" and sends output until the viewer's workspace closes or sharing stops.
- **Shortcuts work only while a terminal has the keyboard**, and Ctrl+Shift+Right and Left were chosen over PageUp and PageDown because a MacBook keyboard has no such keys.
- The note under "Basis" that two machines were never tried is out of date: the owner ran terminal sharing between a Linux PC and a MacBook on 2026-11-21 and reported it working. No numbers were recorded, so the acceptance list below is still open.

Tests: `TerminalsPresenterTest` (pushed changes without any intent, tab stepping, close-selected, reconnect), `TerminalSharingTest` (viewer loses its connection: the terminal stays listed, reconnect-now recovers it with the output printed meanwhile; sharing ended while away: dropped after the grace time; withdrawn while connected: dropped at once), `TerminalKeepAliveTest` (a silent server is noticed within seconds at a short ping interval, a server that answers pings is kept), `TerminalComponentTest` (the four shortcuts become commands and nothing is typed into the shell; an ordinary key still is), `TerminalsScreenTest` (compact controls, status line, reconnect, watched terminal kept while offline).

Not verified, because it needs a person at the running application: keyboard focus after each of the four cases, the shortcuts with a real keyboard, the row count in a 1080p window (target 35), the look of the two new icons, and everything in the acceptance list.

### Stage 2

No protocol, server or dependency change. A device with the older application can still watch a device with this one and the other way round.

| Item | What was built |
|---|---|
| 8 Source's grid on the viewer | A `TerminalComponent` made for a watched terminal takes a `Flow` of the source's columns and rows. Its panel reports that size instead of what fits its pixels, so the emulator is always exactly as wide and tall as the source. The font goes from 14 pt down to 8 pt until the grid fits; if it still does not fit, the widget sits in a scroll pane and scrolls. It does not grow above 14 pt. |
| 9 Screen snapshot | `ScreenMirror` in `:platform:desktop` runs `jediterm-core` without a window. The check asked for in the plan succeeded: the emulator runs headless with a stub display, and the buffer can be written out with colours, attributes and the cursor. `TerminalIo.screenThenOutput(maxBytes)` gives that copy and then the live output with no gap or overlap. The mirror follows output and resizes from session start so a late viewer sees cursor positions computed at the original grid sizes. Snapshots preserve cleared message backgrounds and blank rows after soft wraps. Up to 1000 scrollback lines are included, oldest dropped first to stay inside the limit. |
| 10 Flow control | The pump in `DesktopTerminalSharing` works in rounds: a screen copy to every viewer, then output. A round ends when a viewer attaches or asks again, or when more than 64 frames (about 0.5 MiB) wait for the socket. The next round starts when the waiting frames have gone out, at most one every 150 ms. Nothing is dropped at the source any more; the viewer still resets its terminal for each screen copy, but a copy is now a screen, not 256 KiB of history. The second 256 KiB buffer per share is gone. |
| 11 Encoding | Unchanged, as planned. To be decided from the acceptance measurements. |

Limits of the screen copy, by design of the first version:

- Scroll margins and character-set shifts are not carried over. A full-screen program that relies on them (an editor with split windows, a file manager drawing lines with the alternate character set) can look wrong on a viewer that joins in the middle, until the program redraws that part. The fallback in "Risks" (asking the program to redraw) was not needed for the checks made and is not built.
- With the alternate screen in use, the copy carries the scrollback and the alternate screen but not the hidden main screen; after the program exits, the viewer shows what the shell prints next.
- Output positions in the stream now start at 262144 instead of 0, so the position before a snapshot is never negative; the server rejects negative positions.
- When one viewer attaches, every viewer of that terminal gets a fresh screen copy (one redraw).

Tests: `ScreenMirrorTest` (a second emulator fed only the copy reproduces it: colours, wrapped lines, scrollback, cursor, alternate screen, hidden cursor, resize; sequences and characters split between chunks; the size limit), `PtyTerminalHostTest` (a real shell: the copy says which screen is shown, then live output follows), `TerminalComponentTest` (the watched terminal keeps the source's grid in a large, a small and a too-small area and follows a resize), `TerminalSharingTest` (frames continue exactly where the previous one ended; 3 MB printed through a slowed connection reaches the viewer as one to three screen copies and it ends on the source's last output).

Not verified, because it needs the running applications on two machines: how the scaled font looks, an editor and `top` joined in the middle, and the real effect on a slow or wireless link.

### Stage 3

No protocol or server change. One new local table: `device_setting(name, value)` in the workspace's SQLite (migration `17.sqm`, schema version 18), for choices of this device that are never synchronized. A workspace opened by an older build is refused with the existing "newer version" message, as for every schema change.

| Item | What was built |
|---|---|
| 12 Remembered sharing | The owner accepted the proposal on 2026-11-22. **Settings → Features → Share new terminals with my devices**, off by default, kept per device (`TerminalSettings`, `SqlTerminalSettings`). When on, a new terminal is shared at once; if there is no server or no other device it starts private without an error. Terminals already open keep their sharing. Every share made from the screen or by this setting is now a share "with all my devices" (`TerminalSharing.shareWithAll`): a device paired later is added and a revoked one removed while the share lasts. |
| 13 Titles | `PtyTerminalHost` reads the title a shell or program sets (OSC 0 and 2) from the output and shows it on the tab; a click on a tab followed by a second click within half a second opens the name for editing (Enter keeps, Escape cancels, empty returns to the shell's title). The user's name wins over the shell's. Titles are cut to 80 characters, the server's limit, and shortened to 30 on the tab. The shared title follows. |
| 14 Font size | Ctrl+Plus (also Ctrl+= and the numeric keypad), Ctrl+Minus and Ctrl+0, from 8 to 28 pt, default 14, for all terminals of this device and remembered. For a watched terminal the chosen size is the largest it is drawn at; it still shrinks to fit the source's grid. The same actions are in the terminal's right-click menu. |

Deviations and things to know:

- **Item 12 does not remember which individual terminals were shared.** Terminals do not survive a restart, so there is nothing to restore; the setting covers the complaint that sharing had to be switched on for every terminal after every start.
- **ADR-026 still holds as the default:** a new terminal is private unless this device's setting says otherwise. Hiding the Terminals feature hides the setting; it stops sharing as before.
- **A shell title shows the user, host and directory** (the usual prompt of Ubuntu's bash sets it). It is also what viewers see as the tab name.
- **Ctrl+Minus, Ctrl+= and Ctrl+0 no longer reach the shell.** Ctrl+Minus was readline's "undo" (also on Ctrl+X Ctrl+U); other desktop terminals take the same keys.
- **Renaming has no keyboard-only path yet**; it needs the pointer.
- Not designed in `docs/design/prototype.html` first, like the earlier stages.

Tests: `TerminalsPresenterTest` (private by default, shared when chosen, starts private when sharing is impossible, zoom limits and reset, remembered, rename), `TerminalSettingsTest` (defaults, survives reopening, out-of-range values, nothing in the outbox), `PtyTerminalHostTest` (a real shell sets the title; the user's name wins; empty name returns to the shell's; 80-character limit), `TerminalComponentTest` (zoom keys become commands and are not typed), `TerminalSharingTest` (a device paired after sharing is included; the shared title follows), `TerminalsScreenTest` (rename by two clicks, long title shortened), `SettingsScreenTest` (the switch, off by default, gone with the feature).

Not verified in the running application: the look of the zoomed font, renaming with a real pointer and keyboard, and the title of your own shell.

## Affected code

| Module | Change |
|---|---|
| `:shared:domain` | `TerminalHost` and `TerminalSharing` expose state flows; `reconnectNow`; screen snapshot on `TerminalIo`. |
| `:platform:desktop` | Headless emulator per session, fixed-grid mode and focus/shortcut hooks in `TerminalComponent`. |
| `:shared:data` | Backoff, ping, sticky directory handling, backlog-based flow control in `DesktopTerminalSharing`; ping interval in `DesktopSyncTransport`. |
| `:shared:presentation` | Presenter built on flows; `viewing` kept through reconnects; reconnect intent. |
| `:shared:ui` | Compact `TerminalsScreen`, connection banner. |
| `:apps:desktop` | Widget ownership per session. |
| `:server` | None in stages 1 and 2. |

## Risks

- The findings are from code reading. The owner then clarified that the main complaint is how much data must be entered to connect a device; that is planned separately in [pairing-comfort.md](pairing-comfort.md) and comes first.
- Item 9 depends on a `jediterm-core` capability that is not yet confirmed. If it fails, the fallback is to keep raw history but cut it at a line boundary and ask full-screen programs to redraw by re-sending the window size on the source.
- Keeping widgets alive (item 1) holds up to six local and several remote scrollback buffers in memory; bound the scrollback lines.
- Font scaling (item 8) can become unreadable for a wide source on a small window; hence the minimum size with scrolling.
