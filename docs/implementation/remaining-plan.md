# Remaining implementation plan

2026-11-21. Architect plan for everything left in generation 1 plus the approved terminal feature. It follows the owner's order of the same day: finish M5, then M6D, then the terminal spike and feature, then iOS (M8), then Android (M7) and M9. iOS was moved ahead of Android by ADR-028; milestone identifiers are unchanged. Status claims come from the project documents and the checks run on 2026-11-21; nothing in this file is implemented.

Phases A and B are specified to implementer level because the code was inspected. Phases C to G are specified to work-package level and each needs its own short architect pass at entry, because they depend on decisions and assessments that do not exist yet.

## Order and dependencies

```text
A  M5 close-out ──► B  M6D readiness ──► E  Terminals ──► F  M8 iOS ──► D  M7 Android ──► G  M9 release
                                                          ▲              ▲
C1 design approval ───────────────────────────────────────┘              │
C2–C3 Compose port (best landed before E, required before D) ────────────┘
Apple entitlement request and Mac build environment: start now, they have outside lead time.
```

Owner decisions that block work are collected at the end.

---

## Phase A — close M5

### A1. Stop the Focus screen redrawing every second

- **Problem (measured):** `FocusPresenter.run()` wraps its one-second background refresh in `protect`, which sets `busy = true` and then `busy = false`. An idle presenter produced 10 busy changes and 0 other changes in 5 seconds. Every Focus control is disabled while `busy` is true, so the screen redraws and its controls flicker twice a second.
- **Change:** in `kmp/shared/presentation/.../FocusPresenter.kt`, mark `busy` only for user intents. The background refresh keeps the error handling of `protect` but does not touch `busy`. `InboxPresenter` already uses this shape (`busy = intent != null`).
- **Test:** in `FocusPresenterTest`, run the presenter idle with a repository that suspends and assert no state is emitted after the first load; assert `busy` is still true while an intent is in progress.
- **Exit:** the new test passes; existing focus presenter and UI tests pass.

### A2. Replace pause with close-and-keep-closed (ADR-027)

Affected: `:shared:domain` (`Focus.kt`), `:platform:desktop` (`LinuxFocusEnforcer.kt`, `LinuxProcessControl.kt`, `NativeSteamCatalog.kt`, `FocusProcessJournal.kt`), `:shared:presentation` (`FocusPresenter.kt`), `:shared:ui` (`FocusScreen.kt`). No server, protocol or database change.

1. **Choose the close mechanism with evidence, before writing the adapter.** Try in this order on the installed Flatpak Steam and record what each does to the window, the helper processes and a running game: (a) Steam's own shutdown request; (b) terminate signal to the identified launcher processes through the existing pidfd path; (c) ending the Flatpak application instance. Pick the gentlest one that reliably closes the whole client. Keep a bounded wait, then force.
2. **Domain:** keep the `FocusEnforcer` port. `apply` now means “ensure selected applications are closed”; `release` means “stop closing” and resumes anything an older build left paused. Replace the `pausedProcesses` count in `FocusEnforcement` with a neutral count of applications currently kept closed. Add one query to the port for “a game started from the application is running”.
3. **Adapter:** reuse the closed Steam catalog and the executable identity checks unchanged. Add the close operation next to the existing signal operation. Detect a running game through Steam's game-launch wrapper process inside the Steam install; confirm that marker in step 1.
4. **Legacy recovery:** on start and on `release`, still read `focus-processes` and resume journaled pauses. New code writes nothing to the journal. Remove the journal one release later.
5. **Presenter:** `Activate` is refused with a clear message while a game is running. Each close is appended to focus history through the existing audit path with a new action name.
6. **UI:** the activation dialog states that Steam will be closed and that unsaved game progress can be lost. Replace “Best-effort monitoring active” and “Waiting for Steam launcher” with wording for “kept closed” and “not running”. Show the last close time.
7. **Tests:** replace pause/resume fixtures with close and re-close fixtures for all four native/Flatpak layout combinations; unrelated processes untouched; force after timeout; activation refused with a game fixture; legacy journal resume; release stops closing. Keep the unsupported-session guards.

**Exit:** platform, presentation and focus UI suites pass; a fixture started while the rule blocks is closed within the bounded time; no process is left suspended.

### A3. Live acceptance with the owner

Repeat the 2026-11-21 procedure with the new build: activate; Steam closes; reopening it closes it again with a visible reason; release by task completion, time, override, disable and normal app close each stop the closing; activation is refused while a game runs. Record results in `M5-acceptance.md`, then mark M5 in ROADMAP.md. Crash recovery no longer needs a controlled test because nothing stays suspended; confirm that by killing the app mid-block and checking Steam can be started.

