# Terminals step 3 — local terminals

2026-11-21. Implements step 3 of [terminals-architecture.md](terminals-architecture.md): shell sessions inside Ultima, no network. Sharing, the server relay and viewing (steps 4 to 6) are not implemented.

## What it does

- A **Terminals** destination after Shared inbox. **New terminal** starts `$SHELL -i` (fallback `/bin/bash`) in the home directory with `TERM=xterm-256color` and `COLORTERM=truecolor`. The app removes the launcher’s `NO_COLOR` from the child environment. A shell profile can still disable colors. For remote viewing, start a new shell on the source computer after updating it.
- Up to six sessions, shown as tabs; one terminal is visible at a time. A shell that ends by itself is marked "(ended)" and can be closed.
- Each session keeps its latest 256 KiB of output in memory. Leaving the screen and coming back, or switching tabs, shows the kept output again; the shell is not restarted.
- Sessions close when their tab is closed, on workspace switch, logout and application close. The close and switch confirmations say so, and closing Ultima asks first when a terminal is running.
- While the workspace menu or any dialog of the window is open, the terminal is replaced by a notice (spike result: Compose content is drawn behind the native widget).

## Where the code is

| Module | Part |
|---|---|
| `:shared:domain` | `Terminals.kt`: `TerminalSession`, `TerminalIo` (output as a `Flow`), `TerminalHost`, session limit. The module now exposes `kotlinx-coroutines-core`. |
| `:platform:desktop` | `PtyTerminalHost` (pty4j sessions, output ring, cleanup), `TerminalComponent` (JediTerm widget over a `TerminalIo`). |
| `:shared:presentation` | `TerminalsPresenter`, state and intents; new `WorkspaceDestination.TERMINALS`. |
| `:shared:ui` | `TerminalsScreen` with a surface slot; navigation entry, icon and label; `WorkspaceMenu` reports when it is open. |
| `:apps:desktop` | `TerminalSurface` (`SwingPanel`), wiring in the session factory, session, controller and application. |

No database, protocol or server change.

## Checks

- `PtyTerminalHostTest` (real shells): typing reaches the shell, kept output is replayed to a late widget, resize reaches the shell, six-session limit, closing leaves no shell process, a shell that exits is reported.
- `TerminalsPresenterTest`: selection after start and close, limit and start failure reported.
- `TerminalsScreenTest`: navigation, only the selected session is shown, intents, full and empty states at 180 % text, menu-open signal.
- `./release-checks.sh clients` passes.
- Live on this machine (X11): prompt appeared, a typed command ran, the size followed the window (141×22), a second terminal opened, and the placeholder replaced the terminal while the workspace menu was open. Killing the application ended both shells.

## Not verified

- Wayland.
- The installed deb package (pty4j extracts a native library at run time).
- Full-screen programs (editor, `top`), copy and paste, scrollback and non-Latin input by hand.
- Dialog-open placeholder for each individual dialog; only the workspace menu was seen live, the others share the same flag.

## Known limits

- The terminal background is the dark design colour (`#242532`) with light text; the font is JediTerm's default. The dark colours were not looked at live.
- Returning to the screen replays raw kept output, so a full-screen program may look wrong until it redraws.
- Shells inherit Ultima's environment.
- The first run prints an SLF4J "no providers" notice on the console; the terminal libraries log through SLF4J and the desktop app has no logging backend. Harmless, not addressed here.
