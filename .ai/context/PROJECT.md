# UltimaApp

## Purpose
Personal productivity application combining task planning, time tracking, distraction blocking, and a shared transfer inbox across a user's devices. Generation 1 also supports explicit file sharing between users on the same server.

## Status and authority
As of 2026-11-17 M1 foundations, the M2 offline task board and Linux M3 timers/reminders are implemented and locally verified: Gradle modules, Linux/Android task creation/editing/status moves/reordering, filters and Undo, SQLDelight migrations and atomic pending operations, sleep-aware timers/history, native desktop reminder submission, Ktor/PostgreSQL foundation, Docker configuration and CI. Android M1/M2 work is retained; subsequent Android implementation is deferred until desktop/backend readiness. The complete architecture proposal was approved by the owner on 2026-11-17. M0 platform feasibility and visual approval remain open; the conditional Linux helper requires evidence and separate approval. See docs/implementation/M3.md for current verification evidence; M1/M2 reports retain prior checks.

M4 is implemented and locally verified for desktop/backend: pairing and credentials, revisioned task sync/conflicts, active and paused timer continuity, overlap review, targeted reminder receipts, logout/workspace isolation and resumable snapshot recovery. Local server-operator recovery pairing handles loss of the last paired device without changing account identity. See docs/implementation/M4-complete.md for acceptance evidence and operating limits. Hosted CI and the full supported OS/native-keyring matrix remain readiness/release gates; M5 has started: local rule editing/evaluation and best-effort native Steam pause monitoring are implemented; account-scoped rule publication, explicit disabled import and immutable focus activity synchronization are also implemented. Native capability/discovery now refreshes periodically and on explicit retry, with recovery and target-identity safeguards. Searchable, virtualized focus task selection is verified with 2,000 tasks, keyboard selection and 180% text sizing. Native and Flatpak launcher discovery, exact-file identity checks and host-side pause/recovery in the installed Flatpak runtime are implemented and fixture verified. The current SteamRT64 launcher layout is included and read-only matching against running launchers is verified (M5-steamrt64-fix.md). Steam is installed here as Flatpak; actual Steam client and wider OS/package acceptance remain pending. See docs/implementation/M5-flatpak.md, M5-acceptance.md, M5-native-reliability.md, M5-audit.md, M5-sharing.md and M5.md.

M6 desktop/backend implementation is complete and locally verified: explicit text/files, restart/resume, same-server account grants with one-use receive codes, per-chunk revoke checks, durable text/file receipts, scheduled cleanup and a matching PostgreSQL/blob restore rehearsal. See docs/implementation/M6-complete.md. M5 real-Steam acceptance is the next requested activity; physical/native OS acceptance, hosted CI and deployment readiness remain M6D/release work.

## Product direction
Confirmed by owner: modular application; Kotlin Multiplatform for desktop and Android; initially local backend, with Ktor suggested; desktop and backend must be ready before mobile work; since 2026-11-21 (ADR-028) iOS comes next and Android is the last platform of generation 1; Linux first. Initial desktop and iOS designs are requested together.

Proposed interpretation: local-first clients plus one self-hosted server on a Linux machine reachable on the LAN. A phone cannot reach a desktop's localhost. Outside the LAN, a separately configured private network or later hosted deployment is required. Server shutdown does not prevent local work, but delays synchronization and transfers. No public hosting is configured by this proposal.

## Stack
Implemented foundation stack: Kotlin/KMP domain and data, Compose Multiplatform desktop/Android UI, a retained Android scaffold, Ktor server, SQLDelight SQLite and PostgreSQL server. Ktor desktop task sync, active timer handoff and time-evidence review are implemented; Filesystem blob storage and desktop transfers are implemented; SwiftUI/native iOS remain planned. Pinned versions live in gradle/libs.versions.toml. JDK 21, Android API 26 minimum / SDK 36 compile and target, and Linux x86-64 are the initial build baseline. Android implementation resumes at M7 after desktop/backend readiness; SwiftUI and native iOS integration remain M8 work.