---

## Phase B — M6D desktop and backend readiness

### B0. Repository and first hosted CI run (owner action first)

The project folder is not a git repository, so `.github/workflows/build.yml` has never run. The owner creates the repository and remote. Then: confirm `.gitignore` excludes `local.properties`, build output, blob data and any credentials; push; fix whatever the first run shows. **Exit:** both workflow jobs green on the default branch.

### B1. Desktop packaging and startup

- `kmp/apps/desktop/build.gradle.kts` has no native distribution block. Add one for a Linux package (decide deb and/or AppImage at entry) with application name, icon and desktop entry.
- Declare runtime requirements the app already has: Python 3 at `/usr/bin/python3` for focus process control, a secret service for the keyring, a notification service.
- “Open at login” (already shown in design): an XDG autostart entry written only on explicit user action.
- **Tests/exit:** install on a clean user account, launch from the desktop menu, open an existing workspace, upgrade over a previous install without touching the workspace directory, uninstall leaves user data.

### B2. Server deployment, backup and restore

- `backend/compose.yaml` publishes HTTP on `127.0.0.1` only. A phone or second PC cannot reach that, and the client requires HTTPS off loopback. Add a documented LAN profile: TLS keystore mounted read-only, `ULTIMA_TLS_*` set, port published on the LAN interface, and how the certificate fingerprint is obtained for pairing.
- Write the operator guide: first bootstrap, recovery pairing, upgrade, and coordinated PostgreSQL plus blob backup and restore, based on the existing `backend/scripts/test-restore.py` rehearsal.
- **Exit:** a second machine pairs over the LAN with a pinned certificate; a restore onto a fresh host is demonstrated from the guide alone.

### B3. Regression and security checks as repeatable jobs

Collect the checks named in the ROADMAP release list into CI or a documented script: migration fixtures for every SQLite and PostgreSQL step, pairing expiry and rate limit, revoked device, cross-account access, transfer quota, path traversal, log scan for tokens and message bodies. Most exist as tests; the work is inventory, gaps and wiring. **Exit:** one command or CI job runs them all; gaps are listed or closed.

### B4. Physical and accessibility acceptance

Two physical PCs: tasks, timer handoff, reminders, text, files, grants and revocation. Native file dialogs. Keyring present and absent. Screen reader and keyboard-only pass over the critical flows. **Exit:** results table in a new `M6D.md`. Status 2026-11-30: results so far and the checklist for the rest are in [M6D-B4.md](M6D-B4.md).

### B5. Close the M0 gates that affect what is advertised

Pin minimum distribution and session versions. Assess Wayland and Snap for the new close mechanism from A2 (closing an application is less session-dependent than pausing, so the supported set may grow; decide from evidence). Publish the capability matrix in README. **Exit:** matrix published; unsupported configurations report “unavailable”.

**M6D exit:** B0 to B5 done, no critical or high defect open in desktop/backend scope.

---

## Phase C — design decisions and UI port

### C1. Decisions (owner; can happen now)

1. Approve or change the v3 visual direction. **Approved:** the owner reported on 2026-11-30 that the v3 look in the running application is accepted.
2. Settle the destination list. Production has Today, Tasks, Time, Focus, Shared inbox, Reminders, Devices (server), Settings. The prototype has no Reminders and merges server into Devices, and adds Terminals.

### C2. Port v3 to Compose

Tokens into `WorkspaceTheme.kt`; sidebar tiles and selected state in `WorkspaceNavigation.kt`; grouped surfaces in `ScreenComponents.kt`; then screen by screen. Presentation contracts do not change. Existing UI tests are updated, not deleted. Dark theme stays out.

Status 2026-11-23: done for every desktop screen. What each screen took from the prototype and where it deliberately differs is recorded in `docs/design/DESIGN.md`. Accepted by the owner in the running application on 2026-11-30.

### C3. Settings redesign with per-device feature visibility

- Sections as in the prototype; real settings only (no demo switches).
- Visibility is device-local and never synchronized (owner decision 2026-11-21). Store it in the workspace's local SQLite; check existing local tables first and add a forward migration only if none fits. It must not enter the outbox.
- Navigation filters destinations by the setting; Tasks and Settings cannot be hidden; opening a hidden destination goes to Settings.
- Side effects from DESIGN.md are requirements: the timer bar stays while a session runs, an active focus rule keeps working, inbox delivery continues, hiding Terminals stops sharing.
- **Tests:** presenter and UI tests for each rule; migration fixture if a migration is added.

