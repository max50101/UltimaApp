# Terminals — technical architecture (plan)

2026-11-21. Architect output for ADR-026. **Nothing here is implemented.** The step 1 spike was run on 2026-11-21; see “Spike results”. Work must not start before the M6D gate. The UX is in [DESIGN.md](../design/DESIGN.md) (“Terminals and feature visibility”). This plan was written against the code as it is today; file and class names below were checked in the repository.

## Summary

The desktop app starts shell sessions itself through a PTY, shows them in an embedded terminal widget, and can publish the output of chosen sessions to chosen paired devices of the same account. A viewing device renders the same byte stream in the same widget, read-only.

Two planes are kept apart:

- **Local plane** (no network): PTY process ↔ terminal widget on the source desktop. It must keep working with the server down and must never slow down because a viewer is slow.
- **Relay plane**: one authenticated WebSocket per device to the Ktor server. The server keeps an in-memory registry, authorizes every publish/attach, and forwards frames. It stores nothing in PostgreSQL and writes no terminal content to disk or logs.

No new Gradle module, no database migration on either side, no change to existing endpoints.

```text
source desktop                              server                         viewer desktop
PtyTerminalHost (pty4j)                 TerminalRelay (memory)
   │ bytes                                    ▲   │
   ├──► JediTerm widget (local)               │   │
   └──► TerminalSharing ── WS /v1/terminals/stream ──► TerminalSharing ──► JediTerm widget (read-only)
          scrollback ring, seq                authz + fan-out                 attach / detach only
```

## Decisions that differ from or sharpen ADR-026

1. **Viewers cannot resize.** ADR-026 listed resize as a first control message. In view-only mode a remote resize would change the source user's own terminal, so the viewer-to-source direction carries only attach and detach. Resize and input are reserved for the later remote-input ADR. ADR-026 is corrected accordingly.
2. **Recipients are an explicit device list captured when sharing is switched on.** A device paired later does not see an already shared session until the user shares again. This matches how inbox recipients are validated today.
3. **Output leaves the source only while at least one viewer is attached.** With no viewer, nothing is sent to the server at all.

## Affected areas

| Module | Change |
|---|---|
| `gradle/libs.versions.toml`, `settings.gradle.kts` | Add pty4j, jediterm-core/ui, ktor-server-websockets, ktor-client-websockets. Add the JetBrains repository with a content filter for `org.jetbrains.jediterm` only. |
| `:shared:protocol` | New `Terminals.kt`: versioned frame types and limits. |
| `:shared:domain` | New `Terminals.kt`: models and two ports (`TerminalHost`, `TerminalSharing`). No toolkit, PTY or transport types. |
| `:platform:desktop` | pty4j adapter for `TerminalHost`; factory for the JediTerm Swing component. Both libraries are dependencies of this module only. |
| `:shared:data` | `SyncTransport` gains one stream method; `DesktopSyncTransport` implements it over the existing pinned-TLS client; new `DesktopTerminalSharing`; small credential accessor on `SqlServerSync`. No SQLDelight change. |
| `:shared:presentation` | New `TerminalsPresenter` with state/intents, same shape as `InboxPresenter`. |
| `:shared:ui` | New `TerminalsScreen` (cards, switches, viewer list) in `commonMain`; `WorkspaceDestination.TERMINALS` after `INBOX`. The terminal surface is a composable slot parameter, so `shared:ui` stays free of Swing. |
| `:apps:desktop` | Wires host, sharing and presenter in `DesktopSessionFactory`; `DesktopSession`/`WorkspaceSession` expose state, intents and per-session IO; a `SwingPanel` composable fills the slot. |
| `:server` | Install the WebSockets plugin in `foundation`; new `http/TerminalRoutes.kt` and `TerminalRelay.kt`; `accountRoutes` wires them; device revocation notifies the relay. No migration. |

Android and iOS are untouched. `shared:ui` keeps compiling for Android because the Swing surface lives in `apps:desktop`.

## Contracts

### Domain (`shared/domain/.../Terminals.kt`)

