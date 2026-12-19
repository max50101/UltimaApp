# Ultima — generation 1 roadmap

Updated: 2026-12-19. Desktop and backend first. Owner decision 2026-11-21 (ADR-028): iOS is the next platform after the desktop/backend readiness gate, and Android is last. Milestone identifiers are unchanged, so M8 (iOS) now precedes M7 (Android). The module architecture is approved. Prototype v3 (docs/design/prototype.html) is the owner-selected native implementation reference; final visual acceptance remains open. M1/M2 and Linux M3 timers/reminders are implemented; current verification results are recorded in docs/implementation/M3.md. M0 feasibility/design gates remain open.

This is a dependency-ordered delivery plan, not a calendar commitment. Team capacity, supported OS versions and Linux enforcement feasibility are not yet known. Estimate dates after milestone M0. A milestone completes only when its exit criteria are demonstrated; documentation or a mockup does not count as implemented behavior.

## Delivery map
```text
M0 — feasibility + design review (platform-specific gates remain explicit)
 ↓
M1 — foundations → M2 — local tasks and board → M3 — Linux time/reminders
 ↓
M4 — desktop/server identity + sync → M5 — Linux focus → M6 — desktop/server inbox
 ↓
M6D — desktop/backend readiness → M8 — iOS → M7 — Android implementation
 ↓
M9 — generation 1 release hardening
```
Secure a macOS build environment for the native client and track Family Controls separately before Screen Time work; iOS implementation is M8 and now comes before M7. UI design and test planning can advance before dependent runtime features. This sequence does not require extra modules or infrastructure beyond the approved inventory.

## Milestones and gates

