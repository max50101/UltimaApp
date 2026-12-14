# Architecture — generation 1 proposal

Status: **approved by owner as one complete module set** on 2026-11-17. The conditional Linux enforcement helper still requires feasibility evidence and separate approval.
Repository update: M1 Gradle boundaries and foundation code now exist. The :server project lives in backend/; shared/platform/app projects live in kmp/. Linux clock/calendar/notification adapters are implemented for M3; Android and iOS adapters remain deferred.

M4 implementation update: desktop task sync now uses separate server revision metadata and frozen durable operation envelopes. Existing local outbox payloads are preserved during guest linking. Linux keyring storage has an explicit session-only fallback; persistent reconnect control keeps disconnect effective even when keyring deletion fails. Active timer handoff and whole-interval overlap review now exist; paused-session browsing/resume/finish are now implemented; resumable, explicitly confirmed snapshot recovery now retains local drafts, raw evidence and delivery receipts. Raw source intervals remain separate from authoritative timer boundaries and native clocks.

## Summary
Use offline-first clients and a modular Ktor monolith. Share domain rules and data synchronization through KMP; share Compose UI on Linux/Android. Complete desktop/backend readiness before mobile work; then add SwiftUI iOS, and Android last (ADR-028), retaining native capability adapters. Keep backend deployment independent from the desktop application's lifecycle. A native platform boundary owns reminders, clipboard, files, credentials and enforcement.

## Complete module inventory
Arrows mean compile-time dependency. `domain` has no project dependency. Feature separation within domain/data/server uses packages initially; avoid four copies of every layer.

| Proposed module / target | Responsibility and reason for boundary | Direct project dependencies |
|---|---|---|
| `:shared:domain` | Pure task, timer, focus-policy, transfer metadata models; use cases and repository/platform ports. Shared business rules without OS or transport code. | none |
| `:shared:protocol` | Versioned serializable API DTOs, operation envelopes and errors; shared wire contract, never database entities. | none |
| `:shared:data` | SQLDelight repositories, outbox, Ktor client, DTO mapping and sync coordinator. One transactional persistence boundary. | domain, protocol |
| `:shared:presentation` | Platform-neutral state holders and intents for tasks/time/focus/inbox; no UI toolkit or native lifecycle objects. | domain |
| `:shared:ui` | Compose design tokens, reusable controls, navigation destinations and feature screens for desktop/Android. | presentation, domain |
| `:platform:desktop` | Linux-first platform ports: local notifications, credential store, clipboard, file picker, native enforcement bridge. Other desktop OS adapters later inside platform source packages. | domain |
| `:platform:android` | Alarm scheduling, permissions, share intents, credential storage and supported enforcement adapter. | domain |
| `:apps:desktop` | Linux executable, window/tray lifecycle, dependency wiring and navigation host. | ui, presentation, data, domain, platform:desktop |
| `:apps:android` | Android executable, lifecycle, permissions entry points and dependency wiring. | ui, presentation, data, domain, platform:android |
| `:shared:ios` | KMP framework facade exporting domain operations and observable presentation states to Swift; hides persistence/network internals. | domain, presentation, data |
| `:server` | Ktor composition plus accounts/tasks/time/focus/sync/transfers packages, SQL persistence and durable job runner. One deployment and transaction boundary. | protocol, domain |
| `iosApp` (Xcode app, not Gradle module) | SwiftUI UI, platform-port implementations and shared framework wiring. | shared:ios framework |
| iOS extension targets | Device Activity Monitor, Shield Configuration/Action and Share Extension. Separate sandbox/lifecycle mandated by OS; minimal app-group snapshot exchange. | native shared utilities; no whole KMP runtime required |
| `desktop-enforcer` (conditional native executable) | Narrow authenticated local IPC helper if Linux spike proves separate process/privilege necessary. Not accepted as mandatory until feasibility result. | versioned IPC schema; no server or UI dependency |

No new feature-level Gradle modules, DI framework, broker or generic core/utils module is proposed. Split packages only when ownership or build isolation justifies it. Version catalogs/build convention files are build infrastructure, not business modules.

## Dependency and runtime flow
```text
Desktop / Android composition -> Compose UI -> presentation -> domain
                     |                                  repository ports
                     +-> data ------------------------------^ 
                     +-> platform adapters -----------------^ 
iOS SwiftUI -> shared:ios -> presentation/domain/data
                   + native adapters -> domain ports

data -> protocol <- Ktor server -> domain
client SQLite/outbox -- HTTPS operations --> PostgreSQL + blob filesystem
                    <-- cursor changes ----
                    <-- WS invalidation --- (optional, never source of truth)
```
Domain must not import platform APIs, Compose, SQL, HTTP or server code. UI calls state holders/use cases, not repositories. Shared presentation has explicit start/stop scopes and immutable state. App roots wire dependencies manually initially. Server routes authenticate/validate, services authorize and transact, repositories persist. No client imports server internals.