```kotlin
data class TerminalSession(val id: String, val title: String, val cols: Int, val rows: Int,
    val running: Boolean, val sharedWith: List<String> /* device ids */, val viewers: Int)
data class RemoteTerminal(val sourceDeviceId: String, val sourceName: String, val id: String,
    val title: String, val cols: Int, val rows: Int)
data class TerminalsStatus(val linked: Boolean, val relay: RelayState, val local: List<TerminalSession>,
    val remote: List<RemoteTerminal>, val devices: List<PairedDevice>, val notice: String?)
enum class RelayState { OFFLINE, CONNECTING, ONLINE, UNSUPPORTED }

/** Byte-level access for a widget. Output is hot; a collector that falls behind loses nothing locally. */
interface TerminalIo {
    val output: Flow<ByteArray>
    fun input(bytes: ByteArray)          // local keyboard only; remote IO implements this as a no-op
    fun resize(cols: Int, rows: Int)     // local only
}

interface TerminalHost {                 // implemented in :platform:desktop
    suspend fun start(): String
    suspend fun close(id: String)
    fun sessions(): List<TerminalSession>
    fun io(id: String): TerminalIo
    suspend fun closeAll()
}

interface TerminalSharing {              // implemented in :shared:data
    suspend fun run()                    // owns the socket; returns only on cancellation
    suspend fun status(): TerminalsStatus
    suspend fun share(id: String, recipientDeviceIds: List<String>)
    suspend fun stopSharing(id: String)
    fun view(remote: RemoteTerminal): TerminalIo   // attaches on first collection, detaches on cancel
}
```

High-rate bytes never pass through presenter state. The presenter holds lists and flags; widgets collect `TerminalIo.output` directly.

### Wire protocol (`shared/protocol/.../Terminals.kt`)

Endpoint: `GET /v1/terminals/stream`, WebSocket upgrade, `Authorization: Bearer <device credential>` on the handshake, same TLS pinning as every other request. Frames are JSON text frames of one `@Serializable` sealed type; byte payloads are base64, the same convention as file chunks (ADR-024). `TERMINAL_PROTOCOL = 1`.

| Direction | Frame | Purpose |
|---|---|---|
| client → relay | `ClientHello(protocol)` | First frame. Unsupported version is answered with `Failure` and close. |
| relay → client | `Hello(protocol, limits)` | Accepted; carries the limits below. |
| relay → client | `Directory(sources)` | Sessions this device is allowed to view. Pushed on every change. |
| source → relay | `Publish(sessionId, title, cols, rows, recipients)` | Share or re-share. Recipients are validated as active devices of the same account. |
| source → relay | `Unpublish(sessionId)` | Stop sharing; viewers get `Closed`. |
| source → relay → viewers | `Output(sessionId, seq, data)` | Live bytes. `seq` is the byte offset of the first byte. |
| source → relay → one viewer | `Snapshot(sessionId, viewerDeviceId, seq, cols, rows, data)` | Scrollback replay for a newly attached viewer. |
| source → relay → viewers | `Resized(sessionId, cols, rows)` | The source window changed size. |
| viewer → relay | `Attach(sourceDeviceId, sessionId)`, `Detach(...)` | Start or stop viewing. |
| relay → source | `ViewerAttached(sessionId, viewerDeviceId)`, `ViewerDetached(...)` | Source sends a `Snapshot`, and starts or stops emitting `Output`. |
| relay → viewer | `Resync(sessionId)` | Viewer fell behind and was cut off; it must attach again. |
| relay → viewer | `Closed(sessionId, reason)` | Unpublished, source offline, or access removed. |
| relay → client | `Failure(code)` | `unsupported_protocol`, `limit_exceeded`, `forbidden`, `invalid_frame`. |

Limits (constants in the protocol file, enforced by the relay, respected by clients):

- 6 published sessions per source device; 16 attached viewers per session.
- `Output` payload at most 8 KiB decoded; `Snapshot` payload at most 256 KiB decoded.
- WebSocket `maxFrameSize` 512 KiB; ping every 15 s, timeout 30 s.
- One stream per device; a second connection with the same device replaces the first.

Remote input is added later as protocol 2 with new frame types and a per-session grant. Protocol 1 has no field for it.

## Component design

### Source side