## Repository structure
- `.ai/context/`: canonical project, architecture, decisions.
- `.ai/rules/`, `.ai/skills/`, `.ai/agents/`, `.ai/workflows/`: working instructions.
- `.agents/skills/`: available design workflows.
- `docs/design/`: initial UX specification and reviewable visual concepts.
- `backend/`: independently runnable :server module, Docker and PostgreSQL migration resources.
- `kmp/`: shared modules, client app roots and platform boundaries.
- `gradle/`: shared catalog and wrapper; root build coordinates both directories.

## Main modules
The complete proposed module inventory and dependency graph are in [ARCHITECTURE.md](ARCHITECTURE.md). Gradle boundaries now exist; desktop clock/calendar/notification adapters now support M3; Android adapters and iOS remain reserved foundations. Avoid maintaining a second competing module list here.

## Generation 1 features
1. Track time against a task or standalone activity; stop/resume across devices; view history and account totals. Offline records survive restarts; conflicting simultaneous timers are surfaced.
2. Create, plan, complete and reschedule tasks. Organize them on a status board (To do, In progress, Review, Done), drag between columns and reorder within them, with keyboard/touch alternatives. Schedule local reminders and optionally target another paired device.
3. Block selected distractions while a selected task set is unfinished, until a configured time, or with explicit ANY/ALL combinations. Device-specific enforcement and permission status are visible.
4. Explicitly send text/links/files to own devices; share files with selected users on the same server. Recipients accept downloads. Background clipboard mirroring is not a cross-platform promise.

## Storage and identity
Local SQLite holds domain data, synchronization metadata and an outbox. OS credential storage holds tokens. Server PostgreSQL holds accounts, devices, revisions, permissions and blob metadata; blobs live outside the database. Local guest identity can be linked once to a server account using an explicit migration, preserving IDs and ownership. First server administrator/account bootstrap is local-only; later devices pair with a short-lived one-use challenge confirmed by an authenticated device. Never treat LAN presence as authorization.

## External systems
Optional APNs/FCM for remote mobile notifications require provider credentials and internet. No push provider, telemetry, Kafka, Redis, cloud object store or OAuth dependency is currently configured. Local reminders need no server once scheduled.

## Constraints
Offline work is essential. Immediate cross-device consistency is impossible during partitions. Blocking is a voluntary productivity aid; device owners can revoke permissions or uninstall it. iOS entitlement approval and Android distribution policy are feasibility gates. Linux Wayland/X11 and application packaging require separate testing.

## Delivery roadmap
See [ROADMAP.md](ROADMAP.md) for milestone dependencies, exit criteria and release gates. Sequence: feasibility/design review → foundations → local task board → time/reminders → server/sync → focus enforcement → desktop inbox → desktop/backend readiness → iOS → Android → release hardening. Linux first remains unchanged.

## Current design revision
The owner rejected the earlier visual concepts and requested an Apple-inspired redesign in HTML on 2026-11-21. V3 is a self-contained interactive prototype linked from [DESIGN.md](../../docs/design/DESIGN.md), with reviewed desktop and phone screenshots. It keeps the four-status board and explicit navigation, using a light translucent sidebar, system typography, restrained blue actions and softer grouped surfaces. This is a design artifact; the production Compose UI is unchanged. The concept retains the earlier seven destinations; dedicated production Reminders and Server flows still need mapping before implementation. The original Figma file remains an earlier concept. Visual approval remains pending. Later on 2026-11-21 the prototype gained a Terminals destination (design for ADR-026, not implemented) and a macOS-style Settings screen whose Features section shows or hides menu destinations; see DESIGN.md.

## Development commands
See README.md for verified build/test/run commands and docs/implementation/M3.md for results. Desktop/backend mode is the default (`desktopOnly=true`) and needs no Android SDK. Backend-only mode (-PbackendOnly=true) excludes client roots. Android remains explicitly opt-in with -PdesktopOnly=false while deferred.

