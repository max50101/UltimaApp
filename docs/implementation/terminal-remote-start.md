# Starting a terminal on another computer (ADR-041)

## Local implementation · 2026-12-14

Use the updated desktop and server together. In **Settings → Features** on the host, enable **Share new terminals with my devices** and **Also allow typing from my devices**. If desired, set **Require a password for remote starts** before turning on **Let my devices start terminals on this computer**. These settings belong to the local workspace. From another confirmed device, open **Terminals → New terminal on <name>**. Check the target device ID when prompted. A password is entered for each start.

The source opens an ordinary interactive terminal in the user's home directory. The request accepts no command, path or startup options. The session is shared with typing only to the requesting device. The source tab and local audit log identify the requester. Turning off starts prevents new sessions. To disconnect an existing viewer, stop sharing that tab or close it. Hiding Terminals disables starts. Both computers need Ultima running and connected.

### Authorization and limits

- Protocol 4 is required throughout. Each start uses a fresh ADR-042 signed handshake with a separate purpose, ordered device identities, account and random request ID. The source consumes a challenge once. The request is padded before encryption. The response is authenticated and names the new session or explains refusal. The terminal then uses the normal encrypted session protocol. A timeout does not retry the operation.
- The relay can see who offers starts, whether a password is required, the parties, timing, request ID and message type. It routes ordered exchanges only within the account and limits each requester to one offer every five seconds. The source checks the same cooldown independently, checks current trust and local permission, and serializes local and remote creation under the six-session limit. Changing settings invalidates pending authorization.
- The optional verifier uses PBKDF2-HMAC-SHA256 with 600,000 iterations, a fresh 16-byte salt and a 16-byte derived value in the OS credential store. See [OWASP password storage guidance](https://cheatsheetseries.owasp.org/cheatsheets/Password_Storage_Cheat_Sheet.html). The source tracks failures locally. Five wrong attempts disable starts across restarts until explicitly re-enabled at the source. If credential storage becomes unavailable, password-protected starts fail closed.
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

**Password (optional switch at the source).** Set on the computer that allows starts; kept there as a slow hash in the system's key store; typed on the other device for every start, never stored there, sent only inside the encrypted channel. The source counts wrong tries and switches "Let my devices start terminals" off after five, until someone switches it on at that computer. This guards against a stolen device of the account; the server is already kept out by the channel.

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