- `PtyTerminalHost` starts `$SHELL` (fallback `/bin/bash`) with `TERM=xterm-256color` in the user's home directory. One reader coroutine per session on `Dispatchers.IO` publishes to a `MutableSharedFlow<ByteArray>` with a bounded buffer and `DROP_OLDEST` for remote consumers only; the local widget is fed first.
- Each session keeps a 256 KiB ring of the latest raw output and the running byte offset. The ring exists only in memory on the source.
- On `ViewerAttached`, the sharing component sends `Snapshot` with a terminal reset followed by the ring, then live `Output` coalesced to at most one frame per 30 ms and 8 KiB.
- Closing a session destroys the process (terminate, then force after 2 s), unpublishes it and drops its ring. `closeAll()` runs on workspace logout, workspace close and app exit, inside the existing session shutdown path in `DesktopSession.run`'s `finally` block, next to `focus.close()`.

### Server relay

- `TerminalRoutes` authenticates the upgrade with the existing `RequestContext.principal(call)`, decodes frames with a size check before parsing, and hands typed frames to the relay. It never logs frame content; failures log the exception class only, as `foundation` already does.
- `TerminalRelay` holds, per account, the connected devices and published sessions. It has no JDBC access. Recipient validation goes through `ServerDatabase.readWrite(principal) { it.identities… }`, which also revalidates the caller's credential inside the transaction, as `InboxService.send` does.
- Each connection has a bounded outbound channel (64 frames). The relay never suspends a source on a slow viewer: when a viewer's channel is full, the relay clears it, sends `Resync` and detaches that viewer.
- Revocation: `IdentityService.revoke` succeeding calls `relay.drop(deviceId)`, which closes that device's stream, removes its published sessions and detaches it everywhere. As a safety net the relay revalidates every open connection once a minute and on every `Publish` and `Attach`.
- Server stop closes all streams (`ApplicationStopping`, like `InboxCleanupWorker`). After a restart the registry is empty; clients reconnect and republish.

### Client relay component

- `DesktopTerminalSharing.run()` loops: get the bound account and token, open the stream, send `ClientHello`, republish current shares, serve frames; on failure back off with jitter (1, 2, 5, then 10 s; changed from 1 s to 30 s by [terminals-comfort.md](terminals-comfort.md)) and retry.
- Credentials: `SqlServerSync` gets an internal accessor that takes the existing gate only long enough to read the binding and token, plus an internal `StateFlow` that changes whenever the token is set or cleared. The stream is collected with `collectLatest` on that flow, so disconnect, logout, revocation and re-pairing close it immediately. The token still never leaves `:shared:data`.
- The long-lived socket must not hold the connection gate, so other sync work is never blocked by terminal traffic.
- A 404 or 426 on upgrade sets `RelayState.UNSUPPORTED` with a notice, the same compatibility behaviour as the inbox against an older server.
- Viewer side: `view(remote)` returns a `TerminalIo` whose `output` sends `Attach` on first collection and `Detach` on cancellation. A gap in `seq` or a `Resync` triggers a fresh attach. Nothing received is written to disk.

### UI

- `TerminalsScreen(state, onIntent, surface)` in `shared:ui` draws session cards, the share switch, recipient names and the remote list. `surface: @Composable (TerminalIo, readOnly: Boolean, Modifier) -> Unit` is supplied by the caller.
- `apps:desktop` supplies the surface with `SwingPanel` hosting the JediTerm component built by `:platform:desktop`. A small `TtyConnector` adapter maps JediTerm reads/writes/resizes to `TerminalIo`. For a remote session the adapter ignores writes and resizes and the widget is not focusable for typing.
- Presenter rules: new sessions are private; sharing requires a linked, unlocked workspace; switching sharing on uses the currently active paired devices as recipients and shows their names; a locked workspace shows no sessions.

## Implementation plan

Each step builds and is testable on its own.

