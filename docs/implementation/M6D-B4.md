# M6D B4: physical and accessibility acceptance

2026-11-30. Item B4 of [remaining-plan.md](remaining-plan.md). This file holds what the owner has reported so far and the checklist for what is left. The second computer is the owner's Mac, which is a test platform, not a supported one; no second Linux PC was used.

## Reported by the owner

Each row is the owner's word that the feature works. The owner answered per feature, not per point of each acceptance list, so the single points are not recorded.

| Date | What | Where | Source list |
|---|---|---|---|
| 2026-11-29 | Device key kept in the Keychain (ADR-036) | Mac | [mac-keychain.md](mac-keychain.md) |
| 2026-11-29 | Focus blocks websites (ADR-037) | Mac | [mac-focus.md](mac-focus.md) |
| 2026-11-29 | Reminder notifications and open at login (ADR-038) | Mac | [mac-notifications-startup.md](mac-notifications-startup.md) |
| 2026-11-30 | Shared inbox: tabs, a message with a file (ADR-035) | PC ↔ Mac | [inbox-tabs.md](inbox-tabs.md), step 5 |
| 2026-11-30 | Joining an account with the account ID on the local network (ADR-032) | PC ↔ Mac | [account-id-join.md](account-id-join.md), step 8 |
| 2026-11-30 | Typing into a shared terminal from another device (ADR-033) | PC ↔ Mac | [terminal-input.md](terminal-input.md), step 6 |
| 2026-11-30 | Dragging task cards (H4, fix `95d12f5`) | on the device | [remaining-plan.md](remaining-plan.md), H4 |
| 2026-11-30 | The v3 look in the running application (decision C1) | on the device | [DESIGN.md](../design/DESIGN.md) |

## Still open

The owner did not mark these as checked on 2026-11-30. Each list is short enough to run in one sitting. Write the result next to each point, or tell the result and it is recorded here.

### 1. Joining again with the account ID (ADR-034, step 5)

The Mac now keeps its key (ADR-036), so the key has to be removed by hand to get into this case.

1. On the Mac, quit Ultima. In Keychain Access, delete the item **Ultima** (service `app.ultima.device`). Start Ultima: it is not connected.
2. On the Mac, **Join my account** with the account ID; on the PC, compare the check code and press **Allow**. The Mac is connected.
3. On the PC, **Devices** lists the Mac once, not twice.
4. A terminal the PC shared with the Mac before is still shown on the Mac.
5. On the PC, revoke the Mac. On the Mac, joining with the account ID is refused.

### 2. Tasks, timer and reminders between two computers

1. **Tasks.** Create a task on the PC: it appears on the Mac. Move it to another column on the Mac: the PC follows. Change the order within a column on one: the other follows.
2. **Offline.** Disconnect the Mac from the network, rename a task on it, reconnect: the PC gets the new name. Rename the same task on both while one is offline: the conflict is shown and can be resolved.
3. **Timer handoff.** Start a timer on the PC. On the Mac, take it over: the PC shows it stopped there, the elapsed time continues without a gap or a double count.
4. **Reminder for another device.** On the PC, set a reminder that is delivered on the Mac: it appears on the Mac and not on the PC.
5. **Revoked device.** Revoke the Mac on the PC: the Mac stops synchronising and says why; local tasks on the Mac stay.

### 3. Files and grants

Text and files between the two devices of one account were reported working with the inbox. Not reported yet:

1. **Interrupted transfer.** Send a large file, disconnect the sender mid-way, reconnect: the transfer resumes and **Save as…** on the other side gives a file of the same size that opens.
2. **Another account.** Share a file with a second account through a receive code: that account downloads it; without a grant it cannot; after the grant is revoked a new download is refused.
3. **Native file dialogs.** **Choose file** and **Save as…** open the system dialog on both computers; cancelling changes nothing.

### 4. Keyring present and absent (Linux)

1. With the keyring unlocked, pair and restart: the PC is connected again.
2. With `secret-tool` unavailable or the keyring locked, pairing says the key cannot be stored and offers "this session only"; nothing is written to a file.

### 5. Keyboard only and screen reader

On the PC with Orca, and on the Mac with VoiceOver if wanted.

1. **Keyboard only:** create a task, move it to another column with **Actions → Move to**, start and stop a timer, open Shared inbox, send a message, open Settings. Every control is reachable with Tab and has a visible focus mark.
2. **Screen reader:** the same path. Each control is announced with a name that says what it does; a moved task announces its new status.
3. **Large text:** with the system text size raised, nothing is cut off on the task board and in the dialogs.

## Not possible on the present machines

- A second Linux PC: package install, upgrade and a real login with **Open at login** on Linux.
- Wayland and Snap: no run exists, so they stay "unavailable" in the capability matrix.

## Exit

B4 is done when the lists above are reported, or a point is recorded as failing with a defect opened for it. No critical or high defect may stay open for M6D.
