# M4 — desktop/backend completion

Completed and locally verified on 2026-11-18. Android remains deferred. This report supersedes the pending-work statements in the historical M4 foundation, desktop, timer and paused-session reports. M5 has not started.

## Delivered behavior

- Authenticated pairing, device revocation, account isolation, HTTPS validation/pinning, explicit guest linking, durable revisioned task transport, ordering, tombstones and conflict review.
- Active timer handoff and paused-session resume/finish across independently stored desktops. Account generations serialize ownership; native monotonic evidence survives offline continuation. Overlaps remain provisional until explicit whole-interval review.
- Targeted reminders use the existing outbox. Immutable occurrence identity prevents duplicate entities. Only the selected recipient submits notifications or reports delivery; creator/recipient cancellation cannot erase a receipt. Interrupted native submissions remain uncertain until explicit retry. Recipient/permission errors preserve the original request and do not block other reminders.
- The desktop toolbar opens an existing workspace, creates a fresh local workspace or logs out. Every directory keeps its own account binding, database and lock. Workers are cancelled and joined before logout/database closure. Logout persists a view lock and disables automatic reconnect, even if credential deletion fails; same-account re-pairing unlocks retained records.
- A local-only server `recover-pairing <account UUID>` command issues an approved five-minute, one-use pairing ticket for an existing account when no paired device remains. The locked screen exposes the necessary nonsecret account UUID. Redeeming rotates the device credential. No administrative recovery/bootstrap HTTP endpoint exists.
- Explicit server-snapshot recovery stages bounded pages durably and resumes interrupted downloads. Atomic installation preserves local drafts, native timer evidence, stronger reminder receipts and original operation IDs/payloads. Superseded operations are archived in place. Different task versions enter ordinary conflict review; missing local tasks are requeued. No local database is silently reset.

## Acceptance evidence

| M4 exit / failure case | Local evidence |
| --- | --- |
| Two independently stored desktops exchange tasks, status and ordering | PostgreSQL-backed `ServerSyncTest`; task conflict, ordering and anchor regressions |
| Exact retry is idempotent; account boundaries and revocation hold | `AccountSyncTest`, HTTP authentication and source-device checks |
| Timer ownership races resolve by generation | Backend timer race tests and independent-client continuity tests |
| Offline overlap remains visible and reviewable | Native evidence, confirmed/provisional totals and stale-review fingerprint tests |
| Server shutdown preserves local work | Real Ktor shutdown followed by offline task/timer/reminder writes and SQLite reopen |
| Recipient-only reminder dispatch and honest cancellation | Separate databases; offline recipient, late Submitted receipt, interrupted claim, restart and restore regressions |
| Logout/account isolation and restart | Persistent lock with failing vault removal, same-account re-pair, separate-account directories and vault keys; workspace preference tests |
| Old server backup and interrupted recovery | Disposable-schema restore simulation; retained acknowledged drafts/missing tasks/raw time; 101-record paginated recovery resumes after restart |
| Last paired device recovery | Local operator ticket preserves account/device identity, invalidates old credential, redeems once; HTTP recovery route remains 404 |
| Locked and recovery UI | Three completion UI tests; locked-workspace render inspected; no task, timer or editor content exposed |

## Verification

All commands completed successfully on the final code:

```sh
python3 backend/scripts/test-postgres.py --clients
bash gradlew :apps:desktop:jvmJar :shared:ui:jvmTest :shared:presentation:jvmTest :shared:domain:jvmTest :platform:desktop:test --no-daemon
docker build -f backend/Dockerfile -t ultima-backend:m4 .
```

The PostgreSQL runner uses an isolated disposable PostgreSQL 17.9 instance and fresh test schemas. No production database was restored, modified or removed.

| Suite | Passed | Skipped |
| --- | ---: | ---: |
| Backend | 17 | 0 |
| Shared data | 46 | 0 |
| Shared UI | 20 | 0 |
| Presentation | 10 | 0 |
| Domain | 6 | 0 |
| Desktop platform | 5 | 1 |
| Total | 104 | 1 |

The skipped case deliberately requires `ULTIMA_NATIVE_NOTIFICATION_TEST=true` and a real graphical notification service. Existing ScrollableTabRow deprecation remains a warning. Desktop JAR, backend distribution and runtime image build successfully. Hosted CI has not been run from this workspace.

## Operating instructions

See [README](../../README.md#accounts-workspaces-and-recovery) for pairing, local operator recovery, workspace switching and snapshot recovery. The backend remains independently deployable from `backend/`; shared desktop/client code remains under `kmp/`. No new module or library was needed. SQLite migration `8.sqm` adds reminder routing, persistent view lock and recovery staging; earlier applied migrations are retained.

## Practical limits and later gates

Reminders require the recipient application to remain open/minimized. Offline cancellation is best effort. Submitted means the OS accepted the request, not that an alert became visible. Switching directories stops the old directory's reminder monitoring; running timers recover when that workspace reopens.

The logout view lock does not encrypt SQLite or defend against the logged-in OS user reading files. Successful native keyring storage has not been exercised on this PC because `secret-tool` is absent; explicit session-only credentials and failed-removal behavior are covered. Full physical-device, supported OS/package and hosted CI matrices remain M6D/M9 work. Full file-plus-database disaster recovery remains a deployment/release rehearsal; M4 verifies database rollback and cursor recovery in isolated tests.

Whole-interval keep/exclude review satisfies the M4 overlap requirement; arbitrary interval trimming, exclusion reversal and retention policy remain hardening work. Existing bounded snapshot/interval/review limits remain as documented in the timer reports. Linux blocking feasibility is still an M0 prerequisite for M5; Steam/application enforcement is not part of M4.

## Final review

Source review checked recipient authority, duplicate occurrence protection, monotonic delivery receipts, snapshot transactions, account-bound credential keys, worker cancellation/closure order and locked UI masking. No critical/high issue remains in this delivered scope. No runtime dependency or module was added. This workspace has no usable Git repository, so review used direct source inspection and recorded changes; no Git diff or commit is claimed.

New files, exact sizes and responsibilities: [completion inventory](M4-complete-files.md). Prior increment inventories remain linked from their reports.