1. **Spike, not merged.** Confirm three things on this machine and record the result in this file: (a) JediTerm inside `SwingPanel` with Compose 1.10.3 on X11 and Wayland, including how it layers with dialogs, menus and the persistent timer bar; (b) a WebSocket through `ktor-client-java` with the pinned `SSLContext`, a bearer header on the handshake, and the client's 15 s `HttpTimeout` not cutting the stream; (c) licences from the published artifacts.
2. **Build setup.** Pin versions in the catalog, add the filtered JetBrains repository, add dependencies to `:platform:desktop`, `:shared:data` (jvmMain) and `:server`.
3. **Local terminals.** Domain models and `TerminalHost`; `PtyTerminalHost`; presenter; screen; destination; session wiring. No network. This is usable alone.
4. **Protocol and relay.** `Terminals.kt` in protocol; WebSockets plugin; routes; relay; revocation hook; server tests.
5. **Sharing from the source.** Transport stream method; `DesktopTerminalSharing` publish path, ring, snapshot, coalescing; credential accessor.
6. **Viewing.** Directory, attach/detach, resync; read-only surface; remote list in the screen.
7. **Acceptance and docs.** Two workspaces on one machine against a local server, then two PCs; implementation report in `docs/implementation/`; update ARCHITECTURE.md from “approved, not implemented”.

## Spike results (step 1)

2026-11-21. Throwaway project outside the repository; nothing was merged and no project build file changed. Machine: elementary OS 8.1, Pantheon on X11, Java 21, Compose 1.10.3, Kotlin 2.4.21, Ktor 3.6.0, JediTerm 3.76, pty4j 0.14.0. **Wayland was not run** (this session is X11); it stays open and must be checked before terminals are advertised there.

### (a) JediTerm inside `SwingPanel`

| Check | Result |
|---|---|
| Shell through pty4j renders in the widget, colours included | Pass. A marker printed by the shell was read back from the widget's text buffer. |
| Window resize reaches the shell | Pass. `stty size` reported 33×122, then 22×84 after the window shrank; the connector received the same sizes. |
| Keyboard focus | The terminal panel became focus owner on request. Real typing was not automated. |
| Closing | Widget closed and shell destroyed; no child process left. |
| Compose content beside the terminal (timer bar, buttons) | Pass, drawn normally. |
| Compose content over the terminal: dropdown menu, `AlertDialog`, an overlay box | **Fail.** All three are drawn behind the terminal. Only the dialog scrim outside the terminal area is visible. |
| `compose.interop.blending=true` | No effect on Linux. |
| `compose.layers.type=COMPONENT` | No effect; still hidden. |
| `compose.layers.type=WINDOW` | Unusable: corrupted rendering and the run failed. |
| Not composing the `SwingPanel` while a menu or dialog is open, with a placeholder in its place | **Pass.** Dialog and menu fully visible; the same widget instance came back afterwards with its content and shell intact. |

Decision for step 3: no global Compose switch is used. Two rules instead:

1. The terminal surface never shares screen area with other Compose content. The timer bar, cards and controls sit beside it.
2. While any dialog, menu or popup of the window is open, the surface slot shows a placeholder instead of the `SwingPanel`. The widget and its session are kept by the caller, not created in the `SwingPanel` factory, so they survive. This needs one "overlay open" flag from the desktop app to the surface; `shared:ui` stays free of Swing.

### (b) WebSocket through `ktor-client-java`

Client built exactly like `DesktopSyncTransport` (pinned `SSLContext`, HTTPS endpoint identification, `HttpTimeout` 15 s request / 5 s connect) plus the client `WebSockets` plugin, against a Netty server with a self-signed EC certificate and the limits from this plan.

| Check | Result |
|---|---|
| Handshake with `Authorization: Bearer` | Pass; the server saw the header on the upgrade request. |
| Stream outlives the 15 s request timeout | Pass: open 45 s including 25 s with no data frames. |
| Snapshot-sized frame (350 KiB text, 512 KiB limit) | Pass. |
| Client-to-server frame after the long idle | Pass. |
| Server stop | Noticed by the client at once. |
| Wrong or missing token | Refused before upgrade: `WebSocketException`, "expected status code 101 but was 401". |
| Wrong certificate pin | Refused: `SSLHandshakeException`, fingerprint mismatch. |
| Server without the route | Refused with `WebSocketHandshakeException` and **no message or status**. |