## Domain and storage ownership
- Task: UUID, account owner, title, notes, status (To do/In progress/Review/Done), per-status order key, planned date/time, timezone, revision, tombstone. Reminders are separate records with target-device scope and stable occurrence IDs.
- Time session: activity/task reference, owner, immutable segments (device, start/end, elapsed duration), status, revision and handoff generation. Totals derive from reconciled segments.
- Focus policy: selected task IDs, logical application groups, target devices, schedule timezone, ANY/ALL predicates and version. Each device maps logical applications to local identifiers; iOS opaque selection tokens stay local.
- Transfer: sender, recipient grants, text or blob reference, content type, size, checksum, expiry, accepted state and per-device delivery receipt. Metadata delivery does not mean bytes downloaded.
- Sync operation: operation UUID, account/device, entity ID, expected revision, payload and status. Server change log uses monotonically increasing cursor within account scope.
- Device: account, token record, last seen, capability/permission status. Availability is informational, not a guarantee of delivery.

Client data mutations and outbox writes commit atomically. Server changes, deduplication result and change-log append commit atomically. Server repositories use account-scoped authorization on every read/write. Clients cannot choose another account by editing a payload.

## Synchronization and conflicts
Pull on connect/resume, then push queued operations and pull through latest cursor. WebSockets notify that newer data exists; reconnect always catches up by cursor. Use bounded batches, exponential backoff with jitter, and cancellation. Acknowledged operation IDs are idempotent on retry. Protocol version negotiation rejects unsupported clients with an actionable upgrade message.

Use optimistic revisions, not client-clock last-write-wins. For concurrent edits, return authoritative record and preserve local draft in a conflict queue. Completion/delete versus edits requires explicit resolution; never silently resurrect a tombstone. Tombstones remain until devices acknowledge the retention watermark; long-offline devices below it must rebootstrap while preserving unsubmitted operations for review. Logout/account change separates databases and cancels in-flight work.

## Task status board and ordering
The owner requested status columns with drag-and-drop and button-like desktop navigation on 2026-11-17. This changes task contracts and interaction requirements, not the approved module inventory. Generation 1 uses To do, In progress, Review and Done; only Done satisfies task-completion predicates.

A move command carries task ID, expected task revision, destination status and optional destination anchor task ID. Store a sortable order key within each account/status; status and ordering update in the same transaction/outbox operation. Server resolves anchors against the authoritative destination column and allocates the order key transactionally. Equal provisional keys have a deterministic task-ID tie-breaker. Concurrent status edits use existing revision conflict handling; a deleted or moved anchor yields an actionable conflict and preserves local move intent. Ordering-key rebalance is transactional and emitted through the change log; exact key encoding is an implementation detail to verify in M2/M4.

Moving within a column changes only order. Filtered views retain hidden cards; anchor-relative insertion uses the full column order. Undo submits a compensating revisioned move. Presentation owns drag preview; domain commits only on drop/explicit menu action. Search, scrolling, virtualization and navigation selection belong in presentation/UI, not domain. Keyboard/touch Move to and native Move up/down provide equivalent behavior. Cancelling a drag leaves persistence untouched.

Status changes never implicitly start or stop a timer. Completing a task with an active timer prompts an explicit stop/continue choice without losing the segment. Review remains unfinished for focus rules. Reopening a selected Done task causes rule reevaluation under the existing policy; the interface explains any renewed restriction.

## Timer and handoff semantics
Use wall-clock instants for history and monotonic elapsed measurement within a boot. Persist start/checkpoints; recover after restart with an explicitly marked estimated segment if monotonic continuity is lost. Sleep counts as elapsed time by default; pause is explicit. Surface suspicious clock jumps.

Connected handoff: server transaction checks expected timer generation, closes previous authoritative segment and opens new one at one server timestamp, increments generation and emits a change. Previous device reconciles upon receipt; UI shows owner and last sync, not merely a running animation. Commands from an old generation cannot overwrite newer ownership.

Offline start/resume creates a provisional local segment. Never claim global single-timer enforcement offline. On reconnect, retain overlapping evidence and ask the user which segment to retain/trim; do not double-count unresolved overlap in confirmed totals. Show confirmed and provisional totals separately. One connected active session per account is the proposed default.

## Focus rules and enforcement
Default: selected task set complete **OR** local schedule reaches 20:00 in the policy's named timezone. Rule editor offers ANY and ALL explicitly. Empty task selection cannot silently satisfy the task predicate; reject it when that condition is enabled. Snapshot task membership when activating a focus session, so adding unrelated tasks does not unexpectedly extend blocking. Deletion is not completion; require explicit removal from the active set. Daily schedule resets at local midnight; define DST gap as next valid instant and repeated time as first occurrence. Preview next unlock time.