---

## Phase D — M7 Android (last platform)

Entry requires M8 passed and C2 to C3 landed. Start with an architect pass that produces `M7-plan.md`.

- **D0. Assessments:** what focus enforcement a normal Play-distributed app may do; exact-alarm and notification permission behaviour on current Android; distribution channel.
- **D1. Build:** re-enable `-PdesktopOnly=false`; bring `apps:android` (one 69-line activity today) and `AndroidDatabase` up to schema 16 and current presenters.
- **D2. Transport:** `DesktopSyncTransport` is JVM-only with the Java HTTP engine. Android needs its own `SyncTransport` with the same pinning and bearer rules. This needs an Android client engine, a new dependency to justify.
- **D3. Platform adapters in `:platform:android`** (empty today): credential storage, notifications and alarms with reboot rescheduling, file picking, share intents, timer clock.
- **D4. Phone UI:** bottom navigation, status tabs, touch targets, text scaling, safe areas.
- **D5–D7. Feature parity in order:** tasks; timers and reminders; pairing and sync; inbox, files and share intents.
- **D8. Focus:** whatever D0 allows, or an honest “not available on this device”.
- **D9. Acceptance:** interoperate with a desktop and the server from B2 on a real phone.

---

## Phase E — terminals

Directly after M6D and before iOS, by owner order of 2026-11-21. It is desktop and server work only, so it needs no Mac and can proceed while the Apple requirements are pending. If the Compose port (C2) has landed, build the Terminals screen in the v3 style; otherwise build it in the current style and port it with the rest. Run the throwaway spike, then the seven steps in [terminals-architecture.md](terminals-architecture.md). Steps 2 to 6 were implemented on 2026-11-21; the comfort and connection follow-up, including the missing step 7 acceptance, is planned in [terminals-comfort.md](terminals-comfort.md). Phone viewers (iOS, Android) are separate later steps. Remote typing needs its own ADR first.

## Phase F — M8 iOS (next platform after M6D)

Entry requires M6D passed, v3 design approved (C1), a macOS build environment and an Apple Developer membership. It does not wait for the Compose port (C2), because the iOS UI is SwiftUI. Start with an architect pass that produces `M8-plan.md`.

- **F0. Outside lead time, start now:** request the Family Controls distribution entitlement; decide Mac hardware versus hosted macOS runners. Nothing iOS can be compiled on the Linux PC.
- **F1. Shared code for a non-JVM target:** enable the existing `enableIos` Gradle switch; add an Apple HTTP engine and a native SQLite driver (new dependencies to justify); move or mirror what lives only in `:shared:data` jvmMain today (`DesktopSyncTransport`, `DesktopDatabase`, file IO) behind the existing common interfaces, keeping the same certificate pinning and bearer rules.
- **F2. `:shared:ios` facade:** export use cases and observable presenter state to Swift; hide persistence and network types. The module directory has no sources yet.
- **F3. Xcode project and SwiftUI screens:** tasks with status tabs, time, reminders, inbox, devices and pairing, settings, following the phone layouts in the prototype.
- **F4. Native ports in Swift:** Keychain credentials, local notifications, file import/export, timer clock.
- **F5. Feature parity in order:** tasks; timers and reminders; pairing and sync; inbox and files; share extension with app-group handoff.
- **F6. Focus:** Screen Time authorization, Apple's app picker, shield configuration and action extensions, schedule-based release that works with the app closed. App selection stays on the device.
- **F7. Acceptance on a real iPhone** against a desktop and the LAN server from B2: sync, timer continuity, reminders, inbox, shields, background limits, Dynamic Type, VoiceOver, safe areas.

## Phase G — M9 release hardening

Run the release checklist in ROADMAP.md against the declared matrix: install and upgrade packaging, restore rehearsal, account security, accessibility, performance, published limitations and recovery instructions.

---

## Phase H — owner requests of 2026-11-28

Recorded at the owner's request; nothing here is designed or implemented yet. Each item gets a short architect pass (ADR where a decision is made, plan with steps) before code. Order is not fixed; H4 is a bug and follows the bugfix workflow.

### H1. Shared inbox: messages and files in separate tabs