The fallback second client engine is not needed. One consequence for step 5: the client cannot tell 404 from other handshake failures by status, so `RelayState.UNSUPPORTED` cannot rely on reading 404 from the exception. Decide in step 5 between a plain `GET` capability probe on the same path before upgrading, and treating that exception type as unsupported.

### (c) Licences and artifacts

| Artifact | Licence in the published POM | Note |
|---|---|---|
| `org.jetbrains.jediterm:jediterm-ui` and `jediterm-core` 3.76 | LGPL 3.0 | Only on the JetBrains repository, not Maven Central. The jars contain no licence file. **Owner decision:** accept LGPL 3.0 for a bundled library (it must stay replaceable and its licence must ship with the package). |
| `org.jetbrains.pty4j:pty4j` 0.14.0 | Eclipse Public License 1.0 | Maven Central. Brings JNA 5.19.1 and native `libpty.so` for several Linux architectures. |
| `net.java.dev.jna:jna`, `jna-platform` 5.19.1 | LGPL 2.1 or later, or Apache 2.0 (dual) | Transitive. |
| `io.ktor:ktor-client-websockets`, `ktor-server-websockets` 3.6.0 | Apache 2.0 | Same version as the existing Ktor dependencies. |

Build finding for step 2: `jediterm-ui` declares `jediterm-core` with runtime scope only, so both must be declared; a content filter for the group `org.jetbrains.jediterm` on the JetBrains repository resolves them.

### Build setup (step 2), done 2026-11-21

The owner accepted LGPL 3.0 for JediTerm. Versions are pinned in `gradle/libs.versions.toml` (JediTerm 3.76, pty4j 0.14.0; the two Ktor WebSocket modules follow the existing Ktor version). `settings.gradle.kts` has the JetBrains repository limited to the `org.jetbrains.jediterm` group. Dependencies: pty4j and both JediTerm jars in `:platform:desktop`, `ktor-client-websockets` in `:shared:data` jvmMain, `ktor-server-websockets` in `:server`. No source uses them yet. The desktop platform and app tests pass, the data and server modules compile, and the deb builds with the new jars inside (about 98 MB, up from 92 MB). The backend Docker image was not rebuilt.

### Local terminals (step 3), done 2026-11-21

Implemented; see [terminals-local.md](terminals-local.md) for the report. Deviations from this plan, each forced by the code or the spike:

- `TerminalIo.output` is a `Flow<ByteArray>` as planned, and each collection first replays the kept output. `:shared:domain` had no coroutines dependency, so it now exposes `kotlinx-coroutines-core` (owner preference 2026-11-21: coroutines, not callbacks).
- `TerminalSession` has no `sharedWith`/`viewers` yet; they arrive with sharing in step 5.
- The screen shows one terminal at a time behind tabs instead of a scrolling list of cards, because the native widget cannot be clipped or overlapped by Compose content.
- The surface slot is `(TerminalSession, Modifier)`; the application resolves the session's IO.

### Protocol and relay (step 4), done 2026-11-21

Implemented: `Terminals.kt` in `:shared:protocol`, `TerminalRelay` and `http/TerminalRoutes.kt` in `:server`, the WebSockets plugin in `foundation`, the revocation hook in the revoke route, a one-minute revalidation job and close-all on server stop. No migration. Notes against this plan:

- Frames forwarded to a viewer (`Output`, `Snapshot`, `Resized`) carry a `sourceDeviceId` filled in by the relay, and `Resync`/`Closed` name the source too, because a viewer can watch sessions of several sources and session ids are only unique per source.
- A repeated `Attach` from a device that is already viewing sends `ViewerAttached` again; that is how a viewer asks for a fresh snapshot after `Resync`.
- A viewer that falls behind is detached from every session it watches on that stream, not only one, because the outbound buffer is per connection.
- A recipient list has 1 to 32 devices and never the source itself.
- The relay has no logging at all. The stream test attaches a log appender and checks that neither payload nor credentials appear.
- Tests: `TerminalFrameTest` (protocol), `TerminalRelayTest` (rules, no database), `TerminalStreamTest` (real route, credentials and HTTP revocation, with the test database). The Ktor test client does not expose the handshake status, so "refused with 401 before upgrade" is asserted only as "no socket opened"; the 401 itself was seen on the real engine in the spike.