Evaluate cached rules locally; server distributes rules and task state but never blocks on every launch. An unsynchronized remote completion cannot unlock this device yet. Show last-sync time and offer manual sync; preserve the configured time release offline. Permission revocation changes status to “Protection unavailable.” An intentional override with confirmation is recorded locally and later synced. Never block system settings, emergency communication, authentication or Ultima itself.

Linux first: spike X11 and Wayland separately, native packages and Flatpak/Snap identities, process lifecycle and helper privileges. Treat user-process monitoring as best effort, with launch races and owner bypass. Do not claim universal pre-launch prevention or silently terminate apps with unsaved work. A stronger helper requires separate approval after its exact privilege and packaging design is demonstrated. Native IPC must be local, authenticated and restricted to allowlisted operations/targets.

Android: normal consumer app has no blanket package-suspension permission. Device-owner/profile-owner APIs are not the consumer baseline. Any accessibility-based intervention needs feasibility/policy review and informed permission; report degradation honestly. iOS: FamilyControls + ManagedSettings + DeviceActivity, individual authorization where supported and approved distribution entitlements; device-local shield tokens. iOS background synchronization cannot guarantee instant remote unlock.

## Reminders and background work
Schedule local OS notifications from persisted reminder records. Reconcile schedules after edits, sync, timezone change and reboot. Permission denial leaves task usable and displays “Reminder not scheduled.” Android exact alarm availability is checked; offer approximate delivery if unavailable. Desktop reminders require an active supported session/agent; expose that dependency.

Targeted phone reminders: sync the schedule to phone before due time. Optional server job sends a provider push only for the selected remote-delivery route; do not independently schedule both local and remote delivery for one occurrence. Persist occurrence/channel ownership and delivery attempts to limit duplicates. Push is best effort; APNs/FCM require internet even if server runs locally. Remote unsynced edits may leave a previously scheduled local alert; surface last-sync state. Durable server jobs restart safely; no Kafka is needed.

## Transfers and shared buffer
Use a “Shared inbox,” not a promise of a system-wide universal clipboard. Explicit Send text/Paste/Share Sheet and explicit Copy on receipt. Optional desktop auto-send is opt-in and excludes sensitive content where detectable; detection is not guaranteed. No automatic execution or opening downloaded files.

Upload to random temporary blob ID; enforce per-user quotas/size limits, chunk offsets and checksum; finalize atomically and publish recipient grants only after verification. Retry/resume by upload ID. Downloads authorize recipient on every request; sanitize display names, never trust path components, never expose filesystem paths. Cancel/expiry cleans orphaned uploads through durable jobs. Grant revocation prevents future server downloads but cannot retract already saved files. Generation 1 sharing is same-server users only; disconnected recipients queue until reachable. No public unauthenticated links by default.

## Security and deployment
Use HTTPS for LAN pairing/sync, verified certificate trust established during explicit pairing; never ship trust-all TLS. Development loopback mode cannot be used remotely. Pairing challenges expire, are rate-limited, one-use and require authenticated confirmation. Use revocable per-device opaque credentials stored hashed server-side and in OS secure storage client-side. Fallback when no Linux secret service exists must prompt, not save plaintext silently. Administrative bootstrap is unavailable over the ordinary LAN interface.

Server host is trusted with stored content in generation 1; this is not end-to-end encryption. OS disk encryption and restricted filesystem permissions protect local files; document that account logout does not erase exported files. Logs exclude clipboard bodies, tokens and file contents. Back up PostgreSQL and finalized blobs consistently; rehearse restore. Schema migrations are forward-only, tested on existing data; never change applied migrations. No production deployment is included here.

## Error handling and state
Typed domain failures map to actionable UI states: local save failed, queued offline, conflict, permission required, unsupported, server unreachable, transfer rejected. Background retries cannot erase user input. Saved locally / synchronizing / synced / conflict are distinct. Database migrations failing must preserve the original database and offer recovery rather than reset data.

## Verification plan
- Task board: drag vs menu equivalence, same-column reorder, cancelled drag, filtered anchors, undo, concurrent moves, deleted anchors, ordering persistence and keyboard focus.
- Domain: ANY/ALL truth table, empty task sets, task deletion, DST/timezone boundaries, timer pause/restart/clock jumps, overlap reconciliation.
- Storage/sync integration: atomic outbox, retry after lost acknowledgement, concurrent edits, tombstone rebootstrap, account isolation and revoked device credentials.
- Handoff: two connected requests race; partitioned starts; old-generation stop; reconnect without duplicate totals.
- Native: Linux X11/Wayland and package matrix, helper outage, permission loss; Android reboot/alarm denial; iOS entitlement/shield/background limits on real hardware.
- Reminders: remote schedule arrives after due time, cancellation offline, no duplicate local/push route, provider unavailable.
- Transfers/security: path traversal, oversized upload, checksum failure, interrupted chunks, revoked recipients, quota exhaustion and cleanup.
- UX: keyboard-only desktop, screen readers, large text, safe areas, empty/loading/error/conflict states; clarify simulated versus live capabilities.

