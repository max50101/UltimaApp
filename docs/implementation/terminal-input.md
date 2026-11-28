# Typing into a shared terminal from another device

2026-11-26. Plan for ADR-033. Steps 1 to 4 are implemented (see Done). It builds on view-only sharing ([terminals-architecture.md](terminals-architecture.md), [terminals-comfort.md](terminals-comfort.md)).

## What the user does

1. On the PC, in Terminals, a shared session gets a switch **Allow typing from my devices**, off by default. Settings has **New terminals: allow typing from my devices**, off by default, usable only with **Share new terminals**.
2. On the Mac the remote tab of that session says **You can type** instead of **View-only**. Clicking into it and typing goes to the PC's shell, paste included.
3. On the PC the tab shows **Typing allowed for Mac**, and **Mac typed just now** while it happens. Turning the switch off, stopping the share or closing the session ends typing at once; the Mac's tab returns to view-only.
4. Terminal settings on the PC list the last typing periods: device, start, end, bytes; never what was typed.

## Protocol 2

Additions to `:shared:protocol/Terminals.kt`; everything in protocol 1 stays.

| Change | Direction | Meaning |
|---|---|---|
| `Publish.input: Boolean = false` | source → relay | Recipients of this share may type. |
| `TerminalSource.input: Boolean = false` | relay → viewer | This session accepts typing from you. |
| `Input(sourceDeviceId, sessionId, data, viewerDeviceId = "")` | viewer → relay → source | Typed bytes, base64, at most 4 KiB. The relay fills `viewerDeviceId`. |

- Negotiation: the client sends `ClientHello(2)`. A new relay answers `Hello(min(client, 2))`. An old relay answers `unsupported_protocol`; the client then connects again with `ClientHello(1)` and stays view-only, so sharing keeps working against an older server. A client sends `Input` and `input = true` only on a protocol 2 stream.
- Relay rules for `Input`: the sender is an active device of the same account, a recipient of the session, attached to it now, and the session's last `Publish` had `input = true`. Anything else is dropped and answered with `Failure("input_refused")` without closing the stream. Data over 4 KiB is `invalid_frame`. At most 64 KiB per second per viewer and session; excess is dropped and also answered with `input_refused`. Nothing is logged or stored.
- The relay never forwards `Input` to anyone but the source of that session.

## Source rules (`DesktopTerminalSharing`)

- Keeps its own `input` flag per shared session. An `Input` frame is written to the PTY only if that flag is on, the viewer is in the session's recipients and has an open attach the source knows about. Everything else is dropped silently.
- Turning the flag on or off republishes the session. Stopping the share, closing the session, logout and the end of the stream clear it. With **Share new terminals** and **allow typing** both on, a new session is published with the flag on.
- Typed bytes go to `TerminalIo.input` of the local session, exactly like local keys. No resize from viewers.
- Each viewer's typing period starts with its first `Input` after attaching and ends at detach, at the switch going off or at the end of the session; it is written to the audit log with the byte count.

## Viewer rules

- `TerminalSharing.view(remote)` returns a `TerminalIo` whose `input` sends `Input` while the directory says `input = true`, and does nothing otherwise. `resize` still does nothing.
- The terminal surface becomes focusable for typing only while the session accepts typing.

## Audit log

- New table in the workspace database (one migration): `terminal_audit(at, kind, device_id, device_name, session_title, bytes)`, kinds `allowed`, `stopped`, `typing`. Kept to the last 200 rows; older rows deleted when a row is added. Never in the outbox, never synchronized.
- Shown in terminal settings as a short list.

## Steps

Each step is implemented, tested and reported before the next.

1. **Protocol and relay.** Protocol 2 frames, negotiation, relay authorization and rate limit. Server tests: recipient and attached device can type; non-recipient, not attached, other account, revoked device and a share without typing cannot; 4 KiB and rate limits; protocol 1 client still works.
2. **Source and viewer.** Per-session flag, source-side enforcement, viewer `input`, fallback to protocol 1 against an old relay. Tests with two clients against the real relay: typed bytes reach the shell; switch off, unshare, detach and close stop them; the source drops input the relay should not have forwarded.
3. **Audit log.** Migration, writing periods and switch changes, bounded size; tests.
4. **Screens.** Switch on the shared session, device setting, indicators on the PC, "You can type" and a focusable surface on the viewer, log list in settings. Presenter and UI tests.
5. **Review** by the `reviewer` role with the security rules, before release.
6. **Acceptance PC ↔ Mac:** type a command from the Mac; switch off on the PC mid-typing; revoke the Mac while typing.

## Not in this work

- Remote resize, input from a phone, cross-account control, typing on a public server (ADR-031 must revisit the accepted risk first).

## Done

### Step 1, protocol and relay (2026-11-28)