No client uses the endpoint yet (steps 5 and 6).

### Sharing from the source (step 5), done 2026-11-21

Implemented: `TerminalSharing` port and status models in `:shared:domain`; `SyncTransport.terminalStream` with the desktop implementation over the existing pinned client; `DesktopTerminalSharing` in `:shared:data`; a credential flow and a paired-device accessor on `SqlServerSync`; a share switch in `TerminalsScreen`; the presenter starts and stops sharing. Notes against this plan:

- Sharing state is a separate `TerminalSharingStatus` (shares by session id) instead of `sharedWith`/`viewers` fields on `TerminalSession`, so the PTY host knows nothing about the network.
- The switch shares with every other active device of the account at that moment; there is no per-device picker yet.
- The snapshot carries no reset sequence. The viewer resets its screen when a snapshot arrives (step 6), which keeps byte offsets exact.
- The source keeps its own 256 KiB window per shared session while someone is watching, in addition to the host's window.
- Older server detection: a refused handshake containing 401 is a refused credential; otherwise an ordinary authenticated request to the same path is made and 404 means "unsupported". An `unsupported_protocol` reply is treated the same way.
- If the socket cannot keep up, output frames are dropped on the source (bounded queue of 256 frames) and the viewer recovers through the offset gap. Local terminals are never slowed.
- Tests: `TerminalSharingTest` (two paired clients against the real relay: nothing read before attach, gap-free ordered output, 8 KiB frames, resize, bounded snapshot, reconnect and republish, detach stops reading, unpublish, credential cleared, older server), plus presenter and screen tests.

Nothing can display a shared terminal yet; that is step 6.

### Viewing (step 6), done 2026-11-21

Implemented: `RemoteTerminal` and `TerminalSharing.view` in `:shared:domain`; directory, attach/detach, gap detection and resync in `DesktopTerminalSharing`; remote tabs and a view-only header in `TerminalsScreen`; the same `TerminalSurface` shows a remote session. Notes against this plan:

- A viewer resets its terminal (`ESC c`) before every snapshot, so a reconnect or resync never leaves stale output on screen.
- A viewer ignores output until its first snapshot, and asks for a new snapshot on an offset gap, on `Resync`, after its own reconnect, and when a session it is waiting for is listed again.
- When the source stops sharing or goes offline the viewer prints one line saying sharing has ended; the tab disappears with the next directory.
- The viewer widget uses its own size, not the source's columns and rows. Lines wrap differently when the windows differ, and full-screen programs can look wrong. The header shows the source's size. Matching the size is left open.
- The remote widget is not made unfocusable; keys typed there go to a no-op.
- Tests: `TerminalSharingTest.aSecondDeviceWatchesReadOnlyAndRecoversAfterTheConnectionBreaks` (two paired clients, each with the real sharing component, against the real relay), plus presenter and screen tests.

Step 7 (acceptance with two running applications, then two PCs) is not done.

### Still open after the spike
- Shipping the LGPL and EPL licence texts inside the package (required before a release). 2026-11-24: the texts and a notices file are in `kmp/apps/desktop/distribution/common/licenses/` and wired into the deb package and the Mac bundle; no package has been built with them yet, so their presence in a built package is not verified.

- Wayland session (owner login needed).
- pty4j native library extraction inside the installed deb package.
- Real keyboard typing, copy/paste and scrollback behaviour by hand.
- The LGPL decision above.

## Tests

- **Protocol:** round-trip of every frame; unknown protocol version rejected.
- **Server** (Ktor test host, database-backed like the existing service tests):
  - upgrade without or with a revoked credential is refused;
  - a device of another account sees an empty directory and cannot attach;
  - a same-account device that is not a recipient cannot attach;
  - publishing to a revoked or foreign recipient is rejected;
  - oversized frame, seventh session and seventeenth viewer are rejected without closing other sessions;
  - a viewer that stops reading gets `Resync` while a second viewer keeps receiving in order;
  - revoking a device closes its stream and its viewers receive `Closed`;
  - source disconnect yields `Closed`; server logs contain no payload text.
