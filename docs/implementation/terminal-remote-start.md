# Starting a terminal on another computer (ADR-041)

## Local implementation · 2026-12-14

Use the updated desktop and server together. In **Settings → Features** on the host, enable **Share new terminals with my devices** and **Also allow typing from my devices**. If desired, set **Require a password for remote starts** before turning on **Let my devices start terminals on this computer**. These settings belong to the local workspace. From another confirmed device, open **Terminals → New terminal on <name>**. Check the target device ID when prompted. The viewer asks for the password once per verified computer during the current app session. After a successful request, it reuses that password for Projects and remote terminal actions. The host still verifies every request.

The viewer keeps the password in memory only. Quitting Ultima or signing out clears it. An access refusal, a change in the computer’s verified keys or withdrawal of the remote start offer also requires a fresh entry. Switching tabs or reopening a viewer does not. Anyone with access to the unlocked viewer can use the remembered password during this time. Git and session management confirmations still apply.

The source opens an ordinary interactive terminal in the user's home directory. The request accepts no command, path or startup options. The session is shared with typing only to the requesting device. The source tab and local audit log identify the requester. Turning off starts prevents new sessions. To disconnect an existing viewer, stop sharing that tab or close it. Hiding Terminals disables starts. Both computers need Ultima running and connected.

### Authorization and limits

