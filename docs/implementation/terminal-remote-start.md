# Starting a terminal on another computer (ADR-041, proposed)

Status: plan, written 2026-12-05. ADR-041 is not accepted; nothing is implemented.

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