- **Platform:** start a shell that prints a marker and read it back; resize reaches the process; `close` and `closeAll` leave no child process. Linux only, skipped elsewhere.
- **Data:** reconnect with backoff and republish; token cleared closes the stream at once; ring never exceeds its bound; snapshot then live output is gap-free by `seq`; `UNSUPPORTED` against a server without the route.
- **Presentation:** new session is private; share requires linked and unlocked; state after close; notices.
- **UI:** `TerminalsScreen` with a fake surface: switch semantics, labels, keyboard reachability, 180 % text, consistent with existing UI tests.
- **Manual:** latency while a build prints fast; server stopped and restarted mid-view; source app closed; laptop suspended and resumed.

## Risks and assumptions

- **Swing inside Compose.** `SwingPanel` is a heavyweight component; Compose content drawn over it (dialogs, menus, the timer bar) may be hidden behind it. Step 1 decides between laying the screen out so nothing overlaps the terminal and enabling Compose's interop blending. This is the main technical unknown.
- **Client WebSocket on the Java engine.** Assumed to support the custom `SSLContext` and handshake headers already used for HTTP. If step 1 disproves it, the fallback is a second client engine for this one stream, which would be a new dependency needing approval.
- **Snapshot fidelity.** Replaying a truncated ring can start in the middle of an escape sequence, so the first screen for a full-screen program (editor, `top`) may be wrong until it redraws. Accepted for the first increment; a screen-state snapshot can replace it later without a protocol change.
- **The server sees content.** Frames pass through server memory unencrypted above TLS. This is the accepted generation 1 trust model; the UI already states it.
- **Viewer size.** The viewer shows the source's columns and rows and scales or scrolls to fit. A narrow viewer window does not reflow the text.
- **Packaging.** pty4j extracts native libraries at run time. This works with `./gradlew :apps:desktop:run`; the packaged distribution must be checked when M6D defines packaging.
- **Environment.** Shells inherit the app's environment. The desktop app holds its credential in the keyring, not in environment variables, so nothing sensitive is inherited today; this must stay true.
- **Not covered here:** remote input, cross-account viewing, Android viewer, a detached host process that survives the app, and the per-device feature-visibility setting from the design (a separate small feature).

## New files

| File | Responsibility |
|---|---|
| `kmp/shared/protocol/.../protocol/Terminals.kt` | Frame types, protocol version and limits. |
| `kmp/shared/domain/.../domain/Terminals.kt` | Models and the `TerminalIo`, `TerminalHost`, `TerminalSharing` ports. |
| `kmp/platform/desktop/.../PtyTerminalHost.kt` | pty4j sessions, reader coroutines, process cleanup. |
| `kmp/platform/desktop/.../TerminalComponent.kt` | Builds the JediTerm Swing component over a `TerminalIo`. |
| `kmp/shared/data/.../data/DesktopTerminalSharing.kt` | Stream lifecycle, publish/attach, ring and snapshot, reconnect. |
| `kmp/shared/presentation/.../TerminalsPresenter.kt` | State, intents and periodic status refresh. |
| `kmp/shared/ui/.../ui/TerminalsScreen.kt` | Screen layout with the surface slot. |
| `kmp/apps/desktop/.../desktop/TerminalSurface.kt` | `SwingPanel` composable that fills the slot. |
| `backend/.../server/TerminalRelay.kt` | In-memory registry, authorization and fan-out. |
| `backend/.../server/http/TerminalRoutes.kt` | WebSocket route, authentication, bounded decoding. |
| Matching test files in each module | As listed under Tests. |

Existing files changed: `gradle/libs.versions.toml`, `settings.gradle.kts`, three module build files, `SyncTransport.kt`, `DesktopSyncTransport.kt`, `SqlServerSync.kt`, `WorkspaceNavigation.kt`, `DesktopWorkspaceScreen.kt`, `WorkspaceSession.kt`, `DesktopSession.kt`, `DesktopSessionFactory.kt`, `DesktopApplication.kt`, `ApplicationModule.kt`, `AccountRoutes.kt`, `IdentityService.kt` (or its route) for the revocation hook.