## Acceptance
See architecture verification scenarios and [design specification](../../docs/design/DESIGN.md). Out of scope for generation 1: public federation, collaborative task editing, enterprise device management, guaranteed tamper resistance, automatic invisible mobile clipboard collection.

## Desktop utility screen refresh (2026-11-19)

At the owner’s request, Time, Reminders, Server and Focus now use a neutral canvas, grouped white cards and responsive forms. The task board, sidebar and compact top header are retained. This is presentation-only; see docs/implementation/utility-screens.md for rendered previews, checks and scope.

## M6 text inbox increment (2026-11-19)

The shared inbox now supports explicit text sends between paired desktop devices through recipient-restricted authenticated endpoints. Durable local queues, exact retry, local cancellation, received-message deduplication, server delivery expiry/quota and selectable received text are implemented. M6 remains in progress for resumable files, same-server user grants, receipts and background cleanup. See docs/implementation/M6-text.md for evidence and limits. No automatic clipboard overwrite or file opening is included.

## M6 file-transfer protocol increment (2026-11-20)

The backend and desktop transport now support bounded resumable file uploads/downloads, SHA-256-before-publication, recipient-only authorized chunks, cancellation, expiry and reserved-storage quotas. PostgreSQL V8 adds file metadata; payloads live in a separate private blob directory with persistent Docker volume configuration. The desktop file picker, durable snapshot/partial queue, progress/cancel/retry and explicit checksum-verified Save are implemented. See docs/implementation/M6-desktop-files.md and M6-files.md. M6 remains in progress; production deployment and physical multi-PC acceptance are not included.

## M6 scheduled retention (2026-11-20)

The backend now cleans expired inbox text and cancelled/expired file payloads without client traffic. Its application-owned worker starts immediately, scans up to 50 due accounts per minute and shares existing account locks. Expiry commits before byte deletion; failed purges retain quota and retry, without blocking other accounts. Existing terminal IDs/hashes remain for idempotence. See docs/implementation/M6-cleanup.md. Cross-user grants, delivery receipts and remaining acceptance/restore checks are still pending.

## M6 file save receipts (2026-11-20)

A recipient queues a durable receipt in the same SQLite transaction that records checksum-verified final publication. The backend accepts matching reports only from the addressed active device for previously verified uploads; first server acknowledgment time is immutable, including retries after expiry/cancellation. Senders poll bounded source-only receipt batches and the Inbox distinguishes acceptance from a recipient's reported save. PostgreSQL V9 preserves verification/receipt metadata; SQLite schema 15 adds retry state. No file paths enter receipts, and receipt failures do not change transfer success. See docs/implementation/M6-receipts.md. Cross-user grants, text delivery receipts and remaining acceptance/restore checks remain pending.

## M6 completion (2026-11-21)

Same-server sharing now uses explicit uploaded sharing sources and short-lived one-use account receive codes. Grants are immutable per delivery/recipient, revocation survives offline restart and blocks subsequent authenticated chunks, and each recipient device can explicitly save/checksum a copy. Text receipt acknowledgments commit only after local message persistence and retry independently of reading. PostgreSQL V10 and SQLite schema 16 retain old records and add grant/receipt state. Local acceptance and disposable coordinated restore evidence is in docs/implementation/M6-complete.md; this supersedes earlier increment-level pending statements. Do M5 acceptance next, then M6D readiness, before Android.

## Prototype v3 desktop design (2026-11-21)

The owner selected docs/design/prototype.html for implementation. The native desktop now uses its light sidebar, blue accent, breadcrumb header, compact cards/panels, typography and bottom timer dock. Today and Settings route to real task/time/reminder/device state and existing management actions. Task dragging/completion/keyboard moves, timers, focus confirmations, pairing/recovery and M6 sharing remain functional. Inbox send/share controls open through Send something while transfer history stays visible. Sample profiles/devices/totals and preview-only toggles/actions were not imported. See docs/implementation/prototype-v3.md for tested scope and visual artifacts. M5 acceptance remains pending; no enforcement was activated by the redesign.