## Approval and implementation plan
Owner approved the complete inventory, including native SwiftUI and server PostgreSQL, on 2026-11-17. Conditional Linux helper remains a feasibility decision. Next: pin versions, scaffold roots/contracts, implement local vertical slice, add sync, prove blocking, implement transfers, and finish iOS. M1 foundation modules have now been created; this approval does not imply later feature milestones are complete.

## Research references (checked 2026-11-17)
- [Compose platform compatibility](https://kotlinlang.org/docs/multiplatform/compose-compatibility-and-versioning.html)
- [Ktor WebSockets](https://ktor.io/docs/server-websockets.html)
- [Android package suspension privileges](https://developer.android.com/reference/android/app/admin/DevicePolicyManager)
- [Android clipboard restrictions](https://source.android.com/docs/security/enhancements)
- [Android alarm scheduling](https://developer.android.com/develop/background-work/services/alarms)
- [Google Play sensitive APIs policy](https://support.google.com/googleplay/android-developer/answer/16558241)
- [Apple Family Controls entitlement](https://developer.apple.com/documentation/FamilyControls/requesting-the-family-controls-entitlement)
- [Apple local notification scheduling](https://developer.apple.com/documentation/usernotifications/scheduling-a-notification-locally-from-your-app)
- [Apple background delivery limits](https://developer.apple.com/documentation/usernotifications/pushing-background-updates-to-your-app)

Linux enforcement details remain unverified until a targeted native spike; this document intentionally specifies a capability boundary rather than asserting a working blocker.

## M4 completion — reminder and workspace boundaries

Reminder occurrences have an immutable creator, recipient and payload. Only the recipient dispatches and reports native delivery; creator cancellation is best effort when the recipient is offline. Revisioned transport preserves stronger delivery evidence across retries and server restore. Submitted means native service acceptance, not guaranteed visibility. Duplicate occurrence IDs cannot create a second reminder entity.

Each desktop workspace is a separately locked SQLite directory with its own account/device binding. One controller cancels and joins its workers before logout or resource closure. Logout persists a view lock and disables reconnect before removing credentials; pairing unlocks the same account. The application lock is not disk encryption. Local-only server recovery pairing issues a short-lived one-use code for an existing account when no paired device remains; no HTTP administrative route is exposed.

Snapshot recovery stages bounded pages durably, then atomically installs a consistent watermark. Existing operation records are superseded rather than deleted; differing local tasks become explicit revision conflicts, missing local rows are requeued, and raw timers/stronger reminder receipts survive. No silent database reset is performed.

## Backend organization after M4

The Ktor backend keeps manual composition in `Main.kt`, `ApplicationModule.kt` and `AccountRoutes.kt`. Environment/TLS settings live in `ServerConfiguration`; `http/` owns bounded ingestion, bearer extraction, IO dispatch and identity/sync/time routes. Root application services coordinate transactions through `ServerDatabase` and typed `RepositorySession` interfaces. `persistence/` contains identity, sync and timer repository contracts plus PostgreSQL implementations sharing one transaction connection. Service code does not depend on JDBC or issue SQL.

`sync/` separates task ordering/validation from reminder creator/recipient rules. `time/` separates authoritative timer commands, source-device evidence upload, bounded event publication and overlap review/totals. Interfaces define persistence, authentication and pairing-limit boundaries; stateless internal policies remain concrete. `PgStore` retains bounded connections, credential revalidation and account-row locking. Low-level JDBC helpers/raw transaction access remain available for isolated integration fixtures, rather than being used by application services. No dependency injection framework or additional Gradle module is introduced.

## Desktop organization after M4

The desktop composition root is split into Main (startup), DesktopApplication (window/confirmations), DesktopController (workspace state and transition lifetime), DesktopSessionFactory (manual wiring), DesktopSession (presenter coordination), and DesktopResources (directory lock/SQLite/HTTP ownership). WorkspaceSession/WorkspaceSessionFactory interfaces make lifecycle ownership independently testable; WorkspaceSelection abstracts remembered directory selection. One structured session scope owns background and intent coroutines and joins them before logout/close. Failed sessions release resources before waiting for retry.

Shared UI separates workspace navigation/status, task columns/cards/editor, time history/persistent timer, reminder list/editor and pairing/conflict components. Presentation contracts are separate from handlers; ActivityMonitor owns periodic local-service refresh under the existing presenter gate. SqlServerSync delegates task application/conflicts to SqlTaskSync, uploads to TaskSyncTransport and staged download coordination to SnapshotRecovery. Existing native repository/credential/transport ports, dispatcher/gate boundaries, wire contracts and migrations remain authoritative. See kmp/apps/desktop/README.md for code navigation and regression evidence.

## M5 local increment

Focus policy/evaluation and ports live in shared domain; SQLDelight stores a per-workspace singleton policy plus local revisioned audit events through a new forward migration. FocusPresenter polls local task state and evaluates daily release without network requests. The Focus screen and editor are separate components. Policy distribution described above remains planned; this increment keeps policies and override events local to the device/workspace.

LinuxFocusEnforcer uses a closed Steam ELF catalog (native and per-user Flatpak) and exact executable matching. Since ADR-027 it closes instead of pausing: while a rule blocks, each matching launcher process gets SIGTERM and, if still present after a bounded 10 s wait, SIGKILL; a launcher started later is closed the same way on the next one-second evaluation. Bounded unprivileged Python pidfd calls validate UID/start/boot (and executable for TERM/KILL). Release only forgets pending closes; nothing is reopened. The port also answers whether a game is running (Steam's `reaper` wrapper beside a catalogued launcher), which refuses activation and holds any close until the game ends (owner decision 2026-11-21). The former write-ahead pause journal is read only to resume launchers paused by an older build and is removed one release later. No autonomous or privileged helper is installed. Capability still excludes Wayland, Snap and untested app classes. DesktopFocusEnforcer is the adapter the app wires: it routes selected application ids to LinuxFocusEnforcer and website ids to LinuxSiteBlocker, which blocks a domain catalog (Twitch, YouTube) and user-entered `site:<domain>` targets through the user's desktop proxy auto-config setting without root and never touches a user-configured proxy (ADR-029). See docs/implementation/M5-close.md for the mechanism evidence and docs/implementation/M5.md for the measured host and open gates.

## M5 account publication increment

Portable focus settings now travel as source-device-owned `focus` entities through the existing outbox/revision/cursor service. The backend uses FocusProfileHandler and the existing repository session; a forward PostgreSQL migration extends the entity-kind constraint. SqlFocusSharing owns transactional publication/import, while FocusProfileSync owns frozen transport and cache application. Forward SQLite migration 10 adds an inert profile cache, last-publication intent and notices.

One publication per source device may be revised only by that device. Account and source names are canonicalized by the server. Wire settings omit activation, daily override and executable paths. Each receiving desktop explicitly reviews/imports a disabled local copy and separately activates using its own capabilities. Existing active policies never follow remote updates automatically. Both reviewed shared/local revisions are checked atomically on import. Recovery rebuilds the shared cache and requeues retained publication intent without changing native policy. Audit events/overrides remain local pending later account audit synchronization. See docs/implementation/M5-sharing.md.

## M5 activity replication

Focus history is now an immutable `focus_event` sync entity. FocusAuditHandler validates source identity, canonical account/device labels and bounded action formats; it never invokes policy or timer control. FocusAuditSync materializes retained local events into frozen outbox requests in batches of 100 and caches received history separately. Restore rebuilds the cache and bounded missing-event reconciliation requeues local source history without changing policy. Permanent rejection has dedicated metadata/notice storage and an explicit retry action; publication success cannot clear a history failure.

Daily override settings and enforcement remain local. The fact that a device reported an override may appear in account history, with a device-reported timestamp; it is not an instruction or proof of protection. Existing guest history is eligible after explicit workspace/account linking. See docs/implementation/M5-audit.md for verification and open native gates.

## M5 native capability refresh

Linux focus probes now expire after five monotonic seconds; explicit Focus Retry bypasses the cache. NativeSteamCatalog rediscovers only canonical executable ELF targets with the expected native launcher layout. Lazy process-access probing reports missing proc support as unavailable. FocusProcessAccess isolates OS inspection for lifecycle tests. A denied pause attempts release, while failed resumes retain existing identity-checked leases. Executable disappearance does not erase recovery ownership. No new helper, dependency, database or server contract is introduced. See docs/implementation/M5-native-reliability.md for the affected checks and unchanged native support limits.

## M5 Flatpak launcher support

The closed native ELF Steam catalog now includes native per-user locations and the `com.valvesoftware.Steam` per-user Flatpak data root. One logical `steam` mapping contains a set of canonical executables, preserving existing policies and shared profiles when both variants are installed. Flatpak candidates must remain inside the canonical application root and retain executable ELF/layout checks; allowed launcher layouts are ubuntu12_32/steam and steamrt64/steam. Host process matching verifies the executable inode, and STOP rechecks both canonical path and same-file identity inside the bounded pidfd operation, preventing mount-namespace path aliases from selecting another host file. CONT retains identity-only recovery for removed/updated executables. No Flatpak kill, process groups, helper, migration or server change is used. Ultima itself must run on the host in X11; sandboxed Ultima, Wayland and Snap remain unavailable. Installed-runtime fixture evidence and real-client acceptance limits are in docs/implementation/M5-flatpak.md.

## M6 recipient-scoped text delivery

Text inbox delivery uses separate authenticated /v1/inbox/text endpoints rather than account-wide task-sync records. InboxService owns validation, source identity, active same-account recipients, exact immutable retries, 16 KiB UTF-8 and 1,000 live-message account limits. PgInboxRepository participates in existing account-locked/revalidated transactions. Only the addressed device can poll its incoming feed. Text delivery expires after seven days; access-triggered cleanup nulls expired bodies while IDs/hashes remain to prevent retry resurrection. This is not a scheduled retention job.

SQLite migration 12.sqm adds the text queue/history, recipient cache and an independent account/device cursor. SqlInbox sends outside database transactions under the existing connection gate; SqlServerSync supplies its existing authenticated transport without exposing tokens. Offline queue writes and cached reads use the serialized database dispatcher independently of network waits. IDs/text/recipient are immutable once queued; accepted sends cannot be locally retracted. Received cache insertion and cursor advancement commit together; explicit server snapshot recovery resets the inbox cursor while retaining local history. Server acceptance is distinct from receipt/read confirmation. Cached received text persists locally beyond server expiry.

InboxPresenter and InboxScreen use existing state/intent and session-scope ownership. Draft edits remain responsive during network work; successful queue writes clear only the draft that was actually submitted. Received text is selectable for explicit copy; no clipboard adapter is invoked automatically. Existing modules and credential/TLS rules are retained. These initial text-only boundaries are extended by the completed M6 sections below.

## M6 file-transfer backend and transport

FileService owns immutable upload metadata, same-account active recipient validation, offsets and quota/state transitions under the existing revalidated account transaction. FileRepository/PgFileRepository persist V8 file records; BlobStore/DiskBlobStore isolate private filesystem bytes. Server-generated blob UUIDs are separate from account-scoped client upload IDs, preventing cross-account path collisions. Names are bounded display metadata, never path components. Opaque `.part`/`.blob` paths use no-follow file channels and private creation permissions.

Chunks contain at most 256 KiB decoded bytes, files at most 64 MiB, and unpurged reservations at most 256 MiB/100 files per account. Resent committed prefixes must match. New chunk bytes are forced before SQL offsets commit; uncommitted tails are truncated on retry. Finalization checks full size/SHA-256, renames, and forces the directory before committing READY. A ready file left by SQL rollback is verified and finalized on retry. Only READY files appear to the addressed recipient; download requests recheck current credentials and authorization per chunk.

Cancellation commits before physical deletion. Expired/cancelled bodies are deleted on account file activity; failed deletion retains quota until successful cleanup. Directory deletion metadata is forced before marking a reservation purged. Terminal upload IDs remain as non-resurrectable metadata. Cross-account grants, receipts and scheduled cleanup are implemented in the subsequent M6 sections below. Transport methods reuse strict TLS/auth and bounded JSON; callers must verify the advertised SHA-256 before publishing downloaded files. No automatic file opening or clipboard action is added.

Native runs use ULTIMA_BLOB_DIRECTORY (default data/blobs relative to process working directory); Compose provides a persistent blob-data volume at /var/lib/ultima/blobs for the non-root user. Default native blob locations are excluded from Git and Docker contexts. Backups must quiesce writes and capture PostgreSQL and the entire blob directory together, including partial uploads. Inconsistent restores fail safely rather than resetting offsets or overwriting blobs. See docs/implementation/M6-files.md for tested crash windows and remaining acceptance.

## M6 desktop file transfers

FileTransfers is the shared domain port; FileTransferPresenter owns view/intent processing and session-scoped polling. DesktopFileTransfers uses the serialized SQLite dispatcher (migration 13.sqm → schema 14), per-job private nonces and the existing authenticated SqlServerSync connection gate. Tokens remain private to sync. TransferFiles isolates IO: bounded source snapshots/partials, no-follow channels, private creation permissions, forced bytes before committed offsets and verified adjacent staging before final publication. Outgoing/incoming jobs retain no source path; explicit destination paths stay local.

Native Swing dialogs select paths only; DesktopController checks the originating workspace directory before dispatching results. Uploads resume from the authoritative server offset after lost acknowledgments. Downloads resume from persisted local offsets, verify size/SHA-256 and never replace existing destinations. Cancellation intent is persisted before cleanup; publication rechecks intent inside a short SQLite transaction. Owned cache/staging files are cleaned after completion/cancel/expiry; user source/final files are never deleted. Cache reservations remain until cleanup succeeds. Workspace shutdown joins transfer workers before closing storage/transport. Reopening an interrupted preparation asks the user to choose the source again. See docs/implementation/M6-desktop-files.md for tests and limits.

## M6 scheduled inbox retention

InboxRetention discovers due accounts through RetentionRepository/PgRetentionRepository using the existing expiry/reservation indexes and keyset pagination. InboxCleanupWorker is an Application child coroutine on Dispatchers.IO, cancelled at ApplicationStopping. It sweeps immediately and then one batch of up to 50 accounts per minute. There is no public maintenance endpoint or device credential requirement.

Each account is locked with the existing identity repository before expiry or deletion work. Text body removal and file expiry commit separately from storage cleanup. Each candidate file is rechecked under the account lock, deleted durably through BlobStore and only then marked purged; rollback leaves a retryable reservation. Failed work advances with the batch cursor to prevent starving other accounts, and later full passes retry it. Persisted terminal rows are the durable work/replay state; no parallel job store, dependency or migration is introduced. Missing blob configuration enables text cleanup only. See docs/implementation/M6-cleanup.md for verification and operational limits.

## M6 file save receipts

FileSavedReceipt/FileReceipt contracts add authenticated POST /v1/inbox/files/{id}/saved and POST /v1/inbox/files/receipts/query. FileService validates addressed recipient, matching checksum and persisted server verification inside the revalidated account transaction. FileRepository retains the immutable first server receipt time independently of file expiry/purge. Query batches are capped at 100 unique IDs; only the authenticated source sees receipt data. Unknown and unauthorized IDs both yield no saved timestamp, without poisoning other requested IDs.

PostgreSQL V9 adds verified/recipient_saved_at; legacy READY rows are backfilled as verified, while older terminal rows without evidence remain unverified. SQLite migration 14.sqm (schema 15) adds file_receipt and backfills previously saved incoming jobs/published outgoing watches. DesktopFileTransfers records pending reports in the same transaction as successful final publication. SqlFileReceipts handles network/retry independently of file phases/IO, using existing credential gates, dispatcher and session scope. Incoming reports retry at 30-second backoff; outgoing watches poll batches with minute backoff for the 200 most recent jobs, and explicit Refresh resets backoff. Byte work and cache cleanup take priority. The UI calls receipts device reports, not proof of reading or current file possession. See docs/implementation/M6-receipts.md.

## Completed M6: account grants and durable text receipts

FileSharingService and FileSharingRepository/PgFileSharingRepository own same-server file grants. A recipient creates a 256-bit one-use receive code (hash stored server-side, ten-minute expiry, twenty outstanding codes/account). The sender explicitly uploads a source-owned file and grants the intended account access. At most 100 active incoming/outgoing grants are allowed per account. Used-code retries resolve the same grant; a revoked delivery/recipient grant is never silently reactivated. Another delivery is required. No public account search or anonymous download link exists.

Cross-account operations resolve the owner, release discovery transactions, then use ServerDatabase.readFileAccess to acquire both account rows in UUID-string order before current credential validation. Every shared chunk reloads recipient/account permission and READY/unexpired metadata under these locks. Normal single-account requests, revocation and retention use compatible account locks. Shared save receipts are immutable per grant/device, with the first account acknowledgment summarized in grant metadata. Revocation cannot retract already downloaded copies, so late reports may acknowledge earlier saves.

DesktopFileSharing owns grant metadata caching, ephemeral receive codes and a persistent offline revoke queue. DesktopFileTransfers reuses its private snapshots, bounded cache, resumed partials and verified explicit Save, with separate shared-download markers to route authenticated chunk/receipt requests. FileTransferPresenter extends existing view/intents; FileSharingPanel owns only form/selection/confirmation state. Existing workspace/session lifetimes and picker-origin guards remain authoritative.

SqlTextReceipts queues incoming IDs in the same SQLite transaction as received text/cache cursor advancement. It retries bounded recipient acknowledgments and source receipt queries under the existing connection gate. Received means persisted by the device, not read. PostgreSQL V10 adds grant/code/per-device receipt tables and text acknowledgment metadata; SQLite 15.sqm upgrades to schema 16 with grant cache/revoke routing and text receipt state. Existing records remain intact. See docs/implementation/M6-complete.md for end-to-end and coordinated restore evidence.

## Approved, not implemented: terminal session sharing (ADR-026)

Current live sharing (ADR-042, 2026-12-14). The following historical notes describe earlier relay versions. Today only protocol 4 is accepted. In shared data, DesktopTerminalSharing owns a SecureRelay per WebSocket, including the emulator traffic of DesktopScreenSharing. DeviceTrust supplies accepted keys and invalidates the connection on lost trust. SecureHandshake authenticates ephemeral keys. SecureRelay encrypts terminal output, snapshots, typing, screen video and controls before transport, and verifies them before dispatch. The server routes by metadata and enforces membership and quotas. Source devices still enforce input permissions. Stored data is unchanged. See docs/implementation/device-encryption.md for exposed metadata and review requirements.

Status 2026-11-21: local terminals are implemented (plan step 3); sharing, the relay and viewing are not. `TerminalHost`/`TerminalIo` live in `:shared:domain`, `PtyTerminalHost` (pty4j) and `TerminalComponent` (JediTerm) in `:platform:desktop`, `TerminalsPresenter` in `:shared:presentation`, `TerminalsScreen` with a surface slot in `:shared:ui`, and the `SwingPanel` surface in `:apps:desktop`. Sessions belong to the open workspace session and are closed in its shutdown path. Two rules follow from the spike: the terminal widget never shares screen area with other Compose content, and it is replaced by a placeholder while a menu or dialog of the window is open. `TerminalIo.output` is a `Flow` that replays the kept output to each new collector; `:shared:domain` exposes `kotlinx-coroutines-core` for it. See docs/implementation/terminals-local.md. The server side (plan step 4) is also implemented: versioned frames in `:shared:protocol`, an in-memory `TerminalRelay` and the authenticated `GET /v1/terminals/stream` WebSocket in `:server`, with revocation closing live streams. The source side (plan step 5) is implemented too: `DesktopTerminalSharing` in `:shared:data` keeps one stream per connected workspace, republishes after reconnect and sends output only while a viewer is attached. Viewing (step 6) is implemented in the same component: a device lists the sessions shared with it and renders one read-only, recovering from gaps and reconnects with a fresh snapshot. Acceptance with two running applications and two PCs (step 7) is open. Since 2026-11-22 (stage 1 of docs/implementation/terminals-comfort.md): `TerminalHost.sessions` and `TerminalSharing.status` are `StateFlow`s that the presenter combines instead of polling; `:apps:desktop` keeps one terminal widget per session for the life of the workspace (`TerminalWidgets`); the sharing side keeps the list of remote sessions through a lost connection, pings the server and offers `reconnectNow()`. Stage 2 (same date): `ScreenMirror` in `:platform:desktop` is a headless `jediterm-core` emulator per watched session; `TerminalIo.screenThenOutput` gives a clean screen copy followed by live output, which `DesktopTerminalSharing` sends in rounds with backlog-based flow control; a watched terminal's widget is held to the source's columns and rows. No protocol change. Stage 3 (same date): per-device terminal choices (`TerminalSettings`, table `device_setting`, migration 17.sqm → schema 18; never synchronized) hold the font size and "share new terminals"; shares follow the device list (`shareWithAll`); tab titles come from the shell (OSC 0/2) or the user (`TerminalHost.rename`).

Owner approved on 2026-11-21 view-only sharing of Ultima-owned PTY sessions from a Linux desktop to explicitly selected paired devices of the same account. Nothing is implemented and it is outside generation 1; work must not start before M6D. Planned boundaries, with no new Gradle module: a domain port for session/sharing state, a PTY adapter in `:platform:desktop`, versioned frame/control DTOs in `:shared:protocol`, an authenticated relay in `:server`, and one presentation/UI destination.

This is the single approved exception to the rule above that WebSockets only signal invalidation: the relay carries ephemeral terminal frames, is never a source of truth for synchronized data, persists and logs no terminal content, and revalidates device credential and same-account recipient per connection. The server host can observe relayed content. Cross-account sharing, mirroring of foreign terminal windows and a detached host process are excluded and need separate decisions. Remote input is a planned later step with its own ADR; the relay protocol stays versioned and bidirectional-capable so it can be added without redesign. Selected libraries (pty4j, JediTerm via SwingPanel, Ktor WebSockets) are listed in ADR-026 and are not yet in the build; The technical plan, including frame types, limits and backpressure, is docs/implementation/terminals-architecture.md.

## Native prototype v3 presentation

WorkspaceTheme centralizes prototype palette, typography and shapes; native button wrappers and code-native line icons provide consistent styling without a web runtime, new dependency or bundled proprietary font. DesktopApplication applies the same theme to root dialogs. The shell places the workspace menu in the light sidebar (header on narrow windows), retains real connection/account state, and reserves space for the bottom timer dock so it cannot obscure scroll/focus targets.

WorkspaceDestination adds Today and Settings as view-only routes. Their screens consume existing TaskBoardState/ActivityState/ServerState and existing intents; navigation remains session presentation state, with Tasks still the initial destination. No persistence, API, permission or background-worker behavior changes. The Time chart uses recent completed local sessions and explicitly avoids presenting sample weekly/confirmed totals. Inbox composer visibility is local UI state; presenter-owned text drafts, file queues and revocation/receipt state remain unchanged. See docs/implementation/prototype-v3.md.
