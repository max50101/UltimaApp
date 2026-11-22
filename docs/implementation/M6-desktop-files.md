# M6 — desktop file transfers

Implemented 2026-11-20. This completes the desktop queue/UI increment, not the entire M6 milestone.

## Behavior

Inbox now supports explicit file selection for another paired device, a persistent upload/download list, byte progress, retry, cancellation and confirmed server revocation. The recipient chooses Save as and a new destination; nothing downloads merely because it appears in the list. Existing destination files are rejected, and received files are never automatically opened. Server acceptance is distinguished from recipient receipt/save.

Uploads use a private snapshot: edits to the original after queueing do not change the transfer. Local source paths are not persisted or sent to the backend. The private `.ultima-transfer-cache` directory travels with the workspace; cache files use opaque UUID names and private creation permissions. Local reservations are bounded to eight retained transfers / 256 MiB per account; individual files remain limited to 64 MiB. Cache/staging paths are excluded from Git and Docker build contexts.

Upload retries query authoritative server offsets, including after a committed chunk's acknowledgment was lost. Download bytes are forced before SQLite progress commits; a retry truncates any uncommitted tail. Full size/SHA-256 verification precedes adjacent staging and final publication. A matching already-published destination supports recovery after rename succeeded but the SQLite transaction did not commit. Publication never uses replacement options. User source/final files are never deleted by cleanup.

SQLite migration 13.sqm adds file jobs and notice storage (schema 14), preserving tasks and text. Cancellation persists intent immediately; worker progress cannot undo it, and publication checks intent inside its short transaction. Cleanup removes only owned cache/staging files, releasing reservations after successful removal. Completed copies remain after server revocation. Revocation requires backend confirmation and cannot retract already downloaded bytes.

Transfers resume when their workspace reopens and reconnects, with the existing credential policy. Closing, switching workspace or logging out cancels and joins workers before closing the database/transport. Interrupted source preparation becomes a failed entry requiring source selection again. Native file-dialog results are checked against their originating workspace before dispatch. File view/intent processing is separate from text drafts and the task board.

## Verification

```sh
python3 backend/scripts/test-postgres.py --clients
bash gradlew :apps:desktop:jvmJar :apps:desktop:jvmTest :shared:ui:jvmTest --no-daemon --no-parallel -Pkotlin.compiler.execution.strategy=in-process -Pkotlin.incremental=false
```

| Suite | Passed | Skipped |
| --- | ---: | ---: |
| Backend | 26 | 0 |
| Shared data | 61 | 0 |
| Shared UI | 36 | 0 |
| Desktop application | 6 | 0 |
| Total | 129 | 0 |

The two new desktop-engine tests use the real HTTP backend, disposable PostgreSQL schemas, independent actual SQLite files and temporary payloads. They cover offline queueing, immutable snapshots, lost upload acknowledgments, closing/reopening database drivers during upload/download, retained partial progress, checksum rejection and retry from zero, existing-destination protection, cancellation and source revocation after saving. A migration regression preserves task/text fixtures. The UI test verifies explicit Save and confirmed revoke actions across a virtualized list. The controller regression rejects a stale file-dialog action after switching workspaces. Desktop JAR built; fixture screenshot visually inspected at `kmp/shared/ui/build/reports/m6-files-desktop.png`.

Initial checks exposed invalid default callback lambdas, test fixture/type errors and a UI test assuming offscreen lazy-list nodes existed. These were corrected before the passing runs. The existing ScrollableTabRow deprecation remains. No application database, running backend deployment, actual user payloads or Steam state was modified.

## Review and remaining scope

Reviewed source changes against pre-edit snapshots because this directory has no Git metadata. Checked IO ownership, credential boundaries, destination handling, cancellation/publication races, database compatibility, structured worker shutdown and bounded cache reservations. No new dependency/module or privileged component was added.

Native chooser code compiled, but physical dialog interaction, physical multi-PC acceptance, disk power-loss behavior and coordinated backup/restore were not exercised. No filesystem encryption or protection against malicious same-user filesystem races is claimed. Moving/removing a selected destination's parent may require choosing Save as again. The backend still requires its existing blob-directory configuration and restart/update to expose file routes.

M6 still needs cross-user grants/revocation, delivery receipts, scheduled server cleanup and full acceptance/restore checks. Android remains deferred. See [backend protocol](M6-files.md) and [new-file inventory](M6-desktop-files-inventory.md).