- `:shared:protocol/Terminals.kt`: `TERMINAL_PROTOCOL_INPUT = 2`; `Publish.input` and `TerminalSource.input` (default false, so a protocol 1 peer's frames mean view-only); the `Input` frame; `TERMINAL_INPUT_MAX_BYTES` (4 KiB) and `TERMINAL_INPUT_BYTES_PER_SECOND` (64 KiB). `TERMINAL_PROTOCOL` stays 1 and is what the desktop client still sends; the client moves to protocol 2 in step 2.
- Route: accepts protocol 1 and 2 and answers `Hello` with the version asked for; anything else is `unsupported_protocol` as before.
- `TerminalRelay`:
  - each connection remembers its protocol; a protocol 1 connection that sends `Input` or publishes with `input = true` gets `invalid_frame`, and its directory never says it may type;
  - a share keeps the `input` flag of its last `Publish`; a republish without it ends typing at once;
  - `Input` is forwarded only to the session's source, only from a device of the same account that is a recipient and attached now, and only while the flag is on; otherwise `forbidden`. The relay sets `viewerDeviceId` itself, replacing whatever the viewer sent;
  - empty, oversized or non-base64 payloads are `invalid_frame`; more than 64 KiB per second per viewer and session is `limit_exceeded` and dropped;
  - detaching, being cut off for a resync, leaving the recipients and revocation remove the viewer's rate state with its attach.
- Credentials are not revalidated on every keystroke: `Attach` and `Publish` revalidate, revocation drops the stream at once through the existing hook, and the relay revalidates open streams every minute.

Deviation: the plan said a forbidden `Input` is dropped "without closing the stream"; it is, and the viewer receives `Failure("forbidden")`, which the step 2 client must ignore while the directory catches up (replaced by `input_refused` in step 2).

Tests: `TerminalRelayTest` (attached recipient types, the relay names the typist; view-only share, not attached, other account, unknown session and the source itself are refused; empty, oversized and malformed payloads; the rate limit and the next second; detach, turning typing off and revocation end it; a protocol 1 device can neither allow nor type nor see the flag). `TerminalStreamTest` (through the real route: protocol 2 handshake, a protocol 1 viewer stays view-only, typed bytes reach the source with the typist's ID, nothing typed appears in the logs; version 3 is refused). `TerminalFrameTest` (round-trip of the new frame and flags; a protocol 1 `Publish` decodes as view-only).

Checks: `./release-checks.sh clients` passes; `python3 backend/scripts/test-postgres.py --clients`: 55 server and 76 client storage tests, none skipped. `test-restore.py` was not run: nothing it covers changed.

Changed in step 2: refused typing (not allowed, not attached, over the rate) is answered with `Failure("input_refused")` instead of `forbidden` and `limit_exceeded`. Those two codes already mean "a recipient is gone" and "the sharing limit was reached" to the source and show a notice; a refused keystroke must not.

### Step 2, source and viewer (2026-11-28)

- Domain (`Terminals.kt`): `RemoteTerminal.input`, `TerminalShare.typing`, `TerminalSharingStatus.typingAvailable` (the current stream is protocol 2), and `TerminalSharing.allowTyping(id, allowed)`. All new fields default to false.
- Transport: `terminalStream` takes the protocol to send in the hello; the default stays 1.
- `DesktopTerminalSharing`, source side:
  - asks for protocol 2; when the server answers `unsupported_protocol` it connects again at once with protocol 1 and stays view-only for that credential;
  - `allowTyping` republishes the session with the flag; it fails for a session that is not shared and, when turning typing on, while the stream does not carry typing;
  - a typed frame is written to the local session, like local keys, only if the share allows typing, the frame names this device as source, and the typing device is a recipient attached now; a broken or empty payload is dropped. Everything else is dropped silently. The write happens under the same lock as `allowTyping`, so once typing is turned off no more bytes arrive;
  - a new share, the end of the stream, stopping the share and closing the session all end typing; after a reconnect sessions are published view-only.
- Viewer side: `view(remote).input` sends typed bytes in frames of at most 4 KiB, only while its output is collected, the stream is protocol 2 and the directory lists the session with `input = true`; otherwise it does nothing. `resize` still does nothing.
- `input_refused` is ignored by the client: it leaves the notice as it was.

The device setting for new terminals is left for step 4: it is a call to `allowTyping` right after sharing.

Tests: `TerminalSharingTest.aViewerTypesOnlyWhileTheSourceAllowsItAndTheSourceChecksForItself`, two clients against the real relay on PostgreSQL. View-only share: nothing typed arrives. Allowed: keys and a 10 000-byte paste arrive in order; resize does nothing. Frames a faulty relay could pass on (another typist, another source, broken and empty payloads) are dropped by the source. Turning typing off, detaching, the end of the stream, stopping the share and closing the session each stop typing. An older server: the client asks for 2, then 1, shares view-only and cannot allow typing. A mutation that removes the source-side check makes this test fail. The relay test now expects `input_refused`.

Checks: `./release-checks.sh clients` passes; `python3 backend/scripts/test-postgres.py --clients`: 55 server and 77 client storage tests, none skipped.

### Step 3, audit log (2026-11-28)

- Migration `18.sqm`: table `terminal_audit(id, kind, started_at, ended_at, session_title, device_id, device_name, bytes)`, `kind` limited to `allowed`, `stopped`, `typing`. Queries in `TerminalAudit.sq`. Device-local like `device_setting`: never in the outbox, never synchronized.
- Domain: `TerminalAuditKind`, `TerminalAuditEntry`, `TERMINAL_AUDIT_ROWS = 200` and the port `TerminalAudit` (`record`, `recent`, newest first), next to `TerminalSettings`.
- `SqlTerminalAudit`: adds a line and deletes everything older than the newest 200 in one transaction.
- `DesktopTerminalSharing` takes the log (optional) and a clock:
  - `allowed` when typing is turned on;
  - `typing` per device: from its first accepted keystroke to its detach, its removal from the recipients, or the end of typing; with device ID, its name at that moment and the byte count;
  - `stopped` when typing ends for any reason: switched off, the share stopped or replaced, the session closed, the stream ended. Open periods are written first.
  - A failed write is ignored: the log is a record, not a gate.
- The desktop app passes `SqlTerminalAudit` on the workspace database.

Deviation from the plan: one `at` column became `started_at` and `ended_at` (equal for `allowed` and `stopped`), because a typing period needs both; `device_id` and `device_name` are empty for switch lines. A device that attaches but types nothing gets no `typing` line.

Tests: `TerminalAuditTest` (empty at first, newest first, every field kept, survives reopening, not in the outbox, bounded to 200 rows). `TerminalSharingTest` typing test, on the real relay: after switching off the log is `allowed`, `typing` (Laptop, 10 004 bytes), `stopped`, in time order, and no line holds typed text; a detach ends a period; the end of the stream, stopping the share and closing the session each add `stopped`. `DatabaseTest.everyHistoricalVersionUpgradesWithoutLosingRows` covers the upgrade from version 17.

Checks: `./release-checks.sh clients` passes; `python3 backend/scripts/test-postgres.py --clients`: 55 server and 78 client storage tests, none skipped. `test-restore.py` was not run: the server's backup and restore are unchanged.

### Step 4, screens (2026-11-28)

- Domain: `TerminalPreferences.typeNew` (off) and `TerminalShare.typingNow`, the devices that typed in the last 5 seconds.
- `SqlTerminalSettings` stores `terminal.type_new` next to `terminal.share_new` (`TerminalSettingsTest` covers it).
- `DesktopTerminalSharing` marks a device as typing just now on its first keystroke and clears the mark after 5 quiet seconds or when its period ends. The status changes twice per burst of typing, not on every key.
- `TerminalsPresenter`:
  - intents `AllowTyping(id, allowed)` and `TypeNew(enabled)`;
  - a new terminal is shared and then allowed typing only when both settings are on; an older server or a missing device leaves it view-only or private, without an error;
  - takes the log and a time format; `TerminalsState.audit` holds the lines, newest first, read again whenever the shares change. A line says when, which device and how many bytes, never what was typed.
- Terminals screen:
  - on a shared terminal, a keyboard toggle "Allow typing into … from my devices", off by default; not shown on a private terminal;
  - the badge says "Typing allowed", the status line "Typing allowed for Laptop · Laptop typed just now · 1 watching", with the server warning extended to typing;
  - on the viewer, a remote terminal that accepts typing says "You can type" and "What you type runs on Desktop"; otherwise it stays "View only".
- Settings, Terminals on this device: "Also allow typing from my devices", enabled only while "Share new terminals" is on; "Typing from other devices" lists the last 20 lines of the log, or a note while it is empty.
- The desktop app passes the log and the calendar's time format to the presenter.

Deviation: the plan said the viewer's terminal becomes focusable for typing only while the session accepts typing. The widget already sends keys to `view().input`, which does nothing while typing is not allowed, and focus is still needed to select and copy text. So the surface is unchanged, and the badge and status line tell whether typing goes through.

Tests: `TerminalsPresenterTest` (a private terminal cannot allow typing; a shared one starts view-only and toggles; the setting applies only together with sharing new terminals; an older server leaves a new terminal view-only without an error and explains a manual attempt; log lines are formatted and reloaded). `TerminalsScreenTest` (no toggle on a private terminal; the toggle sends both intents; badge, status line and "typed just now" on the source; "You can type" and "View only" on the viewer). `SettingsScreenTest` (the new switch is off and disabled without sharing of new terminals; empty and filled log). `TerminalSharingTest` now also checks "typed just now" and its fading.

Checks: `./release-checks.sh clients` passes; `python3 backend/scripts/test-postgres.py --clients`: 55 server and 78 client storage tests, none skipped. One run of `:shared:presentation:jvmTest` failed in `ServerPresenterTest.aJoiningDeviceWaitsByItselfUntilApprovedOrTheLinkStopsWorking`, a test this step does not touch; it passed three reruns and the release checks.