| Milestone | Deliverable and affected areas | Depends on | Exit criteria | Status |
|---|---|---|---|---|
| M0 — remove critical uncertainty | Linux X11/Wayland and native/Flatpak/Snap blocking spike; later mobile permission/distribution and entitlement assessments; connected/offline timer handoff experiment; review the implemented v3 task board and navigation | Approved architecture | Written capability matrix with tested OS/package versions; documented limitations and privilege requirements; decide whether helper is needed; review task statuses, reorder behavior and visual direction | In progress: capability matrix with the tested OS/package versions published in README (2026-11-21, docs/implementation/M6D-B5.md); real Flatpak Steam on X11 demonstrated, no helper needed; Wayland and Snap stay unavailable because no run exists; mobile assessments open; the v3 look in the running application was approved by the owner on 2026-11-30 |
| M1 — runnable foundations | Approved shared modules and Linux/Android app roots; compatible version catalog; manual dependency wiring; SQLite migrations; error model; minimal Ktor server foundation | M0 decisions | Clean checkout builds Linux and Android; CI compiles shared code; app launches on Linux and Android; database migration preserves a fixture; no network required to open workspace | Implemented and locally verified; hosted CI run pending |
| M2 — useful offline task board | Tasks in domain/data/presentation/ui; To do/In progress/Review/Done; compact cards, search, area filter, keyboard/touch Move to, drag between columns and reorder within columns; create/edit/detail; undo; accessible sidebar | M1 | Create/edit/move/reorder persists across restart; all pointer moves have keyboard alternatives; empty/error/large-text states verified; task completion influences focus predicate tests; representative large board stays responsive | Implemented and locally verified; hosted CI/accessibility matrix pending |
| M3 — local time and reminders | Linux task/standalone sessions, pause/resume, history, sleep-aware monotonic elapsed and reboot recovery; persistent timer across destinations; persisted local reminders and desktop notification capability/reboot reconciliation | M2 | Timer survives app restart without resetting history; sleep/clock-change behavior matches architecture; moving status never implicitly starts/stops timer; local reminder schedules/cancels; denied permissions display actionable state | Implemented and locally verified on Linux; Android deferred; hosted CI pending |
| M4 — account and cross-device continuity | Ktor/PostgreSQL services, pairing, device revocation, authenticated HTTPS, local-account linking, transactional outbox, revisions/cursors, tombstones, task order sync, connected timer handoff and offline conflict UI | M3; M0 handoff evidence | Two independently stored Linux clients exchange task/status/order changes; duplicate retry is idempotent; two-device timer race resolves by generation; offline overlap remains reviewable; revoked device and cross-account access denied; server shutdown preserves local work | Implemented and locally verified: identity/tasks, active/paused timers, overlaps, targeted reminders, logout/workspaces and snapshot recovery; hosted CI/native OS matrix pending |
| M5 — focus rules with real device enforcement | ANY/ALL editor, fixed task set, timezone/DST release, capability/status UI; Linux adapter; Android enforcement deferred to M7; helper only if separately approved | M4 plus M0 feasibility | Demonstrate actual blocking for each advertised configuration; permission loss/helper outage visibly degrades; offline time release works; remote completion applies after sync; system/emergency apps remain accessible; no unsupported device shows “protected” | Accepted by owner on 2026-11-21: local ANY/ALL editor and persisted daily rules; account rule publication/import and activity sync; Linux adapter closes Steam and keeps it closed (ADR-027, with hold while a game runs), replacing the rejected launcher pause. Verified live on Flatpak Steam/X11: activate, re-close, normal close, disable. Not run live and accepted on fixture/presenter tests: release by override, task completion and time, activation refusal during a game, hold during a game, kill mid-block. See docs/implementation/M5-acceptance.md. Wider physical OS/package matrix remains M0/M6D work |
| M6 — shared inbox and delivery | Explicit text sends, recipient selection, resumable files, same-server user grants, quotas, expiration, checksums, cancel/retry; local occurrence deduplication; mobile push route deferred to mobile implementation | M4; complete M5 before release candidate | Text transfers between paired desktop devices; interruption/resume preserves file checksum; authorized second user can download; unauthorized user cannot; revoked grant blocks new downloads; offline queue and cleanup tested; no implicit clipboard overwrite | Implemented and locally verified: paired-device text/files, same-server account grants through one-use receive codes, per-chunk authorization/revocation, durable queues and receipts, checksums, quotas, scheduled cleanup and matching PostgreSQL/blob restore rehearsal. See docs/implementation/M6-complete.md. Physical multi-PC/native-dialog matrix and hosted CI remain readiness/release checks; M5 acceptance is next at owner request. |
| M6D — desktop/backend readiness | Linux packaging/startup behavior, server deployment/backup/restore instructions, migrations and security regression checks, advertised desktop capability matrix | M3–M6; relevant M0 gates | Desktop and backend feature flows pass independently; install/run/recovery are demonstrated; no critical/high defects in delivered desktop/backend scope | In progress. 2026-11-21: B2 LAN/TLS Compose profile and operator guide added and rehearsed (setup, backup, wipe, restore) on one host, see docs/implementation/M6D-B2.md; B3: `./release-checks.sh` runs all automated regression and security checks and passes locally, remaining gaps listed in docs/implementation/M6D-B3.md; B1: deb package with menu entry, icon, bundled runtime, recommended tools and an explicit open-at-login setting builds and starts from an extracted copy, real install/upgrade/uninstall not yet run (docs/implementation/M6D-B1.md); B5: supported configurations and capability matrix published, Wayland and Snap kept unavailable, owner confirmation of the distribution list pending (docs/implementation/M6D-B5.md); second-machine pairing, B0 (hosted CI never run), B4 open |
| M7 — Android implementation | Bring retained Android scaffold forward to desktop/backend contracts; mobile task UI, timer continuity, local notifications/reboot handling, supported enforcement, pairing/sync, inbox and share intents | M8; Android permission/distribution assessment | Android feature flows interoperate with the ready backend/desktop; permission/background limits, accessibility and packaging verified | Deferred; last platform (ADR-028) |
| M8 — iOS implementation | Independent Swift client (ADR-043), remote terminal and native SwiftUI screens, local notifications, share extension, app-group snapshots, Screen Time extensions and approved entitlements | M6D, shared contracts stable, macOS build environment, Apple requirements satisfied (runs before M7, ADR-028) | On real hardware: task/status/order sync, timer continuity, local reminders, explicit inbox actions and supported shields; foreground/background limits visible; Dynamic Type/VoiceOver/safe areas verified | In progress. Development-signed Release archive verified on 2026-12-19. See the [iPhone beta checks](../../docs/implementation/ios-native.md#beta-checks). |
| M9 — hardening and release | Packaging/install/update for selected Linux distributions and Android; iOS distribution; restore rehearsal, migrations, account security, accessibility, performance, support documentation | M1–M8 | Release checklist below passes; all advertised capabilities reproduced on supported matrix; known limitations published; no critical/high unresolved defect | Not started |

## M0 concrete work queue
1. Define supported Linux distribution/session combinations and target application identities. Record native package vs Flatpak/Snap behavior separately.
2. Test process/launch observation, interception limitations, unsaved-work behavior, helper permissions and graceful loss of protection. Do not install privileged hooks or alter OS policy without explicit authorization.
3. Produce a recommendation: supported voluntary blocker, limited best-effort intervention, or unsupported configuration. If a privileged helper is necessary, present its scope and IPC design for the separate approval already required by architecture.
4. Handoff revision/generation evidence is recorded in the M4 integration tests and docs/implementation/M4-complete.md: two independent clients, ownership races and offline overlap review. Linux enforcement feasibility remains open.
5. Complete Android distribution/enforcement assessment at the Android entry gate and iOS entitlement eligibility before Screen Time implementation. See [the native iPhone plan](../../docs/implementation/ios-native.md).
6. Review the native v3 implementation: sidebar buttons, task density, status names, drag-and-drop, task details, Time, Focus, Inbox, Devices and Settings. Record design approval separately from module approval.
7. Choose/pin compatible versions and minimum OS targets; estimate the next milestone from measured scope.

## First usable increment
The first usable Linux application is M2+M3: offline task board, persisted ordering, timer and local reminders. It is not generation 1 feature-complete because blocking, sharing and mobile implementation remain outstanding. The first connected increment is M4. The desktop/backend feature-complete candidate is M6, followed by readiness gate M6D. iOS (M8) starts after that gate; Android (M7) follows, and the complete generation 1 release is M9.

## Task-board acceptance contract
- Four stable statuses in generation 1: To do, In progress, Review, Done. Custom columns are deferred.
- Dragging across columns updates status and ordering atomically. Dragging within a column updates ordering only. Cancelled drag changes nothing.
- Show a visible target and insertion indicator; allow scrolling to offscreen targets. Do not require drag precision on touch.
- Card menu/details exposes Move to; keyboard access preserves focus and announces the resulting status. Reorder alternatives must include Move up/down in the native implementation.
- Undo is a new revisioned mutation, not an invisible database rollback after synchronization.
- Filtered views do not discard hidden tasks. Rank insertion is relative to the chosen visible anchor in the full column; moving to the column end means the full column end.
- Completing a task through drag, menu or checkbox has the same domain result. Review is unfinished. Status changes do not start/stop timers automatically; active-timer completion offers an explicit follow-up.
- Concurrent reorder/status operations must preserve the task once and surface rejected local intent rather than overwrite silently.

## Scope decisions and assumptions
Owner revised platform priority on 2026-11-17: desktop and backend must be ready before Android implementation resumes. Existing Android/M1–M2 work is retained. Default Gradle/CI builds exclude Android; `-PdesktopOnly=false` is the explicit opt-in for later mobile work. No Android M3 implementation or verification is claimed.

No new modules are required for this request. Status/order belongs in the existing task model, repository, protocol, presentation and UI boundaries. The HTML artifact is a disposable design prototype, not a new web-client platform or production stack decision.

Approved by owner on 2026-11-21, not scheduled: view-only sharing of Ultima-owned terminal sessions to paired devices (ADR-026). It is outside generation 1 scope and must not start before M6D passes. Owner order on 2026-11-21: finish M5 acceptance, then M6D, then run the throwaway spike from docs/implementation/terminals-architecture.md and build the terminal feature, before iOS (M8) and Android (M7); a phone viewer is a separate later step after the mobile clients exist.

Optional: push providers, stronger helper pending approval. Deferred: Windows/macOS enforcement, custom status workflows, task collaboration, public file links/federation, E2EE, tamper-proof blocking. Dark theme is a later visual pass before claiming theme support; current v2 review is light theme.

## Release checklist
- Every local operation remains usable with server offline; reconnection neither loses edits nor duplicates time.
- Status/reorder/reminder migration fixtures pass on existing data; logout separates account state.
- Auth/authorization, pairing expiry, revoked devices, transfer quotas and path traversal checks pass.
- File/DB backup and restore are rehearsed together; no credentials/content appear in logs.
- App-blocking capability matrix is truthful; permission revocation and device reboot tested.
- Keyboard, screen reader, mobile touch, large text, resize and reduced-motion checks pass for critical flows.
- App packaging and upgrade tested on declared targets; release docs include limitations and recovery instructions.

## Planning updates
The work-package plan for everything not yet implemented, in the owner's order of 2026-11-21, is docs/implementation/remaining-plan.md.

Update this roadmap when a milestone passes or evidence changes scope. Record architectural decisions in DECISIONS.md, not in progress chatter. Keep PROJECT.md's delivery summary linked here to avoid divergent plans.