- Protocol 4 is required throughout. Each start uses a fresh ADR-042 signed handshake with a separate purpose, ordered device identities, account and random request ID. The source consumes a challenge once. The request is padded before encryption. The response is authenticated and names the new session or explains refusal. The terminal then uses the normal encrypted session protocol. If a Projects offer times out, is interrupted or meets the relay cooldown, the desktop viewer can retry the handshake once with a fresh request ID after checking the same account, device keys and live permissions. An invalid answer stops the exchange. Once the encrypted request goes out, a timeout never retries the operation.
- The relay can see who offers starts, whether a password is required, the parties, timing, request ID and message type. It routes ordered exchanges only within the account and limits each requester to one offer every five seconds. The source checks the same cooldown independently, checks current trust and local permission, and serializes local and remote creation under the six-session limit. Changing settings invalidates pending authorization.
- The optional verifier uses PBKDF2-HMAC-SHA256 with 600,000 iterations, a fresh 16-byte salt and a 16-byte derived value in the OS credential store. See [OWASP password storage guidance](https://cheatsheetseries.owasp.org/cheatsheets/Password_Storage_Cheat_Sheet.html). The source tracks failures locally. Five wrong attempts disable starts across restarts until explicitly re-enabled at the source. If the system credential store cannot be read, the computer stays listed with its password requirement. Ultima rejects the request, invalidates existing project grants and preserves the saved switch. A new request checks the store and password again. Ultima never replays the failed operation. Failed password writes and the five-attempt lockout still disable starts.
- The source still trusts confirmed devices. Without the optional password, an unlocked confirmed device can open a shell. Keep hosting private pending independent review of ADR-042 and the new exchange.

### Storage, rollout and acceptance

SQLite migration `24.sqm` upgrades schema 24 to 25 by rebuilding the bounded local terminal audit table with the additional event kind. Migration 22 was already used by encryption. The existing device settings table stores flags and the failure count. The backend keeps no start history. Back up the workspace before updating. For rollback use the matching older build and pre-upgrade backup. No automatic down migration exists.

The local server image is `ultima-backend:adr041`. It has not been deployed. Physical acceptance remains open. On Linux and Mac verify key store persistence, a start in each direction, typing and host attribution, denial after disabling either prerequisite, lockout and local recovery, and closing or unsharing a tab. Check that offline and unconfirmed devices cannot start sessions.

### Added files

| File | Bytes | Responsibility |
|---|---:|---|
| `24.sqm` | 758 | Preserve audit rows while admitting the remote-start event |
| `RemoteStartAccess.kt` | 5086 | Manage local permission, verifier and lockout |
| `SecureStarts.kt` | 7457 | Authenticate each exchange and encrypt requests and results |

## Original proposal · 2026-12-05

The original notes below describe the proposal before ADR-042. The implementation above supersedes the older protocol fallback, migration number and server trust assumptions.

**Revised the same day after the owner's answer.** The risk of a broken server is not acceptable to the owner, who plans a hosted server. This feature therefore waits for the encryption between devices (ADR-042, `device-encryption.md`): the start request and the whole session travel only inside that channel, so the server can neither forge a start nor read or type into the session. The protocol sketched below is carried inside that channel instead of as plain frames, and the relay's part shrinks to passing it on and counting.

**Password (optional switch at the source).** Set on the computer that allows starts; kept there as a slow hash in the system's key store; entered on the other device once per app session, kept there only in memory, sent only inside the encrypted channel. The source counts wrong tries and switches "Let my devices start terminals" off after five, until someone switches it on at that computer. This guards against a stolen device of the account; the server is already kept out by the channel.

## What works today, without any change

On the PC, in Settings → Features:

- "Share new terminals with my devices"
- "Also allow typing from my devices"

With both on, every terminal opened on the PC from then on is shared and can be typed into from the Mac; nothing is clicked per terminal. What is still needed is somebody at the PC who opens a terminal, and the application running there.

## What the owner asked for

Open a terminal on the main PC from the Mac, without going to the PC.

## What it becomes

- On the PC a third switch under the two above: "Let my devices start terminals on this computer". Off by default, kept on this device only. It needs the two above and is switched off with them.
- On the Mac, in Terminals, each computer that allows it shows "New terminal on <name>". It starts a session on that computer, in the home folder, shared with typing, and opens it on the Mac.
- On the PC the session is an ordinary tab, marked "started from <device>"; it can be closed or its sharing stopped there like any other. The local log gets a line.
- It works only while the application runs on the PC (it can open at login) and is connected.

## Design

### Protocol 4

- The source's publish of its choices carries `startable`; the directory names the devices that are.
- New frame viewer → relay → source: `TerminalStartRequest(targetDeviceId, requestId)`; answer `TerminalStartResult(requestId, sessionId | reason)`. Reasons: `not_allowed`, `limit`, `busy`.
- An older client is never sent the announcement; a client steps down to protocol 3 on an older server and hides the button.

### Relay (`TerminalRelay.kt`)

Passes a request only between devices of one account, only to a device that announced `startable`, at most one in five seconds per requesting device. Nothing is stored.

### Source (`DesktopTerminalSharing.kt`, `TerminalsPresenter.kt`)

Checks its own setting again, then the limit of six sessions, starts through `TerminalHost.start()`, shares the session and allows typing, records who asked. The answer carries the session id so the viewer can open it at once.

### Storage

`TerminalPreferences` gains the switch. The log gets a kind `STARTED_REMOTELY`: local migration 22, which rebuilds the table's check once more.

## Steps

1. Protocol 4 and the relay, with relay tests.
2. The source: the setting, the check, the start, the log.
3. The viewer: the button, opening the new session.
4. Server rebuild, acceptance PC ↔ Mac.

## What the owner decides

With the switch on, a paired device can get a shell on the PC at any time the application runs, not only in terminals a person opened. A stolen credential of a paired device, or the server's host, could use that. Revoking the device or switching it off ends it. This is the reason the decision is the owner's and the switch is off by default.

## Not part of it

Running a given command, choosing the folder, starting the application on the PC when it is not running, waking the PC.

## Desktop sessions and image previews

The desktop terminal sidebar groups tabs by registered project within each device. Local project launches keep their project identity. Ordinary shells on Linux and macOS follow the nearest registered folder when the working directory changes. Remote groups use only session associations already learned from Projects during this connection. The sidebar preserves tab numbers and shows a flat list when no projects are known.

**Projects → Active sessions** lists running terminals launched from the project. Open returns to the same process. Recent Codex chats are saved conversations that can be resumed. A shell opened elsewhere and changed into the project with `cd` stays outside this list.

To close a remote session, open its terminal and choose the close icon beside the typing status. Confirm the host and title before stopping running commands. The host checks the original device, attachment, typing and remote-start permissions, including the password when configured. Opening an existing shared session does not transfer ownership.

In a new desktop terminal, open a local image link in Codex. Click the side preview to enlarge it, zoom, save to Downloads or add the preview to Results. **Published originals** opens the session gallery for full-resolution files previously published with `ultima publish`. Codex scales its PNG to fit the terminal. The preview alone cannot recover the original. Remote preview requires an attached viewer with typing permission and Results support.

The desktop host accepts up to six concurrent Kitty direct PNG previews per terminal (up to 8 MiB and 8 megapixels each, 16 MiB and 16 megapixels combined). It ignores indirect file references and replaces each transfer with an opaque marker for terminal replay. Updating or deleting one numbered image leaves the others in place. When Codex scrolls a preview out of its old position, the host keeps the PNG within the same budget so it can be placed again without retransmission. Hidden previews cannot be read or saved. The oldest hidden preview expires first when the budget is exceeded, followed by the oldest visible one. The viewer fetches the image in bounded blocks through the encrypted live Results channel. Only an explicit save creates a gallery file.

## Publish from a regular terminal

On each Linux or Mac host, import the project in Ultima. Run `ultima install-cli` once **inside a new Ultima terminal** to install the per-user publisher and Codex skill. It preserves unrelated files. In an ordinary terminal or IDE, work from the project or any subdirectory. Use `~/.local/bin/ultima` if that directory is missing from PATH.

```sh
ultima status
ultima publish "login screen.png" settings.png
```

The standalone command chooses the closest registered ancestor of the current directory. It ignores inherited terminal destinations, works with Ultima closed and requires no network connection. Workspace selection follows `ULTIMA_DATA_DIR`, then the desktop's selected workspace, then the default under `XDG_DATA_HOME` or `~/.local/share`. If you override the app workspace, use the same absolute override in the shell. Unregistered folders cannot publish.

Open **Projects → the project → Results** on a connected device once Ultima is running again. Each external publication is a separate batch in project history. It grants no access to the shell. Inside an Ultima terminal, `ultima publish` continues to use its own session. To publish directly to the nearest registered project instead, use `ultima publish --project FILE...`.

## Results · 2026-12-20

Use an updated relay, desktop host and viewer. A terminal launched from Projects keeps its original project. In a regular Ultima shell, use `cd` to enter a registered folder before starting Codex. Results combines this shell’s publications with the history of the nearest registered project. The host checks the shell’s current directory, including subdirectories, each time files are requested. Leaving that project removes its history from the gallery. The terminal’s own publications remain available. No files are moved or copied.

- Save finished screenshots in `$ULTIMA_OUTPUT_DIR`, or run `ultima publish "login screen.png" settings.png` from the host shell. The command copies the selected files into this session's private directory, preserving older copies. Only direct, visible, regular files between 1 byte and 64 MiB are listed. Links and nested directories are excluded.
- To let Codex discover the publishing instructions across projects, run `ultima install-skill` once per host user. This creates `~/.agents/skills/ultima-results/SKILL.md` and updates the previous bundled version while preserving customized skills. Start a fresh Codex chat and ask it to use `$ultima-results` to publish the requested screenshots. New Codex chats launched through Projects receive the session output directory as an additional writable directory. Resuming a chat keeps its existing permissions because Codex can reject `--add-dir` during resume. The terminal receives `$ULTIMA_OUTPUT_DIR`, but a shared Codex daemon can run tools with a different environment. Codex may ask for approval to write to Results.
- If the chat is already running elsewhere, the command is missing, or the destination is uncertain, open **Results → Copy for Codex** in the live desktop terminal. Paste the instructions into that chat and specify the files to publish. The local helper resolves the selected running session through the host’s workspace socket. It ignores any inherited Results directory for this command. After reopening a terminal, copy fresh instructions. Do not reuse commands across chats. Both desktop apps need the update. For a manually started new CLI chat, use `codex --no-daemon` if supported.
- Open **Results** in the terminal toolbar or the iPhone terminal menu. The count refreshes while the session is visible. Choose **All**, **Images**, **Text**, **Markdown** or **Others** to filter the current list by file extension. Counts reflect the loaded results. Changing the filter clears the selection. **Save all** applies only to the visible category. Open a PNG or JPEG to inspect it. Select two images on desktop to compare them. Save selected originals or all files to Downloads on desktop, or use Files, Photos (images only) or the share sheet on iPhone.
- On desktop, choose **PDF** to filter documents. Click a PDF in Results or Files to open a temporary local copy in the default viewer. Ultima schedules the preview for deletion on normal exit. Use the checkbox and **Save** for a permanent copy in Downloads. On iPhone, tap a PDF under **Others** to use Quick Look.
- **Projects → Results** shows recent project publications, including past sessions and external batches. The gallery lists up to 100 recent files from the most recent 100 session folders, scanning at most 1,000 entries per folder. Files persist under the host workspace's `results/<project>/<session>` until removed locally. Closing a terminal stops live access. It does not erase project history.

The relay advertises Results in its protocol 4 hello. The four `files_` exchange messages reuse the signed exchange with a distinct `results` purpose. Requests address a session or an authenticated project history grant and an opaque file ID. Names, previews and original file chunks travel encrypted. The relay can observe the endpoints, timing and sizes. Results uses no Inbox storage. The host must be connected.

When you start or resume a chat from **Projects**, the terminal’s **Results** includes recent files from the same project, including earlier chats and standalone publications. The updated desktop host handles this for both desktop and iPhone viewers. Publishing, image previews from terminal links and activity notifications still use the current session.

Remote live access requires a confirmed device actively viewing that terminal with typing permission. The device that launched the project receives a 15-minute history grant bound to that project, device, connection and remote-start policy. When you open or refresh terminal Results for a known project, the viewer checks whether it still has access. After expiry it requests a fresh grant using the usual authenticated Projects flow if the current start offer permits it and any required password is already remembered. Each viewer keeps a separate grant for each authorized project. Switching between terminal tabs or opening another project's Results leaves the other grants and their expiry times unchanged. The tab badge keeps its last count while the file list reloads. Background polls never request a grant. If authorization is unavailable, the gallery stays limited to this session. Open **Projects → Results** for the same project on the viewing device to renew access or authorize project history in a regular shared shell, then return to the terminal. This also works for project history after the terminal closes. Sharing a terminal with another device does not grant that device project history. Each read checks access again. Do not publish sensitive material that other authorized project viewers should not see.

While the sole writable creator watches a remote terminal, the host displays a snapshot at the creator’s grid size. Its window cannot resize the PTY until control returns. A reconnect rechecks the requested dimensions. On iPhone, vertical swipes send wheel events to a writable full-screen app that requests SGR mouse tracking. Ordinary shells and view-only terminals keep local scrolling.

For terminals opened on the host, the host keeps its own size by default. When exactly one verified viewer is attached and typing is allowed, open **Terminal settings → Fit to viewer** on the host. This temporarily uses the viewer’s grid for that tab. Turning the switch off, disabling typing, disconnecting or attaching another viewer restores the host grid. The viewer gains no additional rights to close the terminal or access project history.

### Project activity

Start Codex from **Projects**. New PNG and JPEG files published to the session appear automatically in Results. On desktop, open the live terminal’s **Results** window and select **Notify me**. You can close the window and switch screens. The watch ends when you disable it, leave the workspace or lose the shared session. A notification reports a completed Codex turn, which can include a question or a request for approval.

Ultima requests OSC 9 completion notifications for new chats. Projects uses `codex --no-daemon resume <id>` when supported so an idle chat inherits the new terminal environment. When the Codex writer lock is held, the probe fails or the flag is unavailable, Ultima keeps plain `codex resume <id>` to allow attaching to a shared chat. This best-effort check depends on the Codex CLI lock layout. It never removes locks or stops a daemon. Completion alerts for resumed chats depend on the host's Codex notification settings. Ultima leaves those settings unchanged.

On iPhone, enable **Notifications → Codex turn completed**. Keep **Inbox and file transfers** enabled to include screenshot alerts. Open a writable Codex chat from Projects. Ultima remembers the most recently watched chat and checks it during system-scheduled background refresh. This is best effort. The computer must be online and the session must remain shared with typing enabled. Open **Files → Project galleries** for shortcuts to projects already listed on verified computers, or use **Projects → Results** for the full list.

A confirmed viewer can establish an activity watch while attached with typing enabled. The existing encrypted Results exchange accepts `S:<session UUID> activity` and returns only two decimal counters separated by one space, completed Codex turns and screenshot revisions. The first read establishes a silent baseline. A detached viewer can check those counters for up to 24 hours after the last attached check. Detached checks never renew the watch. Disabling typing or withdrawing the share ends access. File lists, previews, downloads and terminal output still require their existing permissions. The relay needs no new message type.

## Files without a terminal

In **Files → Share folder** on a desktop, pick a folder and select a verified recipient by device name and ID. This is a separate, read-only permission. Neither terminal control nor remote start is required. The selected peer can list visible files and subfolders and download originals. Stop sharing in Files or use Disconnect All. Folder grants are in memory only. They end on host relay disconnect, workspace close, device removal, or hiding the Inbox feature. Reconnect and re-share after restarting the host.

On another desktop or iPhone, open **Files**, select that computer under **Locations**, and choose the folder. Use the grid for thumbnails or the list for names and sizes. Favorites are saved on this device for the current workspace or iPhone enrollment. Recent folders last for this session. If a folder is shared again with a new grant, open it under Locations and favorite the new entry. Recent and favorite folder shortcuts cannot renew a revoked grant. Desktop saves go to Downloads. Use Save to Files, Photos for images, or the share sheet on iPhone. Use **Transfers** for the separate Inbox upload and download flow. Inbox storage remains server-readable.

In desktop Files, focus a file and press **Space** to preview it. Press **Space** again or **Escape** to close. Drag a remote file to **This computer** to save it to Downloads. Drag a local file onto a device or check one file and choose **Send to device**. Confirm the recipient before queuing the server-readable Inbox transfer. Folder shares stay read-only. Cancel a download to discard its partial file and keep any completed originals.

To send a screenshot from the desktop clipboard, open **Files** and use **Paste image**, **Ctrl+V** on Linux or **⌘V** on Mac. Copy the image itself, not its file path. Check the preview and recipient, then choose **Send image**. The selected computer is suggested when you browse it. A PNG goes to the recipient’s Inbox via the same server-readable transfer queue. No shared folder is required. The clipboard is read only on request. For images above 16 megapixels, send the saved file instead.

The browser uses the same encrypted exchange as Results. A viewer can supply opaque folder and entry IDs, never a host path. Root access is bound to the selected directory identity. The browser excludes hidden entries, links, empty files and files over 64 MiB. It enumerates up to 10,000 entries per directory, with 200 visible per page. Search, sort and bulk selection apply to the current page. Previously saved or previewed copies remain on the receiving device when the host stops sharing.
