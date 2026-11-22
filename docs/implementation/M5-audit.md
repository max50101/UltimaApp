# M5 — immutable account focus activity

2026-11-19. Focus activity now synchronizes between paired desktops. This completes the previously open audit-replication slice; **M5 remains in progress** for real Steam/application and OS/package validation. Native enforcement is unchanged.

## Behavior

Focus shows **Recent synced focus activity** with up to 50 events from the paired account. Settings saves, activation, daily override, disable, task removal, rule import and publication requests are reported. The list is ordered by device-reported time; offline records can arrive later. These are authenticated device reports, not proof that native enforcement succeeded or a tamper-resistant compliance log.

An `OVERRIDE_TODAY` entry is a historical fact only. It does not carry override settings or call another desktop's policy/enforcer. Received events are written only to a history cache. Existing local activation, selected tasks, release time and override remain unchanged.

After explicitly linking a local workspace to an account, its retained local focus events are eligible for upload, including events recorded before pairing. History contains action identifiers, source identity and device-reported timestamps; no executable paths or process IDs are transmitted. Account/device labels are canonicalized by the backend.

## Durability and authorization

- Policy changes and their local events retain the existing atomic SQLite write. Sync materializes missing events into the existing outbox in batches of at most 100 and freezes exact request envelopes before network IO.
- The server validates source ownership and allowed action formats. Events are immutable after creation. Duplicate retries return the original result; another account cannot read them, and revoked credentials cannot upload.
- A cache of acknowledged/received event IDs prevents re-upload and echo. Incoming history never enters the local source-event table. Two-device tests verify exactly one copy of each event after a lost response.
- Permanent rejection retains the local event and raw request, supersedes the failed outbox operation and records a dedicated history warning. It does not block task/timer synchronization. **Retry activity uploads** clears rejection metadata for a new attempt after a backend/app upgrade. A successful rule publication cannot clear this independent warning.
- Server-restore recovery atomically rebuilds the history cache with the snapshot. Retained local events missing from the restored account are requeued in bounded batches on subsequent sync. Original event IDs and raw outbox history remain intact; local policy does not change.

Forward PostgreSQL migration `V6__focus_audit.sql` extends the existing entity-kind constraint. SQLite `11.sqm` adds the activity cache/index, permanent-rejection markers and dedicated notice storage. Existing policy, audit rows and applied migrations are preserved. There is no new module, dependency or native process-control mechanism.

## Use

Update the backend and desktop, pair workspaces to the same account and use Focus normally. Automatic sync or **Server → Sync now** sends activity. Open Focus and scroll to **Recent synced focus activity** to review it. If history uploads were rejected, update/check the backend, choose **Retry activity uploads**, then sync again. This action retries reporting and never activates focus.

## Verification

Desktop build and regression checks:

```sh
bash gradlew :apps:desktop:jvmJar :apps:desktop:jvmTest :shared:ui:jvmTest :shared:presentation:jvmTest :shared:domain:jvmTest :platform:desktop:test --no-daemon --no-parallel -Pkotlin.compiler.execution.strategy=in-process -Pkotlin.incremental=false
python3 backend/scripts/test-postgres.py --clients
```

The PostgreSQL runner uses only a disposable test database and isolated schemas. No real Steam instance, user process, production workspace or running production backend was modified.

New coverage verifies source/account authorization, canonical names, immutable events, duplicate replay, revocation, two-device override-history isolation, explicit retry after a simulated unsupported backend, independent publication/history warnings, server rollback recovery and migration from the existing M5 schema retaining active policy and source events. A UI test checks that remote override history is informational and that Retry emits no activation action.

Final test results:

| Suite | Passed | Skipped |
| --- | ---: | ---: |
| Backend | 19 | 0 |
| Shared data | 55 | 0 |
| UI | 26 | 0 |
| Presentation | 13 | 0 |
| Domain | 10 | 0 |
| Desktop platform | 9 | 1 |
| Desktop application | 6 | 0 |
| Total | 138 | 1 |

The skipped test is the existing optional real-session notification smoke. Hosted CI and actual Steam/OS matrix testing were not run. The backend Docker image also built successfully with `docker build -f backend/Dockerfile -t ultima-backend:m5 .`.

Initial concurrent checks encountered Kotlin cache contention and a retry query added after SQLDelight generation. Sequential regeneration resolved that issue. A new UI assertion also needed an explicit compatible type. These initial failures were corrected before the final checks. The existing ScrollableTabRow deprecation remains a warning.

## Review and remaining M5

Reviewed immutable server writes, exact retry, local source/cache separation, bounded uploads, recovery requeue, rejection retention, independent warnings and lack of policy/enforcer calls from history ingestion. Pre-edit source snapshots are used because this workspace has no usable Git repository. Previous SQL/SQLite migration files remain byte-identical.

Real native Steam functional testing, broader application/Wayland/Flatpak/Snap feasibility, large-selection/accessibility acceptance and hosted CI remain open. The previous crash-reopen recovery and best-effort launcher-only limitations are unchanged. A stronger or privileged helper still requires separate approval; none was installed.

New file sizes and responsibilities: [activity inventory](M5-audit-files.md).