- **Problem (owner):** the Shared inbox screen shows too much at once. Today it is one scrolling page: refresh buttons, the text form, recent text and the file transfer panel (`InboxScreen.kt`, `FileTransferPanel.kt`).
- **Wanted:** tabs inside Shared inbox, **Messages** and **Files**.
- **New:** a message can carry an attached file. The attachment is stored once and is listed twice: in the message in Messages, and in the history in Files.
- **Plan:** [inbox-tabs.md](inbox-tabs.md) (2026-11-28): step 1 is the tabs, steps 2 to 4 the attachment (ADR-035, proposed).
- **To decide:** whether an attachment is a normal file transfer linked from the message (likely: reuses quotas, expiry, checksums, receipts and the explicit save of ADR-006) or a new kind; what the recipient sees before the file has arrived; what expiry of the file does to the message; protocol change for the message (an optional reference, so older clients still show the text); design in `docs/design/prototype.html` first.

### H2. Key store on macOS

- **Problem:** the device key is kept only by `LinuxCredentials` (Secret Service through `secret-tool`). On a Mac nothing keeps it, so after every start the Mac is offline and has to join again (ADR-034 makes that possible, with an Allow each time).
- **Wanted:** a `CredentialStore` for macOS on the Keychain, chosen at start by platform, with the same rule as on Linux: no plaintext fallback.
- **Plan:** [mac-keychain.md](mac-keychain.md) (2026-11-29, ADR-036, proposed): the system `security` tool with the secret on standard input; step 1 is a check on the Mac.
- **To decide with evidence on a Mac:** how to reach the Keychain from the JVM without putting the secret on a command line (the `security` tool takes the password as an argument, visible to other processes); a small native bridge or an existing library, with the dependency justified; behaviour when the Keychain is locked or access is denied; how the unsigned test bundle is treated by Keychain access prompts.

### H3. Focus on macOS: websites only

- **Owner decision:** on the Mac, focus blocks websites by domain; closing applications (ADR-027) is not offered there.
- **Linux today (ADR-029):** the user's system proxy is set to an auto-config script that sends the chosen domains to a dead local proxy; it covers browsers that follow the system proxy.
- **Plan:** [mac-focus.md](mac-focus.md) (2026-11-29, ADR-037, proposed): the same auto-config script through `networksetup` on every active network service; step 1 is a check on the Mac.
- **To decide with evidence on a Mac:** whether the same approach works there (`networksetup -setautoproxyurl` per network service), whether it needs administrator rights, whether a `data:` or `file://` script is accepted, which browsers follow it; how to restore the previous setting after a crash; what the Focus screen shows on a Mac instead of the application list.

### H4. Task board: drag and drop does not work (bug)

- **Report (owner):** dragging tasks on the board does not work.
- **Known from the code:** a card moves only by a press-and-hold on its drag handle (`detectDragGesturesAfterLongPress` in `TaskCard.kt`, tagged `drag-<id>`, described as "Hold to drag … Move controls are in Actions"); the UI test drives that handle. A plain mouse drag of the card or of the handle without holding does nothing.
- **Closed 2026-11-30:** commit `95d12f5` (2026-11-28) lets a card be dragged after a hold or at once by its handle; the owner reported on 2026-11-30 that dragging works.
- **Next (as recorded before the fix):** reproduce with the owner's steps (which platform, where the drag starts, hold or not), then decide whether this is a defect in the hold path or the expectation of an immediate mouse drag on desktop; regression test for the confirmed case.

## Decisions needed from the owner

| # | Decision | Blocks |
|---|---|---|
| 1 | Create the git repository and remote | B0 and everything that needs CI |
| 2 | Approve the v3 design (approved 2026-11-30) | C2 |
| 3 | Final destination list (Reminders, Devices/Server) | C2, C3 |
| 4 | Linux package format(s) | B1 |
| 5 | Supported distributions and sessions | B5 |
| 6 | Mac hardware or hosted macOS runners, and an Apple Developer membership | F0 and all of iOS |
| 7 | Android distribution channel | D0 |

## Risks

- **A2 close mechanism.** The gentlest method may not close the whole client, and the forceful one may lose game progress. Step 1 exists to find out before design is fixed.
- **B2 TLS on a home LAN.** A self-signed certificate with fingerprint pinning is the supported path; it must be simple enough to follow from the guide.
- **iOS on a Linux-only setup.** Without a Mac or macOS runners no iOS work can be built or tested. This is the first thing to settle for the new order.
- **Apple entitlement timing.** Focus blocking on iOS cannot ship without it, and approval time is not under the project's control.
- **F1 and D2 extra transports.** Up to three transport implementations can drift. Share request building and validation in common code where possible.
- **Terminals before the mobile clients.** The relay protocol is fixed before any phone viewer exists; keeping it versioned, as planned, is what lets phone viewers and remote typing be added later.
